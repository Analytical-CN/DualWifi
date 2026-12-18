package dualwifi;

import android.net.Network;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 副链本地代理：只听 127.0.0.1，一个端口同时说 SOCKS5 与 HTTP 代理（含 CONNECT）。
 *
 * 关键约束：
 *  1. 出站 socket 必须先 Network.bindSocket 绑到副网，再 connect；绑定失败就报错关闭，
 *     绝不退回未绑定 socket（否则流量会偷偷走主网，语义就错了）。
 *  2. 域名解析走 Network.getAllByName（经副网 DNS），不能用 InetAddress.getAllByName。
 *  3. 空闲时只有一个 accept 线程阻塞在 ServerSocket.accept 上；连接数有硬上限，
 *     超出直接关闭；stop() 关掉监听与该轮全部活动 socket，线程随之退出。
 */
final class LocalProxy {
  static final int DEFAULT_PORT = 1080;
  static final int MIN_PORT = 1024;
  static final int MAX_PORT = 65535;
  static final int MAX_CLIENTS = 32;

  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int HANDSHAKE_TIMEOUT_MS = 10000;
  private static final int MAX_HEADER_BYTES = 32768;
  private static final int BUF_SIZE = 8192;

  private final Set<Socket> active = ConcurrentHashMap.newKeySet();
  private final AtomicInteger clients = new AtomicInteger();
  private volatile ServerSocket server;
  private volatile Network net;
  private volatile int port;

