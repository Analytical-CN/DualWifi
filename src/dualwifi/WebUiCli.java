package dualwifi;

import android.content.Context;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Looper;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.json.*;

/**
 * Privileged command-line bridge for the Web UI.
 *
 * 状态目录必须和守护用同一个：曾经守护写到模块目录外、面板还读模块目录里，
 * 结果就是"面板说没连上、其实连着"（2026-11-28 整包安装后暴露）。
 * 放在模块目录外还有一个原因：KernelSU 重装模块会把模块目录整个换掉。
 */
public final class WebUiCli {
  // 只有这一个路径常量：模块目录里不再存任何运行状态。
  private static final File STATE = new File("/data/adb/dualwifi");
  private static final File PREFS = new File(STATE, "preferences.json");

  private static final File STATUS = new File(STATE, "status.json");
  /** 自己认识的状态契约版本。守护写更高版本时，说明面板比模块旧，
   *  双方对字段含义的理解可能已经不一致——这时宁可明说"请更新"，
   *  也不要拿旧读法去解释新字段。详见 `文档/状态契约.md`。 */
  private static final int CONTRACT = 3;
  /** 上一次扫描的成品。webui.sh 的 scan 分支直接读它，省掉起 JVM 与等系统扫描。 */
  private static final File SCAN = new File(STATE, "scan.json");
  /** 系统一次扫描要 3～6 秒才回填缓存，原实现只等 1.5 秒，缓存被清时就会读到空表。 */
  private static final long SCAN_WAIT_MS = 6000L;
  private static WifiManager manager;

  public static void main(String[] args) {
    try {
      JSONObject out;
      if ((args.length == 1 || args.length == 4)
          && args[0].matches("portal-(primary|secondary)-(browser|system)")) {
        String[] portalArgs = args[0].split("-");
        Target target = args.length == 4 ? new Target(args[1], args[2], args[3]) : null;
        out = portal(portalArgs[1], portalArgs[2], target);
      } else if (args.length <= 2 && "portal-owner".equals(args[0])) {
        out = portalOwner(args.length == 2 ? args[1] : null);
      } else {
        if (args.length != 1) throw new IllegalArgumentException("expected one action");
        switch (args[0]) {
          // status 这条正常路径根本不进这里：webui.sh 发现是 status 就直接读文件返回，
          // 不启 JVM（一次 app_process 要 986ms，而读完三个小文件只要 10ms）。
          // 面板只在快路径报 running=false 时才回来调 status-deep，那时才需要
          // 向系统查主网——守护不在时只有 getConnectionInfo() 知道主网是谁。
          // 两个名字指向同一份实现，不留第二套逻辑。
          case "status": case "status-deep": out = status(); break;
          case "diagnose": out = diagnose(); break;
          case "scan": out = scan(); break;
          case "connect": out = connect(); break;
          case "apply": out = apply(); break;
          default: throw new IllegalArgumentException("unknown action");
        }
      }
      System.out.println(out.toString());
    } catch (Throwable t) {
      System.out.println(error(message(t)));
    }
  }

  /** 深查询版状态：只在面板发现快路径报 running=false 时才走到这里。
   *  守护在跑时状态文件就是权威；守护不在时那份记录可能停在几小时前，
   *  主网只能问系统（getConnectionInfo）——这一步要起 JVM 还要进 Android API，
   *  所以绝不能放在开屏必经路径上（开屏走 webui.sh 的直读快路径，10ms）。
   *  两条路径的输出形状必须一致：面板只认 status / running / stale 三个键。 */
  private static JSONObject status() throws Exception {
    JSONObject out = new JSONObject().put("ok", true);
    JSONObject stat = readJson(STATUS);
    if (stat == null) stat = new JSONObject();
    boolean alive = daemonProcessAlive();
    boolean running = alive && heartbeatFresh();
    // 守护不在时状态文件可能不存在或很旧：主网仍要如实显示，否则面板会把
    // "已经连着主网"说成"未连接"，还会把扩展列表整片置灰。
    // 只在守护确实没跑时才查系统——守护在跑时双链下 getConnectionInfo() 可能是副链。
    // 这是全仓唯一允许"绕过真源直接问系统"的状态读取点，所以必须留下痕迹：
    // primarySource=system 会一路传到面板，让用户知道这半边信息不是守护测的。
    String primarySource = "daemon";
    if (!running) {
      if (hasPrimary(stat)) primarySource = "daemon-stale";
      else { fillPrimaryFromSystem(stat); primarySource = "system"; }
    }
    int schema = stat.optInt("schema", 1);
    long ts = stat.optLong("ts", 0);
    // age 是"这份快照离现在多久"，不是"状态还新不新鲜"：链路稳定时守护本来
    // 就不重写它（见守护 publish 的注释）。判活只能看 running（心跳）。
    long age = ts > 0 ? Math.max(0, System.currentTimeMillis() - ts) : -1;
    // 主网的新鲜度必须单独算：副链每轮都在写，主网可能十分钟前就没确认了。
    // 拿整个文件的 ts 当主网的 ts，会把"十分钟没核对"说成"三秒前"。
    JSONObject primaryLink = stat.optJSONObject("primaryLink");
    long primaryTs = primaryLink == null ? 0 : primaryLink.optLong("ts", 0);
    long primaryAge = primaryTs > 0 ? Math.max(0, System.currentTimeMillis() - primaryTs) : -1;
    out.put("status", stat);
    out.put("running", running);
    // 进程还在、心跳却停了 = 卡死。和"根本没启动"是两回事：
    // 前者要重启服务，后者要查模块有没有装上，面板不能把两者说成同一句话。
    out.put("stale", alive && !running);
    // 契约版本：守护写了比本 CLI 更新的结构时，旧读法可能把新字段解释错，
    // 这时面板只能说"请更新模块"，不许猜。详见 `文档/状态契约.md`。
    out.put("schema", schema);
    out.put("contract", schema > CONTRACT ? "newer" : "ok");
    out.put("age", age);
    out.put("primaryAge", primaryAge);
    out.put("primarySource", primarySource);
    // 门户归属单独补一份：status.json 里有，但它可能是几小时前写的，
    // 而面板只认这个字段决定显示「系统窗口」还是「模块窗口」。守护没跑时
    // 不补就会一律说成系统窗口——用户照着按钮点「改用模块」，其实早就是模块了。
    out.put("portalOwner", readPortalOwner());
    return out;
  }

