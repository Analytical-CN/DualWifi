package dualwifi;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Looper;
import java.io.*;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.json.*;

/**
 * Web UI 的特权命令行桥接，以 app_process 运行。
 *
 * 状态目录必须与守护共用同一路径，否则面板与守护各读一份、对连接状态得出矛盾结论。
 * 放在模块目录外：KernelSU 重装模块会替换整个模块目录，运行状态不能存在其中。
 */
public final class WebUiCli {
  // 运行时状态的唯一根目录，所有状态文件都在这里。
  private static final File STATE = new File("/data/adb/dualwifi");
  private static final File PREFS = new File(STATE, "preferences.json");

  private static final File STATUS = new File(STATE, "status.json");
  /** 本 CLI 认识的状态契约版本；守护写入更高版本时字段含义可能已变，面板只报"请更新"而不猜读。
   *  详见 `文档/状态契约.md`。 */
  private static final int CONTRACT = 3;
  /** 上一次扫描的成品。webui.sh 的 scan 分支直接读它，省掉起 JVM 与等系统扫描。 */
  private static final File SCAN = new File(STATE, "scan.json");
  /** 等待扫描缓存回填的上限：系统回填较慢，等待不足会读到空表。 */
  private static final long SCAN_WAIT_MS = 6000L;
  private static WifiManager manager;

  public static void main(String[] args) {
    System.out.println(run(args, readStdin()));
  }

  /** 命令行与守护通道共用的唯一执行入口：返回 JSON 字符串，不写标准输出。 */
  static String run(String[] args, byte[] stdin) {
    try {
      return dispatch(args, stdin).toString();
    } catch (Throwable t) {
      return error(message(t)).toString();
    }
  }

  private static JSONObject dispatch(String[] args, byte[] stdin) throws Exception {
    if ((args.length == 1 || args.length == 4)
        && args[0].matches("portal-(primary|secondary)-(browser|system)")) {
      String[] portalArgs = args[0].split("-");
      Target target = args.length == 4 ? new Target(args[1], args[2], args[3]) : null;
      return portal(portalArgs[1], portalArgs[2], target);
    }
    if (args.length == 2 && args[0].startsWith("relay-")) {
      return relayCommand(args[0], args[1]);
    }
    if (args.length == 1 && ("tunnel-on".equals(args[0]) || "tunnel-off".equals(args[0]))) {
      return tunnelEnabled("tunnel-on".equals(args[0]));
    }
    if (args.length == 1 && "tunnel-clear".equals(args[0])) {
      return tunnelClear();
    }
    if (args.length == 2 && "tunnel-capture".equals(args[0])) {
      return tunnelCaptureEnabled(args[1]);
    }
    if (args.length == 2 && ("tunnel-capture-add".equals(args[0])
        || "tunnel-capture-remove".equals(args[0]))) {
      return tunnelCaptureApp("tunnel-capture-add".equals(args[0]), args[1]);
    }
    if (args.length == 5 && "tunnel-config".equals(args[0])) {
      return tunnelConfig(args[1], args[2], args[3], args[4]);
    }
    if (args.length == 1 && "applist".equals(args[0])) {
      return appList();
    }
    if (args.length <= 2 && "portal-owner".equals(args[0])) {
      return portalOwner(args.length == 2 ? args[1] : null);
    }
    if (args.length == 2 && "secondary-fallback".equals(args[0])) {
      return secondaryFallback(args[1]);
    }
    if (args.length == 2 && "primary-policy".equals(args[0])) {
      return primaryPolicy(args[1]);
    }
    if (args.length == 1 && "tunnel-discover".equals(args[0])) {
      return tunnelDiscover();
    }
    if (args.length != 1) throw new IllegalArgumentException("expected one action");
    switch (args[0]) {
      // status 的常规路径由 webui.sh 直接读文件返回，不启 JVM；这里只处理
      // 快路径报 running=false 后的 status-deep，此时才需向系统查主网。
      // 两个名字共用同一实现，不留第二套逻辑。
      case "status": case "status-deep": return status();
      case "diagnose": return diagnose();
      case "scan": return scan();
      case "scan-start": return scanStart();
      case "scan-read": return scanRead();
      case "connect": return connect(stdin);
      case "apply": return apply(stdin);
      default: throw new IllegalArgumentException("unknown action");
    }
  }

