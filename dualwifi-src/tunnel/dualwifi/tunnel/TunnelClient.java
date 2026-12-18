package dualwifi.tunnel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 多路径隧道客户端（纯 Java，Android 守护与桌面测试共用）。
 *
 * 角色：
 *   - 在 127.0.0.1:localPort 提供 SOCKS5（CONNECT + UDP ASSOCIATE）与 HTTP（CONNECT + 普通请求）代理；
 *   - 用 PathOpener 打开两条到服务端的 TCP 路径（主网 / 扩展 WLAN 各一条，由调用方决定绑定哪个网络）；
 *   - TCP 流量：同一条流按 16KB 分片轮转到两条路径，接收端按偏移重排，缺口用 NACK 让发送端从缓存重发；
 *   - UDP 流量：同一数据报同时发到两条路径，接收端按序号去重；
 *   - 任一时刻至少有 1 条路径即可工作，掉一条会自动重连（同 sessionId），两条都没了正在进行的连接会被关闭。
 *
 * 服务器地址、端口、令牌全部由调用方从用户配置传入；本类不含任何默认服务器。
 */
public final class TunnelClient implements StreamRelay.Sink, PathConn.Listener {
  /** 由调用方实现：pathIndex 0=主网（系统默认），1=扩展 WLAN（绑定副链 Network）。 */
  public interface PathOpener {
    Socket open(int pathIndex, String host, int port) throws IOException;
  }

  public static final int DEFAULT_LOCAL_PORT = 1081;
  private static final int MAX_CLIENTS = 32;
  private static final int OPEN_TIMEOUT_MS = 15000;
  private static final int HANDSHAKE_TIMEOUT_MS = 6000;
  private static final long BACKOFF_MIN_MS = 1500L;
  private static final long BACKOFF_MAX_MS = 15000L;

  public static final class Snapshot {
    public final String state;   // off / connecting / up / error
    public final String error;
    public final int paths;
    public final boolean localRunning;
    public final int localPort;
    Snapshot(String state, String error, int paths, boolean localRunning, int localPort) {
      this.state = state; this.error = error; this.paths = paths;
      this.localRunning = localRunning; this.localPort = localPort;
    }
  }

  private static final class AuthException extends IOException {
    AuthException() { super("authentication failed"); }
  }

  private static final class PendingOpen {
    final CountDownLatch latch = new CountDownLatch(1);
    volatile String error = null;
    void succeed() { latch.countDown(); }
    void fail(String why) { error = why == null ? "failed" : why; latch.countDown(); }
  }

  private final String host;
  private final int port;
  private final String token;
  private final int localPort;
  private final PathOpener opener;
  private final long sessionId;

  private volatile boolean running;
  private volatile boolean altAvailable;
  private volatile String fatalError = "";
  private volatile ServerSocket localServer;
  private final Object wake = new Object();
  private final long[] nextTryAt = new long[2];
  private final long[] backoff = {BACKOFF_MIN_MS, BACKOFF_MIN_MS};

  private final CopyOnWriteArrayList<PathConn> paths = new CopyOnWriteArrayList<>();
  private final ConcurrentHashMap<Integer, StreamRelay> streams = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, PendingOpen> pendings = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, UdpFlow> udpFlows = new ConcurrentHashMap<>();
  private final AtomicInteger nextStreamId = new AtomicInteger(1);
  private final AtomicInteger nextFlowId = new AtomicInteger(1);
  private final AtomicInteger clients = new AtomicInteger();

  public TunnelClient(String host, int port, String token, int localPort, PathOpener opener) {
    if (host == null || host.isEmpty()) throw new IllegalArgumentException("host required");
    if (port <= 0 || port > 65535) throw new IllegalArgumentException("invalid port");
    if (token == null || token.isEmpty()) throw new IllegalArgumentException("token required");
    if (localPort < 1024 || localPort > 65535) throw new IllegalArgumentException("invalid local port");
    this.host = host;
    this.port = port;
    this.token = token;
    this.localPort = localPort;
    this.opener = opener;
    long id = (System.nanoTime() ^ 0x9E3779B97F4A7C15L) & Long.MAX_VALUE;
    this.sessionId = id == 0 ? 1 : id;
  }