  /** 一次性回答「卡在哪一段」：选网 → 系统受理 → 链路 → 门户。
   *
   *  为什么需要它：面板上那些提示（「接入点没接受请求」「设备拒绝了请求」）都是猜的，
   *  用户和开发者都无从下手。这里把四段分开判，每段要么给证据，要么明说「不知道」。
   *
   *  证据只有两处来源，不在别处再造第三套：
   *    ① 守护写的 status.json —— stage / stageWhy 是它亲眼看到的（发单、超时、caps）；
   *    ② 此刻能直接问到的系统事实 —— 目标接入点还在不在扫描缓存里。
   *  后者特别重要：`No secondary cmm candidate` 这类系统内部判断我们看不到，
   *  但"这台 AP 现在还在不在扫描结果里"是等价的、我们能看见的证据。
   *
   *  判不出来就写 unknown，绝不为了话好听而编一个原因。 */
  private static JSONObject diagnose() throws Exception {
    JSONObject stat = readJson(STATUS);
    if (stat == null) stat = new JSONObject();
    boolean alive = daemonProcessAlive();
    boolean running = alive && heartbeatFresh();
    Link primary = linkOf(stat, "primary");
    Link secondary = linkOf(stat, "secondary");
    String stage = stat.optString("stage", "");
    String why = stat.optString("stageWhy", "");

    JSONArray segments = new JSONArray();
    String verdict = "unknown";
    String advice = "";

    // ---- ① 选网：目标是谁，此刻还扫不扫得到 ----
    String targetBssid = stat.optString("targetBssid", "");
    JSONObject sl = stat.optJSONObject("secondaryLink");
    if (targetBssid.isEmpty() && sl != null) targetBssid = sl.optString("bssid", "");
    ScanResult seen = findInCache(targetBssid);
    long seenAgeMs = cacheAgeMs(seen);
    String selState, selDetail;
    if (!running) {
      selState = "unknown"; selDetail = "守护没在跑，选网过程没有记录";
    } else if (stage.isEmpty()) {
      selState = "unknown"; selDetail = "守护还没写阶段（刚启动）";
    } else {
      selState = "SEARCHING".equals(stage) ? "wait" : "ok";
      selDetail = why.isEmpty() ? "目标 " + (secondary.ssid.isEmpty() ? "未定" : secondary.ssid) : why;
    }
    if (!targetBssid.isEmpty()) {
      // 链路已经建成时，"现在不在扫描缓存里"是必然的——建好之后守护就不扫了，
      // 缓存自然会老化。这时候还照念这句话，就成了自相矛盾（上一行说已建成，
      // 下一行说扫不到），正是契约里要杜绝的"陈述环失真"。
      boolean settled = "ONLINE".equals(stage) || "CONNECTED".equals(stage) || "PORTAL".equals(stage);
      if (settled) selDetail += "；已在这台接入点上建成链路";
      else if (seen == null) selDetail += "；这台接入点此刻已不在扫描缓存里";
      else selDetail += "；这台接入点 " + (seenAgeMs >= 0 ? (seenAgeMs / 1000) + " 秒前" : "曾")
          + "扫到（" + seen.level + "dBm）";
    }
    segments.put(seg("select", "选网", selState, selDetail));

    // ---- ② 系统受理：单子交出去了吗，系统给回答了吗 ----
    String sysState, sysDetail;
    if (!running) {
      sysState = "unknown"; sysDetail = "守护没在跑，系统侧没人记录";
    } else if ("REQUESTED".equals(stage)) {
      // 45 秒内没有候选是常态失败：发单后系统要自己扫一轮，扫不到就静默等到超时。
      sysState = "wait";
      sysDetail = "请求已交给系统，正在等它把目标接入点扫进候选";
      // 判据是"新鲜度"，不是"缓存里有没有"：缓存能留几分钟，系统选候选只用当轮扫描。
      // 2026-12-06 16:25 就是这样——缓存里明明有 3b:e3，系统两轮扫描都没带回它，
      // 白等满 45 秒。只看"在不在缓存"会给出"一切正常"的假安慰。
      boolean staleTarget = !targetBssid.isEmpty()
          && (seen == null || (seenAgeMs >= 0 && seenAgeMs > 60000L));
      if (staleTarget) {
        sysState = "fail";
        sysDetail = "请求已交给系统，但目标接入点最近一分钟都没被扫到——"
            + "系统每 20 秒扫一轮，扫不到它就没有候选，只能等超时";
        verdict = "system_no_candidate";
        advice = "换同 SSID 的另一个接入点，通常几秒就成；"
            + "若这个频段整体只有这一台，就得靠近路由器或改用别的网络";
      }
    } else if ("BLOCKED".equals(stage)) {
      sysState = "fail"; sysDetail = why;
      verdict = why.contains("密码") ? "bad_credentials" : "system_rejected";
    } else if ("SEARCHING".equals(stage)) {
      sysState = "wait"; sysDetail = "还没发单：" + why;
      if ("unknown".equals(verdict)) verdict = "no_candidate";
    } else {
      sysState = "ok"; sysDetail = "系统已建成第二条链路";
    }
    segments.put(seg("system", "系统受理", sysState, sysDetail));

    // ---- ③ 链路：接口在不在，能不能通 ----
    String linkState, linkDetail;
    if (!secondary.present) {
      linkState = "fail"; linkDetail = "没有第二条链路";
      if ("unknown".equals(verdict)) verdict = "no_second_link";
    } else if (Boolean.TRUE.equals(secondary.validated)) {
      linkState = "ok";
      linkDetail = bandName(secondary.band) + " " + secondary.ssid + "，已通过联网验证";
    } else if (Boolean.FALSE.equals(secondary.validated)) {
      linkState = "warn";
      linkDetail = bandName(secondary.band) + " " + secondary.ssid + "，已连上但系统没验证通过";
      if ("unknown".equals(verdict)) verdict = "not_validated";
    } else {
      linkState = "unknown";
      linkDetail = "已连上，验证结果未知";
    }
    segments.put(seg("link", "链路", linkState, linkDetail));

    // ---- ④ 门户：需不需要登录，归谁管 ----
    String owner = readPortalOwner();
    String result = stat.optString("portalResult", "");
    String portalState, portalDetail;
    if (!secondary.present) {
      portalState = "skip"; portalDetail = "还没有第二条链路，暂时谈不上门户";
    } else if (Boolean.TRUE.equals(secondary.portal)) {
      portalState = "warn";
      portalDetail = "需要网页登录，当前由" + ("module".equals(owner) ? "模块窗口" : "系统窗口") + "接管";
      if ("online".equals(verdict) || "unknown".equals(verdict)) verdict = "needs_portal";
      if (advice.isEmpty()) advice = "打开门户登录页完成认证";
    } else if (Boolean.TRUE.equals(secondary.validated)) {
      portalState = "ok"; portalDetail = "不需要登录（已通过验证）";
      if ("unknown".equals(verdict)) verdict = "online";
    } else {
      portalState = "unknown"; portalDetail = "不知道需不需要登录：系统没给门户标记，链路也没通过验证";
      if ("unknown".equals(verdict)) verdict = "not_validated";
    }
    if (!result.isEmpty()) portalDetail += "；上次打开结果：" + result;
    segments.put(seg("portal", "门户", portalState, portalDetail));

    JSONObject out = new JSONObject().put("ok", true);
    out.put("running", running);
    out.put("stale", alive && !running);
    out.put("stage", stage);
    out.put("why", why);
    out.put("verdict", verdict);
    out.put("advice", advice);
    out.put("portalOwner", owner);
    out.put("segments", segments);
    // 链路摘要给面板直接用，免得它再从 status 里翻。
    out.put("primary", new JSONObject().put("ssid", primary.ssid)
        .put("band", primary.band).put("validated", primary.validated == null ? JSONObject.NULL : primary.validated));
    out.put("secondary", new JSONObject().put("ssid", secondary.ssid)
        .put("band", secondary.band).put("present", secondary.present)
        .put("validated", secondary.validated == null ? JSONObject.NULL : secondary.validated)
        .put("portal", secondary.portal == null ? JSONObject.NULL : secondary.portal));
    return out;
  }