  private static byte[] readStdin() {
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[1024];
      int n, total = 0;
      while (total < 1025 && (n = System.in.read(buf)) != -1) { out.write(buf, 0, n); total += n; }
      return out.toByteArray();
    } catch (IOException e) { return new byte[0]; }
  }

  /** 深查询版状态，仅在快路径报 running=false 时使用。
   *  守护不在时状态文件可能过期，主网须向系统 getConnectionInfo() 查询；这一步要起 JVM
   *  并进入 Android API，不能放进开屏必经路径。两条路径输出形状须一致，面板只认
   *  status / running / stale 三个键。 */
  private static JSONObject status() throws Exception {
    JSONObject out = new JSONObject().put("ok", true);
    JSONObject stat = readJson(STATUS);
    if (stat == null) stat = new JSONObject();
    boolean alive = daemonProcessAlive();
    boolean running = alive && heartbeatFresh();
    // 守护不在时状态文件可能过期，主网仍要如实显示，否则面板把已连主网说成未连接。
    // 只在守护确实没跑时才查系统——双链下 getConnectionInfo() 可能是副链。
    // 这是唯一允许绕过真源直接问系统的读取点，primarySource=system 会传到面板标明来源。
    String primarySource = "daemon";
    if (!running) {
      if (hasPrimary(stat)) primarySource = "daemon-stale";
      else { fillPrimaryFromSystem(stat); primarySource = "system"; }
    }
    int schema = stat.optInt("schema", 1);
    long ts = stat.optLong("ts", 0);
    // age 是快照距今多久，不代表状态新鲜度：链路稳定时守护本就不重写，判活只看 running（心跳）。
    long age = ts > 0 ? Math.max(0, System.currentTimeMillis() - ts) : -1;
    // 主网新鲜度须单独算：副链每轮都写、主网却可能很久未确认，用文件 ts 会高估其新鲜度。
    JSONObject primaryLink = stat.optJSONObject("primaryLink");
    long primaryTs = primaryLink == null ? 0 : primaryLink.optLong("ts", 0);
    long primaryAge = primaryTs > 0 ? Math.max(0, System.currentTimeMillis() - primaryTs) : -1;
    out.put("status", stat);
    out.put("running", running);
    // 进程在、心跳停 = 卡死，与"根本没启动"不同：前者要重启服务，后者要查模块是否装上。
    out.put("stale", alive && !running);
    // 契约版本：守护写入更新结构时旧读法会误解新字段，面板只能提示更新，不许猜。详见 `文档/状态契约.md`。
    out.put("schema", schema);
    out.put("contract", schema > CONTRACT ? "newer" : "ok");
    out.put("age", age);
    out.put("primaryAge", primaryAge);
    out.put("primarySource", primarySource);
    // 门户归属单独补：status.json 里的值可能过期，而面板只认此字段决定显示哪种窗口；
    // 守护没跑时不补会一律说成系统窗口，误导用户去点"改用模块"。
    out.put("portalOwner", readPortalOwner());
    // 面板标题旁的版本号：唯一真源是 module.prop 的 version=（与管理器显示同一行），
    // 页面不硬编码。读不到/格式不对给空串，面板就不显示，绝不编一个版本。
    out.put("version", moduleVersion());
    return out;
  }

  /** module.prop 的 version= 值；只认 v[0-9A-Za-z._-] 字符集。唯一来源，别处不抄。 */
  private static String moduleVersion() {
    try {
      java.util.List<String> lines = java.nio.file.Files.readAllLines(
          java.nio.file.Paths.get("/data/adb/modules/dualwifi/module.prop"),
          StandardCharsets.UTF_8);
      for (String line : lines) {
        if (!line.startsWith("version=")) continue;
        String v = line.substring("version=".length()).trim();
        return v.matches("v[0-9A-Za-z._-]{1,31}") ? v : "";
      }
    } catch (Throwable ignore) {}
    return "";
  }

  /** 分段诊断「卡在哪一段」：选网 → 系统受理 → 链路 → 门户。
   *  面板的提示是猜测，这里每段要么给证据、要么明说「不知道」，判不出就写 unknown。
   *  证据只取两处：守护写入的 stage/stageWhy，以及此刻扫描缓存里目标是否还在
   *  （后者是"系统能否看到该 AP"的等价可见证据），不在别处再造第三套。 */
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
      // 链路建成后守护不再扫描、缓存自然老化，此时"扫不到"属正常，不可与"已建成"自相矛盾。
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
      // 判据是"新鲜度"而非"在不在缓存"：缓存可留存数分钟，系统选候选只用当轮扫描；
      // 只看缓存会给"一切正常"的假安慰。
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

  /** 守护没跑时的兜底：从系统问主网身份，但问不到验证状态。
   *  getConnectionInfo() 只有 SSID/BSSID/频率；VALIDATED 等能力挂在默认网络的
   *  NetworkCapabilities 上，双链下未必是主网。故 validated 写 null（未知）而非 false，
   *  否则面板把正常网络说成待认证；读方须把 null 当第三态显示。 */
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

  /** 守护是否"在干活"：进程存在不等于在工作，还须心跳新鲜（守护每轮巡检刷新）。
   *  心跳超过 90 秒未更新即视为没在跑，面板据实报服务无响应；
   *  心跳文件不存在（老版本或首轮未跑）时只按进程判断，不误报。 */
  private static boolean daemonRunning() {
    return daemonProcessAlive() && heartbeatFresh();
  }

  /** 守护进程是否存在：读 PID 文件 → 看 /proc 是否有该号 → 核对 cmdline 确为我们自己的类。
   *  PID 文件不会随进程退出清理、号码也会被复用，只凭其一都会误判，故须核对 cmdline。
   *  无 PID 文件时退化为"心跳新鲜即算在跑"：宁可把卡死说成在跑，也不误报"没运行"误导用户重装。
   *  不用 pgrep：toybox 把 cmdline 尾部 NUL 当空格致锚定失败，去掉锚定又会命中 pgrep 自身。 */
  private static boolean daemonProcessAlive() {
    String pid = "";
    try {
      File f = new File(STATE, "pid");
      if (f.isFile()) pid = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
    } catch (Throwable ignore) {}
    if (!pid.matches("\\d+")) return heartbeatFresh();
    // PID 号在重启后会被复用，只凭 /proc/<pid> 存在会把别的进程认成守护；
    // 必须核对 cmdline 含我们的类名。cmdline 以 NUL 分隔，解码后做包含判断即可，
    // 不要锚定结尾（toybox 把尾 NUL 当空格）。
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

  private static volatile Context systemCtx;

  /** 守护进程内调用时注入它已有的系统 Context；独立 CLI 进程不走这里。 */
  static void useContext(Context ctx) { systemCtx = ctx; }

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

  /** 等扫描回填的采样步进：系统回填通常 1~3 秒，步进越粗，命中的那一刻就越晚被看见。
   *  只影响"多快发现已回填"，不改总等待上限（上限是 SCAN_WAIT_MS，下面按 deadline 判）。 */
  private static final long SCAN_POLL_MS = 150L;

  /** 重扫采样的间隔与轮数：总窗口（轮数 × 间隔）必须保持在 ~3.2 秒附近，不能因为调密
   *  采样而缩短窗口——窗口缩了，回填慢的那次扫描就永远等不到。7×450 改 16×200 是把
   *  同样的窗口切细，命中延迟最多从 450ms 降到 200ms。 */
  private static final long RESCAN_STEP_MS = 200L;
  private static final int RESCAN_ROUNDS = 16;
  /** 第几轮之后才放宽到"同 SSID 兄弟接入点"：按时间换算（≈1.4 秒），别按轮数照抄旧值。 */
  private static final int RESCAN_SIBLING_FROM = 7;

  private static boolean scanRequestActive() throws Exception {
    JSONObject stat = daemonRunning() ? readJson(STATUS) : null;
    // phase 是契约字段名；state 只在 v1.12 的旧快照里才有，一并认。
    return stat != null
        && "REQUESTING".equals(stat.optString("phase", stat.optString("state", "")));
  }

  /** 只触发系统扫描、不等结果：面板调用后立刻返回，用户可以继续操作面板；
   *  过一两秒再发 scan-read 取当前缓存。这样一次面板命令只占几十毫秒，
   *  不会把命令通道（以及排在后面的连接/开关命令）堵住 6 秒。 */
  private static JSONObject scanStart() throws Exception {
    boolean requestActive = scanRequestActive();
    if (!requestActive) run("cmd", "wifi", "start-scan");
    return new JSONObject().put("ok", true).put("started", !requestActive);
  }

  /** 只读系统当前扫描缓存并落盘，不触发扫描也不等待回填。 */
  private static JSONObject scanRead() throws Exception {
    boolean requestActive = scanRequestActive();
    JSONObject out = new JSONObject().put("ok", true).put("networks", scanNetworks())
        .put("note", requestActive
            ? "Connection is pending; showing the current Android scan cache without interrupting it"
            : "Showing Android scan cache; results may not yet reflect the requested scan")
        .put("ts", System.currentTimeMillis());
    writeCache(SCAN, out);
    return out;
  }

  /** 旧版一次性扫描：触发 + 等待回填（最长 SCAN_WAIT_MS）。保留给旧面板与命令行兼容，
   *  新版面板走 scan-start / scan-read 两段，避免长命令阻塞。 */
  private static JSONObject scan() throws Exception {
    boolean requestActive = scanRequestActive();
    if (!requestActive) {
      // 息屏或唤醒时扫描缓存会被清空，回填较慢；等待不足会出现"已连接"与"无附近网络"并存的矛盾。
      WifiManager wifi = wifi();
      long before = newestStamp(wifi);
      run("cmd", "wifi", "start-scan");
      long deadline = android.os.SystemClock.elapsedRealtime() + SCAN_WAIT_MS;
      while (android.os.SystemClock.elapsedRealtime() < deadline) {
        if (newestStamp(wifi) > before) break;
        Thread.sleep(SCAN_POLL_MS);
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
      // 门户标记直接读契约字段：守护已明确写出 portal 真假，读方不该自行推断
      // （链路 UP/CHECKING 并不等于门户认证中）。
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

  /** 主动重扫再匹配：缓存被清不代表网络不存在，应自行重扫而非让用户刷新。
   *  先只认原接入点，数轮后放宽到同 SSID 同频段的兄弟 AP（多 AP 下系统自己也会换）；
   *  放宽仅限"找哪台 AP"，SSID 不同绝不顶替。 */
  private static ScanResult rescanAp(WifiManager wifi, Target t) {
    try { wifi.startScan(); } catch (Exception ignored) { }
    for (int i = 0; i < RESCAN_ROUNDS; i++) {
      try { Thread.sleep(RESCAN_STEP_MS); } catch (InterruptedException e) { return null; }
      ScanResult hit = findAp(wifi, t, i >= RESCAN_SIBLING_FROM);
      if (hit != null) return hit;
    }
    return null;
  }

  private static JSONObject connect(byte[] stdin) throws Exception {
    String[] fields = readNulFields(stdin, 5);
    Target target = new Target(fields[0], fields[1], fields[2]);
    String security = fields[3], password = fields[4];
    if (!supportsSecurity(security)) throw new IllegalArgumentException("unsupported security");
    WifiManager wifi = wifi();
    // 面板列表来自旧的扫描快照，这里读的是系统当前缓存；缓存被清时列表里的网络可能不在表里。
    // 处理顺序：精确匹配 → 主动重扫 → 同 SSID 兄弟 AP → 都不中才算真没有。
    ScanResult selected = findAp(wifi, target, false);
    if (selected == null) selected = rescanAp(wifi, target);
    if (selected == null) throw new IllegalStateException("access point not found; rescan");
    if (!target.bssid.equalsIgnoreCase(selected.BSSID)) {
      // 同 SSID 兄弟 AP 属同一网络（同子网、用户无感），系统也会自行换；按它建链即可。
      // 只放宽"找哪台 AP"，SSID 仍须一致。
      target = new Target(target.ssid, selected.BSSID, String.valueOf(target.band));
    }
    // 安全类型以刚扫到的这条为准，不与前端快照比较：同一 AP 可能同时广播 open 与 OWE，
    // 两次取到哪个都正常，当成"已变化"会错挡正常连接。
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
      // portal 只报"守护明确说需要登录"，未知报 false；不能据链路 UP 推断，否则把已验证链路说成待登录。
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
    // 面板只管扩展链路；同频段目标等于换主网，会拆掉在跑的副链，归系统 Wi-Fi 设置处理。
    // 写配置前先拒绝，避免顺手启用保存网络引发系统自动切网。
    if (sameBandAsPrimary) throw new IllegalStateException("primary band; switch it in system settings");
    if (!running) throw new IllegalStateException("daemon is not running");
    if (networkId < 0) networkId = addProfile(wifi, target.ssid, security, password);
    // 带密码即表示用户确认该网络凭据（首次连接或路由器改密）；已保存的 profile 须同步更新，
    // 否则系统仍用旧凭据。
    else if (!password.isEmpty()) updatePassword(wifi, networkId, security, password);
    if (networkId >= 0) enableSavedProfile(wifi, networkId);
    writePrefsSections(new JSONObject().put("ssid", "").put("band", 0),
        target.json().put("requestId", UUID.randomUUID().toString()));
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

  /** 契约形状的链路视图。validated / portal 用 Boolean，null 是"未知"这一第三态：
   *  守护没跑时只能问到 SSID，写成 false 会让面板把正常网络说成待认证。
   *  所有从 status.json 读链路的地方都必须经 linkOf()，避免各读点自行拼键、schema 变更时漏读。 */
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
    // ---- 以下仅兼容 schema<3 的旧状态文件（平铺键），新文件走上面的契约分支 ----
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
      // 旧文件没有"副链在不在"字段，只能按阶段推断，这是唯一允许推断处；schema>=3 不走此分支。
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
    // 副链 BSSID 来自能力回调，常被系统脱敏成空串；空值不可用作否决条件，否则误报"接入点已变化"。
    if (!bssid.isEmpty() && !have.bssid.isEmpty() && !bssid.equalsIgnoreCase(have.bssid)) return false;
    return true;
  }

  private static boolean needsPortal(JSONObject stat, String role) {
    // 门户能力位是瞬时快照，用户点"网页登录"时可能已变；这里只判链路在不在，
    // 门户究竟有没有、是哪一页交给浏览器探测。不要再加"系统说需不需要"的判据。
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

  private static JSONObject apply(byte[] stdin) throws Exception {
    String[] v = readNulFields(stdin, 8);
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
    writePrefsSections(primary, secondary);
    return new JSONObject().put("ok",true).put("accepted",true);
  }

  /** 只替换 primary/secondary 两段，relay 等其它配置原样保留（apply/connect 都不能整文件覆盖）。 */
  private static void writePrefsSections(JSONObject primary, JSONObject secondary) throws Exception {
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    prefs.put("primary", primary).put("secondary", secondary);
    writeAtomic(PREFS, prefs.toString());
  }

  private static boolean relayListContains(JSONArray apps, String pkg) {
    for (int i = 0; i < apps.length(); i++) if (pkg.equals(apps.optString(i, ""))) return true;
    return false;
  }

  /**
   * 副链转发设置的唯一写入口（relay-proxy / relay-split / relay-port / relay-add / relay-remove）。
   * 只改 preferences.json 的 relay 段并原子落盘；守护下一次巡检（或通道后的即时触发）读走生效。
   */
  private static JSONObject relayCommand(String action, String value) throws Exception {
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    JSONObject relay = prefs.optJSONObject("relay");
    if (relay == null) relay = new JSONObject();
    boolean proxy = relay.optBoolean("proxy", false);
    int port = relay.optInt("port", 1080);
    if (port < 1024 || port > 65535) port = 1080;
    boolean split = relay.optBoolean("split", false);
    JSONArray old = relay.optJSONArray("apps");
    JSONArray apps = new JSONArray();
    if (old != null) {
      for (int i = 0; i < old.length(); i++) {
        String p = old.optString(i, "");
        if (p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") && !relayListContains(apps, p)) apps.put(p);
      }
    }
    switch (action) {
      case "relay-proxy":
        if (!"on".equals(value) && !"off".equals(value)) throw new IllegalArgumentException("relay value must be on or off");
        proxy = "on".equals(value);
        break;
      case "relay-split":
        if (!"on".equals(value) && !"off".equals(value)) throw new IllegalArgumentException("relay value must be on or off");
        split = "on".equals(value);
        break;
      case "relay-port": {
        int wanted;
        try {
          wanted = Integer.parseInt(value);
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("port must be 1024..65535");
        }
        if (wanted < 1024 || wanted > 65535) throw new IllegalArgumentException("port must be 1024..65535");
        port = wanted;
        break;
      }
      case "relay-add": {
        if (value == null || value.length() > 128 || !value.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
          throw new IllegalArgumentException("invalid package name");
        }
        try {
          systemContext().getPackageManager().getPackageInfo(value, 0);
        } catch (Throwable t) {
          throw new IllegalArgumentException("app not installed");
        }
        if (!relayListContains(apps, value)) {
          if (apps.length() >= 32) throw new IllegalArgumentException("too many apps");
          apps.put(value);
        }
        break;
      }
      case "relay-remove": {
        if (value == null || value.length() > 128) throw new IllegalArgumentException("invalid package name");
        JSONArray next = new JSONArray();
        for (int i = 0; i < apps.length(); i++) {
          String p = apps.optString(i, "");
          if (!value.equals(p)) next.put(p);
        }
        apps = next;
        break;
      }
      default:
        throw new IllegalArgumentException("unknown action");
    }
    relay.put("proxy", proxy).put("port", port).put("split", split).put("apps", apps);
    prefs.put("relay", relay);
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("relay", relay);
  }

  // ---- 多路径隧道配置（只写 preferences.json 的 tunnel 段；地址/令牌由用户自行填写）----

  private static final String TUNNEL_HOST_RE =
      "[A-Za-z0-9_:]([A-Za-z0-9._:-]{0,251}[A-Za-z0-9_:])?";
  private static final String TUNNEL_TOKEN_RE = "[A-Za-z0-9._~+/=-]{1,128}";

  /** 开关隧道；配置不完整时拒绝开启，避免用一个空地址去启动客户端。 */
  private static JSONObject tunnelEnabled(boolean on) throws Exception {
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    JSONObject t = prefs.optJSONObject("tunnel");
    if (t == null) t = new JSONObject();
    String host = t.optString("host", "");
    int port = t.optInt("port", 0);
    String token = t.optString("token", "");
    int localPort = t.optInt("localPort", 1081);
    if (on) {
      if (!host.matches(TUNNEL_HOST_RE)) throw new IllegalArgumentException("tunnel host required");
      if (port < 1 || port > 65535) throw new IllegalArgumentException("tunnel port must be 1..65535");
      if (!token.matches(TUNNEL_TOKEN_RE)) throw new IllegalArgumentException("tunnel token required");
      if (localPort < 1024 || localPort > 65535) {
        throw new IllegalArgumentException("tunnel local port must be 1024..65535");
      }
    }
    t.put("enabled", on).put("host", host).put("port", port)
        .put("token", token).put("localPort", localPort);
    prefs.put("tunnel", t);
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("tunnel", tunnelPublic(t));
  }

  /** 清空隧道配置并关闭（地址/令牌全部移除，回到默认状态）。 */
  private static JSONObject tunnelClear() throws Exception {
    JSONObject prefs = readJson(PREFS);
    if (prefs != null && prefs.has("tunnel")) {
      prefs.remove("tunnel");
      writeAtomic(PREFS, prefs.toString());
    }
    return new JSONObject().put("ok", true).put("tunnel", new JSONObject()
        .put("enabled", false).put("host", "").put("port", 0)
        .put("localPort", 1081).put("hasToken", false)
        .put("capture", false).put("captureApps", new JSONArray()));
  }

  /** 开关“接管所选应用（TUN）”；实际是否生效由守护在隧道连通且选择应用后决定。 */
  private static JSONObject tunnelCaptureEnabled(String value) throws Exception {
    if (!"on".equals(value) && !"off".equals(value)) {
      throw new IllegalArgumentException("tunnel capture value must be on or off");
    }
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    JSONObject t = prefs.optJSONObject("tunnel");
    if (t == null) t = new JSONObject();
    t.put("capture", "on".equals(value));
    prefs.put("tunnel", t);
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("tunnel", tunnelPublic(t));
  }

  /** 添加/移除被 TUN 接管的应用（包名去重、最多 32 个，必须已安装）。 */
  private static JSONObject tunnelCaptureApp(boolean add, String pkg) throws Exception {
    if (pkg == null || pkg.length() > 128 || !pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
      throw new IllegalArgumentException("invalid package name");
    }
    if (add) {
      try {
        systemContext().getPackageManager().getPackageInfo(pkg, 0);
      } catch (Throwable t) {
        throw new IllegalArgumentException("app not installed");
      }
    }
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    JSONObject t = prefs.optJSONObject("tunnel");
    if (t == null) t = new JSONObject();
    JSONArray old = t.optJSONArray("captureApps");
    JSONArray apps = new JSONArray();
    boolean has = false;
    if (old != null) {
      for (int i = 0; i < old.length(); i++) {
        String p = old.optString(i, "");
        if (!p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) continue;
        if (p.equals(pkg)) {
          has = true;
          if (!add) continue;
        }
        boolean dup = false;
        for (int j = 0; j < apps.length(); j++) {
          if (p.equals(apps.optString(j, ""))) { dup = true; break; }
        }
        if (!dup) apps.put(p);
      }
    }
    if (add && !has) {
      if (apps.length() >= 32) throw new IllegalArgumentException("too many apps");
      apps.put(pkg);
    }
    t.put("captureApps", apps);
    prefs.put("tunnel", t);
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("tunnel", tunnelPublic(t));
  }

  /** host port token localPort；token 传 "-" 表示保留原令牌（面板不回显令牌原文）。 */
  private static JSONObject tunnelConfig(String host, String portText, String token,
      String localPortText) throws Exception {
    if (host == null || !host.matches(TUNNEL_HOST_RE)) {
      throw new IllegalArgumentException("invalid tunnel host");
    }
    int port, localPort;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("tunnel port must be 1..65535");
    }
    if (port < 1 || port > 65535) throw new IllegalArgumentException("tunnel port must be 1..65535");
    try {
      localPort = Integer.parseInt(localPortText);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("tunnel local port must be 1024..65535");
    }
    if (localPort < 1024 || localPort > 65535) {
      throw new IllegalArgumentException("tunnel local port must be 1024..65535");
    }
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    JSONObject t = prefs.optJSONObject("tunnel");
    if (t == null) t = new JSONObject();
    String nextToken;
    if ("-".equals(token)) {
      String old = t.optString("token", "");
      nextToken = old.matches(TUNNEL_TOKEN_RE) ? old : "";
    } else {
      if (token == null || !token.matches(TUNNEL_TOKEN_RE)) {
        throw new IllegalArgumentException("invalid tunnel token");
      }
      nextToken = token;
    }
    t.put("enabled", t.optBoolean("enabled", false))
        .put("host", host).put("port", port).put("token", nextToken).put("localPort", localPort);
    prefs.put("tunnel", t);
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("tunnel", tunnelPublic(t));
  }

  /** 回显配置但不含令牌原文，只给 hasToken。 */
  private static JSONObject tunnelPublic(JSONObject t) throws Exception {
    String token = t.optString("token", "");
    JSONArray capOld = t.optJSONArray("captureApps");
    JSONArray capApps = new JSONArray();
    if (capOld != null) {
      for (int i = 0; i < capOld.length() && capApps.length() < 32; i++) {
        String p = capOld.optString(i, "");
        if (!p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) continue;
        boolean dup = false;
        for (int j = 0; j < capApps.length(); j++) if (p.equals(capApps.optString(j, ""))) dup = true;
        if (!dup) capApps.put(p);
      }
    }
    return new JSONObject()
        .put("enabled", t.optBoolean("enabled", false))
        .put("host", t.optString("host", ""))
        .put("port", t.optInt("port", 0))
        .put("localPort", t.optInt("localPort", 1081))
        .put("hasToken", token.matches(TUNNEL_TOKEN_RE))
        .put("capture", t.optBoolean("capture", false))
        .put("captureApps", capApps);
  }

  /** 可选开关：所选第二 WiFi 等不到时临时换网（所选回来自动切回）。只改顶层键，
   *  不改 primary/secondary 段（避免和用户选择互相覆盖）。 */
  private static JSONObject secondaryFallback(String value) throws Exception {
    if (!"on".equals(value) && !"off".equals(value)) {
      throw new IllegalArgumentException("secondary fallback value must be on or off");
    }
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    prefs.put("secondaryFallback", "on".equals(value));
    writeAtomic(PREFS, prefs.toString());
    return new JSONObject().put("ok", true).put("secondaryFallback", "on".equals(value));
  }

  /** 主链路策略：system（跟随系统，默认）/ yield（撞频让位）/ takeover（接管主链）。
   *  切到 takeover 时把此刻主网身份写进 primaryLock；离开展开时清掉锁，不残留旧目标。 */
  private static JSONObject primaryPolicy(String value) throws Exception {
    if (!"system".equals(value) && !"yield".equals(value) && !"takeover".equals(value)) {
      throw new IllegalArgumentException("primary policy value must be system, yield or takeover");
    }
    JSONObject prefs = readJson(PREFS);
    if (prefs == null) prefs = new JSONObject();
    prefs.put("primaryPolicy", value);
    JSONObject lock = null;
    if ("takeover".equals(value)) {
      JSONObject stat = readJson(STATUS);
      JSONObject pl = stat == null ? null : stat.optJSONObject("primaryLink");
      String ssid = pl == null ? "" : pl.optString("ssid", "");
      int band = pl == null ? 0 : pl.optInt("band", 0);
      String bssid = pl == null ? "" : pl.optString("bssid", "");
      if (pl == null || !pl.optBoolean("present", false) || ssid.isEmpty()
          || (band != 1 && band != 2)) {
        throw new IllegalStateException("primary wifi not connected; connect it before takeover");
      }
      lock = new JSONObject().put("ssid", ssid).put("band", band).put("bssid", bssid);
      prefs.put("primaryLock", lock);
    } else {
      prefs.remove("primaryLock");
    }
    writeAtomic(PREFS, prefs.toString());
    JSONObject pc = new JSONObject().put("policy", value)
        .put("lockSsid", lock == null ? "" : lock.optString("ssid", ""))
        .put("lockBssid", lock == null ? "" : lock.optString("bssid", ""))
        .put("lockBand", lock == null ? 0 : lock.optInt("band", 0));
    return new JSONObject().put("ok", true).put("primaryPolicy", value).put("primaryControl", pc);
  }

  private static final int DISCOVERY_PORT = 18444;
  private static final String DISCOVERY_MAGIC = "DUALWIFI_FEEDBOOSTER_DISCOVER_V1";

  /** 局域网发现 FeedBooster：在每个 Wi-Fi 网络上发 UDP 广播询问（由系统按该网络选源地址），
   *  收到回包就返回可达的 host:port（不交换令牌、不改配置）。只读固定端口，1.5 秒上限。 */
  private static JSONObject tunnelDiscover() throws Exception {
    ConnectivityManager cm = (ConnectivityManager) systemContext()
        .getSystemService(Context.CONNECTIVITY_SERVICE);
    List<Network> targets = new ArrayList<>();
    Network active = null;
    if (cm != null) {
      try { active = cm.getActiveNetwork(); } catch (Throwable ignore) { }
      try {
        Network[] all = cm.getAllNetworks();
        if (all != null) {
          for (Network n : all) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) targets.add(n);
          }
        }
      } catch (Throwable ignore) { }
    }
    List<DatagramSocket> sockets = new ArrayList<>();
    Map<DatagramSocket, Network> owner = new HashMap<>();
    byte[] probe = DISCOVERY_MAGIC.getBytes(StandardCharsets.UTF_8);
    InetSocketAddress broadcast = new InetSocketAddress(
        InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT);
    for (Network n : targets) {
      DatagramSocket s = null;
      try {
        s = new DatagramSocket();
        s.setBroadcast(true);
        n.bindSocket(s);
        s.send(new DatagramPacket(probe, probe.length, broadcast));
        sockets.add(s);
        owner.put(s, n);
      } catch (Throwable t) {
        if (s != null) try { s.close(); } catch (Throwable ignore) { }
      }
    }
    if (sockets.isEmpty()) {
      DatagramSocket s = null;
      try {
        s = new DatagramSocket();
        s.setBroadcast(true);
        s.send(new DatagramPacket(probe, probe.length, broadcast));
        sockets.add(s);
        owner.put(s, null);
      } catch (Throwable t) {
        if (s != null) try { s.close(); } catch (Throwable ignore) { }
      }
    }
    JSONArray found = new JSONArray();
    Set<String> seen = new HashSet<>();
    long deadline = System.currentTimeMillis() + 1500L;
    byte[] buf = new byte[512];
    while (System.currentTimeMillis() < deadline && !sockets.isEmpty() && found.length() == 0) {
      for (Iterator<DatagramSocket> it = sockets.iterator(); it.hasNext(); ) {
        DatagramSocket s = it.next();
        try {
          long remain = deadline - System.currentTimeMillis();
          if (remain <= 0) break;
          s.setSoTimeout((int) Math.max(50L, Math.min(200L, remain)));
          DatagramPacket p = new DatagramPacket(buf, buf.length);
          s.receive(p);
          JSONObject reply;
          try {
            reply = new JSONObject(new String(p.getData(), p.getOffset(), p.getLength(),
                StandardCharsets.UTF_8));
          } catch (Exception e) { continue; }
          if (!"feedbooster".equals(reply.optString("service", ""))) continue;
          int port = reply.optInt("port", 0);
          String host = p.getAddress() == null ? "" : p.getAddress().getHostAddress();
          if (host.isEmpty() || port < 1 || port > 65535) continue;
          String key = host + ":" + port;
          if (!seen.add(key)) continue;
          Network via = owner.get(s);
          boolean preferred = via != null && via.equals(active);
          found.put(new JSONObject().put("host", host).put("port", port)
              .put("preferred", preferred).put("via", via == null ? "" : String.valueOf(via)));
        } catch (SocketTimeoutException timeout) {
          // 这一小段没有回包，继续等下一个窗口
        } catch (Throwable t) {
          it.remove();
          try { s.close(); } catch (Throwable ignore) { }
        }
      }
    }
    for (DatagramSocket s : sockets) try { s.close(); } catch (Throwable ignore) { }
    if (found.length() == 0) throw new IllegalStateException("discovery_not_found");
    JSONObject best = found.optJSONObject(0);
    for (int i = 0; i < found.length(); i++) {
      JSONObject e = found.optJSONObject(i);
      if (e != null && e.optBoolean("preferred", false)) { best = e; break; }
    }
    return new JSONObject().put("ok", true)
        .put("host", best.optString("host", "")).put("port", best.optInt("port", 0))
        .put("found", found);
  }

  /** 应用选择器数据源：有网络权限、非本模块的已安装应用（按名称排序）。按需调用，不缓存。 */
  private static JSONObject appList() throws Exception {
    Context ctx = systemContext();
    PackageManager pm = ctx.getPackageManager();
    if (pm == null) throw new IllegalStateException("package manager unavailable");
    List<ApplicationInfo> installed = pm.getInstalledApplications(0);
    List<JSONObject> rows = new ArrayList<>();
    for (ApplicationInfo ai : installed) {
      if (ai == null || ai.packageName == null || "dualwifi.portal".equals(ai.packageName)) continue;
      if (pm.checkPermission("android.permission.INTERNET", ai.packageName) != PackageManager.PERMISSION_GRANTED) continue;
      String label;
      try {
        label = String.valueOf(pm.getApplicationLabel(ai));
      } catch (Throwable t) {
        label = ai.packageName;
      }
      rows.add(new JSONObject().put("package", ai.packageName).put("label", label).put("uid", ai.uid));
    }
    rows.sort((a, b) -> a.optString("label").compareToIgnoreCase(b.optString("label")));
    JSONArray out = new JSONArray();
    for (JSONObject r : rows) out.put(r);
    return new JSONObject().put("ok", true).put("apps", out);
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

  /** 系统默认的门户登录包（AOSP 标准名）。升级时把旧版本禁用的它恢复回来；
   *  切换逻辑不禁用整个包，系统始终留作兜底。 */
  private static final String CAPTIVE_PKG = "com.android.captiveportallogin";
  private static final File PORTAL_OWNER = new File(STATE, "portal-owner");

  /** 门户登录交给谁：system = 系统登录窗（默认）；module = 模块自带浏览器。
   *  系统发的是隐式 intent android.net.conn.CAPTIVE_PORTAL，由包管理器按默认打开方式解析；
   *  切换 = 开关入口别名（PortalEntry）+ 写入/清除首选 Activity，系统包全程启用。
   *  android:priority 在 Android 16 被按 0 处理、无法自动胜出，故由 root 经隐藏接口写首选，
   *  详见 PortalRouting。 */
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
    // 只认真实路由、不看 pm 退出码（不可靠）：首选是否真让系统路由到我们才是切换生效的唯一判据。
    // 原始输出与最终路由落 portal-owner.log 供排障，面板不读。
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

  /** 给已保存的网络换密码：路由器改密后旧凭据会一直连不上，须允许就地更新而非逼用户删网络。
   *  updateNetwork 是整份替换，必须先取出系统现有配置再改密码，不能只 new SSID + 密码（会清空其它字段）。 */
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
  private static String[] readNulFields(byte[] data, int expected) throws IOException {
    if (data.length > 1024) throw new IllegalArgumentException("input too large");
    String[] fields = new String[expected];
    int start = 0, field = 0;
    for (int pos = 0; pos < data.length; pos++) {
      if (data[pos] != 0) continue;
      if (field >= expected) throw new IllegalArgumentException("invalid NUL field count");
      fields[field++] = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(data, start, pos - start)).toString();
      start = pos + 1;
    }
    if (field != expected || start != data.length) throw new IllegalArgumentException("invalid NUL field count");
    return fields;
  }
  private static JSONObject readJson(File f) { try { if(!f.isFile())return null; byte[] b=Files.readAllBytes(f.toPath()); return new JSONObject(new String(b,StandardCharsets.UTF_8)); } catch(Throwable t){return null;} }
  private static JSONObject error(String s) { try { return new JSONObject().put("ok",false).put("error",s); } catch (JSONException e) { return new JSONObject(); } }
  /** 只有这两种异常的消息直接给用户看（我们自抛的短码）；其它异常带出类名，
   *  以便区分 IO、权限等类型，不压成笼统的 "operation failed"。 */
  private static String message(Throwable t) {
    if (t instanceof IllegalArgumentException || t instanceof IllegalStateException)
      return String.valueOf(t.getMessage());
    String n = t.getClass().getSimpleName();
    return "internal:" + (n.isEmpty() ? "error" : n);
  }
  private static Result run(String... args) throws Exception { Process p=new ProcessBuilder(args).redirectErrorStream(true).start(); ByteArrayOutputStream b=new ByteArrayOutputStream();try(InputStream in=p.getInputStream()){byte[] x=new byte[4096];int n;while((n=in.read(x))!=-1)b.write(x,0,n);}int c=p.waitFor();return new Result(new String(b.toByteArray(),StandardCharsets.UTF_8),c); }
  private static final class Result { final String out;final int code;Result(String o,int c){out=o;code=c;} }
}
