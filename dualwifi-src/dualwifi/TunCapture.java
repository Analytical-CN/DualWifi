package dualwifi;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 多路径隧道的“TUN 接管所选应用”：不占 Android 的 VpnService 槽位。
 *
 * 组成（全部 root 下运行，均不依赖内核模块）：
 *   1. 第三方 MIT 组件 hev-socks5-tunnel（lwIP tun2socks）打开 /dev/net/tun 建 dualwifi_tun，
 *      把捕获到的 IPv4 包在用户态还原成 TCP/UDP 连接，经 127.0.0.1:<隧道本地端口>（SOCKS5）发出；
 *   2. 策略路由只把所选应用（uid 10000–19999）未显式绑网/未受保护的 socket 指向该 TUN：
 *        ip rule add priority 8800 uidrange U-U fwmark 0/0x30000 lookup 881
 *        ip route replace default dev dualwifi_tun table 881
 *   3. 守护自身、hev、netd 都是 uid 0 或带显式网络 fwmark，不会命中本规则，天然不回环。
 *
 * 安全边界：
 *   - 只动 uid 10000–19999 且 fwmark 低掩码为 0 的流量（跳过 bindNetwork / VpnService.protect）；
 *   - 不做 IPv6、不接管 DNS（系统解析器仍走原网络），因此不会把主网/游戏/系统流量带进黑洞；
 *   - 规则清单写 /data/adb/dualwifi/tun-rules，失败回滚、停用/停守护/重启/卸载均清理；
 *   - 隧道未连通/断开时主动撤规则并停 hev（回到系统原网络，不留死路由）。
 */
final class TunCapture {
  interface Logger { void log(String message); }

  static final String IFACE = "dualwifi_tun";
  static final int TABLE = 881;
  static final int PRIORITY = 8800;
  static final String FWMARK = "0/0x30000";
  private static final String BIN = "/data/adb/modules/dualwifi/files/hev-socks5-tunnel";
  private static final File STATE = new File("/data/adb/dualwifi");
  private static final File CONF = new File(STATE, "hev-tunnel.yml");
  private static final File PID = new File(STATE, "hev-tunnel.pid");
  private static final File RULES = new File(STATE, "tun-rules");

  private static boolean active = false;
  private static int uidCount = 0;
  private static String error = "";
  private static String appliedSig = "";
  private static String failedSig = "";
  private static long failedAt = 0;
  private static String lastFail = "";

  private TunCapture() { }

  static synchronized boolean active() { return active; }
  static synchronized int uidCount() { return uidCount; }
  static synchronized String error() { return error == null ? "" : error; }

  /** 启动时清理上一次进程被强杀留下的 pid/规则/TUN 接口。 */
  static synchronized void cleanupResidual(Logger logger) {
    try {
      stopHevProcess();
      removeRules(logger);
    } catch (Throwable t) {
      log(logger, "TUN 残留清理失败: " + t.getClass().getSimpleName());
    }
    active = false;
    uidCount = 0;
    appliedSig = "";
  }

