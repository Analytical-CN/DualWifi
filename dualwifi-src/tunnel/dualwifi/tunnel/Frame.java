package dualwifi.tunnel;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 多路径隧道线协议（客户端与服务端共用，纯 Java，无 Android 依赖）。
 *
 * 一条 TCP 连接 = 一条“路径”。客户端用主网、扩展 WLAN 各建一条，握手时带同一个
 * sessionId；服务端按 sessionId 把两条路径算作同一个会话，流量在两条路径之间分片。
 *
 * 握手（大端）：
 *   客户端 -> 服务端: "DWMP" | ver(1) | sessionId(8) | pathId(1) | tokenLen(2) | token(utf8)
 *   服务端 -> 客户端: "DWMP" | ver(1) | status(1)     0=OK 1=认证失败 2=格式错误 3=繁忙
 *
 * 帧（大端）：type(1) | stream(4) | seq(8) | len(4) | payload(len)
 *   OPEN   stream=流号 payload=addr(hostLen(1)+host+port(2))  仅客户端→服务端
 *   OPEN_OK / OPEN_ERR(载荷为原因 utf8)
 *   DATA   seq=该方向字节偏移（绝对偏移，接收端据此重排）
 *   FIN    seq=该方向总字节数
 *   RST    payload=原因
 *   UDP    stream=flowId seq=包序号 payload=addr+数据（同一条流两个方向各自递增序号）
 *   NACK   seq=缺口起始偏移 payload=4 字节长度（接收端请求发送端用缓存重发）
 *   PING / PONG  seq 回显
 */
public final class Frame {
  public static final byte[] MAGIC = {'D', 'W', 'M', 'P'};
  public static final int VERSION = 1;
  public static final int HEADER = 17;
  public static final int MAX_PAYLOAD = 65536;
  /** 每个 DATA 分片上限；也是发送端读本地 socket 的缓冲。 */
  public static final int DATA_CHUNK = 16384;

  public static final int HS_STATUS_OK = 0;
  public static final int HS_STATUS_AUTH = 1;
  public static final int HS_STATUS_BAD = 2;
  public static final int HS_STATUS_BUSY = 3;

  public static final int OPEN = 1;
  public static final int OPEN_OK = 2;
  public static final int OPEN_ERR = 3;
  public static final int DATA = 4;
  public static final int FIN = 5;
  public static final int RST = 6;
  public static final int UDP = 7;
  public static final int NACK = 8;
  public static final int PING = 9;
  public static final int PONG = 10;

  public final int type;
  public final int stream;
  public final long seq;
  public final byte[] payload;

  private Frame(int type, int stream, long seq, byte[] payload) {
    this.type = type;
    this.stream = stream;
    this.seq = seq;
    this.payload = payload;
  }

  public static byte[] encode(int type, int stream, long seq, byte[] payload, int off, int len) {
    int plen = payload == null ? 0 : len;
    byte[] out = new byte[HEADER + plen];
    out[0] = (byte) type;
    putInt(out, 1, stream);
    putLong(out, 5, seq);
    putInt(out, 13, plen);
    if (plen > 0) System.arraycopy(payload, off, out, HEADER, plen);
    return out;
  }

  public static byte[] encode(int type, int stream, long seq, byte[] payload, int len) {
    return encode(type, stream, seq, payload, 0, len);
  }

  public static byte[] encodeEmpty(int type, int stream, long seq) {
    return encode(type, stream, seq, null, 0, 0);
  }

  public static Frame read(DataInputStream in) throws IOException {
    byte[] h = new byte[HEADER];
    in.readFully(h);
    int type = h[0] & 0xFF;
    if (type < OPEN || type > PONG) throw new IOException("bad frame type " + type);
    int stream = getInt(h, 1);
    long seq = getLong(h, 5);
    int len = getInt(h, 13);
    if (len < 0 || len > MAX_PAYLOAD) throw new IOException("bad frame length " + len);
    byte[] payload;
    if (len == 0) payload = new byte[0];
    else {
      payload = new byte[len];
      in.readFully(payload);
    }
    return new Frame(type, stream, seq, payload);
  }

  // ---------------------------------------------------------------- 握手

  public static void writeClientHandshake(DataOutputStream out, long sessionId, int pathId,
      String token) throws IOException {
    byte[] tk = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    if (tk.length > 128) throw new IOException("token too long");
    out.write(MAGIC);
    out.writeByte(VERSION);
    out.writeLong(sessionId);
    out.writeByte(pathId & 0xFF);
    out.writeShort(tk.length);
    out.write(tk);
    out.flush();
  }

