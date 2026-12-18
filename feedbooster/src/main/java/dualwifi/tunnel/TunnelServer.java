package dualwifi.tunnel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 多路径隧道服务端（纯 Java，普通进程即可运行，不需要 root / 内核模块）。
 *
 * 用法：java -cp dualwifi-relay.jar dualwifi.tunnel.TunnelServer --port 端口 --token 令牌
 * 令牌也可用环境变量 DWMP_TOKEN 提供；仓库和程序里不内置任何服务器地址或令牌。
 *
 * 职责：
 *   - 按 sessionId 把同一客户端的两条 TCP 路径聚成一个会话；
 *   - OPEN：替客户端连接目标（TCP），回 OPEN_OK / OPEN_ERR；
 *   - DATA/FIN/RST/NACK：与客户端共用 StreamRelay（重排、按偏移重发）；
 *   - UDP：按 flowId + 包序号去重后转发目标，回包从两条路径各发一份；
 *   - 所有路径断开后保留会话 45 秒，期间客户端同 sessionId 重连可继续；超时清理。
 */
public final class TunnelServer {
  private static final int MAX_SESSIONS = 64;
  private static final int MAX_STREAMS_PER_SESSION = 256;
  private static final int MAX_UDP_FLOWS_PER_SESSION = 64;
  private static final long EMPTY_SESSION_GRACE_MS = 45000L;

  private final String bind;
  private final int port;
  private final String token;
  private final ConcurrentHashMap<Long, ServerSession> sessions = new ConcurrentHashMap<>();
  private final ExecutorService pool = Executors.newCachedThreadPool(daemonFactory("dwmp-srv-"));
  private final ScheduledExecutorService timer =
      Executors.newSingleThreadScheduledExecutor(daemonFactory("dwmp-timer-"));
  private volatile ServerSocket serverSocket;
  private volatile boolean started;
  private volatile boolean closed;

  /**
   * 宿主可注入的出站策略（默认走系统默认网络）。
   * Android 前台服务用它把监听/回包留在 Wi-Fi 网络，同时把出站目标连接绑到有互联网的网络。
   */
  public interface TargetBinder {
    Socket openTcp();
    DatagramSocket openUdp() throws IOException;
    InetAddress[] resolve(String host) throws IOException;
  }

  private static final TargetBinder DEFAULT_BINDER = new TargetBinder() {
    @Override public Socket openTcp() { return new Socket(); }
    @Override public DatagramSocket openUdp() throws IOException { return new DatagramSocket(); }
    @Override public InetAddress[] resolve(String host) throws IOException {
      return InetAddress.getAllByName(host);
    }
  };

  private final TargetBinder binder;

  public TunnelServer(String bind, int port, String token) {
    this(bind, port, token, DEFAULT_BINDER);
  }

  /** 供 Android 前台服务等宿主嵌入：start() 在后台线程接受连接，close() 停止并释放线程。 */
  public TunnelServer(String bind, int port, String token, TargetBinder binder) {
    this.bind = bind;
    this.port = port;
    this.token = token;
    this.binder = binder == null ? DEFAULT_BINDER : binder;
  }

  private static ThreadFactory daemonFactory(final String prefix) {
    return new ThreadFactory() {
      private final AtomicLong seq = new AtomicLong();
      @Override public Thread newThread(Runnable r) {
        Thread t = new Thread(r, prefix + seq.incrementAndGet());
        t.setDaemon(true);
        return t;
      }
    };
  }

  private static void usage() {
    System.err.println("usage: java -cp dualwifi-relay.jar dualwifi.tunnel.TunnelServer"
        + " --port <1-65535> [--bind <addr>] [--token <token>]");
    System.err.println("       token can also be set via env DWMP_TOKEN");
  }

  public static void main(String[] args) throws Exception {
    Integer port = null;
    String bind = "0.0.0.0";
    String token = System.getenv("DWMP_TOKEN");
    for (int i = 0; i < args.length; i++) {
      String a = args[i];
      if ("--port".equals(a) && i + 1 < args.length) {
        try { port = Integer.parseInt(args[++i]); } catch (NumberFormatException e) { port = -1; }
      } else if ("--bind".equals(a) && i + 1 < args.length) {
        bind = args[++i];
      } else if ("--token".equals(a) && i + 1 < args.length) {
        token = args[++i];
      } else if ("--help".equals(a) || "-h".equals(a)) {
        usage();
        return;
      } else {
        System.err.println("unknown argument: " + a);
        usage();
        System.exit(2);
      }
    }
    if (port == null || port <= 0 || port > 65535) {
      usage();
      System.exit(2);
    }
    if (token == null || token.isEmpty()) {
      System.err.println("token is required (--token or DWMP_TOKEN)");
      usage();
      System.exit(2);
    }
    final TunnelServer server = new TunnelServer(bind, port, token);
    Runtime.getRuntime().addShutdownHook(new Thread(server::close, "dwmp-shutdown"));
    server.start();
    new CountDownLatch(1).await();
  }

