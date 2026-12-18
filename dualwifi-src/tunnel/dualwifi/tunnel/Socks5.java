package dualwifi.tunnel;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/** SOCKS5 地址（ATYP + ADDR + PORT）与隧道内部地址之间的转换。 */
final class Socks5 {
  static final class Addr {
    final String host;
    final int port;
    /** 在原始字节数组里地址段结束后的下一个下标（fromStream 为 -1）。 */
    final int next;
    Addr(String host, int port, int next) {
      this.host = host; this.port = port; this.next = next;
    }
  }

  private Socks5() { }

  /** 从流里读 ATYP 之后的部分（ATYP 已由调用方读出）。 */
  static Addr readAfterAtyp(InputStream in, int atyp) throws IOException {
    String host;
    if (atyp == 0x01) {
      byte[] b = readFully(in, 4);
      host = (b[0] & 255) + "." + (b[1] & 255) + "." + (b[2] & 255) + "." + (b[3] & 255);
    } else if (atyp == 0x04) {
      byte[] b = readFully(in, 16);
      host = InetAddress.getByAddress(b).getHostAddress();
    } else if (atyp == 0x03) {
      int len = in.read();
      if (len <= 0) throw new IOException("bad domain length");
      host = new String(readFully(in, len), StandardCharsets.UTF_8);
    } else {
      throw new IOException("unsupported address type " + atyp);
    }
    int hi = in.read();
    int lo = in.read();
    if (hi < 0 || lo < 0) throw new IOException("short port");
    return new Addr(host, (hi << 8) | lo, -1);
  }

  /** 从数据报偏移 off 处读 ATYP + ADDR + PORT；next 指向地址段之后。 */
  static Addr decodePacket(byte[] b, int off, int limit) throws IOException {
    if (off >= limit) throw new IOException("short packet");
    int atyp = b[off++] & 0xFF;
    String host;
    if (atyp == 0x01) {
      need(off, 4, limit);
      host = (b[off] & 255) + "." + (b[off + 1] & 255) + "." + (b[off + 2] & 255) + "." + (b[off + 3] & 255);
      off += 4;
    } else if (atyp == 0x04) {
      need(off, 16, limit);
      byte[] raw = new byte[16];
      System.arraycopy(b, off, raw, 0, 16);
      host = InetAddress.getByAddress(raw).getHostAddress();
      off += 16;
    } else if (atyp == 0x03) {
      need(off, 1, limit);
      int len = b[off++] & 0xFF;
      if (len == 0) throw new IOException("empty domain");
      need(off, len + 2, limit);
      host = new String(b, off, len, StandardCharsets.UTF_8);
      off += len;
    } else {
      throw new IOException("unsupported address type " + atyp);
    }
    need(off, 2, limit);
    int port = ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    return new Addr(host, port, off + 2);
  }

  /** 编码为 SOCKS5 地址段（ATYP + ADDR + PORT）：IP 字面量按 1/4 编码，其余按域名。 */
  static byte[] encode(String host, int port) {
    if (host == null || host.isEmpty()) throw new IllegalArgumentException("host required");
    String h = host;
    if (isIpv4(h)) {
      String[] p = h.split("\\.");
      byte[] out = new byte[1 + 4 + 2];
      out[0] = 0x01;
      for (int i = 0; i < 4; i++) out[1 + i] = (byte) Integer.parseInt(p[i]);
      out[5] = (byte) (port >>> 8);
      out[6] = (byte) port;
      return out;
    }
    if (h.indexOf(':') >= 0) {
      try {
        InetAddress a = InetAddress.getByName(h);
        if (a instanceof Inet6Address) {
          byte[] raw = a.getAddress();
          byte[] out = new byte[1 + 16 + 2];
          out[0] = 0x04;
          System.arraycopy(raw, 0, out, 1, 16);
          out[17] = (byte) (port >>> 8);
          out[18] = (byte) port;
          return out;
        }
      } catch (Exception ignore) { /* 退回域名编码 */ }
    }
    byte[] d = h.getBytes(StandardCharsets.UTF_8);
    if (d.length > 255) throw new IllegalArgumentException("host too long");
    byte[] out = new byte[1 + 1 + d.length + 2];
    out[0] = 0x03;
    out[1] = (byte) d.length;
    System.arraycopy(d, 0, out, 2, d.length);
    out[2 + d.length] = (byte) (port >>> 8);
    out[3 + d.length] = (byte) port;
    return out;
  }

  static boolean isIpv4(String s) {
    if (s == null) return false;
    String[] p = s.split("\\.", -1);
    if (p.length != 4) return false;
    for (String x : p) {
      if (x.isEmpty() || x.length() > 3) return false;
      int v;
      try { v = Integer.parseInt(x); } catch (NumberFormatException e) { return false; }
      if (v < 0 || v > 255) return false;
    }
    return true;
  }

  private static void need(int off, int n, int limit) throws IOException {
    if (off < 0 || n < 0 || off + n > limit) throw new IOException("short address");
  }

  private static byte[] readFully(InputStream in, int n) throws IOException {
    byte[] b = new byte[n];
    int off = 0;
    while (off < n) {
      int r = in.read(b, off, n - off);
      if (r < 0) throw new IOException("unexpected EOF");
      off += r;
    }
    return b;
  }
}