  synchronized void ensure(Network network, int wantedPort) throws IOException {
    if (isRunning() && this.net == network && this.port == wantedPort) return;
    stop();
    ServerSocket ss = new ServerSocket();
    try {
      ss.setReuseAddress(true);
      ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), wantedPort), 16);
    } catch (IOException e) {
      closeQuietly(ss);
      throw e;
    }
    this.net = network;
    this.port = wantedPort;
    this.server = ss;
    Thread t = new Thread(() -> acceptLoop(ss, network), "dualwifi-proxy");
    t.setDaemon(true);
    t.start();
  }

  synchronized void stop() {
    ServerSocket ss = server;
    server = null;
    net = null;
    closeQuietly(ss);
    for (Socket s : active) closeQuietly(s);
    active.clear();
  }

  boolean isRunning() {
    ServerSocket ss = server;
    return ss != null && !ss.isClosed();
  }

  int port() { return port; }

  int clientCount() { return clients.get(); }

  private void acceptLoop(ServerSocket ss, Network network) {
    while (!ss.isClosed()) {
      Socket client;
      try {
        client = ss.accept();
      } catch (IOException e) {
        break;
      }
      if (clients.incrementAndGet() > MAX_CLIENTS) {
        clients.decrementAndGet();
        closeQuietly(client);
        continue;
      }
      active.add(client);
      Thread t = new Thread(() -> {
        try {
          handle(client, network);
        } catch (Throwable ignore) {
          // 单个客户端失败不影响监听；连接级错误直接关连接。
        } finally {
          closeQuietly(client);
          active.remove(client);
          clients.decrementAndGet();
        }
      }, "dualwifi-proxy-conn");
      t.setDaemon(true);
      t.start();
    }
  }

  private void handle(Socket client, Network network) throws IOException {
    client.setTcpNoDelay(true);
    client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
    BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 16384);
    OutputStream out = client.getOutputStream();
    int first = in.read();
    if (first < 0) return;
    if (first == 0x05) handleSocks5(client, in, out, network);
    else handleHttp(client, in, out, first, network);
  }

  // ---------------------------------------------------------------- SOCKS5

  private void handleSocks5(Socket client, InputStream in, OutputStream out, Network network)
      throws IOException {
    int nMethods = readByte(in);
    boolean noAuth = false;
    for (int i = 0; i < nMethods; i++) if (readByte(in) == 0x00) noAuth = true;
    if (!noAuth) {
      out.write(new byte[] {0x05, (byte) 0xFF});
      out.flush();
      return;
    }
    out.write(new byte[] {0x05, 0x00});
    out.flush();
    int ver = readByte(in);
    int cmd = readByte(in);
    readByte(in); // RSV
    int atyp = readByte(in);
    if (ver != 0x05) return;
    if (cmd != 0x01) {
      socksReply(out, 0x07, null, 0); // command not supported
      return;
    }
    InetAddress[] targets;
    int port;
    if (atyp == 0x01) {
      byte[] b = readN(in, 4);
      targets = new InetAddress[] {InetAddress.getByAddress(b)};
      port = readPort(in);
    } else if (atyp == 0x04) {
      byte[] b = readN(in, 16);
      targets = new InetAddress[] {InetAddress.getByAddress(b)};
      port = readPort(in);
    } else if (atyp == 0x03) {
      int len = readByte(in);
      if (len <= 0) { socksReply(out, 0x08, null, 0); return; }
      String host = new String(readN(in, len), StandardCharsets.UTF_8);
      port = readPort(in);
      try {
        targets = resolve(network, host);
      } catch (UnknownHostException e) {
        socksReply(out, 0x04, null, 0);
        return;
      }
    } else {
      socksReply(out, 0x08, null, 0);
      return;
    }
    Socket target = null;
    for (InetAddress addr : targets) {
      try {
        target = connectVia(network, addr, port);
        break;
      } catch (IOException ignored) {
        // 换下一个解析结果；全部失败统一回 host unreachable。
      }
    }
    if (target == null) {
      socksReply(out, 0x04, null, 0);
      return;
    }
    InetAddress local = target.getLocalAddress();
    int localPort = target.getLocalPort();
    socksReply(out, 0x00, local, localPort);
    client.setSoTimeout(0);
    relay(client, in, out, target);
  }

  private static void socksReply(OutputStream out, int rep, InetAddress addr, int port)
      throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream(22);
    buf.write(0x05);
    buf.write(rep);
    buf.write(0x00);
    if (addr instanceof Inet4Address) {
      buf.write(0x01);
      buf.write(addr.getAddress());
    } else if (addr instanceof Inet6Address) {
      buf.write(0x04);
      buf.write(addr.getAddress());
    } else {
      buf.write(0x01);
      buf.write(new byte[] {0, 0, 0, 0});
    }
    buf.write((port >>> 8) & 0xFF);
    buf.write(port & 0xFF);
    out.write(buf.toByteArray());
    out.flush();
  }

  // ---------------------------------------------------------------- HTTP

  private void handleHttp(Socket client, BufferedInputStream in, OutputStream out, int first,
      Network network) throws IOException {
    ByteArrayOutputStream hb = new ByteArrayOutputStream(512);
    hb.write(first);
    int prev3 = -1, prev2 = -1, prev1 = first;
    boolean complete = false;
    while (hb.size() < MAX_HEADER_BYTES) {
      int b = in.read();
      if (b < 0) return;
      hb.write(b);
      if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
        complete = true;
        break;
      }
      prev3 = prev2;
      prev2 = prev1;
      prev1 = b;
    }
    if (!complete) {
      httpError(out, 431, "Request Header Fields Too Large");
      return;
    }
    String head = new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
    // 去掉末尾 \r\n\r\n
    String[] lines = head.substring(0, head.length() - 4).split("\r\n");
    if (lines.length == 0) {
      httpError(out, 400, "Bad Request");
      return;
    }
    String[] reqLine = lines[0].split(" ");
    if (reqLine.length != 3 || !reqLine[2].startsWith("HTTP/")) {
      httpError(out, 400, "Bad Request");
      return;
    }
    String method = reqLine[0];
    String target = reqLine[1];
    String version = reqLine[2];

    if ("CONNECT".equalsIgnoreCase(method)) {
      HostPort hp = parseAuthority(target, 443);
      if (hp == null) { httpError(out, 400, "Bad Request"); return; }
      Socket remote;
      try {
        remote = connectHost(network, hp.host, hp.port);
      } catch (IOException e) {
        httpError(out, 502, "Bad Gateway");
        return;
      }
      out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      client.setSoTimeout(0);
      relay(client, in, out, remote);
      return;
    }

    // 普通 HTTP 代理请求：把绝对 URI 改成 origin-form 再转发。
    String hostHeader = null;
    StringBuilder rest = new StringBuilder();
    for (int i = 1; i < lines.length; i++) {
      String line = lines[i];
      int colon = line.indexOf(':');
      if (colon <= 0) continue;
      String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
      if ("proxy-connection".equals(name) || "proxy-authorization".equals(name)) continue;
      if ("host".equals(name)) hostHeader = line.substring(colon + 1).trim();
      rest.append(line).append("\r\n");
    }

    HostPort hp;
    String path;
    if (target.regionMatches(true, 0, "http://", 0, 7)) {
      String restTarget = target.substring(7);
      int slash = restTarget.indexOf('/');
      int q = restTarget.indexOf('?');
      int cut = slash >= 0 && q >= 0 ? Math.min(slash, q) : Math.max(slash, q);
      String authority = cut >= 0 ? restTarget.substring(0, cut) : restTarget;
      path = cut >= 0 ? restTarget.substring(cut) : "/";
      if (path.startsWith("?")) path = "/" + path;
      int at = authority.lastIndexOf('@');
      if (at >= 0) authority = authority.substring(at + 1);
      hp = parseAuthority(authority, 80);
      if (hp == null) { httpError(out, 400, "Bad Request"); return; }
    } else if (target.startsWith("/")) {
      if (hostHeader == null) { httpError(out, 400, "Bad Request"); return; }
      hp = parseAuthority(hostHeader, 80);
      if (hp == null) { httpError(out, 400, "Bad Request"); return; }
      path = target;
    } else {
      httpError(out, 400, "Bad Request");
      return;
    }
    if (hostHeader == null) {
      String h = hp.port == 80 ? (hp.host.indexOf(':') >= 0 ? "[" + hp.host + "]" : hp.host)
          : (hp.host.indexOf(':') >= 0 ? "[" + hp.host + "]:" + hp.port : hp.host + ":" + hp.port);
      rest.insert(0, "Host: " + h + "\r\n");
    }
    Socket remote;
    try {
      remote = connectHost(network, hp.host, hp.port);
    } catch (IOException e) {
      httpError(out, 502, "Bad Gateway");
      return;
    }
    String rebuilt = method + " " + path + " " + version + "\r\n" + rest + "\r\n";
    OutputStream remoteOut = remote.getOutputStream();
    remoteOut.write(rebuilt.getBytes(StandardCharsets.ISO_8859_1));
    remoteOut.flush();
    client.setSoTimeout(0);
    relay(client, in, out, remote);
  }

  private static void httpError(OutputStream out, int code, String reason) throws IOException {
    String body = code + " " + reason + "\n";
    byte[] bodyBytes = body.getBytes(StandardCharsets.ISO_8859_1);
    String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
        + "Content-Type: text/plain\r\n"
        + "Content-Length: " + bodyBytes.length + "\r\n"
        + "Connection: close\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.ISO_8859_1));
    out.write(bodyBytes);
    out.flush();
  }

  private static final class HostPort {
    final String host;
    final int port;
    HostPort(String host, int port) { this.host = host; this.port = port; }
  }

  private static HostPort parseAuthority(String authority, int defaultPort) {
    if (authority == null) return null;
    String s = authority.trim();
    if (s.isEmpty()) return null;
    String host;
    int port = defaultPort;
    if (s.startsWith("[")) {
      int end = s.indexOf(']');
      if (end < 0) return null;
      host = s.substring(1, end);
      if (end + 1 < s.length()) {
        if (s.charAt(end + 1) != ':') return null;
        port = parsePort(s.substring(end + 2));
      }
    } else {
      int colon = s.lastIndexOf(':');
      if (colon >= 0 && s.indexOf(':') == colon) {
        host = s.substring(0, colon);
        port = parsePort(s.substring(colon + 1));
      } else {
        host = s;
      }
    }
    if (host.isEmpty() || port <= 0 || port > 65535) return null;
    return new HostPort(host, port);
  }

  private static int parsePort(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  // ---------------------------------------------------------------- 公共出口与转发

  private static Socket connectHost(Network network, String host, int port) throws IOException {
    IOException last = null;
    for (InetAddress addr : resolve(network, host)) {
      try {
        return connectVia(network, addr, port);
      } catch (IOException e) {
        last = e;
      }
    }
    throw last != null ? last : new UnknownHostException(host);
  }

  private static InetAddress[] resolve(Network network, String host) throws UnknownHostException {
    InetAddress[] arr = network.getAllByName(host);
    if (arr == null || arr.length == 0) throw new UnknownHostException(host);
    return arr;
  }

  /** 绑定副网后再 connect；绑定失败直接抛，绝不退回未绑定 socket。 */
  private static Socket connectVia(Network network, InetAddress addr, int port) throws IOException {
    Socket s = new Socket();
    try {
      network.bindSocket(s);
      s.connect(new InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS);
      s.setTcpNoDelay(true);
      return s;
    } catch (IOException e) {
      closeQuietly(s);
      throw e;
    }
  }

  /** 双向转发：当前线程泵 client→target，另起守护线程泵 target→client；任一端结束即拆。 */
  private void relay(Socket client, InputStream clientIn, OutputStream clientOut, Socket target) {
    active.add(target);
    try {
      final InputStream targetIn = target.getInputStream();
      final OutputStream targetOut = target.getOutputStream();
      Thread back = new Thread(() -> {
        try {
          pump(targetIn, clientOut);
        } catch (IOException ignored) { }
        closeQuietly(target);
        closeQuietly(client);
      }, "dualwifi-proxy-back");
      back.setDaemon(true);
      back.start();
      try {
        pump(clientIn, targetOut);
      } catch (IOException ignored) { }
      closeQuietly(target);
      closeQuietly(client);
      try {
        back.join(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    } catch (IOException ignored) {
      closeQuietly(target);
      closeQuietly(client);
    } finally {
      active.remove(target);
    }
  }

  private static void pump(InputStream in, OutputStream out) throws IOException {
    byte[] buf = new byte[BUF_SIZE];
    int n;
    while ((n = in.read(buf)) >= 0) {
      if (n == 0) continue;
      out.write(buf, 0, n);
      out.flush();
    }
  }

  private static int readByte(InputStream in) throws IOException {
    int b = in.read();
    if (b < 0) throw new IOException("unexpected EOF");
    return b;
  }

  private static byte[] readN(InputStream in, int n) throws IOException {
    byte[] b = new byte[n];
    int off = 0;
    while (off < n) {
      int r = in.read(b, off, n - off);
      if (r < 0) throw new IOException("unexpected EOF");
      off += r;
    }
    return b;
  }

  private static int readPort(InputStream in) throws IOException {
    int hi = readByte(in);
    int lo = readByte(in);
    return (hi << 8) | lo;
  }

  private static void closeQuietly(Closeable c) {
    if (c == null) return;
    try { c.close(); } catch (Throwable ignore) { }
  }
}