  /** 绑定端口并启动接受线程；绑定失败直接把 IOException 抛给调用方。 */
  public synchronized void start() throws IOException {
    if (started) return;
    ServerSocket ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(bind, port), 64);
    serverSocket = ss;
    started = true;
    log("listening on " + bind + ":" + port + " (token required)");
    // 每 500ms 给每条路径发一个 PING：路径调度用 RTT 做权重，不额外起每路径线程。
    timer.scheduleAtFixedRate(() -> {
      long now = System.currentTimeMillis();
      for (ServerSession session : sessions.values()) {
        if (session.closed.get()) continue;
        for (PathConn p : session.paths) {
          if (p.isOpen()) p.tryOffer(Frame.encodeEmpty(Frame.PING, 0, now));
        }
      }
    }, 500L, 500L, TimeUnit.MILLISECONDS);
    Thread accept = new Thread(this::acceptLoop, "dwmp-accept");
    accept.setDaemon(true);
    accept.start();
  }

  private void acceptLoop() {
    ServerSocket ss = serverSocket;
    if (ss == null) return;
    while (!closed) {
      final Socket s;
      try {
        s = ss.accept();
      } catch (IOException e) {
        if (closed || ss.isClosed()) break;
        continue;
      }
      try {
        pool.execute(() -> handle(s));
      } catch (RuntimeException e) {
        close(s);
        if (closed) break;
      }
    }
  }

  /** 停止监听、关闭所有会话并释放线程池；可重复调用。 */
  public synchronized void close() {
    if (closed) return;
    closed = true;
    close(serverSocket);
    for (ServerSession s : new ArrayList<>(sessions.values())) s.shutdown();
    sessions.clear();
    pool.shutdownNow();
    timer.shutdownNow();
    log("stopped");
  }

  public boolean isRunning() {
    ServerSocket ss = serverSocket;
    return started && !closed && ss != null && !ss.isClosed();
  }

  public int port() { return port; }

  public int sessionCount() { return sessions.size(); }

  private void handle(Socket s) {
    try {
      s.setTcpNoDelay(true);
      s.setSoTimeout(7000);
      DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 32768));
      DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 32768));
      Frame.ClientHandshake hs = Frame.readClientHandshake(in);
      if (!constantEquals(hs.token, token)) {
        Frame.writeServerHandshake(out, Frame.HS_STATUS_AUTH);
        close(s);
        return;
      }
      boolean existing = sessions.containsKey(hs.sessionId);
      if (!existing && sessions.size() >= MAX_SESSIONS) {
        Frame.writeServerHandshake(out, Frame.HS_STATUS_BUSY);
        close(s);
        return;
      }
      ServerSession session = sessions.computeIfAbsent(hs.sessionId, id -> new ServerSession(id, this));
      // 关键顺序：先写握手成功，再把流交给 PathConn（否则路径写线程可能抢在握手前写帧）。
      Frame.writeServerHandshake(out, Frame.HS_STATUS_OK);
      s.setSoTimeout(0);
      if (!session.attachPath(hs.pathId, s, in, out)) {
        close(s);
      }
    } catch (Throwable t) {
      close(s);
    }
  }

  private static boolean constantEquals(String a, String b) {
    if (a == null || b == null) return false;
    byte[] x = a.getBytes(StandardCharsets.UTF_8);
    byte[] y = b.getBytes(StandardCharsets.UTF_8);
    int diff = x.length ^ y.length;
    for (int i = 0; i < Math.min(x.length, y.length); i++) diff |= x[i] ^ y[i];
    return diff == 0;
  }

  private void closeSession(ServerSession s) {
    if (s == null) return;
    log("session " + Long.toHexString(s.id) + " closed");
    s.shutdown();
  }

  private static final ArrayDeque<String> RECENT = new ArrayDeque<>();
  private static final int RECENT_MAX = 60;

  private static void log(String msg) {
    System.err.println("[dwmp] " + msg);
    String line = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + " " + msg;
    synchronized (RECENT) {
      RECENT.addLast(line);
      while (RECENT.size() > RECENT_MAX) RECENT.removeFirst();
    }
  }

  /** 最近 60 条日志（给宿主界面只读展示）。 */
  public static String recentLog() {
    synchronized (RECENT) {
      StringBuilder sb = new StringBuilder();
      for (String line : RECENT) {
        if (sb.length() > 0) sb.append('\n');
        sb.append(line);
      }
      return sb.toString();
    }
  }

  private static void close(java.io.Closeable c) {
    if (c == null) return;
    try { c.close(); } catch (Throwable ignore) { }
  }

  // ================================================================ 会话

  private static final class ServerSession implements PathConn.Listener, StreamRelay.Sink {
    final long id;
    final TunnelServer server;
    final CopyOnWriteArrayList<PathConn> paths = new CopyOnWriteArrayList<>();
    final ConcurrentHashMap<Integer, StreamRelay> streams = new ConcurrentHashMap<>();
    final ConcurrentHashMap<Integer, ServerUdpFlow> udpFlows = new ConcurrentHashMap<>();
    final AtomicBoolean closed = new AtomicBoolean();
    private final Object attachLock = new Object();
    private long attachSeq = 0;

    ServerSession(long id, TunnelServer server) {
      this.id = id;
      this.server = server;
    }

    boolean attachPath(int pathId, Socket socket, DataInputStream in, OutputStream out) {
      PathConn old = null;
      PathConn p = new PathConn(pathId, socket, in, out, this);
      synchronized (attachLock) {
        if (closed.get()) return false;
        for (PathConn q : paths) if (q.pathId == pathId) { old = q; break; }
        if (old != null) paths.remove(old);
        paths.add(p);
        attachSeq++;
      }
      p.start();
      if (old != null) old.close("path replaced");
      return true;
    }

    void shutdown() {
      if (!closed.compareAndSet(false, true)) return;
      server.sessions.remove(id, this);
      for (PathConn p : new ArrayList<>(paths)) p.close("session closed");
      paths.clear();
      for (StreamRelay r : new ArrayList<>(streams.values())) r.shutdown(false);
      streams.clear();
      for (ServerUdpFlow f : new ArrayList<>(udpFlows.values())) f.close();
      udpFlows.clear();
    }

    @Override
    public void onClosed(PathConn path, String why) {
      paths.remove(path);
      if (closed.get()) return;
      if (paths.isEmpty()) {
        final long seq;
        synchronized (attachLock) {
          if (!paths.isEmpty()) return;
          seq = attachSeq;
        }
        try {
          server.timer.schedule(() -> {
            boolean dead;
            synchronized (attachLock) {
              dead = paths.isEmpty() && attachSeq == seq && !closed.get();
            }
            if (dead) server.closeSession(this);
          }, EMPTY_SESSION_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignore) { }
      }
    }

    @Override
    public void onFrame(PathConn path, Frame f) {
      switch (f.type) {
        case Frame.OPEN:
          handleOpen(f);
          break;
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
          handleUdp(f);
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

    private void handleOpen(Frame f) {
      final int streamId = f.stream;
      if (streams.size() >= MAX_STREAMS_PER_SESSION) {
        sendOpenErr(streamId, "too many streams");
        return;
      }
      final Frame.Addr addr;
      try {
        addr = Frame.decodeAddr(f.payload, 0, f.payload.length);
      } catch (IOException e) {
        sendOpenErr(streamId, "bad address");
        return;
      }
      final StreamRelay relay = new StreamRelay(streamId, this);
      if (streams.putIfAbsent(streamId, relay) != null) {
        sendOpenErr(streamId, "stream already open");
        return;
      }
      server.pool.execute(() -> {
        Socket target = null;
        try {
          InetAddress[] resolved = server.binder.resolve(addr.host);
          if (resolved == null || resolved.length == 0) throw new IOException("no address for host");
          IOException last = null;
          for (InetAddress candidate : resolved) {
            try {
              target = server.binder.openTcp();
              target.connect(new InetSocketAddress(candidate, addr.port), 10000);
              last = null;
              break;
            } catch (IOException e) {
              last = e;
              close(target);
              target = null;
            }
          }
          if (last != null) throw last;
          if (target == null) throw new IOException("no usable address");
          target.setTcpNoDelay(true);
          if (closed.get() || relay.isClosed() || streams.get(streamId) != relay) {
            close(target);
            return;
          }
          sendOpenOk(streamId);
          relay.attach(new BufferedInputStream(target.getInputStream(), 32768),
              new BufferedOutputStream(target.getOutputStream(), 32768), target);
          relay.start();
        } catch (Throwable t) {
          close(target);
          streams.remove(streamId, relay);
          sendOpenErr(streamId, "connect failed: " + t.getClass().getSimpleName());
        }
      });
    }

    private void handleUdp(Frame f) {
      ServerUdpFlow flow = udpFlows.get(f.stream);
      if (flow == null) {
        if (udpFlows.size() >= MAX_UDP_FLOWS_PER_SESSION) return;
        try {
          ServerUdpFlow created = new ServerUdpFlow(this, f.stream);
          ServerUdpFlow prev = udpFlows.putIfAbsent(f.stream, created);
          if (prev != null) {
            created.close();
            flow = prev;
          } else {
            flow = created;
          }
        } catch (IOException e) {
          return;
        }
      }
      flow.onClientPacket(f.seq, f.payload);
    }

    private void sendOpenOk(int streamId) {
      sendBalanced(Frame.encodeEmpty(Frame.OPEN_OK, streamId, 0));
    }

    private void sendOpenErr(int streamId, String why) {
      byte[] p = why == null ? new byte[0] : why.getBytes(StandardCharsets.UTF_8);
      sendBalanced(Frame.encode(Frame.OPEN_ERR, streamId, 0, p, p.length));
    }

    // ---- StreamRelay.Sink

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
    }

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
      while (!closed.get() && best.isOpen()) {
        if (best.offer(frame, 250L)) return true;
      }
      return false;
    }

    private static long pathScore(PathConn p) {
      long rtt = p.rttMs();
      if (rtt < 1) rtt = 1;
      return (p.queued() + 1L) * rtt;
    }

    void broadcast(byte[] frame) {
      for (PathConn p : paths) {
        if (p.isOpen()) p.tryOffer(frame);
      }
    }
  }

  // ================================================================ UDP 流

  private static final class ServerUdpFlow {
    final ServerSession session;
    final int flowId;
    final DatagramSocket socket;
    final SeqWindow seen = new SeqWindow();
    final AtomicLong txSeq = new AtomicLong();
    final AtomicBoolean closed = new AtomicBoolean();
    volatile long lastActive = System.currentTimeMillis();

    ServerUdpFlow(ServerSession session, int flowId) throws IOException {
      this.session = session;
      this.flowId = flowId;
      DatagramSocket s = session.server.binder.openUdp();
      s.setSoTimeout(15000);
      this.socket = s;
      Thread t = new Thread(this::loop, "dwmp-udp-flow-" + flowId);
      t.setDaemon(true);
      t.start();
    }

    void onClientPacket(long seq, byte[] payload) {
      if (closed.get()) return;
      if (!seen.accept(seq)) return;
      lastActive = System.currentTimeMillis();
      try {
        int alen = Frame.addrLength(payload, 0, payload.length);
        Frame.Addr dst = Frame.decodeAddr(payload, 0, payload.length);
        int dataLen = payload.length - alen;
        InetAddress[] resolved = session.server.binder.resolve(dst.host);
        if (resolved == null || resolved.length == 0) return;
        InetAddress addr = resolved[0];
        socket.send(new DatagramPacket(payload, alen, dataLen, addr, dst.port));
      } catch (Throwable ignore) { }
    }

    private void loop() {
      byte[] buf = new byte[65536];
      while (!closed.get()) {
        try {
          DatagramPacket pkt = new DatagramPacket(buf, buf.length);
          socket.receive(pkt);
          lastActive = System.currentTimeMillis();
          byte[] addr = Frame.encodeAddr(pkt.getAddress().getHostAddress(), pkt.getPort());
          int dataLen = pkt.getLength();
          if (addr.length + dataLen > Frame.MAX_PAYLOAD) continue;
          byte[] payload = new byte[addr.length + dataLen];
          System.arraycopy(addr, 0, payload, 0, addr.length);
          System.arraycopy(buf, 0, payload, addr.length, dataLen);
          byte[] frame = Frame.encode(Frame.UDP, flowId, txSeq.incrementAndGet(), payload, payload.length);
          session.broadcast(frame);
        } catch (SocketTimeoutException e) {
          if (System.currentTimeMillis() - lastActive > 120000L) break;
        } catch (Throwable t) {
          if (closed.get()) break;
        }
      }
      close();
    }

    void close() {
      if (!closed.compareAndSet(false, true)) return;
      try { socket.close(); } catch (Throwable ignore) { }
      session.udpFlows.remove(flowId, this);
    }
  }
}