  private static JSONObject seg(String id, String label, String state, String detail) throws Exception {
    return new JSONObject().put("id", id).put("label", label)
        .put("state", state).put("detail", detail);
  }

  private static String bandName(int band) {
    return band == 1 ? "2.4G" : band == 2 ? "5G" : band == 3 ? "6G" : "未知频段";
  }

  /** 目标接入点此刻在不在系统扫描缓存里。这是「系统扫不扫得到」的等价证据。 */
  private static ScanResult findInCache(String bssid) {
    if (bssid == null || bssid.isEmpty()) return null;
    try {
      for (ScanResult ap : wifi().getScanResults()) {
        if (bssid.equalsIgnoreCase(ap.BSSID)) return ap;
      }
    } catch (Throwable ignored) { }
    return null;
  }


  /** 这条扫描结果离现在多久（毫秒，-1 = 系统没给时间戳）。
   *  ScanResult.timestamp 是 elapsedRealtimeNanos/1000，单位微秒。 */
  private static long cacheAgeMs(ScanResult ap) {
    if (ap == null || ap.timestamp <= 0) return -1;
    long nowUs = android.os.SystemClock.elapsedRealtimeNanos() / 1000L;
    if (ap.timestamp > nowUs) return -1;
    return (nowUs - ap.timestamp) / 1000L;
  }


  /** 主网在不在。走 linkOf，新旧两种形状在那里已经统一翻译过一次。 */
  private static boolean hasPrimary(JSONObject stat) {
    return linkOf(stat, "primary").present;
  }

  /** 守护没跑时的兜底：只能从系统问出主网是谁，问不出它验没验证。
   *
   *  `getConnectionInfo()` 只给 SSID/BSSID/频率，`VALIDATED` 与 `CAPTIVE_PORTAL`
   *  挂在 NetworkCapabilities 上，而那些能力属于"当前默认网络"，双链路下
   *  未必是主网那一张。所以这里宁可把 validated 写成 null（未知），
   *  也不写 false——false 会让面板说"未联网，点此登录"，把好端端的网络说成待认证。
   *  读方必须把 null 当第三态显示，契约文档里有这一条。 */
  private static void fillPrimaryFromSystem(JSONObject stat) throws Exception {
    WifiInfo info = wifi().getConnectionInfo();
    if (info == null) return;
    String ssid = displaySsid(info.getSSID());
    int band = frequencyBand(info.getFrequency());
    if (!validSsid(ssid) || ssid.isEmpty() || "<unknown ssid>".equals(ssid) || band == 0) return;
    long now = System.currentTimeMillis();
    stat.put("primary", ssid).put("primaryBand", band).put("primaryBssid", info.getBSSID())
        .put("primaryValidated", false)
        // 同时补契约形状：面板只读 primaryLink，不必为"守护在/不在"写两套读法。
        .put("primaryLink", new JSONObject()
            .put("present", true).put("ssid", ssid).put("band", band)
            .put("bssid", info.getBSSID())
            .put("validated", JSONObject.NULL).put("portal", JSONObject.NULL)
            .put("ts", now).put("source", "system"));
  }

  /** 守护是不是"在干活"。进程在 ≠ 在干活：2026-11-28 那个守护卡在一条 su 通知命令上，
   *  进程活了三小时，日志和状态文件全停那一刻，掉线不重连，面板却照样显示"已连接"。
   *  所以除了看进程，还要看心跳文件（守护每轮巡检写一次）。
   *  超过 90 秒没更新就当作没在跑——面板会如实说服务没响应，而不是骗人。
   *  心跳文件不存在（老版本或刚装还没跑第一轮）时只按进程判断，不误报。 */
  private static boolean daemonRunning() {
    return daemonProcessAlive() && heartbeatFresh();
  }

  /** 守护在不在。三步：读 PID 文件 → 看 /proc 里还有没有这个号 → **核对它不是别人**。
   *  pid 文件在进程被 kill 之后不会被清理，只看文件会把死掉的进程说成活的；
   *  而 PID 号还会被复用，只看号码会把系统里的别的进程说成守护。两件事都实测踩过。
   *  没有 PID 文件（老版本守护、或刚装上还没跑第一轮）时退化为"心跳新鲜即算在跑"：
   *  宁可把卡死说成在跑，也不要把活着的服务报成"没运行"——后者会让用户去重装一个
   *  完全正常的模块，代价大得多。
   *  ⚠ 不能用 pgrep：实测这台机器上 `pgrep -f 'DualWifiDaemon$'` 恒失败
   *  （toybox 把 cmdline 尾部的 NUL 当空格，`$` 锚不上），去掉锚定又会命中
   *  pgrep 自己的命令行。两条路一条恒假一条恒真，都没有可用性。 */
  private static boolean daemonProcessAlive() {
    String pid = "";
    try {
      File f = new File(STATE, "pid");
      if (f.isFile()) pid = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
    } catch (Throwable ignore) {}
    if (!pid.matches("\\d+")) return heartbeatFresh();
    // PID 号会被复用：设备重启后 PID 空间重置，同一个号归了别的进程。
    // 只看 /proc/<pid> 在不在，就会把系统里的别的进程认成守护——2026-11-30 实测，
    // 旧号 7598 开机时被占用，service.sh 判"already running, skip"，守护整夜没起来。
    // 所以必须核对 cmdline 里有没有我们的类名。cmdline 是 NUL 分隔的，
    // 解码成字符串后直接做包含判断即可（不要锚定结尾，toybox 会把尾 NUL 当空格）。
    File proc = new File("/proc", pid);
    if (!proc.isDirectory()) return false;
    try {
      String cmd = new String(Files.readAllBytes(new File(proc, "cmdline").toPath()),
          StandardCharsets.UTF_8);
      return cmd.contains("dualwifi.DualWifiDaemon");
    } catch (Throwable e) {
      // 读不到就当它不在：/proc 条目在进程退出瞬间会消失，这是竞态不是异常。
      return false;
    }
  }

  private static boolean heartbeatFresh() {
    File hb = new File(STATE, "hb");
    if (!hb.isFile()) return true;
    long ts;
    try {
      ts = Long.parseLong(
          new String(Files.readAllBytes(hb.toPath()), StandardCharsets.UTF_8).trim());
    } catch (Throwable ignore) {
      return true;
    }
    return System.currentTimeMillis() / 1000 - ts < 90;
  }

  private static Context systemCtx;