  public Snapshot snapshot() {
    int n = openPathCount();
    String state;
    if (!fatalError.isEmpty()) state = "error";
    else if (!running) state = "off";
    else if (n > 0) state = "up";
    else state = "connecting";
    ServerSocket ls = localServer;
    return new Snapshot(state, fatalError, n, ls != null && !ls.isClosed(), localPort);
  }

  public void setAltAvailable(boolean available) {
    if (altAvailable == available) return;
    altAvailable = available;
    synchronized (wake) { wake.notifyAll(); }
  }

  public void start() {
    if (running) return;
    fatalError = "";
    running = true;
    try {
      bindLocal();
    } catch (IOException e) {
      running = false;
      fatalError = "本地端口 " + localPort + " 无法监听（被占用或无权限）";
      return;
    }
    Thread t = new Thread(this::controlLoop, "dwmp-client-ctl");
    t.setDaemon(true);
    t.start();
  }

  /** 停掉监听、所有连接与路径。可重复调用。 */
  public void stop() {
    running = false;
    synchronized (wake) { wake.notifyAll(); }
    teardown(true);
  }

  private void failFatal(String message) {
    fatalError = message;
    running = false;
    synchronized (wake) { wake.notifyAll(); }
    teardown(false);
  }

  private void teardown(boolean clearError) {
    ServerSocket ls = localServer;
    localServer = null;
    closeQuietly(ls);
    failPending("tunnel stopped");
    for (StreamRelay r : new ArrayList<>(streams.values())) r.shutdown(false);
    streams.clear();
    for (UdpFlow f : new ArrayList<>(udpFlows.values())) f.close();
    udpFlows.clear();
    for (PathConn p : new ArrayList<>(paths)) p.close("client stop");
    paths.clear();
    if (clearError) fatalError = "";
  }

