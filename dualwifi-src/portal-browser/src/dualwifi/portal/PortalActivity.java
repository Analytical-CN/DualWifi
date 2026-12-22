package dualwifi.portal;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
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
 * 门户登录页：用系统 WebView（设备自带 Chromium）渲染，不打包引擎，APK 得以保持极小。
 *
 * 整个进程 bindProcessToNetwork 钉在目标 Wi-Fi 上，页面所有请求都从这条链路出去，不串回主 Wi-Fi。
 * WebView 请求由宿主进程的网络栈发起（渲染进程无权建 socket），故进程级绑定对它同样有效。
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
  /** 文件日志专用单线程；静态保证 Activity 重建后仍在同一线程追加，不重复建池。 */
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
  /** 用户已点"继续"的证书错误域名，避免多个子资源连环弹窗；仅本次打开有效。 */
  private final java.util.Set<String> sslTrustedHosts = new java.util.HashSet<>();
  /** 当前页面 host，只在主线程写。保险箱 JS 接口跑在 JavaBridge 线程，禁止调用 WebView 的任何方法，
   *  只能读这个缓存，故用 volatile。 */
  private volatile String pageHost = "";
  private ExecutorService probeExecutor;
  private boolean closed;
  private String vaultJs;
  /** "已填入上次账号"只提示一次：脚本在校验失败后会重试填入，连弹 Toast 会让人误以为出错。 */
  private boolean filledToastShown;
  /** 当前页面地址，供「窗口被系统重建」时回到原处：重建后若重新探测，表单会被清空、跳回门户首页。
   *  manifest 的 configChanges 已写全，但 ROM 仍可能因内存紧张或显示模式切换重建 Activity。 */
  private String lastUrl;
  /** 静默模式（extra silent=true 或系统直接找上门且配置静默开启）：窗口透明、不拦触摸，
   *  后台填表并自动提交，不进浏览器界面。 */
  private boolean silent;
  /** 系统门户 intent 拉起的静默：失败/超时不能直接 finish 把用户晾着，要自己转成可见窗口。 */
  private boolean selfFallback;
  /** 静默填表脚本已经点了登录（vault.js 通过 JS 桥上报）；此时才允许把提交后的弹窗
   *  折叠进主 WebView，提交前的弹窗一律不替换主页面（防止还没填表就被成功页顶走）。 */
  private volatile boolean silentSubmitSeen;
  /** 提交后是否已放行过一次主框架导航（首个成功/跳转页）；之后再来的重载与弹窗一律拦掉，
   *  防止门户页在登录↔成功之间循环、或用空 location 重载把同一提交反复打出去。 */
  private volatile boolean postSubmitNavSeen;
  /** 静默拦截弹窗用的空壳 WebView：用完即毁，Activity 退出时兜底销毁，避免 WebView 泄漏。 */
  private final java.util.List<WebView> helperWebViews = new java.util.ArrayList<>();
  /** 系统每轮验证失败都可能重发 CAPTIVE_PORTAL intent；20 秒内同一链路的重复自动拉起直接吞掉，
   *  否则关掉窗口后会被"反复回弹"。手动的 ACTION_OPEN 不受影响。 */
  private static volatile long lastSystemAutoAt = 0L;
  private static volatile long lastSystemAutoHandle = 0L;
  private boolean returnedToManager;
  /** 本次请求的原始句柄。不可拿 network.getNetworkHandle() 比较：绕过 Private DNS 会返回
   *  另一个 Network 对象、句柄不同，据此判断会把同一网络误判为别网而关窗。 */
  private long requestedHandle = -1L;
  private static final String STATE_URL = "portal.lastUrl";

  /** 本次探针地址；每次页面导航后在绑定链路上复检，对应系统 CaptivePortal.reevaluateNetwork()
   *  （该对象不可得，只能自行实现）。 */
  private String probeUrl;
  /** followRedirects 是否见到明确的 204（地址被完整返回、无正文）。204 是强证据：
   *  网关无法伪造（伪造即真放行）；任意 HTTP 200 不能作为放行依据，故只认 204。 */
  private volatile boolean probeSaysOpen;
  /** 连续两次 204 才认，抵掉网关的临时放行。 */
  private int clearProbes;
  /** 系统是否已判定链路可用（VALIDATED）；这是收窗的唯一硬判据，网页显示不参与判断。 */
  private volatile boolean validated;
  /** 注册回调时链路是否已 VALIDATED。回调注册即回放一次当前状态，若为 true 说明网络早通、
   *  并非用户刚登录成功；据此关窗会让窗口刚开即关。只有从 false 翻为 true 才算成功。 */
  private boolean baselineValidated;
  private volatile boolean capValidatedSeen;
  private boolean finishLogged;
  private boolean closing;
  /** 验证通过后延迟片刻再收窗，让网关的成功页渲染出来（系统登录窗是立刻关的）。 */
  private static final long VALIDATED_HOLD_MS = 2000L;

  private static final int PROBE_CLEAR = 0;    // 已放行
  private static final int PROBE_CAPTIVE = 1;  // 仍被门户拦截
  private static final int PROBE_UNKNOWN = 2;  // 超时/异常，不作判断

  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    // 静默模式：主题层已经透明、无动画、无预览（styles.xml PortalTheme）。这里在业务之前
    // 就把窗口设为不可见/不抢焦点，避免系统先画白底启动窗或播放入场动画——“闪一下门户”
    // 正是那一帧。可视模式把窗口底铺白：主题是透明的，错误页/说明页没自带底色时也
    // 不能透出下层应用。
    Window firstWindow = getWindow();
    Intent launch = getIntent();
    boolean requestedSilent = launch != null && launch.getBooleanExtra("silent", false);
    // 系统接手门户后，ConnectivityService 会自己发隐式 CAPTIVE_PORTAL intent 进本 Activity，
    // 这条路径没有守护的 silent extra；只要模块接管的门户窗开着且静默开关未关、保险箱有账号，
    // 就跟副链的显式静默一样后台完成，避免主链弹窗打断当前应用。
    boolean fromSystem = launch != null
        && ACTION_SYSTEM_CAPTIVE_PORTAL.equals(launch.getAction());
    vault = new VaultStore(this);
    boolean hasVault = !vault.hostNames().isEmpty();
    boolean wantSilent = requestedSilent || (fromSystem && systemSilentPreferred());
    boolean quietLaunch = wantSilent && hasVault;
    if (wantSilent && !hasVault) fileLog("silent skipped: vault empty → visible");
    selfFallback = fromSystem && quietLaunch;
    silent = quietLaunch;
    if (quietLaunch) {
      firstWindow.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
          | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
      firstWindow.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
      firstWindow.setDimAmount(0f);
      firstWindow.getDecorView().setAlpha(0f);
    } else {
      firstWindow.setBackgroundDrawable(
          new android.graphics.drawable.ColorDrawable(Color.WHITE));
    }
    // 常驻状态通知的前台服务：用当前前台身份启动（允许），此后通知由系统持有、滑不掉。
    // 守护从 root 拉起 app 进程会被 ZUI（联想拯救者）自启管理拦（实测 ZuiAutoRunManager），这里由 app
    // 自己在前台启动不受限；失败不影响门户本身。
    try { startForegroundService(new Intent(this, StatusService.class)); }
    catch (Throwable ignore) { }
    if (state != null) {
      String saved = state.getString(STATE_URL);
      if (saved != null && validWebUrl(saved)) lastUrl = saved;
    }
    openRequest(getIntent());
    // 返回手势/侧滑返回一律关窗：旧实现先 webView.goBack()，门户页有「登录↔成功」跳转历史时
    // 会在历史里来回翻，用户滑返回永远退不出去。注册预测返回回调覆盖手势导航。
    if (android.os.Build.VERSION.SDK_INT >= 33) {
      try {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::finish);
      } catch (Throwable ignore) { }
    }
  }

  /** 重建前保存当前地址、onCreate 还原；View 层级（历史、表单）系统不恢复，只能救回地址。 */
  @Override protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    if (lastUrl != null && validWebUrl(lastUrl)) out.putString(STATE_URL, lastUrl);
  }

  @Override protected void onNewIntent(android.content.Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    long requested = handleOf(intent);
    // 比的是当初请求的句柄，不是 network.getNetworkHandle()：绕 Private DNS 返回 copy、句柄不同。
    if (requestedHandle > 0 && requested == requestedHandle) {
      // 同一网络：静默窗口还在时收到显式的可视请求（守护 15 秒回退会这样发），把它转成
      // 可见窗口，而不是被同句柄去重吞掉、让静默失败后永远看不到登录页。
      boolean incomingSilent = intent.getBooleanExtra("silent", false);
      if (!incomingSilent && silent && !ACTION_SYSTEM_CAPTIVE_PORTAL.equals(intent.getAction())) {
        fileLog("same handle visible request → fallback visible");
        selfFallback = true;
        fallbackToVisible("external visible request", "自动登录未完成，请手动确认或登录。");
      }
      return;
    }
    shutdown();
    fileLog("other network intent handle=" + requested + " (current=" + requestedHandle
        + ") → replace old portal");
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
    fileLog("open request action=" + intent.getAction() + " handle=" + handle
        + " silent=" + silent + " selfFallback=" + selfFallback
        + " vaultEmpty=" + vault.hostNames().isEmpty());
    if (fromSystem) {
      fileLog("system captive portal intent url=" + probeUrl + " handle=" + handle);
      long nowM = SystemClock.elapsedRealtime();
      if (handle == lastSystemAutoHandle && nowM - lastSystemAutoAt < 20000L) {
        fileLog("duplicate system captive portal intent suppressed handle=" + handle);
        finish();
        return;
      }
      lastSystemAutoHandle = handle;
      lastSystemAutoAt = nowM;
    }
    if (handle <= 0 || !validHttpProbe(probeUrl)) { showError("门户检测请求无效"); return; }
    if (silent) new Handler(Looper.getMainLooper()).postDelayed(() -> {
      if (!closed && !closing) {
        if (selfFallback) {
          fileLog("silent timeout → visible fallback");
          fallbackToVisible("timeout", "");
        } else {
          fileLog("silent timeout 18s → finish");
          finish();
        }
      }
    }, selfFallback ? 15000L : 18000L);
    this.probeUrl = probeUrl;
    this.requestedHandle = handle;

    connectivity = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
    // 门户网络多劫持 DNS，须绕开 Private DNS（DoT），否则登录后跳转会解析到错误地址；
    // 系统 CaptivePortalLogin 亦如此。该方法为 @hide，取不到则退回原网络。
    network = bypassPrivateDns(Network.fromNetworkHandle(handle));
    NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
    if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
      showError("请求的 Wi-Fi 网络不可用"); return;
    }
    // 必须在创建 WebView 之前绑定：绑定只影响之后新建的 socket，WebView 网络栈一旦建立，
    // 连接池与 DNS 缓存归主网，再绑也不改既有会话。
    if (!connectivity.bindProcessToNetwork(network)) { showError("无法绑定到请求的 Wi-Fi 网络"); return; }
    // 进门基线：回调一注册即回放当前能力，须区分"本来就通"与"刚变通"，否则窗口开即自关。
    baselineValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    capValidatedSeen = baselineValidated;

    callback = new ConnectivityManager.NetworkCallback() {
      @Override public void onLost(Network lost) {
        if (network.equals(lost)) runOnUiThread(() -> shutdownForLostNetwork());
      }
      /** 系统 CaptivePortalLogin 仅凭 VALIDATED 决定收窗，不看 URL 或页面文字，我们同样不猜。 */
      @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities nc) {
        if (!network.equals(n)) return;
        final boolean now = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (now != capValidatedSeen) {
          capValidatedSeen = now;
          fileLog("callback: validated=" + now + " baseline=" + baselineValidated);
        }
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
    // 重建出来的窗口直接回原页、不重新探测：否则正在提交的表单会被清空、跳回门户首页。
    final String resume = lastUrl;
    lastUrl = null;
    if (resume != null) {
      fileLog("resume after relaunch url=" + resume);
      startBrowser(resume, "窗口被系统重建，已回到刚才的页面。");
      return;
    }
    // 打开前系统已验证通过则无需登录：不可继续探测，否则探针立即回 204、确认后收窗，
    // 用户看到"点了登录，窗口闪一下什么都没有"。
    if (baselineValidated) {
      fileLog("validated at launch → status page, skip probe");
      showAlreadyOpen(probeUrl);
      return;
    }
    // 这是可视模式的"正在探测"占位提示。不能对静默模式调用 showError：静默且非系统
    // 拉起（selfFallback=false）时 showError 会把提示当错误直接 finish()，静默登录在
    // 探测开始前就自我关闭、永远走不到填表与提交（真机 2026-12-23 01:56 复现）。
    if (!silent) showError("正在检测门户重定向…");
    probeExecutor.execute(() -> {
      String destination = probePortal(probeUrl);
      runOnUiThread(() -> {
        if (closed || isFinishing()) return;
        fileLog("initial probe destination=" + (destination == null ? "-" : destination)
            + " saysOpen=" + probeSaysOpen + " validated=" + validated);
        // 探测期间系统已判可用（如上次登录刚生效），无需再开浏览器。
        if (validated) { finishSoon(0L, "validated during probe"); return; }
        if (destination == null) {
          if (probeSaysOpen) {
            // 探针明确回 204 表示已放行；绝不可把探针地址塞进 WebView：
            // generate_204 无正文，页面一片白，用户只看到"闪一下"。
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
      // http/https 都收：部分 ROM 把 captive_portal_http_url 配成 https，只认 http 会误判请求无效。
      return ("http".equals(scheme) || "https".equals(scheme))
          && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null;
    } catch (Exception e) { return false; }
  }

  /** 系统探针多为 generate_204，网关对其放行、问不出门户；用用户真要去的站点补探一次。 */
  private static final String FALLBACK_PROBE = "http://www.baidu.com/";

  /** 找门户页地址，跟随最多 4 次跳转、http/https 都接受。
   *  "打得开"不等于"是登录页"，只认两条硬证据：① 跨站跳转——网关把要去的 A 带到了 B；
   *  ② 原地 200 但 favicon 返回 HTML——响应被网关替换。两条都不成立即无门户，返回 null；
   *  204 表示明确无需认证，同样返回 null。证书好坏不在此判，由 WebView 的 SSL 回调交给用户。 */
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
          // 204 型探针正常只回 204 空体；回 200 且正文是 HTML 即响应被网关换成登录页，
          // 比 favicon 更直接（不少网关 favicon 直接 404，靠它证伪会漏判）。
          if (isNoContentProbe(current) && bodyLooksHtml(connection)) return current;
          return null;
        }
        return null;
      } catch (Exception e) {
        fileLog("probe hop" + hop + " failed: " + e.getClass().getSimpleName());
        android.util.Log.w(TAG, "probe failed: " + e.getClass().getSimpleName());
        return null;
      } finally { if (connection != null) connection.disconnect(); }
    }
    return null;
  }

  /** 原地 200 的证伪：正常站点 favicon 给图片，被网关替换成登录页时回的是 HTML（正文以 '<' 开头）。
   *  只看正文开头、不看 Content-Type——网关常原样保留原响应头。 */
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

  /** 同站点粗判：只比可注册域末两段，IP 整串比；仅用于判断跳转是否离开本站，
   *  判松无妨——真被带走还有 favicon 证伪兜底。 */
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
      // 门户过期时 WebView 私有存储里常留着上一轮 localStorage token 与会话 cookie：登录页
      // 据此以为“已在线”，自己 window.open 成功页把主 WebView 顶走（实测 WHUT：login.html ↔
      // success.html 无限循环，vault 永远 no-form，静默登录只能超时弹可见窗）。
      // 门户浏览器只服务登录页：每次新开清掉旧站点数据，强制页面重新要求登录。
      try { android.webkit.WebStorage.getInstance().deleteAllData(); } catch (Throwable ignore) { }
      try { cookieManager().removeAllCookies(null); cookieManager().flush(); } catch (Throwable ignore) { }

      webView = new WebView(this);
      // 门户页多不设缓存头，不清缓存会拿到旧登录页（"登录完还是门户界面"）；
      // 与系统 CaptivePortalLogin 一致，每次打开先 clearCache(true)。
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
      // 门户登录按钮常用 target="_blank"/window.open；禁多窗口会使其静默失效（页面一闪无反应）。
      // 这里放开，onCreateWindow 把新窗口折叠进同一 WebView，不开真窗口。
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
          // 只记主框架导航，作为"提交后有没有跳转"的证据；子资源太多会冲掉日志。
          if (request.isForMainFrame()) {
            fileLog("nav " + target);
            if (silent && silentSubmitSeen) {
              if (postSubmitNavSeen) {
                fileLog("silent: block post-submit nav " + target);
                return true;
              }
              postSubmitNavSeen = true;
              fileLog("silent: allow first post-submit nav " + target);
            }
          }
          // 只走 http/https；intent://、market:// 这些交给系统等于跳出绑定网络
          return !validWebUrl(target);
        }
        /** 校园门户多为内网自签证书，系统 CaptivePortalLogin 也允许忽略。这里不静默放行
         *  （中间人风险要可见），但必须给"继续"出口：否则 WebView 直接中断、用户连按钮都看不到。 */
        @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
          String host = "";
          try { host = new URI(error.getUrl()).getHost(); } catch (Exception ignore) {}
          // 证书错误会中断导航；若发生在提交后表现为"点登录闪一下、页面没跳"，须记录。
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
        /** 加载失败须在界面上给出提示并可点击重试，而非只写 logcat 留给用户一片白页。 */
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
          // 记住当前地址供重建还原；只认 http/https，about:blank（shutdown 时加载）不记。
          if (validWebUrl(url)) lastUrl = url;
          injectVault(view);
          // 每次导航后在绑定链路上复检（对应系统 reevaluateNetwork）：登录成功后探针即从拦截转为放行。
          schedulePostNavProbe(url);
          // 把页面 URL 与开头正文打进 logcat（同一 tag、截断），用于确认请求从哪条链路出去。
          view.evaluateJavascript(
              "(function(){var b=document.body;return location.href+' | '+(b?b.innerText.slice(0,300):'');})()",
              value -> fileLog("loaded " + value));
        }
      };
      webView.setWebViewClient(client);
      webView.setWebChromeClient(new WebChromeClient() {
        /** 新窗口请求不弹真窗口：用临时 WebView 接住地址再让主 WebView 加载，
         *  使 target="_blank" 的登录后跳转在同一窗口内完成。 */
        @Override public boolean onCreateWindow(WebView view, boolean isDialog,
            boolean isUserGesture, android.os.Message resultMsg) {
          fileLog("window.open isDialog=" + isDialog + " gesture=" + isUserGesture);
          if (silent && (!silentSubmitSeen || postSubmitNavSeen)) {
            // 静默填表提交前、或提交后已放行过一次导航时，页面自己弹的窗绝不能替换主 WebView：
            // 表单还没填就被跳走时 vault 只能报 no-form。用空壳 WebView 收下请求并拦掉导航。
            fileLog("silent: ignore pre-submit popup");
            final WebView ignored = new WebView(PortalActivity.this);
            helperWebViews.add(ignored);
            ignored.setWebViewClient(new WebViewClient() {
              @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                fileLog("silent: ignored popup nav " + req.getUrl());
                // 被拦下的弹窗页立刻作废：同一命名窗口下次再弹会重新走 onCreateWindow，
                // 不会长期挂着一个占资源的隐藏 WebView。
                helperWebViews.remove(v);
                v.post(v::destroy);
                return true;
              }
            });
            try {
              ((WebView.WebViewTransport) resultMsg.obj).setWebView(ignored);
              resultMsg.sendToTarget();
            } catch (Throwable t) {
              fileLog("silent: popup ignore failed " + t.getClass().getSimpleName());
              helperWebViews.remove(ignored);
              ignored.destroy();
              return false;
            }
            return true;
          }
          final WebView probe = new WebView(PortalActivity.this);
          probe.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
              final String target = req.getUrl().toString();
              fileLog("popup target=" + target);
              if (silent && silentSubmitSeen) postSubmitNavSeen = true;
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

      if (silent) {
        // 窗口全透明且不拦触摸；WebView 仍需正常尺寸布局，否则页面把表单判成不可见就不填了。
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        getWindow().getDecorView().setAlpha(0f);
        setContentView(webView);
        webView.loadUrl(url);
        fileLog("silent browser start url=" + url);
        return;
      }

      showVisibleChrome(hint);
      webView.loadUrl(url);
      fileLog("visible browser start url=" + url);
    } catch (Throwable t) {
      fileLog("webview start failed: " + t.getClass().getSimpleName());
      android.util.Log.e(TAG, "webview start failed", t);
      shutdown(); showError("无法启动门户浏览器");
    }
  }

  /** 把地址栏 + 提示条 + 已有 WebView 装成可视窗口（静默转可视时复用同一个 WebView，不重新加载）。 */
  private void showVisibleChrome(String hint) {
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
    // 保险箱为空时给出说明，避免用户误以为自动填写失效（实为还没有账号）。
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
    if (webView.getParent() instanceof android.view.ViewGroup) {
      ((android.view.ViewGroup) webView.getParent()).removeView(webView);
    }
    layout.addView(webView, new LinearLayout.LayoutParams(-1, 0, 1));
    webView.setTag(origin);
    root.addView(layout, new FrameLayout.LayoutParams(-1, -1));
    setContentView(root);
  }

  /** 门户静默偏好：先读守护写的标记文件 files/portal-silent（"1" 静默 / "0" 可见），
   *  没有该文件时退回旧的 SharedPreferences（默认开）。
   *  系统直接发 CAPTIVE_PORTAL 意图拉起本 Activity 时没有额外参数可传，只能读这里。
   *  不走广播同步：联想的 ZuiAutoRunManager 会拦截 root 广播冷启动应用
   *  （isAllowStart not allow start callingPackage = null），实测广播收不到，
   *  应用私有文件由 root 直接写、属主改成应用 uid，任何机型都能读到。 */
  private boolean systemSilentPreferred() {
    try {
      java.io.File f = new java.io.File(getFilesDir(), "portal-silent");
      if (f.exists()) {
        byte[] buf = new byte[8];
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
          int n = in.read(buf);
          if (n > 0) {
            String v = new String(buf, 0, n, "UTF-8").trim();
            if ("0".equals(v)) return false;
            if ("1".equals(v)) return true;
          }
        } finally { try { in.close(); } catch (Throwable ignore) { } }
      }
    } catch (Throwable ignore) { }
    try {
      return getSharedPreferences("portal_config", MODE_PRIVATE).getBoolean("silent", true);
    } catch (Throwable t) { return true; }
  }

  private void resetVisibleWindow() {
    try {
      Window w = getWindow();
      w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
          | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
      w.getDecorView().setAlpha(1f);
      w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.WHITE));
    } catch (Throwable ignore) { }
  }

  /** 静默失败/超时：系统拉起的场景不能直接 finish，把同一个页面转成可见窗口让用户接手；
   *  显式静默（守护自己发起、已有 15 秒回退）仍按旧行为结束，避免双窗口。 */
  private void fallbackToVisible(String why, String hint) {
    if (closed || closing) return;
    if (!selfFallback) { finish(); return; }
    if (!silent) return;
    fileLog("silent → visible fallback: " + why);
    silent = false;
    resetVisibleWindow();
    final String message = hint == null || hint.isEmpty()
        ? "自动登录未完成，请确认后手动登录。" : hint;
    if (webView != null) {
      try { webView.evaluateJavascript("window.__cfPortalSilent=false", null); } catch (Throwable ignore) { }
      try {
        showVisibleChrome(message);
      } catch (Throwable t) {
        android.util.Log.w(TAG, "visible chrome fallback failed", t);
        showError("无法显示门户窗口");
      }
    } else {
      startBrowser(probeUrl == null || probeUrl.isEmpty() ? FALLBACK_PROBE_URL : probeUrl, message);
    }
  }

  /** 门户劫持 DNS，跳转须绕开 Private DNS。getPrivateDnsBypassingCopy() 为 @hide，
   *  受非 SDK 接口限制时取不到，退回原网络。 */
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

  /** 每次导航后在绑定链路上复检。判据只认 204：204 表示响应完整返回且无正文，
   *  网关伪造即真放行；200 什么都说明不了。系统 VALIDATED 仍是首选判据（一到即收），
   *  探针只是系统不下发 VALIDATED（如 WifiNetworkSpecifier 申请、NetworkMonitor 不标记的副链）
   *  时也能收敛的充分条件。 */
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

  /** 连续两次 204 才算"已放行"（抵掉网关临时放行），只在 UI 线程调用。
   *  探针不关窗，而是给一页结论：关窗会让用户误判"登录按钮没用"。 */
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

  /** 轻量探针：204=放行，3xx=被拦，200 且 204 型地址回 HTML=响应被替换，异常=未知。
   *  只描述本次请求所见，不等于系统已验证（网关可只对探针地址放行），故不用于关窗决策。 */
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
        // 204 型地址回 200 又非登录页，既不能证明放行也不能证明被拦，当"不知道"处理。
        return PROBE_UNKNOWN;
      }
      return PROBE_UNKNOWN;
    } catch (Exception e) {
      fileLog("probeOnce failed target=" + target + ": " + e.getClass().getSimpleName());
      return PROBE_UNKNOWN;
    } finally {
      if (connection != null) connection.disconnect();
    }
  }

  /** 日志同时写入私有目录文件。不能只依赖 logcat：其环形缓冲有限、厂商服务日志量大，
   *  门户进程的日志很快被挤出，文件日志才可靠。写盘异步单线程进行，不阻塞 UI/JS 桥接，超限轮转。 */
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
    finishSoon(webView == null || silent ? 0L : VALIDATED_HOLD_MS, "validated");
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
        // 脚本未打进 APK 会让自动填写静默失效，须留痕。
        fileLog("vault.js missing from assets");
        android.util.Log.w(TAG, "vault.js missing from assets");
        return;
      }
      view.evaluateJavascript("window.__cfPortalSilent=" + (silent ? "true" : "false")
          + ";window.__cfPortalSubmitted=" + (silentSubmitSeen ? "true" : "false") + ";\n" + vaultJs,
          value -> fileLog("vault inject -> " + value));
      // 延迟读脚本记录的试填结论（no-form / no-vault / user-typed / filled，见 vault.js），
      // 作为"没自动填"的排查入口。
      final WebView probe = view;
      view.postDelayed(() -> {
        if (webView != probe || closed) return;
        try {
          probe.evaluateJavascript(
              "(function(){var a=[];var ls=document.querySelectorAll('input[type=password]');"
              + "for(var i=0;i<ls.length;i++){var e=ls[i],r=e.getBoundingClientRect(),s=getComputedStyle(e);"
              + "a.push((e.id||e.name||'?')+' '+Math.round(r.width)+'x'+Math.round(r.height)+' '+s.display+'/'+s.visibility);}"
              + "return JSON.stringify({st:window.__cfPortalVaultState||'none',silent:window.__cfPortalSilent===true,"
              + "sub:window.__cfPortalSubmitted===true,tok:!!localStorage.getItem('token'),pw:a.join(';')});})()",
              value -> fileLog("vault probe " + value));
        } catch (Throwable ignored) { }
      }, 1200);
    } catch (Throwable t) {
      fileLog("vault inject failed: " + t.getClass().getSimpleName());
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

  /** 页面脚本读写账号的唯一入口。host 一律由 Java 侧从当前页面地址取，不采信页面传来的值。 */
  private final class VaultBridge {
    /** 页面侧排障上报：脚本在用户点登录时调用，把 submit 是否发生、表单属性、是否在 iframe 等
     *  写进文件日志。 */
    @JavascriptInterface
    public void submitting() {
      silentSubmitSeen = true;
      fileLog("js: submitting");
    }

    @JavascriptInterface
    public void log(String s) {
      if (s == null) return;
      if (s.contains("silent auto submit")) silentSubmitSeen = true;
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
        fileLog("vault pull failed: " + t.getClass().getSimpleName());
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
          fileLog("vault save skipped: no page host");
          android.util.Log.w(TAG, "vault save skipped: no page host");
          return;
        }
        // 仅在账号密码真正变化时提示；改密码或补全密码也应告知用户已记住。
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
        fileLog("vault save failed: " + t.getClass().getSimpleName());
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
    fileLog("network lost → close portal window");
    closed = true;
    shutdown();
    showError("请求的 Wi-Fi 网络已断开");
  }

  private void shutdown() {
    for (WebView helper : helperWebViews) {
      try { helper.stopLoading(); helper.destroy(); } catch (Throwable ignored) { }
    }
    helperWebViews.clear();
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

  /** 链路已通（系统验证或探针连续两次 204）时给一页结论，而非关窗：
   *  关窗信息量最低，用户无从判断是成功、失败还是点错，这里给出判断依据和下一步。 */
  private void showAlreadyOpen(final String startUrl) {
    if (silent) { validated = true; finishSoon(0L, "silent already open"); return; }
    fileLog("show already-open status page");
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

  /** 没抓到明确登录页时直接打开起点，而非摆一屏说明让用户再点：
   *  "没探到"原因多样（网关只认 HTTPS、探针被白名单放行、favicon 404、meta refresh 等），
   *  应让 WebView 亲自试一次。 */
  private void showNoPortal(final String probeUrl) {
    if (silent) {
      if (selfFallback) {
        fileLog("silent no portal → visible");
        silent = false;
        resetVisibleWindow();
        showNoPortal(probeUrl);
        return;
      }
      finishSoon(0L, "silent no portal");
      return;
    }
    // 系统未配 captive_portal_http_url 时守护回落到通用起点，该起点并非登录入口；
    // 直接打开会让用户以为"点登录结果是百度"。故防呆起点改给说明页，系统配置的探针地址仍直接打开。
    if (sameSite(probeUrl, FALLBACK_PROBE)) {
      showNoPortalStart(probeUrl);
      return;
    }
    startBrowser(probeUrl, "没探到明确的登录页，已直接打开起点地址。若这里是登录框就直接登录；"
        + "若页面空白，说明这条链路可能已经能上网。");
  }

  /** 起点是防呆探针（非登录入口）且未探到登录页，说明网关已不再拦截：给说明页，
   *  并留"仍然打开起点页面"出口。 */
  private void showNoPortalStart(final String probeUrl) {
    if (silent) { finish(); return; }
    fileLog("show no-portal-start status page url=" + probeUrl);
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
    fileLog("show portal error: " + message);
    if (silent) {
      if (selfFallback) {
        silent = false;
        resetVisibleWindow();
      } else {
        finish();
        return;
      }
    }
    TextView text = new TextView(this);
    text.setText(message); text.setTextSize(18); text.setPadding(32, 32, 32, 32);
    text.setGravity(Gravity.CENTER); setContentView(text);
  }

  /** 可视窗口关闭后把管理器（模块面板所在处）拉回前台，别让用户滑回桌面再找面板。
   *  静默模式不抢前台。只认已知管理器包名，找不到就保持系统默认。 */
  @Override public void finish() {
    if (!finishLogged) {
      finishLogged = true;
      fileLog("finish portal silent=" + silent + " validated=" + validated
          + " selfFallback=" + selfFallback);
    }
    if (!silent && !returnedToManager) {
      returnedToManager = true;
      returnToManager();
    }
    super.finish();
    if (silent) {
      // 静默窗口自始至终不可见，退出同样不播放收起动画。
      try { overridePendingTransition(0, 0); } catch (Throwable ignore) { }
    }
  }

  private void returnToManager() {
    try {
      String[] pkgs = {"com.sukisu.ultra", "com.rifsxd.ksunext", "me.weishu.kernelsu",
          "com.dergoogler.mmrl", "com.dergoogler.mmrl.wx"};
      for (String pkg : pkgs) {
        android.content.Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null) {
          launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
              | android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
          startActivity(launch);
          fileLog("return to manager " + pkg);
          return;
        }
      }
    } catch (Throwable t) { android.util.Log.w(TAG, "return to manager failed", t); }
  }

  @Override public void onBackPressed() {
    // 门户窗口是单任务工具页：返回/侧滑一律关窗，不在门户页跳转历史里来回翻。
    finish();
  }

  @Override protected void onDestroy() {
    shutdown();
    // 不解绑进程网络：Activity 结束后 socket 可能还在飞，解绑会把它们甩回主 Wi-Fi。
    // 这个 APK 只干这一件事，进程跟着入口一起结束即可。
    super.onDestroy();
  }
}