  /** app_process 下取系统 Context 的同一处入口：wifi() 与 portal-owner 共用，
   *  ActivityThread.systemMain 一个进程只该走一次。 */
  static Context systemContext() throws Exception {
    if (systemCtx == null) {
      if (Looper.myLooper() == null) Looper.prepare();
      Class<?> at = Class.forName("android.app.ActivityThread");
      Object thread = at.getMethod("systemMain").invoke(null);
      systemCtx = (Context) at.getMethod("getSystemContext").invoke(thread);
      if (systemCtx == null) throw new IllegalStateException("Android system context unavailable");
    }
    return systemCtx;
  }

  private static WifiManager wifi() throws Exception {
    if (manager == null) {
      manager = (WifiManager) systemContext().getSystemService(Context.WIFI_SERVICE);
      if (manager == null) throw new IllegalStateException("Android Wi-Fi service unavailable");
    }
    return manager;
  }

  private static long newestStamp(WifiManager wifi) {
    long newest = 0;
    for (ScanResult ap : wifi.getScanResults()) if (ap.timestamp > newest) newest = ap.timestamp;
    return newest;
  }

  private static JSONObject scan() throws Exception {
    JSONObject stat = daemonRunning() ? readJson(STATUS) : null;
    // phase 是契约字段名；state 只在 v1.12 的旧快照里才有，一并认。
    boolean requestActive = stat != null
        && "REQUESTING".equals(stat.optString("phase", stat.optString("state", "")));
    if (!requestActive) {
      // 息屏或刚唤醒时扫描缓存会被系统清空，而单次扫描要 3～6 秒才回填。
      // 原来固定等 1.5 秒就返回，于是"已连接"与"未发现附近网络"同时出现。
      WifiManager wifi = wifi();
      long before = newestStamp(wifi);
      run("cmd", "wifi", "start-scan");
      long deadline = android.os.SystemClock.elapsedRealtime() + SCAN_WAIT_MS;
      while (android.os.SystemClock.elapsedRealtime() < deadline) {
        if (newestStamp(wifi) > before) break;
        Thread.sleep(400L);
      }
    }
    JSONObject out = new JSONObject().put("ok", true).put("networks", scanNetworks())
        .put("note", requestActive
            ? "Connection is pending; showing the current Android scan cache without interrupting it"
            : "Showing Android scan cache; results may not yet reflect the requested scan")
        .put("ts", System.currentTimeMillis());
    // 落盘给下一次开屏用：webui.sh 的 scan 分支直接吐这个文件，不再起 JVM、不再等系统扫描。
    // 写和读都是这一份 JSON，没有第二套序列化，不会出现"面板的和守护的字段不一致"。
    writeCache(SCAN, out);
    return out;
  }