  private void bindLocal() throws IOException {
    ServerSocket ss = new ServerSocket();
    try {
      ss.setReuseAddress(true);
      ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), localPort), 16);
    } catch (IOException e) {
      closeQuietly(ss);
      throw e;
    }
    localServer = ss;
    Thread t = new Thread(() -> acceptLoop(ss), "dwmp-accept");
    t.setDaemon(true);
    t.start();
  }

  private void failPending(String why) {
    for (PendingOpen p : new ArrayList<>(pendings.values())) p.fail(why);
    pendings.clear();
  }

  private int openPathCount() {
    int n = 0;
    for (PathConn p : paths) if (p.isOpen()) n++;
    return n;
  }

  private PathConn findPath(int pathId) {
    for (PathConn p : paths) if (p.pathId == pathId && p.isOpen()) return p;
    return null;
  }

  // ---------------------------------------------------------------- 路径维护

  private void pingPaths() {
    long now = System.currentTimeMillis();
    for (PathConn p : paths) {
      if (p.isOpen()) p.tryOffer(Frame.encodeEmpty(Frame.PING, 0, now));
    }
  }

  private void controlLoop() {
    while (running) {
      pingPaths();
      long now = System.currentTimeMillis();
      for (int i = 0; i < 2 && running; i++) {
        if (i == 1 && !altAvailable) continue;
        if (findPath(i) != null) continue;
        if (now < nextTryAt[i]) continue;
        try {
          PathConn p = openPath(i);
          if (!running) { p.close("stopped"); break; }
          paths.add(p);
          p.start();
          backoff[i] = BACKOFF_MIN_MS;
          nextTryAt[i] = 0;
        } catch (AuthException e) {
          failFatal("服务器拒绝了令牌（认证失败）");
          return;
        } catch (Throwable t) {
          backoff[i] = Math.min(BACKOFF_MAX_MS, backoff[i] * 2);
          nextTryAt[i] = System.currentTimeMillis() + backoff[i];
        }
      }
      synchronized (wake) {
        if (!running) break;
        boolean settled = findPath(0) != null && (!altAvailable || findPath(1) != null);
        try {
          wake.wait(settled ? 500L : 300L);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
  }

  private PathConn openPath(int pathId) throws IOException {
    Socket s = opener.open(pathId, host, port);
    if (s == null) throw new IOException("path " + pathId + " unavailable");
    try {
      s.setTcpNoDelay(true);
      s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
      DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 32768));
      DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 32768));
      Frame.writeClientHandshake(out, sessionId, pathId, token);
      int status = Frame.readServerHandshake(in);
      if (status != Frame.HS_STATUS_OK) {
        if (status == Frame.HS_STATUS_AUTH) throw new AuthException();
        throw new IOException("handshake rejected status=" + status);
      }
      s.setSoTimeout(0);
      return new PathConn(pathId, s, in, out, this);
    } catch (IOException e) {
      closeQuietly(s);
      throw e;
    }
  }

  @Override
  public void onClosed(PathConn path, String why) {
    paths.remove(path);
    synchronized (wake) { wake.notifyAll(); }
    if (!running) return;
    if (openPathCount() == 0) {
      // 两条路径都没了：本地连接无法续传，直接关掉让应用重试；守护会自动重连路径。
      failPending("tunnel disconnected");
      for (StreamRelay r : new ArrayList<>(streams.values())) r.shutdown(false);
      streams.clear();
      for (UdpFlow f : new ArrayList<>(udpFlows.values())) f.close();
      udpFlows.clear();
    }
  }

  // ---------------------------------------------------------------- 帧分发

  @Override
  public void onFrame(PathConn path, Frame f) {
    switch (f.type) {
      case Frame.OPEN_OK: {
        PendingOpen p = pendings.remove(f.stream);
        if (p != null) p.succeed();
        else sendRst(f.stream, "open cancelled");
        break;
      }
      case Frame.OPEN_ERR: {
        PendingOpen p = pendings.remove(f.stream);
        String why = new String(f.payload, StandardCharsets.UTF_8);
        if (p != null) p.fail(why.isEmpty() ? "target unreachable" : why);
        else sendRst(f.stream, "open cancelled");
        break;
      }
      case Frame.DATA: {
        StreamRelay r = streams.get(f.stream);
        if (r != null) r.onData(f.seq, f.payload);
        break;
      }
      case Frame.FIN: {
        StreamRelay r = streams.get(f.stream);
        if (r != null) r.onFin(f.seq);
        break;
      }
      case Frame.RST: {
        StreamRelay r = streams.get(f.stream);
        if (r != null) r.onRst();
        break;
      }
      case Frame.NACK: {
        StreamRelay r = streams.get(f.stream);
        if (r != null) r.onNack(f.seq, Frame.nackLen(f.payload));
        break;
      }
      case Frame.UDP:
        onUdpFrame(f.stream, f.seq, f.payload);
        break;
      case Frame.PING:
        path.tryOffer(Frame.encodeEmpty(Frame.PONG, 0, f.seq));
        break;
      case Frame.PONG:
        path.onPong(f.seq);
        break;
      default:
        break;
    }
  }

  // ---------------------------------------------------------------- 收发

  @Override
  public void sendData(int streamId, long offset, byte[] data, int off, int len) {
    int pos = off;
    int remaining = len;
    long base = offset;
    while (remaining > 0) {
      int n = Math.min(remaining, Frame.DATA_CHUNK);
      sendBalanced(Frame.encode(Frame.DATA, streamId, base, data, pos, n));
      base += n;
      pos += n;
      remaining -= n;
    }
  }

  @Override
  public void sendFin(int streamId, long offset) {
    sendBalanced(Frame.encodeEmpty(Frame.FIN, streamId, offset));
  }

  @Override
  public void sendRst(int streamId, String reason) {
    byte[] p = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
    broadcast(Frame.encode(Frame.RST, streamId, 0, p, p.length));
  }

  @Override
  public void sendNack(int streamId, long offset, int len) {
    sendBalanced(Frame.encode(Frame.NACK, streamId, offset, Frame.encodeNackLen(len), 4));
  }

  @Override
  public void removeStream(int streamId) {
    streams.remove(streamId);
    pendings.remove(streamId);
  }

  /** 选当前排队最短的路径；该路径 80ms 内进不了队就换另一条，避免被慢路径队头阻塞。 */
  private boolean sendBalanced(byte[] frame) {
    PathConn best = null;
    PathConn second = null;
    long bestScore = Long.MAX_VALUE;
    long secondScore = Long.MAX_VALUE;
    for (PathConn p : paths) {
      if (!p.isOpen()) continue;
      long score = pathScore(p);
      if (score < bestScore) {
        second = best;
        secondScore = bestScore;
        best = p;
        bestScore = score;
      } else if (score < secondScore) {
        second = p;
        secondScore = score;
      }
    }
    if (best == null) return false;
    if (best.offer(frame, 80L)) return true;
    if (second != null && second.offer(frame, 80L)) return true;
    while (running && best.isOpen()) {
      if (best.offer(frame, 250L)) return true;
    }
    return false;
  }

  /** 排队深度 × RTT：RTT 越低、排队越少越优先；RTT 用于近似每条路径的交付速度。 */
  private static long pathScore(PathConn p) {
    long rtt = p.rttMs();
    if (rtt < 1) rtt = 1;
    return (p.queued() + 1L) * rtt;
  }

  private void broadcast(byte[] frame) {
    for (PathConn p : paths) {
      if (p.isOpen()) p.tryOffer(frame);
    }
  }

  // ---------------------------------------------------------------- 打开 TCP 流

  private StreamRelay openStream(String targetHost, int targetPort) throws IOException {
    int id = nextStreamId.getAndIncrement();
    if (id <= 0) {
      nextStreamId.set(1);
      id = nextStreamId.getAndIncrement();
    }
    StreamRelay relay = new StreamRelay(id, this);
    PendingOpen pending = new PendingOpen();
    streams.put(id, relay);
    pendings.put(id, pending);
    try {
      byte[] addr = Frame.encodeAddr(targetHost, targetPort);
      if (!sendBalanced(Frame.encode(Frame.OPEN, id, 0, addr, addr.length))) {
        throw new IOException("tunnel has no active path");
      }
      if (!pending.latch.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        throw new IOException("target open timeout");
      }
      if (pending.error != null) throw new IOException(pending.error);
      return relay;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted");
    } catch (IOException e) {
      streams.remove(id, relay);
      sendRst(id, "open failed");
      relay.shutdown(false);
      throw e;
    } finally {
      pendings.remove(id);
    }
  }

  // ---------------------------------------------------------------- UDP

  private void sendUdpBroadcast(int flowId, long seq, byte[] payload) {
    if (payload.length > Frame.MAX_PAYLOAD) return;
    byte[] frame = Frame.encode(Frame.UDP, flowId, seq, payload, payload.length);
    broadcast(frame);
  }

  private void onUdpFrame(int flowId, long seq, byte[] payload) {
    UdpFlow flow = udpFlows.get(flowId);
    if (flow == null) return;
    if (!flow.seen.accept(seq)) return;
    flow.deliver(payload);
  }

  /** 一次 SOCKS5 UDP ASSOCIATE 对应一个 flow：本地 UDP socket 收应用数据报，隧道封装双发。 */
  private final class UdpFlow {
    final int flowId;
    final DatagramSocket socket;
    final int localPort;
    final SeqWindow seen = new SeqWindow();
    final AtomicLong txSeq = new AtomicLong();
    final AtomicBoolean closed = new AtomicBoolean();
    volatile InetSocketAddress appAddr;

    UdpFlow() throws IOException {
      int id = nextFlowId.getAndIncrement();
      if (id <= 0) {
        nextFlowId.set(1);
        id = nextFlowId.getAndIncrement();
      }
      flowId = id;
      DatagramSocket s = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
      socket = s;
      localPort = s.getLocalPort();
      Thread t = new Thread(this::loop, "dwmp-udp-" + flowId);
      t.setDaemon(true);
      t.start();
    }

    private void loop() {
      byte[] buf = new byte[65536];
      while (!closed.get()) {
        try {
          DatagramPacket pkt = new DatagramPacket(buf, buf.length);
          socket.receive(pkt);
          int len = pkt.getLength();
          if (len < 6) continue;
          if (buf[0] != 0 || buf[1] != 0 || buf[2] != 0) continue; // 只支持 FRAG=0
          Socks5.Addr target = Socks5.decodePacket(buf, 3, len);
          int hdrLen = target.next;
          if (hdrLen > len) continue;
          byte[] addr = Frame.encodeAddr(target.host, target.port);
          int dataLen = len - hdrLen;
          if (addr.length + dataLen > Frame.MAX_PAYLOAD) continue;
          byte[] payload = new byte[addr.length + dataLen];
          System.arraycopy(addr, 0, payload, 0, addr.length);
          System.arraycopy(buf, hdrLen, payload, addr.length, dataLen);
          appAddr = new InetSocketAddress(pkt.getAddress(), pkt.getPort());
          sendUdpBroadcast(flowId, txSeq.incrementAndGet(), payload);
        } catch (Throwable t) {
          if (closed.get()) break;
        }
      }
    }

    void deliver(byte[] payload) {
      InetSocketAddress app = appAddr;
      if (app == null) return;
      try {
        Frame.Addr src = Frame.decodeAddr(payload, 0, payload.length);
        int alen = Frame.addrLength(payload, 0, payload.length);
        byte[] addrPart = Socks5.encode(src.host, src.port);
        int dataLen = payload.length - alen;
        byte[] pkt = new byte[3 + addrPart.length + dataLen];
        System.arraycopy(addrPart, 0, pkt, 3, addrPart.length);
        System.arraycopy(payload, alen, pkt, 3 + addrPart.length, dataLen);
        socket.send(new DatagramPacket(pkt, pkt.length, app));
      } catch (Throwable ignore) { }
    }

    void close() {
      if (!closed.compareAndSet(false, true)) return;
      try { socket.close(); } catch (Throwable ignore) { }
      udpFlows.remove(flowId, this);
    }
  }

  // ---------------------------------------------------------------- 本地代理入口

  private void acceptLoop(ServerSocket ss) {
    while (running && !ss.isClosed()) {
      Socket c;
      try {
        c = ss.accept();
      } catch (IOException e) {
        break;
      }
      if (clients.incrementAndGet() > MAX_CLIENTS) {
        clients.decrementAndGet();
        closeQuietly(c);
        continue;
      }
      Thread t = new Thread(() -> {
        boolean handedOff = false;
        try {
          handedOff = handleLocal(c);
        } catch (Throwable ignore) {
          // 单连接失败不影响监听。
        } finally {
          if (!handedOff) closeQuietly(c);
          clients.decrementAndGet();
        }
      }, "dwmp-conn");
      t.setDaemon(true);
      t.start();
    }
  }

  /** 返回 true 表示 socket 已交给 StreamRelay 管理，本层不能再关闭它。 */
  private boolean handleLocal(Socket client) throws IOException {
    client.setTcpNoDelay(true);
    client.setSoTimeout(12000);
    BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 32768);
    BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream(), 32768);
    int first = in.read();
    if (first < 0) return false;
    if (first == 0x05) return handleSocks5(client, in, out);
    return handleHttp(client, in, out, first);
  }

  // ---- SOCKS5

  private boolean handleSocks5(Socket client, BufferedInputStream in, OutputStream out)
      throws IOException {
    int nMethods = readByte(in);
    boolean noAuth = false;
    for (int i = 0; i < nMethods; i++) if (readByte(in) == 0x00) noAuth = true;
    if (!noAuth) {
      out.write(new byte[] {0x05, (byte) 0xFF});
      out.flush();
      return false;
    }
    out.write(new byte[] {0x05, 0x00});
    out.flush();
    int ver = readByte(in);
    int cmd = readByte(in);
    readByte(in); // RSV
    int atyp = readByte(in);
    if (ver != 0x05) return false;
    Socks5.Addr target;
    try {
      target = Socks5.readAfterAtyp(in, atyp);
    } catch (IOException e) {
      socksReply(out, 0x08);
      return false;
    }
    if (cmd == 0x01) {
      StreamRelay relay;
      try {
        relay = openStream(target.host, target.port);
      } catch (IOException e) {
        socksReply(out, 0x04);
        return false;
      }
      socksReply(out, 0x00);
      client.setSoTimeout(0);
      relay.attach(in, out, client);
      relay.start();
      return true;
    }
    if (cmd == 0x03) {
      UdpFlow flow;
      try {
        flow = new UdpFlow();
      } catch (IOException e) {
        socksReply(out, 0x01);
        return false;
      }
      udpFlows.put(flow.flowId, flow);
      byte[] rep = new byte[] {0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1,
          (byte) (flow.localPort >>> 8), (byte) flow.localPort};
      out.write(rep);
      out.flush();
      client.setSoTimeout(0);
      try {
        // 控制连接保持到客户端关闭；关闭即回收 UDP 端口与流。
        while (in.read() >= 0) { /* keep alive */ }
      } catch (IOException ignore) { }
      flow.close();
      return false;
    }
    socksReply(out, 0x07);
    return false;
  }

  private static void socksReply(OutputStream out, int rep) throws IOException {
    out.write(new byte[] {0x05, (byte) rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
    out.flush();
  }

  // ---- HTTP

  private boolean handleHttp(Socket client, BufferedInputStream in, OutputStream out, int first)
      throws IOException {
    ByteArrayOutputStream hb = new ByteArrayOutputStream(512);
    hb.write(first);
    int prev3 = -1, prev2 = -1, prev1 = first;
    boolean complete = false;
    while (hb.size() < 32768) {
      int b = in.read();
      if (b < 0) return false;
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
      return false;
    }
    String head = new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
    String[] lines = head.substring(0, head.length() - 4).split("\r\n");
    if (lines.length == 0) {
      httpError(out, 400, "Bad Request");
      return false;
    }
    String[] reqLine = lines[0].split(" ");
    if (reqLine.length != 3 || !reqLine[2].startsWith("HTTP/")) {
      httpError(out, 400, "Bad Request");
      return false;
    }
    String method = reqLine[0];
    String target = reqLine[1];
    String version = reqLine[2];

    if ("CONNECT".equalsIgnoreCase(method)) {
      HostPort hp = parseAuthority(target, 443);
      if (hp == null) {
        httpError(out, 400, "Bad Request");
        return false;
      }
      StreamRelay relay;
      try {
        relay = openStream(hp.host, hp.port);
      } catch (IOException e) {
        httpError(out, 502, "Bad Gateway");
        return false;
      }
      out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      out.flush();
      client.setSoTimeout(0);
      relay.attach(in, out, client);
      relay.start();
      return true;
    }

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
      if (hp == null) {
        httpError(out, 400, "Bad Request");
        return false;
      }
    } else if (target.startsWith("/")) {
      if (hostHeader == null) {
        httpError(out, 400, "Bad Request");
        return false;
      }
      hp = parseAuthority(hostHeader, 80);
      if (hp == null) {
        httpError(out, 400, "Bad Request");
        return false;
      }
      path = target;
    } else {
      httpError(out, 400, "Bad Request");
      return false;
    }
    if (hostHeader == null) {
      String h = hp.port == 80 ? (hp.host.indexOf(':') >= 0 ? "[" + hp.host + "]" : hp.host)
          : (hp.host.indexOf(':') >= 0 ? "[" + hp.host + "]:" + hp.port : hp.host + ":" + hp.port);
      rest.insert(0, "Host: " + h + "\r\n");
    }
    StreamRelay relay;
    try {
      relay = openStream(hp.host, hp.port);
    } catch (IOException e) {
      httpError(out, 502, "Bad Gateway");
      return false;
    }
    String rebuilt = method + " " + path + " " + version + "\r\n" + rest + "\r\n";
    byte[] headBytes = rebuilt.getBytes(StandardCharsets.ISO_8859_1);
    InputStream merged = new SequenceInputStream(new ByteArrayInputStream(headBytes), in);
    client.setSoTimeout(0);
    relay.attach(merged, out, client);
    relay.start();
    return true;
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
    String h;
    int p = defaultPort;
    if (s.startsWith("[")) {
      int end = s.indexOf(']');
      if (end < 0) return null;
      h = s.substring(1, end);
      if (end + 1 < s.length()) {
        if (s.charAt(end + 1) != ':') return null;
        p = parsePort(s.substring(end + 2));
      }
    } else {
      int colon = s.lastIndexOf(':');
      if (colon >= 0 && s.indexOf(':') == colon) {
        h = s.substring(0, colon);
        p = parsePort(s.substring(colon + 1));
      } else {
        h = s;
      }
    }
    if (h.isEmpty() || p <= 0 || p > 65535) return null;
    return new HostPort(h, p);
  }

  private static int parsePort(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static int readByte(InputStream in) throws IOException {
    int b = in.read();
    if (b < 0) throw new IOException("unexpected EOF");
    return b;
  }

  private static void closeQuietly(java.io.Closeable c) {
    if (c == null) return;
    try { c.close(); } catch (Throwable ignore) { }
  }
}
