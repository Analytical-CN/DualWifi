import dualwifi.tunnel.TunnelClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 本机回环端到端验证（不依赖设备）：服务端 + 客户端两条路径 + SOCKS5/HTTP/UDP。
 * 运行：sh dualwifi-src/tests/tunnel-e2e.sh
 */
public final class TunnelE2ETest {
  private static final int BIG_SIZE = 1024 * 1024;
  private static final String TOKEN = "e2e-local-token";

  public static void main(String[] args) throws Exception {
    int serverPort = freePort();
    int proxyPort = freePort();
    HttpTarget target = new HttpTarget();
    UdpEcho echo = new UdpEcho();

    Process server = new ProcessBuilder(
        System.getProperty("java.home") + "/bin/java",
        "-cp", System.getProperty("java.class.path"),
        "dualwifi.tunnel.TunnelServer",
        "--port", String.valueOf(serverPort),
        "--bind", "127.0.0.1",
        "--token", TOKEN)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.INHERIT)
        .start();
    TunnelClient client = null;
    try {
      waitPort(serverPort, 5000);
      client = new TunnelClient("127.0.0.1", serverPort, TOKEN, proxyPort,
          (pathIndex, host, port) -> {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, port), 5000);
            return s;
          });
      client.start();
      client.setAltAvailable(true);
      long deadline = System.currentTimeMillis() + 8000;
      while (System.currentTimeMillis() < deadline) {
        TunnelClient.Snapshot snap = client.snapshot();
        if ("up".equals(snap.state) && snap.paths == 2) break;
        Thread.sleep(100);
      }
      TunnelClient.Snapshot snap = client.snapshot();
      check("up".equals(snap.state) && snap.paths == 2,
          "client up with 2 paths (state=" + snap.state + " paths=" + snap.paths + ")");
      check(snap.localRunning, "local proxy listening on " + proxyPort);

      // 1) SOCKS5 CONNECT 下载 1MB，校验内容
      Socket s = socksConnect(proxyPort, "127.0.0.1", target.port());
      s.getOutputStream().write(("GET /big HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
          .getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      byte[] body = readHttpBody(s.getInputStream());
      checkHttpBody(body);
      s.close();
      System.out.println("PASS tcp-socks5-big (" + body.length + " bytes)");

      // 2) HTTP 代理绝对 URI
      Socket h = new Socket("127.0.0.1", proxyPort);
      h.setSoTimeout(15000);
      String req = "GET http://127.0.0.1:" + target.port()
          + "/small HTTP/1.1\r\nHost: 127.0.0.1:" + target.port()
          + "\r\nProxy-Connection: close\r\n\r\n";
      h.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
      h.getOutputStream().flush();
      String small = new String(readHttpBody(h.getInputStream()), StandardCharsets.UTF_8);
      check("hello-dualwifi".equals(small), "http proxy body = " + small);
      h.close();
      System.out.println("PASS http-proxy");

      // 3) 三条流并发下载，验证多路复用各自独立重排
      List<Thread> threads = new ArrayList<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      for (int i = 0; i < 3; i++) {
        Thread t = new Thread(() -> {
          try {
            Socket c = socksConnect(proxyPort, "127.0.0.1", target.port());
            c.getOutputStream().write(("GET /big HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
            c.getOutputStream().flush();
            byte[] b = readHttpBody(c.getInputStream());
            checkHttpBody(b);
            c.close();
          } catch (Throwable e) {
            failure.compareAndSet(null, e);
          }
        });
        threads.add(t);
        t.start();
      }
      for (Thread t : threads) t.join(30000);
      if (failure.get() != null) throw new AssertionError("concurrent failed", failure.get());
      System.out.println("PASS tcp-concurrent-3x1MB");

      // 4) SOCKS5 UDP ASSOCIATE 经隧道往返
      Socket ctrl = new Socket("127.0.0.1", proxyPort);
      ctrl.setSoTimeout(10000);
      OutputStream co = ctrl.getOutputStream();
      InputStream ci = ctrl.getInputStream();
      co.write(new byte[] {5, 1, 0});
      co.flush();
      byte[] greet = readN(ci, 2);
      check(greet[0] == 5 && greet[1] == 0, "socks5 udp greeting");
      co.write(new byte[] {5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
      co.flush();
      byte[] rep = readN(ci, 10);
      check(rep[0] == 5 && rep[1] == 0, "socks5 udp associate accepted (rep=" + rep[1] + ")");
      int udpPort = ((rep[8] & 0xFF) << 8) | (rep[9] & 0xFF);
      DatagramSocket udp = new DatagramSocket();
      udp.setSoTimeout(6000);
      byte[] msg = "ping-dualwifi-udp".getBytes(StandardCharsets.UTF_8);
      ByteArrayOutputStream pkt = new ByteArrayOutputStream();
      pkt.write(new byte[] {0, 0, 0, 1, 127, 0, 0, 1, (byte) (echo.port() >>> 8), (byte) echo.port()});
      pkt.write(msg);
      byte[] pktBytes = pkt.toByteArray();
      boolean got = false;
      for (int attempt = 0; attempt < 3 && !got; attempt++) {
        udp.send(new DatagramPacket(pktBytes, pktBytes.length,
            new InetSocketAddress("127.0.0.1", udpPort)));
        try {
          DatagramPacket in = new DatagramPacket(new byte[4096], 4096);
          udp.receive(in);
          byte[] data = in.getData();
          int len = in.getLength();
          check(len >= 10 && data[0] == 0 && data[1] == 0 && data[2] == 0, "udp response header");
          int alen = 4 + (data[3] == 1 ? 4 : data[3] == 4 ? 16 : (data[4] & 0xFF) + 1);
          String text = new String(data, alen + 2, len - alen - 2, StandardCharsets.UTF_8);
          check(text.equals("ping-dualwifi-udp"), "udp echo text = " + text);
          got = true;
        } catch (SocketTimeoutException e) {
          // 重试（UDP 本来就可能丢）
        }
      }
      check(got, "udp echo through tunnel");
      udp.close();
      ctrl.close();
      System.out.println("PASS udp-echo");

      // 5) 错误令牌必须被拒绝
      int badPort = freePort();
      TunnelClient bad = new TunnelClient("127.0.0.1", serverPort, "wrong-" + TOKEN, badPort,
          (pathIndex, host, port) -> {
            Socket socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 5000);
            return socket;
          });
      bad.start();
      long badDeadline = System.currentTimeMillis() + 6000;
      while (System.currentTimeMillis() < badDeadline && !"error".equals(bad.snapshot().state)) {
        Thread.sleep(100);
      }
      check("error".equals(bad.snapshot().state),
          "wrong token rejected (state=" + bad.snapshot().state + ")");
      bad.stop();
      System.out.println("PASS wrong-token-rejected");
      System.out.println("ALL TUNNEL E2E TESTS PASSED");
    } finally {
      if (client != null) client.stop();
      server.destroy();
      target.close();
      echo.close();
    }
  }

  private static void checkHttpBody(byte[] body) {
    check(body.length == BIG_SIZE, "body length " + body.length);
    for (int i = 0; i < body.length; i += 4096) {
      int expected = (i * 31 + 7) & 0xFF;
      if ((body[i] & 0xFF) != expected) throw new AssertionError("body corrupt at " + i);
    }
  }

  private static void check(boolean ok, String what) {
    if (!ok) throw new AssertionError("FAIL: " + what);
  }

  private static void waitPort(int port, long timeoutMs) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      try (Socket s = new Socket()) {
        s.connect(new InetSocketAddress("127.0.0.1", port), 200);
        return;
      } catch (IOException e) {
        Thread.sleep(50);
      }
    }
    throw new AssertionError("server did not listen on " + port);
  }

  private static int freePort() throws IOException {
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      s.setReuseAddress(true);
      return s.getLocalPort();
    }
  }

  private static Socket socksConnect(int proxyPort, String host, int port) throws IOException {
    Socket s = new Socket("127.0.0.1", proxyPort);
    s.setSoTimeout(15000);
    OutputStream out = s.getOutputStream();
    InputStream in = s.getInputStream();
    out.write(new byte[] {5, 1, 0});
    out.flush();
    byte[] g = readN(in, 2);
    if (g[0] != 5 || g[1] != 0) throw new IOException("socks greeting rejected");
    byte[] h = host.getBytes(StandardCharsets.UTF_8);
    byte[] req = new byte[5 + h.length + 2];
    req[0] = 5; req[1] = 1; req[2] = 0; req[3] = 3; req[4] = (byte) h.length;
    System.arraycopy(h, 0, req, 5, h.length);
    req[5 + h.length] = (byte) (port >>> 8);
    req[6 + h.length] = (byte) port;
    out.write(req);
    out.flush();
    byte[] r = readN(in, 4);
    if (r[0] != 5 || r[1] != 0) throw new IOException("socks connect rejected rep=" + r[1]);
    int alen = r[3] == 1 ? 4 : r[3] == 4 ? 16 : (r[3] == 3 ? (in.read() & 0xFF) : 0);
    readN(in, alen + 2);
    return s;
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

  private static byte[] readHttpBody(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int p3 = -1, p2 = -1, p1 = -1;
    while (true) {
      int b = in.read();
      if (b < 0) throw new IOException("EOF in headers");
      head.write(b);
      if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
      p3 = p2; p2 = p1; p1 = b;
    }
    String h = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
    if (!h.startsWith("HTTP/1.1 200")) throw new IOException("bad status: " + h.split("\r\n")[0]);
    int cl = -1;
    for (String line : h.split("\r\n")) {
      if (line.toLowerCase().startsWith("content-length:")) {
        cl = Integer.parseInt(line.substring(15).trim());
      }
    }
    if (cl < 0) throw new IOException("no content-length");
    return readN(in, cl);
  }

  /** 最小 HTTP 目标：/big 返回 1MB 确定性字节，/small 返回固定文本，回完即关。 */
  private static final class HttpTarget {
    private final ServerSocket ss;
    private final AtomicBoolean closed = new AtomicBoolean();

    HttpTarget() throws IOException {
      ss = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
      Thread t = new Thread(() -> {
        while (!closed.get()) {
          try {
            Socket c = ss.accept();
            Thread h = new Thread(() -> handle(c), "target-http");
            h.setDaemon(true);
            h.start();
          } catch (IOException e) {
            break;
          }
        }
      }, "target-accept");
      t.setDaemon(true);
      t.start();
    }

    int port() { return ss.getLocalPort(); }

    private static void handle(Socket c) {
      try (Socket s = c) {
        s.setSoTimeout(10000);
        InputStream in = s.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int p3 = -1, p2 = -1, p1 = -1;
        while (head.size() < 8192) {
          int b = in.read();
          if (b < 0) return;
          head.write(b);
          if (p3 == '\r' && p2 == '\n' && p1 == '\r' && b == '\n') break;
          p3 = p2; p2 = p1; p1 = b;
        }
        String req = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] first = req.split("\r\n")[0].split(" ");
        String path = first.length > 1 ? first[1] : "/";
        byte[] body;
        if (path.startsWith("/big")) {
          body = new byte[BIG_SIZE];
          for (int i = 0; i < BIG_SIZE; i++) body[i] = (byte) ((i * 31 + 7) & 0xFF);
        } else {
          body = "hello-dualwifi".getBytes(StandardCharsets.UTF_8);
        }
        OutputStream out = s.getOutputStream();
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
            + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
      } catch (Throwable ignore) { }
    }

    void close() {
      closed.set(true);
      try { ss.close(); } catch (IOException ignore) { }
    }
  }

  private static final class UdpEcho {
    private final DatagramSocket socket;

    UdpEcho() throws IOException {
      socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
      Thread t = new Thread(() -> {
        byte[] buf = new byte[65536];
        while (!socket.isClosed()) {
          try {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            socket.receive(p);
            socket.send(new DatagramPacket(p.getData(), p.getOffset(), p.getLength(),
                p.getAddress(), p.getPort()));
          } catch (IOException e) {
            break;
          }
        }
      }, "udp-echo");
      t.setDaemon(true);
      t.start();
    }

    int port() { return socket.getLocalPort(); }
    void close() { socket.close(); }
  }
}
