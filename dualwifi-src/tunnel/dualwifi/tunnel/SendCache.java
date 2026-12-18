package dualwifi.tunnel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单方向已发送分片的最近窗口，用于响应 NACK 重发。
 * 只保留最近 4MB；重发时按“原始块”整块重发（偏移/长度不变），接收端可去重。
 */
final class SendCache {
  static final long MAX_BYTES = 8L * 1024 * 1024;
  private final LinkedHashMap<Long, byte[]> map = new LinkedHashMap<>();
  private long bytes = 0;

  synchronized void record(long offset, byte[] data, int off, int len) {
    if (len <= 0) return;
    byte[] copy = Arrays.copyOfRange(data, off, off + len);
    byte[] old = map.put(offset, copy);
    if (old != null) bytes -= old.length;
    bytes += copy.length;
    Iterator<Map.Entry<Long, byte[]>> it = map.entrySet().iterator();
    while (bytes > MAX_BYTES && it.hasNext()) {
      bytes -= it.next().getValue().length;
      it.remove();
    }
  }

  static final class Chunk {
    final long offset;
    final byte[] data;
    Chunk(long offset, byte[] data) { this.offset = offset; this.data = data; }
  }

  /** 返回与请求区间相交的全部缓存块（整块，不拆）。 */
  synchronized List<Chunk> range(long offset, int len) {
    List<Chunk> out = new ArrayList<>();
    long end = offset + len;
    for (Map.Entry<Long, byte[]> e : map.entrySet()) {
      long s = e.getKey();
      long eEnd = s + e.getValue().length;
      if (eEnd <= offset) continue;
      if (s >= end) continue;
      out.add(new Chunk(s, e.getValue()));
    }
    return out;
  }
}