  public static final class ClientHandshake {
    public final long sessionId;
    public final int pathId;
    public final String token;
    ClientHandshake(long sessionId, int pathId, String token) {
      this.sessionId = sessionId; this.pathId = pathId; this.token = token;
    }
  }

  public static ClientHandshake readClientHandshake(DataInputStream in) throws IOException {
    byte[] magic = new byte[4];
    in.readFully(magic);
    if (!Arrays.equals(magic, MAGIC)) throw new IOException("bad magic");
    int ver = in.readUnsignedByte();
    if (ver != VERSION) throw new IOException("bad version " + ver);
    long sessionId = in.readLong();
    int pathId = in.readUnsignedByte();
    if (pathId > 1) throw new IOException("bad path id " + pathId);
    int len = in.readUnsignedShort();
    if (len > 128) throw new IOException("bad token length " + len);
    byte[] tk = new byte[len];
    in.readFully(tk);
    return new ClientHandshake(sessionId, pathId, new String(tk, StandardCharsets.UTF_8));
  }

  public static void writeServerHandshake(DataOutputStream out, int status) throws IOException {
    out.write(MAGIC);
    out.writeByte(VERSION);
    out.writeByte(status & 0xFF);
    out.flush();
  }

  public static int readServerHandshake(DataInputStream in) throws IOException {
    byte[] magic = new byte[4];
    in.readFully(magic);
    if (!Arrays.equals(magic, MAGIC)) throw new IOException("bad magic");
    int ver = in.readUnsignedByte();
    if (ver != VERSION) throw new IOException("bad version " + ver);
    return in.readUnsignedByte();
  }

  // ---------------------------------------------------------------- 地址

  /** 目标地址统一编码为：hostLen(1) + host(utf8) + port(2)。host 可为域名、IPv4 或 IPv6 字面量。 */
  public static byte[] encodeAddr(String host, int port) {
    if (host == null) throw new IllegalArgumentException("host required");
    byte[] h = host.getBytes(StandardCharsets.UTF_8);
    if (h.length == 0 || h.length > 253) throw new IllegalArgumentException("invalid host");
    if (port < 0 || port > 65535) throw new IllegalArgumentException("invalid port");
    byte[] out = new byte[1 + h.length + 2];
    out[0] = (byte) h.length;
    System.arraycopy(h, 0, out, 1, h.length);
    out[1 + h.length] = (byte) (port >>> 8);
    out[2 + h.length] = (byte) port;
    return out;
  }

  public static final class Addr {
    public final String host;
    public final int port;
    public Addr(String host, int port) { this.host = host; this.port = port; }
  }

  public static Addr decodeAddr(byte[] b, int off, int len) throws IOException {
    if (len < 3) throw new IOException("short addr");
    int hlen = b[off] & 0xFF;
    if (hlen == 0 || hlen > 253 || 1 + hlen + 2 > len) throw new IOException("bad addr");
    String host = new String(b, off + 1, hlen, StandardCharsets.UTF_8);
    int port = ((b[off + 1 + hlen] & 0xFF) << 8) | (b[off + 2 + hlen] & 0xFF);
    return new Addr(host, port);
  }

  public static int addrLength(byte[] b, int off, int len) throws IOException {
    if (len < 3) throw new IOException("short addr");
    int hlen = b[off] & 0xFF;
    if (hlen == 0 || 1 + hlen + 2 > len) throw new IOException("bad addr");
    return 1 + hlen + 2;
  }

  // ---------------------------------------------------------------- 整数工具

  public static byte[] encodeNackLen(int len) {
    byte[] b = new byte[4];
    putInt(b, 0, len);
    return b;
  }

  public static int nackLen(byte[] payload) {
    return payload != null && payload.length >= 4 ? getInt(payload, 0) : 0;
  }

  static void putInt(byte[] b, int off, int v) {
    b[off] = (byte) (v >>> 24);
    b[off + 1] = (byte) (v >>> 16);
    b[off + 2] = (byte) (v >>> 8);
    b[off + 3] = (byte) v;
  }

  static void putLong(byte[] b, int off, long v) {
    putInt(b, off, (int) (v >>> 32));
    putInt(b, off + 4, (int) v);
  }

  public static int getInt(byte[] b, int off) {
    return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
        | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
  }

  static long getLong(byte[] b, int off) {
    return ((long) getInt(b, off) << 32) | (getInt(b, off + 4) & 0xFFFFFFFFL);
  }
}
