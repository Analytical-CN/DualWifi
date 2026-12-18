package dualwifi.tunnel;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一条已握手的隧道 TCP 路径：独立读线程 + 独立写线程 + 有界发送队列。
 * 写端阻塞只发生在本路径自己的队列满时，不拖住另一条路径。
 */
final class PathConn {
  interface Listener {
    void onFrame(PathConn path, Frame frame);
    void onClosed(PathConn path, String why);
  }

  /** 队列上限：按 16KB DATA 估算约 8MB，防止单路径卡死把内存吃光。 */
  static final int QUEUE_FRAMES = 512;
  private static final int IDLE_POLL_MS = 500;

  final int pathId;
  private final Socket socket;
  private final DataInputStream in;
  private final OutputStream out;
  private final Listener listener;
  private final LinkedBlockingDeque<byte[]> queue = new LinkedBlockingDeque<>(QUEUE_FRAMES);
  private final AtomicBoolean closed = new AtomicBoolean();
  private Thread reader;
  /** 路径平滑 RTT（毫秒），由 PONG 更新；调度器按 (排队帧数+1)*RTT 选路。 */
  private volatile long rttMs = 50;

  PathConn(int pathId, Socket socket, DataInputStream in, OutputStream out, Listener listener) {
    this.pathId = pathId;
    this.socket = socket;
    this.in = in;
    this.out = out;
    this.listener = listener;
    // 显式限制发送缓冲：内核默认自动调优会吞下数 MB 数据，慢路径看起来"队列是空的"，
    // 调度器持续往慢路径塞数据，造成队头阻塞与重发风暴。512KB 兼顾高 RTT 吞吐与背压可见。
    try { socket.setSendBufferSize(512 * 1024); } catch (Throwable ignore) { }
  }

  void start() {
    Thread r = new Thread(this::readLoop, "dwmp-path-" + pathId + "-r");
    r.setDaemon(true);
    reader = r;
    r.start();
    Thread w = new Thread(this::writeLoop, "dwmp-path-" + pathId + "-w");
    w.setDaemon(true);
    w.start();
  }

  boolean isOpen() { return !closed.get(); }

  long rttMs() { return rttMs; }

  void onPong(long pingSentAt) {
    long sample = System.currentTimeMillis() - pingSentAt;
    if (sample < 1 || sample > 5000) return;
    long old = rttMs;
    rttMs = (old * 3 + sample) / 4;
  }

  int queued() { return queue.size(); }

  /** 非阻塞入队（UDP 双发、控制帧用，队列满就丢这一份，不阻塞调用线程）。 */
  boolean tryOffer(byte[] frame) {
    return !closed.get() && queue.offer(frame);
  }

  /** 限时入队（DATA/OPEN 选路用）。 */
  boolean offer(byte[] frame, long timeoutMs) {
    if (closed.get()) return false;
    try {
      return queue.offer(frame, timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  void close(String why) {
    if (!closed.compareAndSet(false, true)) return;
    try { socket.close(); } catch (Throwable ignore) { }
    queue.clear();
    try { listener.onClosed(this, why); } catch (Throwable ignore) { }
  }

  boolean isCurrentThreadReader() { return Thread.currentThread() == reader; }

  private void writeLoop() {
    try {
      while (!closed.get()) {
        byte[] frame = queue.poll(IDLE_POLL_MS, TimeUnit.MILLISECONDS);
        if (frame == null) continue;
        out.write(frame);
        out.flush();
      }
    } catch (Throwable t) {
      close("write " + t.getClass().getSimpleName());
    }
  }

  private void readLoop() {
    try {
      while (!closed.get()) {
        Frame f = Frame.read(in);
        listener.onFrame(this, f);
      }
    } catch (Throwable t) {
      String why = t instanceof IOException ? String.valueOf(t.getMessage()) : t.getClass().getSimpleName();
      close("read " + why);
    }
  }
}
