package dualwifi.portal;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.http.SslError;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 门户登录页。
 *
 * 用系统 WebView（设备自带的 Chromium）渲染，不打包任何引擎——同一个页面，
 * 自带引擎要 195 MB，借系统引擎只要 100 多 KB。
 *
 * 引擎换了，网络归属的做法没变：整个进程 bindProcessToNetwork 钉在这条 Wi-Fi 上，
 * 页面里每一个请求都从这条链路出去，不会串回主 Wi-Fi。WebView 的请求由宿主进程的
 * 网络栈发起（渲染进程没有建 socket 的权限），所以进程级绑定对它同样有效。
 */
public final class PortalActivity extends Activity {
  public static final String ACTION_OPEN = "dualwifi.portal.OPEN";
  public static final String EXTRA_NETWORK_HANDLE = "networkHandle";
  public static final String EXTRA_PROBE_URL = "probeUrl";

  private static final String TAG = "PortalBrowser";

  private ConnectivityManager connectivity;
  private Network network;
  private ConnectivityManager.NetworkCallback callback;
  private VaultStore vault;
  private WebView webView;
  private WebViewClient client;
  /** 用户点过"继续"的域名。一个门户页往往有多个子资源各自报证书错，
   *  记下来避免连环弹窗；只在本次打开期间有效，页面关掉即失效。 */
  private final java.util.Set<String> sslTrustedHosts = new java.util.HashSet<>();
  /** 当前页面的 host，只在主线程（setOrigin）写。
   *  保险箱的 JS 接口跑在 JavaBridge 线程，那里禁止调 WebView 的任何方法
   *  （实测 getUrl 会抛 "must be called on the same thread"），所以只能读这个缓存。 */
  private volatile String pageHost = "";
  private ExecutorService probeExecutor;
  private boolean closed;
  private String vaultJs;

  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    vault = new VaultStore(this);
    openRequest(getIntent());
  }

  @Override protected void onNewIntent(android.content.Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    long requested = intent.getLongExtra(EXTRA_NETWORK_HANDLE, -1L);
    if (network != null && requested == network.getNetworkHandle()) return;
    shutdown();
    showError("已有其他网络的门户页面，请先关闭此窗口再打开。");
    finish();
  }

  private void openRequest(android.content.Intent intent) {
    if (!ACTION_OPEN.equals(intent.getAction())) { finish(); return; }
    long handle = intent.getLongExtra(EXTRA_NETWORK_HANDLE, -1L);
    String probeUrl = intent.getStringExtra(EXTRA_PROBE_URL);
    if (handle <= 0 || !validHttpProbe(probeUrl)) { showError("门户检测请求无效"); return; }

    connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
    network = Network.fromNetworkHandle(handle);
    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
      showError("请求的 Wi-Fi 网络不可用"); return;
    }
    // 必须在创建 WebView 之前绑定：绑定只管之后新建的 socket，WebView 的网络栈一旦
    // 起来（连接池、DNS 缓存都归主网），再绑也不改它已建好的会话。
    if (!connectivity.bindProcessToNetwork(network)) { showError("无法绑定到请求的 Wi-Fi 网络"); return; }

    callback = new ConnectivityManager.NetworkCallback() {
      @Override public void onLost(Network lost) {
        if (network.equals(lost)) runOnUiThread(() -> shutdownForLostNetwork());
      }
    };
    try {
      NetworkRequest request = new NetworkRequest.Builder()
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
      connectivity.registerNetworkCallback(request, callback);
    } catch (RuntimeException e) {
      shutdown(); showError("无法监视请求的 Wi-Fi 网络"); return;
    }

    probeExecutor = Executors.newSingleThreadExecutor();
    showError("正在检测门户重定向…");
    probeExecutor.execute(() -> {
      String destination = probePortal(probeUrl);
      runOnUiThread(() -> {
        if (closed || isFinishing()) return;
        if (destination == null) { showNoPortal(probeUrl); return; }
        startBrowser(destination);
      });
    });
  }

  private static boolean validHttpProbe(String url) {
    if (url == null || url.length() > 2048) return false;
    try {
      URI uri = new URI(url);
      return "http".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
          && uri.getUserInfo() == null && uri.getFragment() == null;
    } catch (Exception e) { return false; }
  }

  /** 系统探针多为 generate_204 型地址，网关对它一律放行，问不出门户。
   *  真被拦住的是"用户真的要去的站点"，用它补一次。 */
  private static final String FALLBACK_PROBE = "http://www.baidu.com/";

  /** 找门户页地址。跟随最多 4 次跳转，http/https 都接受。
   *
   *  「这个地址打得开」和「这个地址是登录页」是两件事，混为一谈的后果很具体：
   *  校园网关给白名单站点直接放行，第二次打开时百度正常回 200，旧逻辑把起点自己
   *  当成登录页返回，用户就看到一个百度页面。
   *
   *  所以只认两条硬证据：
   *    ① 跨站跳转——我要去 A，网关把我带到了 B，B 就是登录页；
   *    ② 原地 200，但向同一站点要 favicon 时回的是 HTML——网关在替换响应。
   *  两条都不成立就是没有门户，返回 null。204 表示明确无需认证，同样返回 null。
   *
   *  证书好坏不在这一步判：那归 WebView 的 SSL 回调，用户会看到"继续/取消"。 */
  private String probePortal(String probeUrl) {
    String found = followRedirects(probeUrl);
    if (found != null) return found;
    if (sameSite(probeUrl, FALLBACK_PROBE)) return null;
    return followRedirects(FALLBACK_PROBE);
  }

  private String followRedirects(String start) {
    String current = start;
    boolean escaped = false;
    for (int hop = 0; hop < 4; hop++) {
      HttpURLConnection connection = null;
      try {
        connection = (HttpURLConnection) network.openConnection(new URL(current));
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Connection", "close");
        int code = connection.getResponseCode();
        String location = connection.getHeaderField("Location");
        android.util.Log.i(TAG, "probe hop" + hop + " " + current + " -> " + code
            + " " + (location == null ? "" : location));
        if (code == 204) return null;
        if (code >= 300 && code <= 399) {
          if (location == null) return null;
          String next = new URI(current).resolve(location).toASCIIString();
          if (!validWebUrl(next)) return null;
          if (!sameSite(next, start)) escaped = true;
          current = next;
          continue;
        }
        if (code == 200) {
          if (escaped) return validWebUrl(current) ? current : null;
          return looksIntercepted(current) ? current : null;
        }
        return null;
      } catch (Exception e) {
        android.util.Log.w(TAG, "probe failed: " + e.getClass().getSimpleName());
        return null;
      } finally { if (connection != null) connection.disconnect(); }
    }
    return null;
  }

  /** 原地 200 的证伪。正常站点要 favicon 会给图片（ICO 以 00 00 01 00 开头、
   *  PNG 以 89 50 4E 47 开头），被网关替换成登录页时回的是 HTML，正文以 '<' 开头。
   *  只看正文开头，不看 Content-Type——网关常原样保留原请求的响应头。 */
  private boolean looksIntercepted(String page) {
    HttpURLConnection connection = null;
    try {
      URI base = new URI(page);
      URL icon = new URL(base.getScheme() + "://" + base.getRawAuthority() + "/favicon.ico");
      connection = (HttpURLConnection) network.openConnection(icon);
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(5000);
      connection.setReadTimeout(5000);
      connection.setRequestProperty("Connection", "close");
      if (connection.getResponseCode() != 200) return false;
      try (InputStream in = connection.getInputStream()) {
        byte[] head = new byte[512];
        int n = in.read(head);
        if (n <= 0) return false;
        String text = new String(head, 0, n, StandardCharsets.UTF_8).trim();
        return text.startsWith("<");
      }
    } catch (Exception e) {
      android.util.Log.w(TAG, "favicon probe failed: " + e.getClass().getSimpleName());
      return false;
    } finally { if (connection != null) connection.disconnect(); }
  }

  /** 同一个站点的粗略判定：只比可注册域的末两段，IP 整串比。
   *  只用来回答"跳转有没有把我带走"，判松一点没有代价——
   *  真被带走还有 favicon 证伪兜底。 */
  private static boolean sameSite(String a, String b) {
    String ha = bareHost(a), hb = bareHost(b);
    if (ha.isEmpty() || hb.isEmpty()) return false;
    return siteOf(ha).equals(siteOf(hb));
  }

  private static String siteOf(String host) {
    if (host.matches("[0-9.]+") || host.contains(":")) return host;
    String[] parts = host.split("\\.");
    return parts.length <= 2 ? host : parts[parts.length - 2] + "." + parts[parts.length - 1];
  }

  private static boolean validWebUrl(String url) {
    if (url == null || url.length() > 8192) return false;
    try {
      URI uri = new URI(url);
      return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
          && uri.getHost() != null && uri.getUserInfo() == null;
    } catch (Exception e) { return false; }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private void startBrowser(String url) {
    try {
      cookieManager().setAcceptCookie(true);

      webView = new WebView(this);
      WebSettings s = webView.getSettings();
      s.setJavaScriptEnabled(true);          // 门户页几乎都是 JS 渲染的登录框
      s.setDomStorageEnabled(true);
      s.setDatabaseEnabled(false);
      s.setSaveFormData(false);              // 表单记忆归保险箱，不用系统的
      s.setAllowFileAccess(false);           // 页面不该读本机文件
      s.setAllowContentAccess(false);
      s.setAllowFileAccessFromFileURLs(false);
      s.setAllowUniversalAccessFromFileURLs(false);
      s.setJavaScriptCanOpenWindowsAutomatically(false);
      s.setSupportMultipleWindows(false);
      s.setMediaPlaybackRequiresUserGesture(true);
      s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
      s.setCacheMode(WebSettings.LOAD_DEFAULT);
      // 只给这条链路用，别走磁盘缓存里主网留下的副本
      s.setBlockNetworkImage(false);

      cookieManager().setAcceptThirdPartyCookies(webView, true);

      client = new WebViewClient() {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
          String target = request.getUrl().toString();
          // 只走 http/https；intent://、market:// 这些交给系统等于跳出绑定网络
          return !validWebUrl(target);
        }
        /** 校园网门户几乎都是内网自签证书，系统 CaptivePortalLogin 也允许用户忽略。
         *  这里不静默放行（中间人风险要让人看见），但必须给出口：
         *  没有这段时 WebView 直接以证书错误中断，用户连继续的按钮都点不到，
         *  这才是"门户进不去"最直接的原因。 */
        @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
          String host = "";
          try { host = new URI(error.getUrl()).getHost(); } catch (Exception ignore) {}
          if (host != null && sslTrustedHosts.contains(host)) { handler.proceed(); return; }
          final String shown = host == null ? "" : host;
          new AlertDialog.Builder(PortalActivity.this)
              .setTitle("证书不受信任")
              .setMessage("这个登录页的证书有问题" + (shown.isEmpty() ? "" : "（" + shown + "）")
                  + "，校内门户常见这种情况。\n\n继续访问会把登录表单提交给这个站点，"
                  + "确认它是学校的登录页再继续。")
              .setPositiveButton("仍然继续", (d, w) -> { if (!shown.isEmpty()) sslTrustedHosts.add(shown); handler.proceed(); })
              .setNegativeButton("取消", (d, w) -> handler.cancel())
              .setCancelable(false)
              .show();
        }
        @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
          setOrigin(url);
        }
        @Override public void onPageFinished(WebView view, String url) {
          setOrigin(url);
          injectVault(view);
          // 排障用：把页面 URL 和开头正文打进 logcat。只在同一 tag 下打印、截断 300 字，
          // 不写文件、不发通知——判断"请求到底从哪条链路出去"时，这是唯一能落到纸面的证据。
          view.evaluateJavascript(
              "(function(){var b=document.body;return location.href+' | '+(b?b.innerText.slice(0,300):'');})()",
              value -> android.util.Log.i(TAG, "loaded " + value));
        }
      };
      webView.setWebViewClient(client);
      webView.setWebChromeClient(new WebChromeClient());
      webView.addJavascriptInterface(new VaultBridge(), "CFPortalVault");

      FrameLayout root = new FrameLayout(this);
      root.setBackgroundColor(Color.WHITE);
      LinearLayout layout = new LinearLayout(this);
      layout.setOrientation(LinearLayout.VERTICAL);

      LinearLayout bar = new LinearLayout(this);
      bar.setOrientation(LinearLayout.HORIZONTAL);
      bar.setBackgroundColor(0xFFF2F4F6);
      TextView origin = new TextView(this);
      origin.setTextColor(Color.DKGRAY);
      origin.setTextSize(14); origin.setSingleLine(true); origin.setPadding(16, 10, 16, 10);
      TextView account = new TextView(this);
      account.setText("账号"); account.setTextSize(14); account.setTextColor(0xFF1A73E8);
      account.setPadding(20, 10, 20, 10);
      account.setOnClickListener(v -> showVault());
      bar.addView(origin, new LinearLayout.LayoutParams(0, -2, 1));
      bar.addView(account, new LinearLayout.LayoutParams(-2, -2));

      layout.addView(bar, new LinearLayout.LayoutParams(-1, -2));
      layout.addView(webView, new LinearLayout.LayoutParams(-1, 0, 1));
      webView.setTag(origin);
      root.addView(layout, new FrameLayout.LayoutParams(-1, -1));
      setContentView(root);

      webView.loadUrl(url);
    } catch (Throwable t) {
      android.util.Log.e(TAG, "webview start failed", t);
      shutdown(); showError("无法启动门户浏览器");
    }
  }

  private CookieManager cookieManager() {
    return CookieManager.getInstance();
  }

  private void setOrigin(String url) {
    if (!validWebUrl(url)) return;
    pageHost = bareHost(url);
    if (webView == null) return;
    Object tag = webView.getTag();
    if (tag instanceof TextView) {
      ((TextView) tag).setText(hostOf(url));
    }
  }

  /** 每个页面加载完注入一次；脚本自带去重守卫，重复注入无副作用。 */
  private void injectVault(WebView view) {
    try {
      if (vaultJs == null) vaultJs = readAsset("vault.js");
      if (vaultJs.isEmpty()) return;
      view.evaluateJavascript(vaultJs, null);
    } catch (Throwable t) {
      android.util.Log.w(TAG, "vault inject failed: " + t);
    }
  }

  private String readAsset(String name) {
    try (InputStream in = getAssets().open(name)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      return out.toString(StandardCharsets.UTF_8.name());
    } catch (Exception e) {
      return "";
    }
  }

  private static String hostOf(String url) {
    if (url == null) return "";
    try {
      URI uri = new URI(url);
      String host = uri.getHost();
      if (host == null) return "";
      return uri.getPort() == -1 ? host : host + ":" + uri.getPort();
    } catch (Exception e) { return ""; }
  }

  private static String bareHost(String url) {
    if (url == null) return "";
    try {
      String host = new URI(url).getHost();
      return host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
    } catch (Exception e) { return ""; }
  }

  /**
   * 页面脚本的唯一入口：读账号、存账号。host 一律由 Java 侧从当前页面地址取，
   * 不采信页面传上来的值——页面说自己是哪个域名不算数。
   */
  private final class VaultBridge {
    @JavascriptInterface
    public String pull() {
      try {
        synchronized (vault) {
          String host = currentHost();
          if (host.isEmpty()) return "";
          JSONObject entry = vault.readWithFallback(host);
          if (entry == null) return "";
          JSONObject out = new JSONObject();
          out.put("user", entry.optString("user", ""));
          out.put("pass", entry.optString("pass", ""));
          return out.toString();
        }
      } catch (Throwable t) {
        android.util.Log.w(TAG, "vault pull failed", t);
        return "";
      }
    }

    @JavascriptInterface
    public void save(String user, String pass) {
      try {
        if (pass == null || pass.length() < 4 || pass.length() > 128) return;
        String host = currentHost();
        if (host.isEmpty()) return;
        boolean first;
        synchronized (vault) {
          first = vault.read(host) == null;
          vault.write(host, user == null ? "" : user, pass);
        }
        if (first) runOnUiThread(() -> Toast.makeText(PortalActivity.this,
            "已记住这个门户的账号，下次自动填入", Toast.LENGTH_SHORT).show());
      } catch (Throwable t) {
        android.util.Log.w(TAG, "vault save failed", t);
      }
    }

    @JavascriptInterface
    public void filled() {
      runOnUiThread(() -> Toast.makeText(PortalActivity.this,
          "已填入上次的账号，确认后点登录", Toast.LENGTH_SHORT).show());
    }

    private String currentHost() {
      return pageHost;
    }
  }

  /** 已记住的账号：只显示域名与用户名，密码不显示；点一条即忘记该站点。 */
  private void showVault() {
    List<String> hosts = vault.hostNames();
    if (hosts.isEmpty()) {
      Toast.makeText(this, "还没有记住的账号：在登录页输入一次密码后会自动保存", Toast.LENGTH_LONG).show();
      return;
    }
    String[] labels = new String[hosts.size() + 1];
    for (int i = 0; i < hosts.size(); i++) {
      String user = vault.userOf(hosts.get(i));
      labels[i] = hosts.get(i) + (user.isEmpty() ? "" : "  ·  " + user);
    }
    labels[hosts.size()] = "全部忘记";
    new AlertDialog.Builder(this)
        .setTitle("门户账号")
        .setItems(labels, (dialog, which) -> {
          if (which == hosts.size()) {
            new AlertDialog.Builder(this).setMessage("清除所有已保存的门户账号？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", (d, w) -> { vault.clear(); Toast.makeText(this, "已清除", Toast.LENGTH_SHORT).show(); })
                .show();
          } else {
            String host = hosts.get(which);
            new AlertDialog.Builder(this).setMessage("忘记 " + host + " 的账号？")
                .setNegativeButton("取消", null)
                .setPositiveButton("忘记", (d, w) -> { vault.forget(host); Toast.makeText(this, "已忘记", Toast.LENGTH_SHORT).show(); })
                .show();
          }
        })
        .setNegativeButton("关闭", null)
        .show();
  }

  private void shutdownForLostNetwork() {
    if (closed) return;
    closed = true;
    shutdown();
    showError("请求的 Wi-Fi 网络已断开");
  }

  private void shutdown() {
    if (probeExecutor != null) { probeExecutor.shutdownNow(); probeExecutor = null; }
    if (callback != null && connectivity != null) {
      try { connectivity.unregisterNetworkCallback(callback); } catch (RuntimeException ignored) { }
      callback = null;
    }
    if (webView != null) {
      try {
        webView.stopLoading();
        webView.removeJavascriptInterface("CFPortalVault");
        webView.setWebViewClient(null);
        webView.loadUrl("about:blank");
        webView.destroy();
      } catch (Throwable ignored) { }
      webView = null;
    }
  }

  /** 没抓到登录页不是错误。网关给白名单站点放行时，这条链路本来就能上网——
   *  这时说"没有登录页"是对的，但用户会以为坏了。给一个手动出口：
   *  点进去自己看看到底通没通，通不通都由用户判断。 */
  private void showNoPortal(final String probeUrl) {
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setGravity(Gravity.CENTER);
    box.setPadding(48, 48, 48, 48);
    TextView text = new TextView(this);
    text.setText("没有抓到登录页。\n\n"
        + "这条链路可能已经能上网，也可能只放行了部分站点。"
        + "能打开网页就不用管；打不开可以点下面的按钮进去看看。");
    text.setTextSize(17);
    text.setGravity(Gravity.CENTER);
    android.widget.Button open = new android.widget.Button(this);
    open.setText("仍然打开这个地址");
    open.setAllCaps(false);
    open.setOnClickListener(v -> startBrowser(probeUrl));
    box.addView(text);
    box.addView(open, new LinearLayout.LayoutParams(-2, -2));
    setContentView(box);
  }

  private void showError(String message) {
    TextView text = new TextView(this);
    text.setText(message); text.setTextSize(18); text.setPadding(32, 32, 32, 32);
    text.setGravity(Gravity.CENTER); setContentView(text);
  }

  @Override public void onBackPressed() {
    if (webView != null && webView.canGoBack()) { webView.goBack(); return; }
    finish();
  }

  @Override protected void onDestroy() {
    shutdown();
    // 不解绑进程网络：Activity 结束后 socket 可能还在飞，解绑会把它们甩回主 Wi-Fi。
    // 这个 APK 只干这一件事，进程跟着入口一起结束即可。
    super.onDestroy();
  }
}
