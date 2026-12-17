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
import android.widget.Button;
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
  /** 系统 ConnectivityService.startCaptivePortalAppInternal 发的隐式 intent。
   *  选定处理者后，它带的是这几个 extra，不是我们自己的 networkHandle/probeUrl。 */
  public static final String ACTION_SYSTEM_CAPTIVE_PORTAL = "android.net.conn.CAPTIVE_PORTAL";
  private static final String EXTRA_SYSTEM_NETWORK = "android.net.extra.NETWORK";
  private static final String EXTRA_SYSTEM_URL = "android.net.extra.CAPTIVE_PORTAL_URL";
  /** 系统 intent 偶尔没带 URL 时的兜底起点；与守护侧 openPortalBrowser 的兜底一致。 */
  private static final String FALLBACK_PROBE_URL = "http://www.baidu.com/";

  private static final String TAG = "PortalBrowser";
  /** 文件日志专用的单线程。用静态是为了让 Activity 重建后仍能在同一个线程上追加，
   *  不至于每重建一次就多一个线程池。 */
  private static final java.util.concurrent.ExecutorService LOGGER =
      java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "portal-log");
        t.setDaemon(true);
        return t;
      });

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
  /** 「已填入上次账号」只提示一次。页面校验失败后脚本会在 5 秒后重填，
   *  同一个窗口里连弹几次 Toast 只会让人以为出错了。 */
  private boolean filledToastShown;
  /** 当前页面的地址，用于「窗口被系统重建」时回到原处。
   *
   *  manifest 里的 configChanges 已经写全，正常不会再重建；但 ROM 仍可能因为
   *  别的原因（内存紧张、显示模式切换）重建这个 Activity。重建后如果从
   *  openRequest 重新探测，用户看到的是门户首页、表单被清空——"点一下闪一下"
   *  里最伤人的那部分。有了这个地址，重建至少回到刚才那一页。 */
  private String lastUrl;
  /** 本次请求的原始网络句柄。**不能拿 network.getNetworkHandle() 来比**：
   *  bypassPrivateDns() 可能返回 privateDnsBypassingCopy，那是另一个 Network 对象、
   *  句柄不同。用它比较会让每次 onNewIntent 都误判"是别的网络"并直接关窗。 */
  private long requestedHandle = -1L;
  private static final String STATE_URL = "portal.lastUrl";

  /** 本次打开时用的探针地址。页面每导航一次就在绑定的链路上重打一次，
   *  对应系统 CaptivePortalLogin 里的 CaptivePortal.reevaluateNetwork()。
   *  我们拿不到那个系统对象，只能自己复检。 */
  private String probeUrl;
  /** followRedirects 是否看到了明确的 204 —— 也就是"这个地址被完整返回、没有正文"。
   *
   *  204 是**强证据**：网关无法伪造它（伪造就等于真放行）。
   *  这与 v1.20 的错误判据不同：那次是把任意 HTTP 200 都当成"已放行"，
   *  而校园网关对任何地址都可能回 200。这里只认 204。 */
  private volatile boolean probeSaysOpen;
  /** 连续两次 204 才认，抵掉网关的临时放行。 */
  private int clearProbes;
  /** 系统是否已经把这条链路判成可用（NET_CAPABILITY_VALIDATED）。
   *  这是关窗的唯一硬判据，与系统登录窗一致；网页显示什么不参与判断。 */
  private volatile boolean validated;
  /** 注册回调那一刻，这条链路是否**本来就已经** VALIDATED。
   *
   *  `registerNetworkCallback` 一注册就会立刻回调一次当前状态。如果那一瞬间就是
   *  true，说明网络早就通了（守护判断滞后），不是"用户刚登录成功"——
   *  拿它当成功信号会把窗口刚打开就关掉。只有它从 false 翻成 true 才算数。 */
  private boolean baselineValidated;
  private boolean closing;
  /** 验证通过后留一点时间让网关自己的成功页渲染出来，再收窗。
   *  系统登录窗是立刻关的；这里多留 2 秒，让用户看得见"登录成功"那一页。 */
  private static final long VALIDATED_HOLD_MS = 2000L;

  private static final int PROBE_CLEAR = 0;    // 已放行
  private static final int PROBE_CAPTIVE = 1;  // 仍被门户拦截
  private static final int PROBE_UNKNOWN = 2;  // 超时/异常，不作判断

  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    vault = new VaultStore(this);
    if (state != null) {
      String saved = state.getString(STATE_URL);
      if (saved != null && validWebUrl(saved)) lastUrl = saved;
    }
    openRequest(getIntent());
  }

  /** 重建前把当前页面存下来，onCreate 里还原。View 层级（WebView 的
   *  back-forward list、表单内容）系统不会帮我们恢复，能救回来的只有地址。 */
  @Override protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (lastUrl != null && validWebUrl(lastUrl)) out.putString(STATE_URL, lastUrl);
  }

  @Override protected void onNewIntent(android.content.Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    long requested = handleOf(intent);
    // 比的是"当初请求的句柄"，不是 network.getNetworkHandle()：
    // 绕 Private DNS 时返回的是 copy，句柄不同，拿它比会误判成另一个网络。
    if (requestedHandle > 0 && requested == requestedHandle) return;
    shutdown();
    showError("已有其他网络的门户页面，请先关闭此窗口再打开。");
    finish();
  }

  /** 两种入口（模块守护显式启动 / 系统门户 intent 解析到我们）的网络句柄。 */
  private static long handleOf(android.content.Intent intent) {
    if (ACTION_SYSTEM_CAPTIVE_PORTAL.equals(intent.getAction())) {
      try {
        Network n = (Network) intent.getParcelableExtra(EXTRA_SYSTEM_NETWORK);
        return n == null ? -1L : n.getNetworkHandle();
      } catch (RuntimeException e) { return -1L; }
    }
    return intent.getLongExtra(EXTRA_NETWORK_HANDLE, -1L);
  }

  /** 两种入口的探测起点。系统给的 CAPTIVE_PORTAL_URL 是它自己探到的跳转地址。 */
  private static String probeUrlOf(android.content.Intent intent) {
    if (ACTION_SYSTEM_CAPTIVE_PORTAL.equals(intent.getAction())) {
      String url = null;
      try { url = intent.getStringExtra(EXTRA_SYSTEM_URL); } catch (RuntimeException ignored) { }
      if (url != null) url = url.trim();
      // 系统给的地址不合法时退回通用起点；不要因为一个异常字段就拒绝打开登录页。
      return validHttpProbe(url) ? url : FALLBACK_PROBE_URL;
    }
    return intent.getStringExtra(EXTRA_PROBE_URL);
  }

  private void openRequest(android.content.Intent intent) {
    boolean fromSystem = ACTION_SYSTEM_CAPTIVE_PORTAL.equals(intent.getAction());
    if (!ACTION_OPEN.equals(intent.getAction()) && !fromSystem) { finish(); return; }
    long handle = handleOf(intent);
    String probeUrl = probeUrlOf(intent);
    if (fromSystem) {
      fileLog("system captive portal intent url=" + probeUrl + " handle=" + handle);
    }
    if (handle <= 0 || !validHttpProbe(probeUrl)) { showError("门户检测请求无效"); return; }
    this.probeUrl = probeUrl;
    this.requestedHandle = handle;

    connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
    // 门户网络几乎都劫持 DNS。系统 CaptivePortalLogin 用的是
    // network.getPrivateDnsBypassingCopy()，否则用户开了 Private DNS（DoT）时，
    // 登录后的跳转会被解析到错误的地址。这个方法是 @hide，取不到就退回原网络。
    network = bypassPrivateDns(Network.fromNetworkHandle(handle));
    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
      showError("请求的 Wi-Fi 网络不可用"); return;
    }
    // 必须在创建 WebView 之前绑定：绑定只管之后新建的 socket，WebView 的网络栈一旦
    // 起来（连接池、DNS 缓存都归主网），再绑也不改它已建好的会话。
    if (!connectivity.bindProcessToNetwork(network)) { showError("无法绑定到请求的 Wi-Fi 网络"); return; }
    // 进门时的基线。回调一注册就会回放一次当前能力，必须把"本来就这样"和
    // "刚刚变成这样"分开，否则窗口会在打开的一瞬间被自己关掉。
    baselineValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);

    callback = new ConnectivityManager.NetworkCallback() {
      @Override public void onLost(Network lost) {
        if (network.equals(lost)) runOnUiThread(() -> shutdownForLostNetwork());
      }
      /** 系统 CaptivePortalLogin 就是靠这一个能力位决定收窗的：
       *  `nc.hasCapability(NET_CAPABILITY_VALIDATED)` 为真 → done()。
       *  它不看 URL、不看页面文字，我们同样不猜。 */
      @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities nc) {
        if (!network.equals(n)) return;
        final boolean now = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (!now) {
          // 掉回"未验证"就清基线：之后再变 true 是真的刚通，不是回放。
          baselineValidated = false;
          return;
        }
        if (baselineValidated) return;
        runOnUiThread(PortalActivity.this::onValidated);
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
    // 窗口是被重建出来的（不是用户新打开的）：直接回到刚才那一页，不重新探测。
    // 重新探测的代价很具体——用户正在提交的登录表单被清空、页面跳回门户首页，
    // 而这一切只需要系统改一次配置。只在"确实存了地址"时走这条。
    final String resume = lastUrl;
    lastUrl = null;
    if (resume != null) {
      fileLog("resume after relaunch url=" + resume);
      startBrowser(resume, "窗口被系统重建，已回到刚才的页面。");
      return;
    }
    // 窗口打开之前系统就已经验证通过：这条链路上没有可登录的东西。
    // 这里绝不能继续往下走探测流程 —— 探针会立刻回 204，两次确认后 800ms 收窗，
    // 用户看到的就是"点了登录，窗口闪一下，什么都没有"。
    if (baselineValidated) {
      fileLog("validated at launch → status page, skip probe");
      showAlreadyOpen(probeUrl);
      return;
    }
    showError("正在检测门户重定向…");
    probeExecutor.execute(() -> {
      String destination = probePortal(probeUrl);
      runOnUiThread(() -> {
        if (closed || isFinishing()) return;
        // 探测期间系统已经把这条链路判成可用（例如上一次登录刚生效），
        // 就没有必要再开浏览器。
        if (validated) { finishSoon(0L, "validated during probe"); return; }
        if (destination == null) {
          if (probeSaysOpen) {
            // 探针明确回 204：这条链路已经放行。**绝不能把探针地址塞进 WebView**——
            // generate_204 没有正文，页面只有一片白，用户看到的就是"闪一下"。
            fileLog("probe 204 at start, link already open");
            clearProbes = 1;
            scheduleConfirmProbe();
            return;
          }
          showNoPortal(probeUrl);
          return;
        }
        startBrowser(destination);
      });
    });
  }

  private static boolean validHttpProbe(String url) {
    if (url == null || url.length() > 2048) return false;
    try {
      URI uri = new URI(url);
      String scheme = uri.getScheme();
      if (scheme == null) return false;
      scheme = scheme.toLowerCase(java.util.Locale.ROOT);
      // https 也必须收：部分 ROM 把 captive_portal_http_url 配成 https，
      // 旧实现只认 http，于是守护递过来的探针被判"请求无效"，用户点一下只看到一句话。
      return ("http".equals(scheme) || "https".equals(scheme))
          && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null;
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
        fileLog("probe hop" + hop + " " + current + " -> " + code
            + " " + (location == null ? "" : location));
        if (code == 204) { probeSaysOpen = true; return null; }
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
          if (looksIntercepted(current)) return current;
          // 204 探针地址正常只回 204 + 空体。回 200 且正文是 HTML，只能是网关把响应
          // 换成了登录页——这比 favicon 更直接：不少网关的 /favicon.ico 直接 404，
          // 靠 favicon 证伪会漏判，用户看到的就是"没抓到登录页"。
          if (isNoContentProbe(current) && bodyLooksHtml(connection)) return current;
          return null;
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

  /** generate_204 / hotspot-detect 型地址：正常响应是 204 空体，回 HTML 就是被替换过。 */
  private static boolean isNoContentProbe(String url) {
    if (url == null) return false;
    String u = url.toLowerCase(java.util.Locale.ROOT);
    return u.contains("generate_204") || u.contains("gen_204")
        || u.contains("hotspot-detect") || u.contains("connecttest.txt")
        || u.contains("ncsi.txt");
  }

  /** 正文开头是不是 HTML。只看开头，且不看 Content-Type——网关常原样保留原响应头。 */
  private static boolean bodyLooksHtml(HttpURLConnection connection) {
    try (InputStream in = connection.getInputStream()) {
      byte[] head = new byte[512];
      int n = in.read(head);
      if (n <= 0) return false;
      String text = new String(head, 0, n, StandardCharsets.UTF_8).trim();
      String lower = text.toLowerCase(java.util.Locale.ROOT);
      return text.startsWith("<") || lower.contains("<html") || lower.contains("<meta");
    } catch (Exception e) {
      return false;
    }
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
    startBrowser(url, "");
  }

  @SuppressLint("SetJavaScriptEnabled")
  private void startBrowser(String url, String hint) {
    try {
      cookieManager().setAcceptCookie(true);

      webView = new WebView(this);
      // 门户页基本不设缓存头，登录成功后再打开很容易拿到缓存里的旧登录页，
      // 表现出来就是"登录完了还是门户界面"。系统 CaptivePortalLogin 每次打开
      // 都先 clearCache(true)，这里照做。
      webView.clearCache(true);
      WebSettings s = webView.getSettings();
      s.setJavaScriptEnabled(true);          // 门户页几乎都是 JS 渲染的登录框
      s.setDomStorageEnabled(true);
      s.setDatabaseEnabled(false);
      s.setSaveFormData(false);              // 表单记忆归保险箱，不用系统的
      s.setAllowFileAccess(false);           // 页面不该读本机文件
      s.setAllowContentAccess(false);
      s.setAllowFileAccessFromFileURLs(false);
      s.setAllowUniversalAccessFromFileURLs(false);
      // 校园门户的登录按钮常常是 `target="_blank"` 或 `window.open(...)`。
      // 关掉多窗口时这类提交不会报错、也不会导航——点下去页面一闪，然后什么都不发生，
      // 用户只能得出"登录按钮没用"的结论。这里放开，并用 onCreateWindow 把新窗口
      // 折叠进同一个 WebView（不开真窗口），页面行为与浏览器一致。
      s.setJavaScriptCanOpenWindowsAutomatically(true);
      s.setSupportMultipleWindows(true);
      s.setMediaPlaybackRequiresUserGesture(true);
      s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
      s.setCacheMode(WebSettings.LOAD_DEFAULT);
      // 只给这条链路用，别走磁盘缓存里主网留下的副本
      s.setBlockNetworkImage(false);

      cookieManager().setAcceptThirdPartyCookies(webView, true);

      client = new WebViewClient() {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
          String target = request.getUrl().toString();
          // 只记主框架导航：这是"提交后到底有没有跳"的唯一现场证据。
          // 子资源太多，全记会把日志冲掉。
          if (request.isForMainFrame()) fileLog("nav " + target);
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
          // 证书错误会**中断那次导航**。如果它发生在提交登录之后，表现就是
          // "点登录闪一下、页面没跳"——必须记下来，否则永远看不到。
          fileLog("ssl error host=" + host + " trusted=" + sslTrustedHosts.contains(host));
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
        /** 加载失败必须有话说。旧实现只在 logcat 里留一行，用户看到的是纯白页面，
         *  只能得出"门户打不开"的结论。这里把失败写在地址栏上，点一下重试。 */
        @Override public void onReceivedError(WebView view, WebResourceRequest request,
            android.webkit.WebResourceError error) {
          if (request == null || !request.isForMainFrame()) return;
          final String desc = error == null ? "" : String.valueOf(error.getDescription());
          fileLog("load failed " + request.getUrl() + " " + desc);
          runOnUiThread(() -> {
            Object tag = webView == null ? null : webView.getTag();
            if (tag instanceof TextView) {
              ((TextView) tag).setText("加载失败，点这里重试");
            }
          });
        }
        @Override public void onPageFinished(WebView view, String url) {
          setOrigin(url);
          // 记住当前地址，供「被系统重建」时还原。只认 http/https，
          // about:blank 这种（shutdown 时会 load）不记，否则重建后打开一个空页。
          if (validWebUrl(url)) lastUrl = url;
          injectVault(view);
          // 每次页面导航完都在绑定链路上复检一次（对应系统的 reevaluateNetwork）。
          // 登录成功的那一次导航之后，探针会立刻从"被拦截"变成"已放行"。
          schedulePostNavProbe(url);
          // 排障用：把页面 URL 和开头正文打进 logcat。只在同一 tag 下打印、截断 300 字，
          // 不写文件、不发通知——判断"请求到底从哪条链路出去"时，这是唯一能落到纸面的证据。
          view.evaluateJavascript(
              "(function(){var b=document.body;return location.href+' | '+(b?b.innerText.slice(0,300):'');})()",
              value -> fileLog("loaded " + value));
        }
      };
      webView.setWebViewClient(client);
      webView.setWebChromeClient(new WebChromeClient() {
        /** 页面要开新窗口时，不弹真窗口：用一个临时 WebView 接住它要去的地址，
         *  再让主 WebView 加载。这样"登录后跳到成功页"这类 target="_blank"
         *  的门户能正常走完，用户看到的仍然是同一个窗口。 */
        @Override public boolean onCreateWindow(WebView view, boolean isDialog,
            boolean isUserGesture, android.os.Message resultMsg) {
          fileLog("window.open isDialog=" + isDialog + " gesture=" + isUserGesture);
          final WebView probe = new WebView(PortalActivity.this);
          probe.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
              final String target = req.getUrl().toString();
              fileLog("popup target=" + target);
              if (validWebUrl(target) && webView != null) webView.loadUrl(target);
              probe.destroy();
              return true;
            }
          });
          try {
            ((WebView.WebViewTransport) resultMsg.obj).setWebView(probe);
            resultMsg.sendToTarget();
          } catch (Throwable t) {
            fileLog("window.open failed: " + t);
            probe.destroy();
            return false;
          }
          return true;
        }
      });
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
      // 地址栏兼做重试按钮：加载失败时它会被改成"加载失败，点这里重试"。
      origin.setOnClickListener(v -> { if (webView != null) webView.reload(); });
      TextView account = new TextView(this);
      account.setText("账号"); account.setTextSize(14); account.setTextColor(0xFF1A73E8);
      account.setPadding(20, 10, 20, 10);
      account.setOnClickListener(v -> showVault());
      bar.addView(origin, new LinearLayout.LayoutParams(0, -2, 1));
      bar.addView(account, new LinearLayout.LayoutParams(-2, -2));

      layout.addView(bar, new LinearLayout.LayoutParams(-1, -2));
      // 保险箱空的时候必须说一句：否则第一次打开看到一个空表单，用户只会得出
      // "自动填写根本没用"的结论——实际是还没有账号可填。
      String bannerText = hint == null ? "" : hint;
      if (bannerText.isEmpty() && vault.hostNames().isEmpty()) {
        bannerText = "首次使用这个门户：账号只保存在本机，输入一次后自动记住，下次打开自动填入。";
      }
      if (!bannerText.isEmpty()) {
        TextView banner = new TextView(this);
        banner.setText(bannerText);
        banner.setTextSize(13);
        banner.setTextColor(0xFF444444);
        banner.setBackgroundColor(0xFFFFF8E1);
        banner.setPadding(16, 8, 16, 8);
        layout.addView(banner, new LinearLayout.LayoutParams(-1, -2));
      }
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

  /** 门户劫持 DNS，登录后的跳转必须绕开 Private DNS。
   *  Network.getPrivateDnsBypassingCopy() 是 @hide，targetSdk 35 下可能被
   *  非 SDK 接口限制挡住；取不到就用原网络，行为退回旧版（不会更差）。 */
  private Network bypassPrivateDns(Network n) {
    try {
      java.lang.reflect.Method m = Network.class.getMethod("getPrivateDnsBypassingCopy");
      Object copy = m.invoke(n);
      if (copy instanceof Network) {
        fileLog("private dns bypass copy ok");
        return (Network) copy;
      }
    } catch (Throwable t) {
      fileLog("private dns bypass unavailable: " + t.getClass().getSimpleName());
    }
    return n;
  }

  /** 页面每次导航完，在绑定链路上复检一次。
   *
   *  **判据收严到只认 204。** 两个极端都不对：
   *   - v1.20 把任意 HTTP 200 当"已放行"，而网关对任意地址都可能回 200，
   *     于是登录页一加载完就被连判两次"放行"，窗口在用户提交过程中被关掉；
   *   - v1.21 一条都不认、只等系统 VALIDATED。但这台设备的副链是
   *     `WifiNetworkSpecifier` 申请的，NetworkMonitor 不给它下发 VALIDATED
   *     （实测 8 分钟仍只有 EVER_EVALUATED，而同一时刻 204/200 都是通的），
   *     结果登录成功也没有人能确认成功：窗口不关、通知一直说"需要门户登录"。
   *
   *  204 与 200 的区别是本质的：204 表示"响应被完整返回且没有正文"，
   *  网关伪造它等于真的放行；200 什么都说明不了。
   *
   *  系统 VALIDATED 仍是首选判据（一到就立刻收），探针只是
   *  "系统不下发时也能收敛"的充分条件。 */
  private void schedulePostNavProbe(final String pageUrl) {
    final String target = probeUrl;
    final ExecutorService ex = probeExecutor;
    if (target == null || target.isEmpty() || ex == null || closing) return;
    try {
      ex.execute(() -> {
        int result = probeOnce(target);
        fileLog("post-nav probe=" + result + " page=" + pageUrl);
        runOnUiThread(() -> handleProbeResult(result));
      });
    } catch (RuntimeException ignored) {
      // 窗口已关，线程池收掉了
    }
  }

  /** 隔 1.2 秒再打一次确认。只在 UI 线程调用。 */
  private void scheduleConfirmProbe() {
    final String target = probeUrl;
    final ExecutorService ex = probeExecutor;
    if (target == null || target.isEmpty() || ex == null || closing) {
      finishSoon(0L, "probe says open, no executor");
      return;
    }
    try {
      ex.execute(() -> {
        try { Thread.sleep(1200); } catch (InterruptedException e) { return; }
        int again = probeOnce(target);
        fileLog("confirm probe=" + again);
        runOnUiThread(() -> handleProbeResult(again));
      });
    } catch (RuntimeException ignored) { }
  }

  /** 连续两次 204 才算「已放行」，抵掉网关的临时放行。只在 UI 线程调用。
   *
   *  **探针不关窗**。以前这里在两次 204 之后 finishSoon(800)，结果是：链路早就通了，
   *  用户点「登录」→ 窗口起来 → 800ms 后自己消失 → 用户判断「登录按钮没用」。
   *  2026-12-07 17:21 的 portal.log 就是这个形状（`probe 204 at start` →
   *  `confirm probe=0` → `closing portal: probe 204 x2`）。
   *  现在改成给一页结论，让用户自己决定是关掉还是仍然去登录。 */
  private void handleProbeResult(int result) {
    if (closed || closing || isFinishing() || validated) return;
    if (result != PROBE_CLEAR) { clearProbes = 0; return; }
    clearProbes++;
    if (clearProbes >= 2) {
      fileLog("probe 204 x" + clearProbes + " → show status instead of closing");
      showAlreadyOpen(probeUrl);
      return;
    }
    scheduleConfirmProbe();
  }

  /** 一次最轻的探针：只看到"还被拦"还是"已放行"，**只用于日志与排查**。
   *  204=放行；3xx=被拦；200 且是 204 型探针地址却回了 HTML=被替换。
   *  异常一律算"不知道"。
   *
   *  注意它只描述"这一次请求看到了什么"，不等于"这条链路已通过系统验证"：
   *  网关可以只对探针地址放行、也可以对任意地址都回 200。
   *  所以它不参与关窗决策。 */
  private int probeOnce(String target) {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) network.openConnection(new URL(target));
      connection.setInstanceFollowRedirects(false);
      connection.setUseCaches(false);
      connection.setConnectTimeout(4000);
      connection.setReadTimeout(4000);
      connection.setRequestMethod("GET");
      connection.setRequestProperty("Connection", "close");
      connection.setRequestProperty("Cache-Control", "no-cache");
      int code = connection.getResponseCode();
      if (code == 204) return PROBE_CLEAR;
      if (code >= 300 && code <= 399) return PROBE_CAPTIVE;
      if (code == 200) {
        if (isNoContentProbe(target) && bodyLooksHtml(connection)) return PROBE_CAPTIVE;
        // 204 型地址正常只回 204。回 200 又不像登录页，既不能证明放行、
        // 也不能证明被拦——当"不知道"。v1.20 就是在这里把 200 当成"已放行"，
        // 结果网关一回 200 就把用户正在填的登录页关掉了。
        return PROBE_UNKNOWN;
      }
      return PROBE_UNKNOWN;
    } catch (Exception e) {
      return PROBE_UNKNOWN;
    } finally {
      if (connection != null) connection.disconnect();
    }
  }

  /** 把排水信息同时写进私有目录文件。
   *
   *  **不能只依赖 logcat**：这台设备的 main 环形缓冲只有 256 KiB，而厂商服务
   *  （vendor.qti.qvirt-service_rs 等）每秒刷几十行，门户进程的日志几秒就被挤掉。
   *  用户报"闪一下没反应"时 `logcat -s PortalBrowser` 是空的——不是没打，是被冲掉了。
   *  文件日志不受缓冲影响，出问题直接 cat 就行，这是唯一可靠的证据。
   *
   *  写盘在单线程里异步做，不阻塞 UI / JS 桥接；超过 64KB 轮转成 portal.log.1。 */
  private void fileLog(String line) {
    android.util.Log.i(TAG, line);
    final String text = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        .format(new java.util.Date()) + " " + line + "\n";
    LOGGER.execute(() -> {
      java.io.File f = new java.io.File(getFilesDir(), "portal.log");
      try {
        if (f.length() > 65536) {
          java.io.File old = new java.io.File(getFilesDir(), "portal.log.1");
          if (old.exists()) old.delete();
          f.renameTo(old);
        }
        try (java.io.FileWriter w = new java.io.FileWriter(f, true)) {
          w.write(text);
        }
      } catch (Throwable ignored) { }
    });
  }

  /** 系统说这条链路已验证。这是收窗的唯一硬判据。 */
  private void onValidated() {
    if (validated) return;
    validated = true;
    fileLog("network validated");
    if (closed) return;
    // 还在探测阶段就没有页面可看，直接收。
    finishSoon(webView == null ? 0L : VALIDATED_HOLD_MS, "validated");
  }

  private void finishSoon(long delayMs, String why) {
    if (closing || closed || isFinishing()) return;
    closing = true;
    fileLog("closing portal: " + why);
    Runnable close = () -> {
      if (!isFinishing() && !isDestroyed()) finish();
    };
    if (webView != null) webView.postDelayed(close, delayMs);
    else runOnUiThread(close);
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
      if (vaultJs == null || vaultJs.isEmpty()) {
        // 脚本没打进 APK 的话，整套自动填写就是静默失效——这种失败必须留痕。
        android.util.Log.w(TAG, "vault.js missing from assets");
        return;
      }
      view.evaluateJavascript(vaultJs, value ->
          fileLog("vault inject -> " + value));
      // 脚本自己会异步试填几次。1.2 秒后读它记下的结论，这一行就是"没自动填"的排障入口：
      // no-form / no-vault / user-typed / filled，各自含义见 vault.js 头部注释。
      final WebView probe = view;
      view.postDelayed(() -> {
        if (webView != probe || closed) return;
        try {
          probe.evaluateJavascript("window.__cfPortalVaultState || 'none'",
              value -> fileLog("vault state " + value));
        } catch (Throwable ignored) { }
      }, 1200);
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
    /** 页面侧的排障上报。注入脚本在用户点登录时调它，把"submit 有没有发生、
     *  表单的 action/method/target、是不是在 iframe 里"写进文件日志。
     *  没有这一条，就只能靠猜——而 logcat 在这台设备上留不住证据。 */
    @JavascriptInterface
    public void log(String s) {
      if (s == null) return;
      fileLog("js: " + (s.length() > 300 ? s.substring(0, 300) : s));
    }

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
        if (host.isEmpty()) {
          android.util.Log.w(TAG, "vault save skipped: no page host");
          return;
        }
        // 值的真变了才提示。旧实现按"这个站点第一次保存"判断，于是改密码、或者
        // 早先存了半截密码后来补全，都不吭声——用户没法知道到底记住没有。
        boolean changed;
        synchronized (vault) {
          JSONObject old = vault.read(host);
          changed = old == null || !pass.equals(old.optString("pass", ""))
              || !String.valueOf(user == null ? "" : user).equals(old.optString("user", ""));
          vault.write(host, user == null ? "" : user, pass);
        }
        fileLog("vault saved host=" + host + " user="
            + (user == null || user.isEmpty() ? "-" : user) + " changed=" + changed);
        if (changed) runOnUiThread(() -> Toast.makeText(PortalActivity.this,
            "已记住这个门户的账号，下次自动填入", Toast.LENGTH_SHORT).show());
      } catch (Throwable t) {
        android.util.Log.w(TAG, "vault save failed", t);
      }
    }

    @JavascriptInterface
    public void filled() {
      if (filledToastShown) return;
      filledToastShown = true;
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

  /** 这条链路已经通了（系统已验证，或探针连续两次拿到真空 204）：
   *  给一页结论，而不是把窗口关掉。
   *
   *  关窗是用户报「点登录闪一下」的直接原因，也是信息量最低的做法：用户不知道
   *  是成功了、失败了，还是点错了。这里把判断依据和下一步都给出来。 */
  private void showAlreadyOpen(final String startUrl) {
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(56, 120, 56, 48);
    box.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(this);
    title.setText("这条网络已经可以上网");
    title.setTextSize(22);
    title.setTextColor(0xFF202124);
    box.addView(title);

    TextView body = new TextView(this);
    body.setText("系统已经验证通过，不需要再登录。\n\n"
        + "如果你是想换账号或改密码，可以仍然打开登录页。");
    body.setTextSize(15);
    body.setTextColor(0xFF5F6368);
    body.setPadding(0, 20, 0, 44);
    box.addView(body);

    Button open = new Button(this);
    open.setText("仍然打开登录页");
    open.setOnClickListener(v -> startBrowser(startUrl, "手动打开登录页。"));
    box.addView(open, new LinearLayout.LayoutParams(-1, -2));

    Button close = new Button(this);
    close.setText("关闭");
    close.setOnClickListener(v -> finish());
    box.addView(close, new LinearLayout.LayoutParams(-1, -2));

    setContentView(box);
  }

  /** 没抓到明确的登录页——**直接打开**，不是给一屏说明让人再点一次。
   *
   *  「没探到」的原因太多了：网关只认 HTTPS、探针被白名单放行、首页 200 但 favicon 404、
   *  登录页靠 meta refresh 而不是 3xx……每一种都值得让 WebView 亲自去撞一次。
   *  旧实现在这里摆一屏"没有抓到登录页"，用户唯一能做的就是点那个按钮，
   *  点完还是同一个地址——体感就是"门户登录根本不行"。 */
  private void showNoPortal(final String probeUrl) {
    // 2026-12-17 01:05 现场：系统没配 captive_portal_http_url（settings 返回 null），守护
    // 回落到 baidu 当起点；登录成功后百度直通 200，探针自然探不到登录页。旧行为「直接打开
    // 起点」就是把百度推到用户眼前，看起来像「点登录结果是百度」。起点若是防呆探针
    // （不是登录入口），改给说明页；系统配置的探针地址仍直接打开。
    if (sameSite(probeUrl, FALLBACK_PROBE)) {
      showNoPortalStart(probeUrl);
      return;
    }
    startBrowser(probeUrl, "没探到明确的登录页，已直接打开起点地址。若这里是登录框就直接登录；"
        + "若页面空白，说明这条链路可能已经能上网。");
  }

  /** 起点是防呆探针（baidu，不是真正的登录入口）且没探到登录页：网关已不再拦截这条链路
   *  （起点直接回 200 正常页面）。给说明页，并留「仍然打开起点页面」出口。 */
  private void showNoPortalStart(final String probeUrl) {
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setPadding(56, 120, 56, 48);
    box.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(this);
    title.setText("没探到登录页");
    title.setTextSize(22);
    title.setTextColor(0xFF202124);
    box.addView(title);

    TextView body = new TextView(this);
    body.setText("网关没有再拦截这条链路，起点地址能正常打开；系统可能还在确认状态。\n\n"
        + "请稍后刷新面板。如果仍然提示需要认证，可以关掉本页重新打开一次。");
    body.setTextSize(15);
    body.setTextColor(0xFF5F6368);
    body.setPadding(0, 20, 0, 44);
    box.addView(body);

    Button open = new Button(this);
    open.setText("仍然打开起点页面");
    open.setOnClickListener(v -> startBrowser(probeUrl, "手动打开起点页面。"));
    box.addView(open, new LinearLayout.LayoutParams(-1, -2));

    Button close = new Button(this);
    close.setText("关闭");
    close.setOnClickListener(v -> finish());
    box.addView(close, new LinearLayout.LayoutParams(-1, -2));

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
