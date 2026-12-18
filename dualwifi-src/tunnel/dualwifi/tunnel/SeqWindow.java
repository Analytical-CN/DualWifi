package dualwifi.tunnel;

/** 4096 位滑动窗口的序号去重：UDP 双发时同一序号只放行第一次到达的包。 */
final class SeqWindow {
  private final long[] seen = new long[256];

  synchronized boolean accept(long seq) {
    int slot = (int) (seq & 255L);
    if (seen[slot] == seq) return false;
    seen[slot] = seq;
    return true;
  }
}