  /**
   * 唯一同步入口：want=true 时按 uids/localPort 启动并写规则；want=false 时停掉并撤销。
   * 稳态同签名且进程存活时不跑任何命令。
   */
  static synchronized void sync(boolean want, int localPort, List<Integer> uids, Logger logger) {
    long now = System.currentTimeMillis();
    if (!want) {
      if (!active && !PID.exists() && !RULES.exists() && !new File("/sys/class/net/" + IFACE).exists()) {
        error = "";
        return;
      }
      stopHevProcess();
      removeRules(logger);
      if (active) log(logger, "TUN 接管已停止");
      active = false;
      uidCount = 0;
      appliedSig = "";
      error = "";
      return;
    }
    if (uids == null || uids.isEmpty()) {
      error = "没有可接管的普通应用";
      return;
    }
    String sig = localPort + "|" + uids;
    if (active && hevPid() > 0 && sig.equals(appliedSig)) {
      error = "";
      return;
    }
    if (sig.equals(failedSig) && now - failedAt < 30000L) {
      error = lastFail;
      return;
    }
    stopHevProcess();
    removeRules(logger);
    try {
      writeHevConfig(localPort);
      startHevProcess();
      applyRules(uids);
      active = true;
      uidCount = uids.size();
      appliedSig = sig;
      failedSig = "";
      lastFail = "";
      error = "";
      log(logger, "TUN 接管已启动 uids=" + uids.size() + " socks=127.0.0.1:" + localPort);
    } catch (Throwable t) {
      String why = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
      stopHevProcess();
      removeRules(logger);
      active = false;
      uidCount = 0;
      appliedSig = "";
      failedSig = sig;
      failedAt = now;
      lastFail = "TUN 接管失败：" + why;
      error = lastFail;
      log(logger, lastFail);
    }
  }

  // ---------------------------------------------------------------- 配置与进程

