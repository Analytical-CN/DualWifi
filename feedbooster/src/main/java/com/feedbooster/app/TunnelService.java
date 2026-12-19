package com.feedbooster.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

import dualwifi.tunnel.TunnelServer;

/**
 * 常驻前台服务：在本机运行多路径隧道服务端（纯 Java），供双 Wi-Fi 设备连接。
 * 配置（端口、令牌）只保存在应用私有 SharedPreferences 里；不内置任何地址或令牌。
 *
 * 双网络要点：服务端手机通常 Wi-Fi 连着校园网（供另一台设备的两条链路到达，可能未过门户），
 * 同时蜂窝是默认联网网络。因此把本进程默认网络绑到 Wi-Fi（让监听 socket 的 SYN-ACK 从 Wi-Fi 回去），
 * 出站目标/域名解析再显式绑到可用的上行网络（已验证 Wi-Fi 或蜂窝），避免回包误走蜂窝。
 */
public final class TunnelService extends Service {
  private static final String TAG = "FeedBooster";
  static final String SP = "feedbooster";
  static final String KEY_PORT = "port";
  static final String KEY_TOKEN = "token";
  static final int DEFAULT_PORT = 18443;
  static final int MIN_PORT = 1024;
  static final int MAX_PORT = 65535;
  static final String CHANNEL = "feedbooster-server";
  static final int NOTIFY_ID = 4102;
  static final String EXTRA_PORT = "port";
  static final String EXTRA_TOKEN = "token";
  /** 局域网发现：模块在 18444/UDP 广播固定询问串，服务端只回端口，不回令牌。 */
  static final int DISCOVERY_PORT = 18444;
  static final String DISCOVERY_MAGIC = "DUALWIFI_FEEDBOOSTER_DISCOVER_V1";

  private static volatile TunnelServer server;
  private static volatile String activeSig = "";
  private static volatile String lastError = "";
  private static volatile int activePort = DEFAULT_PORT;