  /** 先写临时文件再原子替换：面板随时可能在读，半截 JSON 会让它报格式错误。 */
  private static void writeCache(File target, JSONObject json) {
    try {
      File dir = target.getParentFile();
      if (dir != null && !dir.exists()) dir.mkdirs();
      File temp = new File(dir, target.getName() + ".tmp");
      Files.write(temp.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(temp.toPath(), target.toPath(),
          StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (Exception ignore) {
      // 缓存写不进去只是下次开屏慢一点，不能让它打断真正的扫描结果返回。
    }
  }

  static JSONArray scanNetworks() throws Exception {
    WifiManager wifi = wifi();
    List<WifiConfiguration> profiles = profiles(wifi);
    JSONObject stat = daemonRunning() ? readJson(STATUS) : null;
    WifiInfo primary = wifi.getConnectionInfo();
    Map<String, ScanResult> unique = new LinkedHashMap<>();
    for (ScanResult ap : wifi.getScanResults()) {
      int band = frequencyBand(ap.frequency);
      if (band == 0 || !validBssid(ap.BSSID) || !validSsid(ap.SSID)
          || "<unknown ssid>".equals(ap.SSID)) continue;
      String key = ap.SSID + "/" + band;
      ScanResult previous = unique.get(key);
      if (previous == null || (ap.timestamp >= previous.timestamp && ap.level > previous.level)
          || (ap.timestamp > previous.timestamp && ap.level >= previous.level - 3)) unique.put(key, ap);
    }
    JSONArray networks = new JSONArray();
    for (ScanResult ap : unique.values()) {
      int band = frequencyBand(ap.frequency);
      String bssid = ap.BSSID.toLowerCase(Locale.ROOT);
      String security = security(ap.capabilities);
      boolean saved = supportsSecurity(security) && savedProfile(profiles, ap.SSID, security, ap);
      boolean isPrimary = matchesStatus(stat, "primary", ap.SSID, bssid, band)
          || (stat == null && matchesPrimary(primary, ap.SSID, bssid, band));
      String role = isPrimary ? "primary"
          : matchesStatus(stat, "secondary", ap.SSID, bssid, band) ? "secondary" : "";
      // 门户标记直接读契约字段。原来这里调 needsPortal()，它在 UP/CHECKING 时也返回
      // true，等于把"已验证或刚连上"也说成"门户认证中"——面板上那句"门户认证中"
      // 因此经常是假的。守护已经明确写了 portal 真假，读方不该再自己推。
      boolean portal = !role.isEmpty() && Boolean.TRUE.equals(linkOf(stat, role).portal);
      networks.put(new JSONObject().put("ssid", ap.SSID).put("band", band).put("rssi", ap.level)
          .put("bssid", bssid).put("security", security).put("saved", saved)
          .put("connected", !role.isEmpty()).put("portal", portal).put("role", role));
    }
    return networks;
  }

  /** 在当前扫描缓存里找这台 AP。allowSibling=true 时同 SSID 同频段的兄弟接入点也算。 */
  private static ScanResult findAp(WifiManager wifi, Target t, boolean allowSibling) {
    ScanResult best = null;
    try {
      for (ScanResult ap : wifi.getScanResults()) {
        if (!t.ssid.equals(ap.SSID)) continue;
        if (frequencyBand(ap.frequency) != t.band) continue;
        if (!allowSibling && !t.bssid.equalsIgnoreCase(ap.BSSID)) continue;
        if (best == null || ap.level > best.level) best = ap;
      }
    } catch (Exception ignored) { }
    return best;
  }

  /** 主动发起一次扫描，最多等约 3 秒。系统的扫描缓存随时可能被清，
   *  缓存空不等于网络不存在——这时该模块自己重扫，而不是叫用户回去点刷新。
   *  前 1.4 秒只认原来那台接入点（尽量别换），之后同 SSID 的兄弟接入点也接受：
   *  多 AP 环境下系统自己也会换，换到同 SSID 的另一台对用户毫无区别。
   *  放宽只发生在"找哪台 AP"，SSID 不同绝不顶替。 */
  private static ScanResult rescanAp(WifiManager wifi, Target t) {
    try { wifi.startScan(); } catch (Exception ignored) { }
    for (int i = 0; i < 7; i++) {
      try { Thread.sleep(450); } catch (InterruptedException e) { return null; }
      ScanResult hit = findAp(wifi, t, i >= 3);
      if (hit != null) return hit;
    }
    return null;
  }

  private static JSONObject connect() throws Exception {
    String[] fields = readNulFields(5);
    Target target = new Target(fields[0], fields[1], fields[2]);
    String security = fields[3], password = fields[4];
    if (!supportsSecurity(security)) throw new IllegalArgumentException("unsupported security");
    WifiManager wifi = wifi();
    // 面板上那一条来自几十秒前的扫描快照，而这里读的是系统**当前**的扫描缓存。
    // 缓存被系统清掉（或刚好刷过一轮）时这条就不在表里——2026-12-06 实测，用户点了
    // 一条明明在列表里的网络，得到的就是 "access point not found"。
    // 处理顺序：精确匹配 → 主动重扫再匹配 → 同 SSID 兄弟接入点 → 还不够才算真没了。
    ScanResult selected = findAp(wifi, target, false);
    if (selected == null) selected = rescanAp(wifi, target);
    if (selected == null) throw new IllegalStateException("access point not found; rescan");
    if (!target.bssid.equalsIgnoreCase(selected.BSSID)) {
      // 同一 SSID 的兄弟接入点是同一个网络（同子网、用户无感），系统自己在多 AP
      // 环境下也会这么换。既然扫描里只剩它，就按它建链，别把用户挡回去重扫。
      // 注意这只放宽"找哪台 AP"，SSID 仍然必须一致——不同 SSID 绝不会互相顶替。
      target = new Target(target.ssid, selected.BSSID, String.valueOf(target.band));
    }
    // 安全类型以后端刚扫到的这一条为准，不拿前端那份快照做相等比较。
    // 开放型校园网（WHUT-DORM 就是）同一接入点会同时广播 open 与 OWE，
    // 两次扫描取到哪一个都正常；当成"已变化"会把正常连接挡在门外——
    // 用户看到的"接入点或安全类型已变化"就是这么来的，配置其实没变。
    String actualSecurity = security(selected.capabilities);
    if (!supportsSecurity(actualSecurity)) throw new IllegalArgumentException("unsupported security");
    security = actualSecurity;
    int networkId = savedNetworkId(profiles(wifi), target.ssid, security, selected);
    boolean running = daemonRunning();
    JSONObject stat = running ? readJson(STATUS) : null;
    WifiInfo primary = wifi.getConnectionInfo();
    String role = matchesStatus(stat, "primary", target.ssid, target.bssid, target.band) ? "primary"
        : matchesStatus(stat, "secondary", target.ssid, target.bssid, target.band) ? "secondary"
        : matchesPrimary(primary, target.ssid, target.bssid, target.band) ? "primary" : "";
    if (!role.isEmpty()) {
      // portal 只报"守护明确说需要登录"，不知道就报 false：
      // 原来这里用 needsPortal()，而它在 UP 时也返回 true，等于告诉面板
      // "已验证的链路还需登录"。面板当前没消费这个字段，但错值留着迟早误导人。
      return connectResult(true, networkId >= 0,
          Boolean.TRUE.equals(linkOf(stat, role).portal), role);
    }
    // 双链路下 getConnectionInfo() 可能返回副链：主网频段以守护写入的 status 为准。
    Link knownPrimary = linkOf(stat, "primary");
    int knownPrimaryBand = knownPrimary.present ? knownPrimary.band : 0;
    boolean validPrimary = primary != null && primary.getNetworkId() >= 0
        && validSsid(displaySsid(primary.getSSID())) && !"<unknown ssid>".equals(primary.getSSID());
    boolean sameBandAsPrimary = stat != null && knownPrimaryBand != 0
        ? target.band == knownPrimaryBand
        : validPrimary && target.band == frequencyBand(primary.getFrequency());
    // 面板只负责扩展链路。同频段目标等于"换主网"，那条路会拆掉已在跑的副链，
    // 归用户在系统 Wi-Fi 设置里决定；这里在写任何配置之前就拒绝，
    // 避免顺手把保存网络打开、引出一次系统自动切网。
    if (sameBandAsPrimary) throw new IllegalStateException("primary band; switch it in system settings");
    if (!running) throw new IllegalStateException("daemon is not running");
    if (networkId < 0) networkId = addProfile(wifi, target.ssid, security, password);
    // 用户这次带了密码，就一定是"我知道这条的密码"（首次连接，或路由器换过密码）。
    // 已保存的 profile 也要跟着改：否则面板点了半天，系统用的还是那份旧凭据。
    else if (!password.isEmpty()) updatePassword(wifi, networkId, security, password);
    if (networkId >= 0) enableSavedProfile(wifi, networkId);
    JSONObject prefs = new JSONObject()
        .put("primary", new JSONObject().put("ssid", "").put("band", 0))
        .put("secondary", target.json().put("requestId", UUID.randomUUID().toString()));
    writeAtomic(PREFS, prefs.toString());
    return connectResult(false, true, false, "secondary");
  }

  private static void enableSavedProfile(WifiManager wifi, int networkId) {
    try {
      Object result = WifiManager.class.getMethod("enableNetwork", int.class, boolean.class)
          .invoke(wifi, networkId, false);
      if (!Boolean.TRUE.equals(result)) throw new IllegalStateException("enableNetwork returned false");
    } catch (ReflectiveOperationException | RuntimeException e) {
      throw new IllegalStateException("Android rejected the selected Wi-Fi profile");
    }
  }

  private static JSONObject connectResult(boolean connected, boolean saved, boolean portal, String role)
      throws JSONException {
    return new JSONObject().put("ok", true).put("connected", connected).put("queued", !connected)
        .put("saved", saved).put("portal", portal).put("role", role);
  }

  private static boolean matchesPrimary(WifiInfo primary, String ssid, String bssid, int band) {
    return primary != null && primary.getNetworkId() >= 0 && band == frequencyBand(primary.getFrequency())
        && bssid.equalsIgnoreCase(primary.getBSSID()) && ssid.equals(displaySsid(primary.getSSID()));
  }

  /** 契约形状的链路视图。`validated` / `portal` 用 Boolean，null 表示"不知道"——
   *  这不是偷懒，是第三种事实：守护没跑时只能向系统问到 SSID，问不到验证状态。
   *  把"未知"写成 false，面板就会说"未联网，点此登录"，把正常的网络说成待认证。
   *
   *  全仓所有"从 status.json 读一条链路"的地方都必须经过 linkOf()。
   *  原来每个读点多自己拼一遍平铺键，schema 一变就有的人读到了、有的人没读到——
   *  2026-12-06 那四个症状全部是这么产生的。 */
  private static final class Link {
    boolean present;
    String ssid = "";
    String bssid = "";
    int band;
    Boolean validated;
    Boolean portal;
  }

  /** 唯一的状态翻译点：契约字段优先，没有就按 v1.12 的平铺键还原。
   *  读方不许在别处再写第二套。 */
  private static Link linkOf(JSONObject stat, String role) {
    Link link = new Link();
    if (stat == null) return link;
    boolean primary = "primary".equals(role);
    JSONObject nested = stat.optJSONObject(primary ? "primaryLink" : "secondaryLink");
    if (nested != null) {
      link.present = nested.optBoolean("present", false);
      link.ssid = nested.optString("ssid", "");
      link.bssid = nested.optString("bssid", "");
      link.band = nested.optInt("band", 0);
      link.validated = nested.isNull("validated") ? null : Boolean.valueOf(nested.optBoolean("validated", false));
      link.portal = nested.isNull("portal") ? null : Boolean.valueOf(nested.optBoolean("portal", false));
      return link;
    }
    // ---- 以下只服务 schema<3 的旧状态文件，v1.14 随兼容键一起删 ----
    if (primary) {
      link.ssid = stat.optString("primary", "");
      link.bssid = stat.optString("primaryBssid", "");
      link.band = stat.optInt("primaryBand", 0);
      link.present = !link.ssid.isEmpty() && link.band != 0;
      link.validated = Boolean.valueOf(stat.optBoolean("primaryValidated", false));
      link.portal = Boolean.valueOf(stat.optBoolean("primaryPortal", false));
    } else {
      link.ssid = stat.optString("ssid", "");
      link.bssid = stat.optString("secondaryBssid", "");
      link.band = stat.optInt("band", 0);
      // 旧文件从来没有写过"副链在不在"：只能按阶段推。这是唯一一处允许推断的地方，
      // 因为旧文件确实没这个字段，别无选择；schema>=3 之后不再走这条分支。
      String phase = stat.optString("state", "");
      link.present = !link.ssid.isEmpty() && link.band != 0
          && ("UP".equals(phase) || "CHECKING".equals(phase) || "PORTAL".equals(phase));
      link.validated = Boolean.valueOf("UP".equals(phase));
      link.portal = Boolean.valueOf("PORTAL".equals(phase));
    }
    return link;
  }

  private static boolean matchesStatus(JSONObject stat, String role, String ssid, String bssid, int band) {
    if (stat == null) return false;
    Link have = linkOf(stat, role);
    if (!have.present) return false;
    if (!ssid.equals(have.ssid)) return false;
    if (band != 0 && have.band != 0 && band != have.band) return false;
    // 副链的 BSSID 来自能力回调，系统同步查能力时常常脱敏成空串。空值不能拿来否决，
    // 否则每次点"网页登录"都回"接入点已变化、请刷新"，而实际什么都没变。
    if (!bssid.isEmpty() && !have.bssid.isEmpty() && !bssid.equalsIgnoreCase(have.bssid)) return false;
    return true;
  }

  private static boolean needsPortal(JSONObject stat, String role) {
    // 门户能力位是系统验证结果的瞬时快照，用户从看到"需要登录"到点下按钮之间经常已经变过。
    // 这里只挡"这条链路根本不在这"的情况——用户主动点了"网页登录"就是明确意图，
    // 门户到底有没有、是哪一页，由浏览器里的探测去回答。
    // 所以判据只有一条：这条链路在不在。不要再往里加"系统说需不需要"。
    if (stat == null) return false;
    return linkOf(stat, role).present;
  }

  private static int frequencyBand(int freq) {
    return freq >= 2400 && freq <= 2500 ? 1 : freq >= 4900 && freq <= 5900 ? 2 : 0;
  }

  private static boolean validSsid(String ssid) {
    return ssid != null && !ssid.isEmpty() && ssid.indexOf(0) < 0
        && ssid.getBytes(StandardCharsets.UTF_8).length <= 32;
  }

  private static boolean validBssid(String bssid) {
    return bssid != null && bssid.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
        && !bssid.equals("00:00:00:00:00:00") && !bssid.equals("02:00:00:00:00:00")
        && (Character.digit(bssid.charAt(1), 16) & 1) == 0;
  }

  private static final class Target {
    final String ssid, bssid;
    final int band;

    Target(String ssid, String bssid, String band) {
      if (!validSsid(ssid)) throw new IllegalArgumentException("SSID must contain 1 to 32 UTF-8 bytes");
      if (!validBssid(bssid)) throw new IllegalArgumentException("invalid BSSID");
      if (!"1".equals(band) && !"2".equals(band)) throw new IllegalArgumentException("band must be 1 or 2");
      this.ssid = ssid;
      this.bssid = bssid.toLowerCase(Locale.ROOT);
      this.band = Integer.parseInt(band);
    }

    JSONObject json() throws JSONException {
      return new JSONObject().put("ssid", ssid).put("bssid", bssid).put("band", band);
    }
  }

  private static JSONObject apply() throws Exception {
    String[] v = readNulFields(8);
    String pSsid=v[0], pBandS=v[1], pSec=v[2], pPass=v[3], sSsid=v[4], sBandS=v[5], sSec=v[6], sPass=v[7];
    int pb=band(pBandS), sb=band(sBandS);
    if (pSsid.isEmpty() && pb != 0) throw new IllegalArgumentException("automatic primary requires band 0");
    if (!pSsid.isEmpty() && !sSsid.isEmpty() && pSsid.equals(sSsid) && pb != 0 && pb == sb)
      throw new IllegalArgumentException("same SSID and band conflict");
    if (pSsid.equals(sSsid) && !pSsid.isEmpty()) {
      if (!pSec.equals("saved") && !sSec.equals("saved") && (!pSec.equals(sSec) || !pPass.equals(sPass)))
        throw new IllegalArgumentException("conflicting profiles for the same SSID");
      if (pSec.equals("saved")) provision(sSsid,sSec,sPass);
      else provision(pSsid,pSec,pPass);
    } else {
      if (!sSsid.isEmpty()) provision(sSsid,sSec,sPass);
      if (!pSsid.isEmpty()) provision(pSsid,pSec,pPass);
    }
    JSONObject primary=new JSONObject().put("ssid",pSsid).put("band",pb);
    JSONObject secondary=new JSONObject().put("ssid",sSsid).put("band",sb);
    writeAtomic(PREFS, new JSONObject().put("primary", primary).put("secondary", secondary).toString());
    return new JSONObject().put("ok",true).put("accepted",true);
  }

  private static JSONObject portal(String side, String mode, Target expected) throws Exception {
    if (!daemonRunning()) throw new IllegalStateException("daemon is not running");
    JSONObject stat = readJson(STATUS);
    if (stat == null) throw new IllegalStateException("daemon status unavailable");
    if (!needsPortal(stat, side)) throw new IllegalStateException("portal login is not currently required");
    if (expected != null && !matchesStatus(stat, side, expected.ssid, expected.bssid, expected.band)) {
      throw new IllegalStateException("portal access point changed; rescan");
    }
    File trigger = new File(STATE, "portal-" + side + "-" + mode);
    writeAtomic(trigger, expected == null ? "" : expected.json().toString());
    return new JSONObject().put("ok", true).put("queued", true);
  }

  /** 系统默认的门户登录包（AOSP 标准名）。只在升级时把旧版本禁用的它恢复回来；
   *  新切换逻辑不再禁用整个包，系统始终留作兜底。 */
  private static final String CAPTIVE_PKG = "com.android.captiveportallogin";
  private static final File PORTAL_OWNER = new File(STATE, "portal-owner");

  /** 门户登录交给谁：system = 系统登录窗（默认）；module = 模块自带浏览器。
   *
   *  系统发门户登录用的是隐式 intent android.net.conn.CAPTIVE_PORTAL，由包管理器按
   *  “默认打开方式”解析。切换 = 开关我们的入口别名（PortalEntry）+ 写入/清除首选
   *  Activity；系统包全程启用。android:priority 在 Android 16 实测被忽略，不能靠它
   *  自动胜出，所以 root 通过隐藏接口写首选 Activity，详见 PortalRouting。 */
  private static JSONObject portalOwner(String wanted) throws Exception {
    String owner = readPortalOwner();
    if (wanted != null) {
      if (!"module".equals(wanted) && !"system".equals(wanted)) {
        throw new IllegalArgumentException("owner must be module or system");
      }
      applyPortalOwner(wanted);
      writeAtomic(PORTAL_OWNER, wanted);
      owner = wanted;
    }
    String route = "";
    try { route = PortalRouting.currentHandler(systemContext()); } catch (Exception ignored) { }
    return new JSONObject().put("ok", true).put("owner", owner).put("route", route);
  }

  static String readPortalOwner() {
    try {
      if (!PORTAL_OWNER.isFile()) return "system";
      String s = new String(java.nio.file.Files.readAllBytes(PORTAL_OWNER.toPath()),
          StandardCharsets.UTF_8).trim();
      return "module".equals(s) ? "module" : "system";
    } catch (Exception e) { return "system"; }
  }

  static void applyPortalOwner(String owner) throws Exception {
    boolean module = "module".equals(owner);
    // 1) 开关我们的入口别名；2) 把旧版本可能禁用的系统包恢复（系统始终留作兜底）。
    Result entry = run("/system/bin/pm", module ? "enable" : "disable",
        "--user", "0", PortalRouting.ENTRY_COMPONENT);
    Result restore = run("/system/bin/pm", "enable", "--user", "0", CAPTIVE_PKG);
    // 结论只认真实路由，不看退出码：pm 的退出码不可靠（2026-12-06 实测），
    // 而“首选 Activity 是否真的让系统路由到我们”才是切换有没有生效的唯一判据。
    // pm 原始输出和最终路由都落 portal-owner.log，面板不看，排障的人能看。
    Context ctx = systemContext();
    try {
      if (module) PortalRouting.preferOurs(ctx);
      else PortalRouting.releaseOurs();
    } catch (Exception e) {
      if (module) {
        // 写不进首选就立刻收回别名：两个处理者并存会弹选择器，比不切换更糟。
        try { run("/system/bin/pm", "disable", "--user", "0", PortalRouting.ENTRY_COMPONENT); }
        catch (Exception ignored) { }
        logPortalOwner(owner + " code=" + entry.code + " restore=" + restore.code
            + " prefer-failed=" + e.getClass().getSimpleName() + ":" + e.getMessage()
            + " out=" + entry.out.replace('\n', ' ').trim());
        throw new IllegalStateException("portal_owner_change_failed");
      }
      // system 方向：首选清不掉但别名已停用，实际路由已经是系统；按真实路由判定。
    }
    String route = PortalRouting.currentHandler(ctx);
    boolean ours = route.startsWith(PortalRouting.PORTAL_PACKAGE + "/");
    logPortalOwner(owner + " code=" + entry.code + " restore=" + restore.code + " route=" + route
        + " out=" + entry.out.replace('\n', ' ').trim());
    if (ours != module) {
      // 不要把这行原始输出交给面板：里面有包名和路径，用户看不懂也帮不上忙。
      throw new IllegalStateException("portal_owner_change_failed");
    }
  }

  /** 只留最近若干行，别让排障日志无限长。 */
  private static void logPortalOwner(String line) {
    try {
      File f = new File(STATE, "portal-owner.log");
      if (f.length() > 16 * 1024) f.delete();
      Files.createDirectories(STATE.toPath());
      Files.write(f.toPath(),
          (new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new Date())
              + " " + line + "\n").getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (Exception ignored) { }
  }

  private static void writeAtomic(File file, String text) throws IOException {
    Files.createDirectories(STATE.toPath());
    Path tmp = Files.createTempFile(STATE.toPath(), ".webui-", ".tmp",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    try {
      try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.getFD().sync();
      }
      Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static void provision(String ssid, String security, String password) throws Exception {
    if ("saved".equals(security)) {
      if (!isSaved(ssid)) throw new IllegalArgumentException("selected network is not saved");
    } else {
      WifiManager wifi = wifi();
      if (!savedProfile(profiles(wifi), ssid, security, null)) addProfile(wifi, ssid, security, password);
    }
  }

  private static int addProfile(WifiManager wifi, String ssid, String security, String password) {
    if (!validSsid(ssid)) throw new IllegalArgumentException("SSID must contain 1 to 32 UTF-8 bytes");
    if (!supportsSecurity(security)) throw new IllegalArgumentException("unsupported security");
    checkPassword(security, password);
    boolean wpa = isWpa(security);
    boolean hexPsk = isHexPsk(security, password);
    WifiConfiguration config = new WifiConfiguration();
    config.SSID = quote(ssid);
    config.setSecurityParams(securityType(security));
    if (wpa) config.preSharedKey = hexPsk ? password : quote(password);
    try {
      // Register the profile with Android only; do not switch the primary connection.
      int id = wifi.addNetwork(config);
      if (id < 0) throw new IllegalStateException("Android rejected network profile");
      return id;
    } catch (RuntimeException e) {
      throw new IllegalStateException("Android rejected network profile");
    } finally {
      config.preSharedKey = null;
    }
  }

  /** 密码校验只有这一份：新建 profile 与"给已保存的网络改密码"都走它，避免两处判据漂移。 */
  private static void checkPassword(String security, String password) {
    boolean wpa = isWpa(security);
    if (wpa && !isHexPsk(security, password)
        && (password.length() < ("wpa3".equals(security) ? 1 : 8)
            || password.getBytes(StandardCharsets.UTF_8).length > 63)) {
      throw new IllegalArgumentException("invalid Wi-Fi password length");
    }
    if (!wpa && !password.isEmpty()) throw new IllegalArgumentException("network does not require a password");
  }

  private static boolean isWpa(String security) {
    return "wpa2".equals(security) || "wpa3".equals(security);
  }

  private static boolean isHexPsk(String security, String password) {
    return "wpa2".equals(security) && password.matches("[0-9a-fA-F]{64}");
  }

  /**
   * 给已保存的网络换密码。用户能在面板里主动做这件事，是因为路由器改密码之后
   * 旧凭据只会一直连不上，而面板原先只有"未保存的网络"才弹密码框——
   * 等于逼用户去系统设置里删掉这个网络。
   *
   * updateNetwork 是整份替换，所以先取出系统里现有的那份再改密码，
   * 不能凭空 new 一个只有 SSID + 密码的配置（那会把其它字段清空）。
   */
  private static void updatePassword(WifiManager wifi, int networkId, String security, String password) {
    checkPassword(security, password);
    if (password.isEmpty()) return;
    WifiConfiguration config = null;
    for (WifiConfiguration candidate : profiles(wifi)) {
      if (candidate.networkId == networkId) { config = candidate; break; }
    }
    if (config == null) throw new IllegalStateException("saved network disappeared; rescan");
    config.preSharedKey = isHexPsk(security, password) ? password : quote(password);
    try {
      if (wifi.updateNetwork(config) < 0) throw new IllegalStateException("Android rejected network profile");
    } catch (RuntimeException e) {
      throw new IllegalStateException("Android rejected network profile");
    } finally {
      config.preSharedKey = null;
    }
  }

  private static List<WifiConfiguration> profiles(WifiManager wifi) {
    List<WifiConfiguration> profiles = wifi.getConfiguredNetworks();
    if (profiles == null) throw new IllegalStateException("Android saved networks unavailable");
    return profiles;
  }

  private static boolean savedProfile(List<WifiConfiguration> profiles, String ssid, String sec, ScanResult ap) {
    return savedNetworkId(profiles, ssid, sec, ap) >= 0;
  }

  private static int savedNetworkId(List<WifiConfiguration> profiles, String ssid, String sec, ScanResult ap) {
    int transitionId = -1;
    for (WifiConfiguration profile : profiles) {
      if (profile.networkId < 0 || !ssid.equals(displaySsid(profile.SSID))) continue;
      if (hasSecurity(profile, sec)) return profile.networkId;
      String caps = ap == null ? "" : capabilities(ap.capabilities);
      if (("wpa3".equals(sec) && caps.contains("psk") && hasSecurity(profile, "wpa2"))
          || ("owe".equals(sec) && caps.contains("owe_transition") && hasSecurity(profile, "open"))) {
        transitionId = profile.networkId;
      }
    }
    return transitionId;
  }

  private static boolean hasSecurity(WifiConfiguration profile, String sec) {
    if (!supportsSecurity(sec)) return false;
    try {
      return Boolean.TRUE.equals(WifiConfiguration.class.getMethod("isSecurityType", int.class)
          .invoke(profile, securityType(sec)));
    } catch (ReflectiveOperationException | SecurityException ignored) {
      switch (sec) {
        case "wpa2": return profile.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK)
            || profile.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK_SHA256);
        case "wpa3": return profile.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.SAE);
        case "owe": return profile.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.OWE);
        default:
          if (!profile.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)) return false;
          for (String key : profile.wepKeys) if (key != null) return false;
          return true;
      }
    }
  }

  static boolean isSaved(String ssid) throws Exception {
    for (WifiConfiguration profile : profiles(wifi())) {
      if (ssid.equals(displaySsid(profile.SSID))) return true;
    }
    return false;
  }

  private static String quote(String value) { return '"' + value + '"'; }

  private static String displaySsid(String value) {
    return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
        ? value.substring(1, value.length() - 1) : value;
  }

  private static String capabilities(String value) {
    return value == null ? "" : value.toLowerCase(Locale.ROOT);
  }

  private static String security(String value) {
    String flags = capabilities(value);
    if (flags.contains("wep") || flags.contains("eap") || flags.contains("wapi")
        || flags.contains("dpp") || flags.contains("osen")) return "unsupported";
    if (flags.contains("sae")) return "wpa3";
    if (flags.contains("psk")) return "wpa2";
    if (flags.contains("owe")) return "owe";
    return flags.contains("wpa") || flags.contains("rsn") || flags.contains("privacy")
        ? "unsupported" : "open";
  }

  private static boolean supportsSecurity(String sec) {
    return "open".equals(sec) || "owe".equals(sec) || "wpa2".equals(sec) || "wpa3".equals(sec);
  }

  private static int securityType(String sec) {
    switch (sec) {
      case "open": return WifiConfiguration.SECURITY_TYPE_OPEN;
      case "owe": return WifiConfiguration.SECURITY_TYPE_OWE;
      case "wpa2": return WifiConfiguration.SECURITY_TYPE_PSK;
      case "wpa3": return WifiConfiguration.SECURITY_TYPE_SAE;
      default: throw new IllegalArgumentException("unsupported security");
    }
  }

  private static int band(String s) { try {int b=Integer.parseInt(s);if(b<0||b>2)throw new Exception();return b;}catch(Throwable t){throw new IllegalArgumentException("band must be 0, 1, or 2");} }
  private static String[] readNulFields(int expected) throws IOException {
    byte[] buf = new byte[1024];
    try {
      int size = 0, n;
      while (size < buf.length && (n = System.in.read(buf, size, buf.length - size)) != -1) size += n;
      if (size == buf.length && System.in.read() != -1) throw new IllegalArgumentException("input too large");
      String[] fields = new String[expected];
      int start = 0, field = 0;
      for (int pos = 0; pos < size; pos++) {
        if (buf[pos] != 0) continue;
        if (field >= expected) throw new IllegalArgumentException("invalid NUL field count");
        fields[field++] = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(buf, start, pos - start)).toString();
        start = pos + 1;
      }
      if (field != expected || start != size) throw new IllegalArgumentException("invalid NUL field count");
      return fields;
    } finally {
      Arrays.fill(buf, (byte) 0);
    }
  }
  private static JSONObject readJson(File f) { try { if(!f.isFile())return null; byte[] b=Files.readAllBytes(f.toPath()); return new JSONObject(new String(b,StandardCharsets.UTF_8)); } catch(Throwable t){return null;} }
  private static JSONObject error(String s) { try { return new JSONObject().put("ok",false).put("error",s); } catch (JSONException e) { return new JSONObject(); } }
  /** 只有这两种异常的消息是写给用户看的（都是我们自己抛的短码）。
   *  其它异常原来一律压成 "operation failed"，面板再包一层「设备拒绝了请求」——
   *  一层层抹下来，用户和开发者都无从下手（2026-12-06 就这样卡了半天）。
   *  现在至少带出异常类名，能分清是 IO、权限还是别的。 */
  private static String message(Throwable t) {
    if (t instanceof IllegalArgumentException || t instanceof IllegalStateException)
      return String.valueOf(t.getMessage());
    String n = t.getClass().getSimpleName();
    return "internal:" + (n.isEmpty() ? "error" : n);
  }
  private static Result run(String... args) throws Exception { Process p=new ProcessBuilder(args).redirectErrorStream(true).start(); ByteArrayOutputStream b=new ByteArrayOutputStream();try(InputStream in=p.getInputStream()){byte[] x=new byte[4096];int n;while((n=in.read(x))!=-1)b.write(x,0,n);}int c=p.waitFor();return new Result(new String(b.toByteArray(),StandardCharsets.UTF_8),c); }
  private static final class Result { final String out;final int code;Result(String o,int c){out=o;code=c;} }
}
