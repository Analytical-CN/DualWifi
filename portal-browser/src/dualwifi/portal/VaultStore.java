package dualwifi.portal;

import android.content.Context;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 门户账号保险箱：只在浏览器应用私有目录里存一份 AES-GCM 密文。
 *
 * 明文结构 {"hosts": {host: {"user": "...", "pass": "..."}}}，加密后整文件覆盖写。
 * 密钥由固定口令与本机 ANDROID_ID 派生（PBKDF2 两万轮），换设备后旧密文自然解不开，
 * 不会把账号带到别处。root 能读到文件，但没有 ANDROID_ID 也解不开内容。
 *
 * 不存门户 URL、不存 cookie、不存令牌——只保存用户自己打的这一组账号密码。
 */
final class VaultStore {
  private static final String TAG = "PortalVault";
  private static final String FILE = "portal_vault.bin";
  private static final String PASS = "currentfish-portal-vault-v2";
  private static final int IV_LEN = 12;
  private static final int TAG_BITS = 128;

  private final Context context;
  private final File file;

  /** 解密结果的缓存。`pull()` 是从页面 JS 主线程同步调过来的，而 PBKDF2 两万轮在
   *  手机上要几十毫秒——每次填表尝试都现解一遍，门户页会明显卡顿（实测 MutationObserver
   *  下每秒最多试两次，等于每秒卡两个几十毫秒）。文件没变就直接回缓存。 */
  private JSONObject cached;
  private long cachedStamp = Long.MIN_VALUE;

  VaultStore(Context context) {
    this.context = context.getApplicationContext();
    this.file = new File(this.context.getFilesDir(), FILE);
  }

  synchronized JSONObject read(String host) {
    JSONObject hosts = hosts();
    JSONObject entry = hosts == null ? null : hosts.optJSONObject(host);
    return entry == null ? null : entry;
  }

  /** 精确 host 没有记录时，只有全库恰好一条才回填——单账号场景不因域名换一个子站就失效。 */
  synchronized JSONObject readWithFallback(String host) {
    JSONObject hosts = hosts();
    if (hosts == null) return null;
    JSONObject exact = hosts.optJSONObject(host);
    if (exact != null) return exact;
    if (hosts.length() == 1) {
      Iterator<String> it = hosts.keys();
      if (it.hasNext()) return hosts.optJSONObject(it.next());
    }
    return null;
  }

  synchronized void write(String host, String user, String pass) {
    JSONObject hosts = hosts();
    if (hosts == null) hosts = new JSONObject();
    try {
      hosts.put(host, new JSONObject().put("user", user).put("pass", pass));
      JSONObject root = new JSONObject().put("hosts", hosts);
      byte[] plain = root.toString().getBytes(StandardCharsets.UTF_8);
      FileOutputStream out = new FileOutputStream(file, false);
      try { out.write(encrypt(plain)); } finally { out.close(); }
      cachedStamp = Long.MIN_VALUE;   // 刚写过，下次读取重新解（同时刷新 mtime 判据）
    } catch (Exception ignored) {
      // 存不进去就不存：宁可下次再问一次，也不能把明文落盘。
    }
  }

  synchronized List<String> hostNames() {
    List<String> names = new ArrayList<>();
    JSONObject hosts = hosts();
    if (hosts == null) return names;
    Iterator<String> it = hosts.keys();
    while (it.hasNext()) names.add(it.next());
    return names;
  }

  synchronized String userOf(String host) {
    JSONObject entry = read(host);
    return entry == null ? "" : entry.optString("user", "");
  }

  synchronized void forget(String host) {
    JSONObject hosts = hosts();
    if (hosts == null || !hosts.has(host)) return;
    hosts.remove(host);
    try {
      if (hosts.length() == 0) { file.delete(); cached = null; cachedStamp = Long.MIN_VALUE; return; }
      byte[] plain = new JSONObject().put("hosts", hosts).toString().getBytes(StandardCharsets.UTF_8);
      FileOutputStream out = new FileOutputStream(file, false);
      try { out.write(encrypt(plain)); } finally { out.close(); }
      cachedStamp = Long.MIN_VALUE;
    } catch (Exception ignored) { }
  }

  synchronized void clear() {
    file.delete();
    cached = null;
    cachedStamp = Long.MIN_VALUE;
  }

  private JSONObject hosts() {
    if (!file.isFile() || file.length() == 0) { cached = null; cachedStamp = Long.MIN_VALUE; return null; }
    // mtime 精度只到秒：同一秒内连写两次靠 size 也未必分得清，所以写入方会主动把
    // cachedStamp 置成 MIN_VALUE 强制失效，这里的 mtime 判据只兜"外部改过文件"。
    long stamp = file.lastModified() * 1000L + file.length();
    if (stamp == cachedStamp) return cached;
    try {
      // 必须读满：InputStream.read(byte[]) 不保证一次读完，旧实现按"读到的长度"截断，
      // 短读时密文被砍掉尾巴 → GCM 校验失败 → 整个保险箱静默变空。
      byte[] all = java.nio.file.Files.readAllBytes(file.toPath());
      cached = new JSONObject(new String(decrypt(all), StandardCharsets.UTF_8)).optJSONObject("hosts");
      cachedStamp = stamp;
      return cached;
    } catch (Exception e) {
      // 解不开只有两种可能：换过签名（ANDROID_ID 变了）或文件损坏。两者都救不回来，
      // 但必须留下痕迹——否则用户只会看到"账号怎么又没了"，查无可查。
      android.util.Log.w(TAG, "vault unreadable: " + e.getClass().getSimpleName());
      cached = null;
      cachedStamp = Long.MIN_VALUE;
      return null;
    }
  }

  private byte[] key() throws Exception {
    String id;
    try { id = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID); }
    catch (Throwable t) { id = ""; }
    PBEKeySpec spec = new PBEKeySpec((PASS + "|" + id).toCharArray(),
        PASS.getBytes(StandardCharsets.UTF_8), 20000, 128);
    return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).getEncoded();
  }

  private byte[] encrypt(byte[] plain) throws Exception {
    byte[] iv = new byte[IV_LEN];
    new SecureRandom().nextBytes(iv);
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, iv));
    byte[] ct = c.doFinal(plain);
    byte[] out = new byte[iv.length + ct.length];
    System.arraycopy(iv, 0, out, 0, iv.length);
    System.arraycopy(ct, 0, out, iv.length, ct.length);
    return out;
  }

  private byte[] decrypt(byte[] all) throws Exception {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"),
        new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(all, 0, IV_LEN)));
    return c.doFinal(Arrays.copyOfRange(all, IV_LEN, all.length));
  }
}