  private static void writeHevConfig(int socksPort) throws IOException {
    String yml = "tunnel:\n"
        + "  name: " + IFACE + "\n"
        + "  mtu: 1500\n"
        + "  multi-queue: false\n"
        + "  ipv4: 198.18.0.1\n"
        + "  icmp: 'off'\n"
        + "socks5:\n"
        + "  port: " + socksPort + "\n"
        + "  address: 127.0.0.1\n"
        + "  udp: 'udp'\n"
        + "misc:\n"
        + "  log-file: " + new File(STATE, "hev-tunnel.log").getAbsolutePath() + "\n"
        + "  log-level: warn\n"
        + "  pid-file: " + PID.getAbsolutePath() + "\n"
        + "  max-session-count: 256\n";
    File tmp = new File(STATE, "hev-tunnel.yml.tmp");
    Files.write(tmp.toPath(), yml.getBytes(StandardCharsets.UTF_8));
    Files.move(tmp.toPath(), CONF.toPath(), StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  private static long hevPid() {
    try {
      if (!PID.isFile()) return 0;
      String s = new String(Files.readAllBytes(PID.toPath()), StandardCharsets.UTF_8).trim();
      if (!s.matches("[1-9][0-9]{0,9}")) return 0;
      long pid = Long.parseLong(s);
      File cmd = new File("/proc/" + pid + "/cmdline");
      if (!cmd.isFile()) return 0;
      String line = new String(Files.readAllBytes(cmd.toPath()), StandardCharsets.UTF_8);
      return line.contains("hev-socks5-tunnel") ? pid : 0;
    } catch (Throwable t) {
      return 0;
    }
  }

  private static void startHevProcess() throws IOException {
    File bin = new File(BIN);
    if (!bin.isFile() || bin.length() == 0) throw new IOException("缺少 TUN 转发组件 hev-socks5-tunnel");
    if (!bin.canExecute()) bin.setExecutable(true, false);
    PID.delete();
    ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), CONF.getAbsolutePath());
    pb.redirectErrorStream(true);
    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(new File(STATE, "hev-launch.log")));
    Process p = pb.start();
    long deadline = System.currentTimeMillis() + 3000L;
    while (System.currentTimeMillis() < deadline) {
      if (hevPid() > 0 && new File("/sys/class/net/" + IFACE).isDirectory()) return;
      if (!p.isAlive()) {
        try { Thread.sleep(120L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        if (hevPid() > 0 && new File("/sys/class/net/" + IFACE).isDirectory()) return;
        break;
      }
      try { Thread.sleep(50L); } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    if (hevPid() > 0 && new File("/sys/class/net/" + IFACE).isDirectory()) return;
    try { p.destroy(); } catch (Throwable ignore) { }
    throw new IOException("hev-socks5-tunnel 未生成 TUN 或进程已退出");
  }

  private static void stopHevProcess() {
    long pid = hevPid();
    if (pid > 0) {
      exec("/system/bin/kill", String.valueOf(pid));
      long deadline = System.currentTimeMillis() + 800L;
      while (System.currentTimeMillis() < deadline && new File("/proc/" + pid).isDirectory()) {
        try { Thread.sleep(40L); } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      if (new File("/proc/" + pid).isDirectory()) {
        exec("/system/bin/kill", "-9", String.valueOf(pid));
      }
    }
    PID.delete();
    if (new File("/sys/class/net/" + IFACE).isDirectory()) {
      exec("/system/bin/ip", "link", "del", IFACE);
    }
  }

  // ---------------------------------------------------------------- 策略路由

  private static void applyRules(List<Integer> uids) throws IOException {
    writeManifest(uids); // 先落清单：中途失败也能被回滚/清理删净
    Result r = execResult("/system/bin/ip", "route", "replace", "default", "dev", IFACE, "table",
        String.valueOf(TABLE));
    if (r.code != 0) throw new IOException("路由表写入失败");
    for (int uid : uids) {
      r = execResult("/system/bin/ip", "rule", "add", "priority", String.valueOf(PRIORITY),
          "uidrange", uid + "-" + uid, "fwmark", FWMARK, "lookup", String.valueOf(TABLE));
      if (r.code != 0) throw new IOException("策略路由写入失败 uid=" + uid);
    }
  }

  private static void writeManifest(List<Integer> uids) throws IOException {
    StringBuilder sb = new StringBuilder();
    for (int uid : uids) sb.append(PRIORITY).append(' ').append(uid).append('\n');
    File tmp = new File(STATE, "tun-rules.tmp");
    Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    Files.move(tmp.toPath(), RULES.toPath(), StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  private static void removeRules(Logger logger) {
    try {
      if (RULES.isFile()) {
        for (String line : Files.readAllLines(RULES.toPath(), StandardCharsets.UTF_8)) {
          String[] p = line.trim().split("\\s+");
          if (p.length == 2 && p[0].matches("[0-9]{1,5}") && p[1].matches("[0-9]{1,5}")) {
            exec("/system/bin/ip", "rule", "del", "priority", p[0], "uidrange", p[1] + "-" + p[1],
                "fwmark", FWMARK);
          }
        }
        RULES.delete();
      }
      exec("/system/bin/ip", "route", "flush", "table", String.valueOf(TABLE));
    } catch (Throwable t) {
      log(logger, "TUN 规则清理失败: " + t.getClass().getSimpleName());
    }
  }

  // ---------------------------------------------------------------- 外部命令

  private static final class Result {
    final int code;
    final String output;
    Result(int code, String output) { this.code = code; this.output = output; }
  }

  private static String exec(String... argv) {
    return execResult(argv).output;
  }

  private static Result execResult(String... argv) {
    Process p = null;
    try {
      p = new ProcessBuilder(argv).redirectErrorStream(true).start();
      final Process proc = p;
      final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
      Thread reader = new Thread(new Runnable() {
        @Override public void run() {
          try (InputStream in = proc.getInputStream()) {
            byte[] b = new byte[1024];
            int n;
            while ((n = in.read(b)) >= 0) if (buf.size() < 4096) buf.write(b, 0, n);
          } catch (Throwable ignore) { }
        }
      }, "dualwifi-tun-exec");
      reader.setDaemon(true);
      reader.start();
      if (!p.waitFor(6000L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        p.destroyForcibly();
        return new Result(-1, "timeout");
      }
      reader.join(200L);
      int code = p.exitValue();
      return new Result(code, new String(buf.toByteArray(), StandardCharsets.UTF_8));
    } catch (Throwable t) {
      if (p != null) p.destroyForcibly();
      return new Result(-1, String.valueOf(t.getMessage()));
    }
  }

  private static void log(Logger logger, String msg) {
    if (logger != null) {
      try { logger.log(msg); } catch (Throwable ignore) { }
    }
  }
}