  private PowerManager.WakeLock wakeLock;
  private WifiManager.WifiLock wifiLock;
  private ConnectivityManager cm;
  private ConnectivityManager.NetworkCallback wifiCallback;
  private volatile boolean discoveryRunning = false;
  private volatile DatagramSocket discoverySocket;
  private Thread discoveryThread;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());

  private final TunnelServer.TargetBinder binder = new TunnelServer.TargetBinder() {
    @Override public Socket openTcp() {
      Socket s = new Socket();
      bindToUpstream(s);
      return s;
    }

    @Override public DatagramSocket openUdp() throws IOException {
      DatagramSocket s = new DatagramSocket();
      bindToUpstream(s);
      return s;
    }

    @Override public InetAddress[] resolve(String host) throws IOException {
      Network up = pickUpstream(cm, pickWifi(cm));
      if (up != null) {
        try {
          return up.getAllByName(host);
        } catch (Throwable ignore) { }
      }
      return InetAddress.getAllByName(host);
    }
  };

  static SharedPreferences prefs(Context c) {
    return c.getSharedPreferences(SP, Context.MODE_PRIVATE);
  }

  static boolean validToken(String t) {
    return t != null && t.matches("[A-Za-z0-9._~+/=-]{1,128}");
  }

  static boolean hasToken(Context c) {
    return validToken(prefs(c).getString(KEY_TOKEN, ""));
  }

  static boolean isRunning() {
    TunnelServer s = server;
    return s != null && s.isRunning();
  }

  static int sessions() {
    TunnelServer s = server;
    return s == null ? 0 : s.sessionCount();
  }

  static int listeningPort() {
    return activePort;
  }

  static String lastError() {
    return lastError;
  }

  static String recentLog() {
    return TunnelServer.recentLog();
  }

  static void start(Context context, int port, String token) {
    Intent i = new Intent(context, TunnelService.class);
    if (port >= MIN_PORT && port <= MAX_PORT) i.putExtra(EXTRA_PORT, port);
    if (token != null && !token.isEmpty()) i.putExtra(EXTRA_TOKEN, token);
    if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
    else context.startService(i);
  }

  // ---- 网络选择 ----

  private static boolean usable(NetworkCapabilities c) {
    return c != null
        && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
  }

  private static Network pickWifi(ConnectivityManager cm) {
    if (cm == null) return null;
    Network best = null;
    try {
      for (Network n : cm.getAllNetworks()) {
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        if (c == null || !c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
        boolean internet = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        if (best == null) best = n;
        if (usable(c)) return n;
        if (internet) best = n;
      }
    } catch (Throwable ignore) { }
    return best;
  }

  /** 出站用网络：Wi-Fi 已验证可直接用 Wi-Fi；否则优先已验证蜂窝，再退回其它已验证非 VPN 网络。 */
  private static Network pickUpstream(ConnectivityManager cm, Network wifi) {
    if (cm == null) return null;
    try {
      if (wifi != null) {
        if (usable(cm.getNetworkCapabilities(wifi))) return wifi;
      }
      Network fallback = null;
      for (Network n : cm.getAllNetworks()) {
        if (n.equals(wifi)) continue;
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        if (!usable(c)) continue;
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return n;
        if (fallback == null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) fallback = n;
      }
      return fallback;
    } catch (Throwable t) {
      return null;
    }
  }

  private void bindToUpstream(Socket s) {
    Network up = pickUpstream(cm, pickWifi(cm));
    if (up == null) return;
    try { up.bindSocket(s); } catch (Throwable ignore) { }
  }

  private void bindToUpstream(DatagramSocket s) {
    Network up = pickUpstream(cm, pickWifi(cm));
    if (up == null) return;
    try { up.bindSocket(s); } catch (Throwable ignore) { }
  }

  /** 把本进程默认网络绑到 Wi-Fi：监听 socket 及其 accept 出的回包都从 Wi-Fi 走。 */
  private void bindProcessToWifi() {
    if (cm == null) return;
    Network wifi = pickWifi(cm);
    try {
      cm.bindProcessToNetwork(wifi);
    } catch (Throwable t) {
      Log.w(TAG, "bindProcessToNetwork failed: " + t.getClass().getSimpleName());
    }
  }

  private void registerWifiCallback() {
    if (cm == null) return;
    try {
      wifiCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
          mainHandler.post(new Runnable() {
            @Override public void run() { bindProcessToWifi(); }
          });
        }
        @Override public void onLost(Network network) {
          mainHandler.post(new Runnable() {
            @Override public void run() { bindProcessToWifi(); }
          });
        }
      };
      NetworkRequest req = new NetworkRequest.Builder()
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .build();
      cm.registerNetworkCallback(req, wifiCallback);
    } catch (Throwable t) {
      Log.w(TAG, "register network callback failed: " + t.getClass().getSimpleName());
    }
  }

  @Override public void onCreate() {
    super.onCreate();
    createChannel();
    cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
    registerWifiCallback();
  }

  private void createChannel() {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (nm == null) return;
    NotificationChannel ch = new NotificationChannel(CHANNEL, "FeedBooster 服务端", NotificationManager.IMPORTANCE_LOW);
    ch.setShowBadge(false);
    ch.setDescription("多路径隧道服务运行状态");
    nm.createNotificationChannel(ch);
  }

  private Notification buildNotification(String text) {
    Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent pi = PendingIntent.getActivity(this, 0, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Notification.Builder b = new Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle("FeedBooster")
        .setContentText(text)
        .setContentIntent(pi)
        .setOngoing(true)
        .setShowWhen(false)
        .setCategory(Notification.CATEGORY_SERVICE);
    return b.build();
  }

  private void startForegroundCompat(Notification n) {
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    } else {
      startForeground(NOTIFY_ID, n);
    }
  }

  private void updateNotification(Notification n) {
    try {
      NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(NOTIFY_ID, n);
    } catch (Throwable ignore) { }
  }

  private void acquireLocks() {
    try {
      if (wakeLock == null) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FeedBooster:server");
        wakeLock.setReferenceCounted(false);
      }
      if (!wakeLock.isHeld()) wakeLock.acquire();
    } catch (Throwable t) {
      Log.w(TAG, "wake lock failed: " + t.getClass().getSimpleName());
    }
    try {
      if (wifiLock == null) {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
          wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FeedBooster:server");
          wifiLock.setReferenceCounted(false);
        }
      }
      if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
    } catch (Throwable t) {
      Log.w(TAG, "wifi lock failed: " + t.getClass().getSimpleName());
    }
  }

  private void releaseLocks() {
    try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignore) { }
    try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignore) { }
  }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    // 先满足前台服务 5 秒内 startForeground 的要求，配置校验与启动放在后面。
    try {
      startForegroundCompat(buildNotification("正在启动…"));
    } catch (Throwable t) {
      Log.w(TAG, "startForeground failed: " + t.getClass().getSimpleName());
    }

    SharedPreferences p = prefs(this);
    int port = p.getInt(KEY_PORT, DEFAULT_PORT);
    String token = p.getString(KEY_TOKEN, "");
    if (intent != null) {
      if (intent.hasExtra(EXTRA_PORT)) {
        int np = intent.getIntExtra(EXTRA_PORT, port);
        if (np >= MIN_PORT && np <= MAX_PORT) {
          port = np;
          p.edit().putInt(KEY_PORT, np).apply();
        }
      }
      if (intent.hasExtra(EXTRA_TOKEN)) {
        String nt = intent.getStringExtra(EXTRA_TOKEN);
        if (validToken(nt)) {
          token = nt;
          p.edit().putString(KEY_TOKEN, nt).apply();
        }
      }
    }

    String error = "";
    if (!validToken(token)) {
      error = "未配置访问令牌，请打开 FeedBooster 填写并保存";
    } else if (port < MIN_PORT || port > MAX_PORT) {
      error = "端口需在 1024–65535 之间";
    }

    // 先绑 Wi-Fi 再建监听：accept 出来的 socket 的回包才会从 Wi-Fi 走。
    bindProcessToWifi();

    synchronized (TunnelService.class) {
      if (error.isEmpty()) {
        activePort = port;
        String sig = port + "|" + token;
        TunnelServer s = server;
        if (s == null || !s.isRunning() || !sig.equals(activeSig)) {
          if (s != null) {
            try { s.close(); } catch (Throwable ignore) { }
          }
          try {
            TunnelServer ns = new TunnelServer("0.0.0.0", port, token, binder);
            ns.start();
            server = ns;
            activeSig = sig;
            lastError = "";
          } catch (Throwable t) {
            server = null;
            activeSig = "";
            error = "启动失败：" + t.getClass().getSimpleName()
                + (t.getMessage() == null ? "" : "（" + t.getMessage() + "）");
            Log.w(TAG, "server start failed", t);
          }
        }
      } else {
        // 配置无效：确保旧实例停掉，避免用旧配置继续跑。
        if (server != null) {
          try { server.close(); } catch (Throwable ignore) { }
          server = null;
          activeSig = "";
        }
      }
    }

    if (!error.isEmpty()) lastError = error;
    else lastError = "";

    acquireLocks();
    if (error.isEmpty() && isRunning()) startDiscovery();
    else stopDiscovery();
    String text;
    if (!error.isEmpty()) {
      text = "未运行：" + error;
    } else {
      text = "监听 0.0.0.0:" + activePort + " · 会话 " + sessions() + " · 令牌校验开";
    }
    updateNotification(buildNotification(text));
    return START_STICKY;
  }

  @Override public void onDestroy() {
    stopDiscovery();
    synchronized (TunnelService.class) {
      if (server != null) {
        try { server.close(); } catch (Throwable ignore) { }
        server = null;
        activeSig = "";
      }
      lastError = "服务已停止";
    }
    try {
      if (cm != null && wifiCallback != null) cm.unregisterNetworkCallback(wifiCallback);
    } catch (Throwable ignore) { }
    wifiCallback = null;
    try { if (cm != null) cm.bindProcessToNetwork(null); } catch (Throwable ignore) { }
    releaseLocks();
    try {
      if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
      else stopForeground(true);
    } catch (Throwable ignore) { }
    super.onDestroy();
  }

  /** 局域网发现响应线程：只回答固定询问串，回包只含服务名与监听端口（无令牌）。 */
  private void startDiscovery() {
    Thread old = discoveryThread;
    if (old != null && old.isAlive()) return;
    discoveryRunning = true;
    Thread t = new Thread(new Runnable() {
      @Override public void run() { discoveryLoop(); }
    }, "feedbooster-discovery");
    t.setDaemon(true);
    discoveryThread = t;
    t.start();
  }

  private void stopDiscovery() {
    discoveryRunning = false;
    DatagramSocket s = discoverySocket;
    if (s != null) {
      try { s.close(); } catch (Throwable ignore) { }
    }
    discoverySocket = null;
  }

  private void discoveryLoop() {
    DatagramSocket sock = null;
    try {
      sock = new DatagramSocket(null);
      sock.setReuseAddress(true);
      sock.bind(new InetSocketAddress(DISCOVERY_PORT));
      sock.setSoTimeout(1000);
      discoverySocket = sock;
      byte[] buf = new byte[512];
      while (discoveryRunning) {
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        try {
          sock.receive(p);
        } catch (SocketTimeoutException e) {
          continue;
        } catch (Throwable t) {
          if (!discoveryRunning) break;
          continue;
        }
        String msg = new String(p.getData(), p.getOffset(), p.getLength(),
            java.nio.charset.StandardCharsets.UTF_8).trim();
        if (!DISCOVERY_MAGIC.equals(msg) || !isRunning()) continue;
        String reply = "{\"ok\":true,\"service\":\"feedbooster\",\"port\":" + listeningPort() + "}";
        byte[] out = reply.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
          sock.send(new DatagramPacket(out, out.length, p.getAddress(), p.getPort()));
        } catch (Throwable ignore) { }
      }
    } catch (Throwable t) {
      Log.w(TAG, "discovery unavailable: " + t.getClass().getSimpleName());
    } finally {
      if (sock != null) try { sock.close(); } catch (Throwable ignore) { }
      if (discoverySocket == sock) discoverySocket = null;
    }
  }

  @Override public void onTaskRemoved(Intent rootIntent) {
    // 从最近任务划掉时保持运行；START_STICKY + 前台服务由系统重建。
  }

  @Override public IBinder onBind(Intent intent) {
    return null;
  }
}
