package dualwifi.tunnel;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一条被隧道的双向连接（一端是本地 socket；客户端为代理连接，服务端为目标连接）。
 *
 * 读取本地 socket → 切 DATA 帧（首尾偏移）→ 交给会话在两条路径间分发并写入 SendCache；
 * 接收对端 DATA → ReorderBuffer 重排 → 按序写本地 socket。
 * 写线程同时承担 NACK：发现缺口按节流重发，不额外起定时器。
 */
final class StreamRelay {
  interface Sink {
    void sendData(int streamId, long offset, byte[] data, int off, int len);
    void sendFin(int streamId, long offset);
    void sendRst(int streamId, String reason);
    void sendNack(int streamId, long offset, int len);
    void removeStream(int streamId);
  }

  private static final int READ_SIZE = Frame.DATA_CHUNK;

  final int id;
  private final Sink sink;
  final ReorderBuffer in = new ReorderBuffer();
  final SendCache out = new SendCache();
  private final AtomicBoolean closed = new AtomicBoolean();
  private InputStream localIn;
  private OutputStream localOut;
  private Closeable localClose;
  private Thread readerThread;
  private Thread writerThread;

  StreamRelay(int id, Sink sink) {
    this.id = id;
    this.sink = sink;
  }

  void attach(InputStream in, OutputStream out, Closeable closeable) {
    this.localIn = in;
    this.localOut = out;
    this.localClose = closeable;
  }

  void start() {
    readerThread = new Thread(this::readLoop, "dwmp-stream-" + id + "-r");
    readerThread.setDaemon(true);
    readerThread.start();
    writerThread = new Thread(this::writeLoop, "dwmp-stream-" + id + "-w");
    writerThread.setDaemon(true);
    writerThread.start();
  }

  boolean isClosed() { return closed.get(); }

  void onData(long offset, byte[] payload) {
    if (closed.get()) return;
    if (!in.put(offset, payload, 0, payload.length)) {
      sink.sendRst(id, "reorder buffer overflow");
      shutdown(true);
    }
  }

  void onFin(long offset) {
    in.finish(offset);
  }

  void onRst() {
    in.resetNow();
    shutdown(true);
  }

  void onNack(long offset, int len) {
    if (len <= 0) return;
    for (SendCache.Chunk c : out.range(offset, len)) {
      sink.sendData(id, c.offset, c.data, 0, c.data.length);
    }
  }

  /** 关闭本地连接；notifySink=true 时把自己从会话流表移除。 */
  void shutdown(boolean notifySink) {
    if (!closed.compareAndSet(false, true)) return;
    in.resetNow();
    try { if (localClose != null) localClose.close(); } catch (Throwable ignore) { }
    if (notifySink) {
      try { sink.removeStream(id); } catch (Throwable ignore) { }
    }
  }

  private void readLoop() {
    byte[] buf = new byte[READ_SIZE];
    long offset = 0;
    try {
      InputStream in = localIn;
      while (!closed.get()) {
        int n = in.read(buf);
        if (n < 0) break;
        if (n == 0) continue;
        out.record(offset, buf, 0, n);
        sink.sendData(id, offset, buf, 0, n);
        offset += n;
      }
      if (!closed.get()) sink.sendFin(id, offset);
    } catch (Throwable t) {
      if (!closed.get()) {
        sink.sendRst(id, "local read closed");
        shutdown(true);
      }
    }
  }

  private void writeLoop() {
    try {
      OutputStream out = localOut;
      while (!closed.get()) {
        byte[] data = in.poll(16384);
        if (data != null) {
          out.write(data);
          out.flush();
          continue;
        }
        if (in.reset()) break;
        if (in.eof()) break;
        long now = System.currentTimeMillis();
        long gap = in.nackOffset(now);
        if (gap >= 0) {
          int len = in.nackLength();
          if (len > 0) sink.sendNack(id, gap, len);
        }
        if (in.abandonGap(now)) break;
        in.await(20);
      }
    } catch (Throwable t) {
      if (!closed.get()) sink.sendRst(id, "local write closed");
    } finally {
      shutdown(true);
    }
  }
}
