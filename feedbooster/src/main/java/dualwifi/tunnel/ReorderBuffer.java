package dualwifi.tunnel;

import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一条流单方向的按字节偏移重排缓冲。
 *   - 收到乱序 DATA 先入 TreeMap；按 next 偏移连续吐出。
 *   - 发现缺口且对端已有更后面的数据/FIN 时，记录缺口时间；由写线程按节流触发 NACK。
 *   - 缺口在 FIN 后长期补不齐（路径已死）则放弃流，避免本地连接永久挂住。
 */
final class ReorderBuffer {
  static final long MAX_BUFFERED = 8L * 1024 * 1024;
  static final long NACK_DELAY_MS = 120L;
  static final long NACK_RETRY_MS = 240L;
  static final long FIN_GAP_GIVEUP_MS = 2500L;

  private final TreeMap<Long, byte[]> chunks = new TreeMap<>();
  private long next = 0;
  private long buffered = 0;
  private long finOffset = -1;
  private boolean reset = false;
  private long gapSince = 0;
  private long lastNackAt = 0;

  synchronized boolean put(long offset, byte[] data, int off, int len) {
    if (reset || len <= 0) return true;
    long end = offset + len;
    if (end <= next) return true;
    if (offset < next) {
      int trim = (int) (next - offset);
      off += trim;
      len -= trim;
      offset = next;
      end = offset + len;
      if (len <= 0) return true;
    }
    if (chunks.containsKey(offset)) return true;
    if (buffered + len > MAX_BUFFERED) return false;
    chunks.put(offset, Arrays.copyOfRange(data, off, off + len));
    buffered += len;
    notifyAll();
    return true;
  }

  /** 非阻塞取下一段按序数据；返回 null 表示当前 next 处没有数据。 */
  synchronized byte[] poll(int max) {
    while (true) {
      if (reset) return null;
      Map.Entry<Long, byte[]> e = chunks.floorEntry(next);
      if (e != null) {
        long s = e.getKey();
        long end = s + e.getValue().length;
        if (end <= next) {
          chunks.remove(s);
          buffered -= e.getValue().length;
          continue;
        }
        byte[] d = e.getValue();
        int from = (int) (next - s);
        int n = Math.min(max, d.length - from);
        byte[] out = Arrays.copyOfRange(d, from, from + n);
        next += n;
        if (next >= end) {
          chunks.remove(s);
          buffered -= d.length;
        }
        gapSince = 0;
        lastNackAt = 0;
        notifyAll();
        return out;
      }
      return null;
    }
  }

  synchronized void finish(long offset) {
    if (reset) return;
    if (offset < next) offset = next;
    if (finOffset < 0 || offset > finOffset) finOffset = offset;
    notifyAll();
  }

  synchronized boolean eof() {
    return reset || (finOffset >= 0 && next >= finOffset);
  }

  synchronized boolean reset() { return reset; }

  synchronized void resetNow() {
    reset = true;
    chunks.clear();
    buffered = 0;
    notifyAll();
  }

  synchronized long nextOffset() { return next; }

  /**
   * 有缺口且已持续超过 NACK_DELAY、距上次 NACK 超过 NACK_RETRY 时，返回需要重发的起始偏移；
   * 否则返回 -1。缺口 = next 处无数据，但对端已送来更后面的数据或 FIN。
   */
  synchronized long nackOffset(long now) {
    if (reset) return -1;
    if (chunks.isEmpty() && finOffset <= next) {
      gapSince = 0;
      return -1;
    }
    Map.Entry<Long, byte[]> first = chunks.floorEntry(next);
    boolean haveNext = first != null && first.getKey() + first.getValue().length > next;
    if (haveNext) {
      gapSince = 0;
      return -1;
    }
    boolean beyond = !chunks.isEmpty() || finOffset > next;
    if (!beyond) {
      gapSince = 0;
      return -1;
    }
    if (gapSince == 0) gapSince = now;
    if (now - gapSince < NACK_DELAY_MS) return -1;
    if (now - lastNackAt < NACK_RETRY_MS) return -1;
    lastNackAt = now;
    return next;
  }

  /** 请求重发的长度：从 next 到已知最远端（或 FIN 偏移）之间，单次最多 64KB。 */
  synchronized int nackLength() {
    long far = finOffset >= 0 ? finOffset : next;
    if (!chunks.isEmpty()) {
      Map.Entry<Long, byte[]> last = chunks.lastEntry();
      long end = last.getKey() + last.getValue().length;
      if (end > far) far = end;
    }
    long n = far - next;
    if (n <= 0) return 0;
    return (int) Math.min(65536L, n);
  }

  /** FIN 已到但缺口长期补不齐：返回 true 让上层放弃这条流。 */
  synchronized boolean abandonGap(long now) {
    return finOffset >= 0 && gapSince > 0 && now - gapSince >= FIN_GAP_GIVEUP_MS;
  }

  synchronized void await(long ms) {
    try {
      wait(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
