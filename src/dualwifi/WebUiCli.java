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
      } else {
        if (args.length != 1) throw new IllegalArgumentException("expected one action");
        switch (args[0]) {
          // status 这条正常路径根本不进这里：webui.sh 发现是 status 就直接读文件返回，
          // 不启 JVM（一次 app_process 要 986ms，而读完三个小文件只要 10ms）。
          // 面板只在快路径报 running=false 时才回来调 status-deep，那时才需要
          // 向系统查主网——守护不在时只有 getConnectionInfo() 知道主网是谁。
          // 两个名字指向同一份实现，不留第二套逻辑。
          case "status": case "status-deep": out = status(); break;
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
    if (!running && !hasPrimary(stat)) fillPrimaryFromSystem(stat);
    out.put("status", stat);
    out.put("running", running);
    // 进程还在、心跳却停了 = 卡死。和"根本没启动"是两回事：
    // 前者要重启服务，后者要查模块有没有装上，面板不能把两者说成同一句话。
    out.put("stale", alive && !running);
    return out;
  }

  private static boolean hasPrimary(JSONObject stat) {
    return validSsid(stat.optString("primary", "")) && stat.optInt("primaryBand", 0) != 0;
  }

  private static void fillPrimaryFromSystem(JSONObject stat) throws Exception {
    WifiInfo info = wifi().getConnectionInfo();
    if (info == null) return;
    String ssid = displaySsid(info.getSSID());
    int band = frequencyBand(info.getFrequency());
    if (!validSsid(ssid) || ssid.isEmpty() || "<unknown ssid>".equals(ssid) || band == 0) return;
    stat.put("primary", ssid).put("primaryBand", band).put("primaryBssid", info.getBSSID())
        .put("primaryValidated", false);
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

  private static WifiManager wifi() throws Exception {
    if (manager == null) {
      if (Looper.myLooper() == null) Looper.prepare();
      Class<?> at = Class.forName("android.app.ActivityThread");
      Object thread = at.getMethod("systemMain").invoke(null);
      Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
      manager = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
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
    boolean requestActive = stat != null && "REQUESTING".equals(stat.optString("state"));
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
      boolean portal = !role.isEmpty() && matchesStatus(stat, role, ap.SSID, bssid, band)
          && needsPortal(stat, role);
      networks.put(new JSONObject().put("ssid", ap.SSID).put("band", band).put("rssi", ap.level)
          .put("bssid", bssid).put("security", security).put("saved", saved)
          .put("connected", !role.isEmpty()).put("portal", portal).put("role", role));
    }
    return networks;
  }

  private static JSONObject connect() throws Exception {
    String[] fields = readNulFields(5);
    Target target = new Target(fields[0], fields[1], fields[2]);
    String security = fields[3], password = fields[4];
    if (!supportsSecurity(security)) throw new IllegalArgumentException("unsupported security");
    WifiManager wifi = wifi();
    ScanResult selected = null;
    for (ScanResult ap : wifi.getScanResults()) {
      if (target.ssid.equals(ap.SSID) && target.bssid.equalsIgnoreCase(ap.BSSID)
          && target.band == frequencyBand(ap.frequency)
          && (selected == null || ap.timestamp > selected.timestamp)) selected = ap;
    }
    if (selected == null) throw new IllegalStateException("access point not found; rescan");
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
      return connectResult(true, networkId >= 0, matchesStatus(stat, role, target.ssid, target.bssid, target.band)
          && needsPortal(stat, role), role);
    }
    // 双链路下 getConnectionInfo() 可能返回副链：主网频段以守护写入的 status 为准。
    int knownPrimaryBand = stat != null ? stat.optInt("primaryBand", 0) : 0;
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

  private static boolean matchesStatus(JSONObject stat, String role, String ssid, String bssid, int band) {
    if (stat == null) return false;
    boolean primary = "primary".equals(role);
    return ssid.equals(stat.optString(primary ? "primary" : "ssid"))
        && bssid.equalsIgnoreCase(stat.optString(primary ? "primaryBssid" : "secondaryBssid"))
        && band == stat.optInt(primary ? "primaryBand" : "band");
  }

  private static boolean needsPortal(JSONObject stat, String role) {
    return "primary".equals(role) ? stat.optBoolean("primaryPortal", false)
        : "PORTAL".equals(stat.optString("state", ""));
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
  private static String message(Throwable t) { return t instanceof IllegalArgumentException || t instanceof IllegalStateException ? String.valueOf(t.getMessage()) : "operation failed"; }
  private static Result run(String... args) throws Exception { Process p=new ProcessBuilder(args).redirectErrorStream(true).start(); ByteArrayOutputStream b=new ByteArrayOutputStream();try(InputStream in=p.getInputStream()){byte[] x=new byte[4096];int n;while((n=in.read(x))!=-1)b.write(x,0,n);}int c=p.waitFor();return new Result(new String(b.toByteArray(),StandardCharsets.UTF_8),c); }
  private static final class Result { final String out;final int code;Result(String o,int c){out=o;code=c;} }
}
