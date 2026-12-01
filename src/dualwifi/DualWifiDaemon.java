package dualwifi;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Looper;
import android.os.Handler;
import android.os.PowerManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.ScanResult;
import android.net.MacAddress;
import android.net.wifi.WifiManager;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 双 WiFi 常驻守护，默认自动选网，支持 WebUI 选择网络和频段。
 * 守护不读也不保存 Wi-Fi 密码；配网凭据由 Android 管理。
 * 建链用 requestNetwork + NetworkCallback 并常驻持有（实测 PendingIntent 会被收回）。
 */
public final class DualWifiDaemon {
  private static final String TAG = "DualWifi";
  // 状态与偏好不能放在模块目录里面：KernelSU 重装或升级时整目录被替换，
  // 用户点选的网络和开关会一起消失（2026-11-28 整包安装实测：preferences.json 直接没了）。
  // 放到 /data/adb 下，模块版本怎么换都不动它；卸载由 uninstall.sh 清理。
  private static final String STATE_DIR = "/data/adb/dualwifi";

  // 内置规则（不对外开放，避免两份真源）：
  // 频段: 1=2.4G, 2=5G；RSSI 门槛从 config 由 shell 传入系统属性，读不到用默认。
  private static final int BAND_2G = 1;
  private static final int BAND_5G = 2;
  // 唯一真源 = config.sh；守护直接读它，不经系统属性中转（避免两份真源）。
  private static final int MIN_RSSI = readIntConf("DUALWIFI_MIN_RSSI", -70);
  // 点选过的接入点只加这么多 dB 权重，不做绝对第一：实测点选的那条会衰减、甚至时有时无，
  // 绝对优先会拿 -73 的发单白等 25 秒超时，而同一 SSID、同一频段、-59 的那条要等冷却结束才轮上。
  private static final int PINNED_BONUS_DB = 8;
  private static final long SCAN_MS = readIntConf("DUALWIFI_SCAN_INTERVAL", 20) * 1000L;
  private static final boolean NOTIFY = "1".equals(readConf("DUALWIFI_NOTIFY", "1"));
  // 建链等待上限 45 秒——等的不是"协商"，是"系统扫够两轮"。
  // 系统受理申请后调 forceConnectivityScan，此后每 20 秒才重扫一次（periodic timer），
  // 而双接口抢射频时扫描会被驱动掐断（error -7），第一次常常只回一两条、
  // 拿不到目标 2.4G，只能等下一轮。2026-11-28 19:38:56 发单 → 19:38:59 判无候选
  // → 19:39:19 才选中并建成，用了 23 秒，正好是第 2 轮扫描。
  // 早先定 30 秒是以为"3 秒就该通、慢的都算异常"；降到 30 之后，凡是要等第 2 轮的单必然超时
  // （19:32:56 那单两轮都空，30 秒一到就被撤回）。45 秒才容得下两轮完整扫描。
  private static final long REQUEST_TIMEOUT_MS = 45000L;
  // 重写多链路模式后留给系统刷新内部状态的时间：写完立刻发单仍会被吞（实测）。
  private static final long MODE_REWRITE_SETTLE_MS = 5000L;
  // 退避台阶：失败 1/2/3 次分别等这么久。
  // 单次申请能成是概率事件（实测约 1/3）：那 45 秒里系统扫的几轮都有可能被射频掐断，
  // 撞上"射频空闲的那一轮"才成。所以失败不是"信号不行"，而是"这一轮运气不好"，
  // 重试本身就是唯一的解法，退避就等于白白少一次机会。
  // 原来 20/40/60 秒再叠上 45 秒等待，一次挫败要熬 65~105 秒；现在失败后几乎立刻再来。
  // 不担心请求堆积：每次超时都先 releaseCurrent() 撤单，系统侧同时只有一张。
  private static final long[] BACKOFF_STEPS_MS = {1000L, 2000L, 5000L};
  // 守护先触发扫描，等 2 秒再读；Age 只作观察和日志，不拿它否决缓存。
  private static final long SCAN_SETTLE_MS = 2000L;
  // 切到 mode=2 后要让 wificond 把第二个 STA 接口建出来再发申请单；
  // 切完立刻 request 会因接口未就绪而空等 25 秒，这是此前成功率低的主因。
  private static final long STA_READY_MS = 1500L;
  // 并发模式只能取 2：本机 ROM 的多链路工厂只处理 2=MULTI_AP；1=DBS 的请求它收下后从不匹配
  // （实测 mode=1 下请求 100% 静默超时，且 wlan1 永不出现）；0 是关闭。
  // 这段注释先后写错过两次，两次都别再照着做：
  //   ① "mode=2 会把扫描限制在主网频段、2.4G 扫不到，所以扫描前必须临时降到 0"——
  //      不成立。mode=2 下 18:16 扫到过 4 条 2.4G；19:39:19 更是在 mode=2 上直接建成了
  //      BSSID 43:e3 / 2462MHz 的第二条链路。mode 从不限制扫描频段。
  //   ② "2.4G 扫不到是那些接入点当时不广播、太远"——也不对，那只是表象。19:52 抓到的实况是：
  //      ScanSettings 要的就是全频段（band:24Ghz & 5Ghz(DFS incl)…，频率表 2412~2462 全在），
  //      但发起后 1 毫秒就被驱动掐断（NL80211_CMD_SCAN_ABORTED → wificond Scan aborted
  //      → error -7），只回 2 个 BSS。掐断它的是射频：两条链路同时在线时，
  //      一套射频要分时服务两个接口，全信道扫描抢不到独占时间，驱动直接放弃。
  //      （对照：关掉多链路让 wlan1 消失后，同一条 start-scan 立刻成功，Age 4.9 秒。）
  // 所以"为了扫描去动 mode"依然毫无意义——频繁 0→2 会刷新系统内部状态，
  // 把正在协商的申请单静默吞掉（17:31 那次超时就是这么来的）。
  private static final int TARGET_MODE = 2;

  private static ConnectivityManager cm;
  private static WifiManager wifi;
  private static PowerManager power;
  private static Context ctx;
  // 持一把高性能 WifiLock 让无线接口在息屏期间保持活跃。
  // 息屏后系统会把 WLAN 送进省电并挂起，扫描被强制打断（Scan aborted -7）→ 第二链路必然超时。
  // 注意 -7 有两个来源：息屏省电，和亮屏时双接口抢射频（后者见 TARGET_MODE 的注释）。
  // 这把锁只解决前一个，别指望它治"亮屏也连不上"。
  private static WifiManager.WifiLock wifiLock;
  private static Network primaryNetwork;
  private static boolean primaryPortal, primaryValidated;
  private static boolean validated;
  private static Preference secondPref = new Preference("", 0);
  private static String portalResult = "";
  private static long portalTs;
  private static String lastState = "STARTING", lastSsid = "", lastNote = "";
  /** 上次记"息屏保持"日志的时刻。只在状态切换时记的话，"安静地保持在息屏"
   *  和"进程根本没在跑"在日志上长得一模一样，排查时分不开。 */
  private static long lastHoldLogAt = 0;
  private static int lastBand;
  private static Handler handler;
  private static final AtomicReference<Network> secondary = new AtomicReference<Network>();
  /** 当前副链的建成时刻（elapsedRealtime），用于"查不到能力"的宽限期。 */
  private static volatile long secondaryUpAt = 0;
  /** 连续多少轮"系统不认这个网络句柄"。单次可能正好撞上系统刷新，连续两轮才算数。 */
  private static int capsGoneRounds = 0;
  private static final int CAPS_GONE_ROUNDS = 2;
  private static final long CAPS_GRACE_MS = 20000L;
  private static final AtomicReference<ConnectivityManager.NetworkCallback> heldCb =
      new AtomicReference<ConnectivityManager.NetworkCallback>();
  private static final AtomicReference<String> currentSsid = new AtomicReference<String>("");
  private static final AtomicReference<Integer> currentBand = new AtomicReference<Integer>(0);
  // 门户登录会过期：过期时链路对象还在，只是 capability 从 VALIDATED 变成 CAPTIVE_PORTAL。
  private static final AtomicBoolean portalNeeded = new AtomicBoolean(false);
  private static final AtomicBoolean requesting = new AtomicBoolean(false);
  // 成功提醒去重：一次建链只提醒一次；断开后清掉，下次重连再提醒。
  private static final AtomicBoolean upNotified = new AtomicBoolean(false);
  // wificond 僵死自愈：扫描缓存全是 >1000s 时说明扫描服务卡死，杀掉让它自启。
  private static long lastWificondKill = 0;
  private static String primarySsid = "", primaryBssid = "", secondaryBssid = "";
  // 已发单、系统还没回话的目标接入点。面板要能在"协商中"这一段时间里认出
  // "我等的是不是你点的那一条"，否则只能看到一个查不到任何东西的状态文件。
  private static String targetBssid = "";
  private static int primaryBand = 0;
  private static int failStreak = 0;
  // 接入点冷却必须分两种，混成一个就会自己把自己锁死：
  //   硬失败——系统明确拒绝（onUnavailable）、或"onAvailable 但没有第二接口"的假成功：
  //     这个接入点真的不能要，冷却 90 秒。
  //   软错过——申请静默超时。绝大多数时候不是这个接入点坏了，而是那 45 秒里系统扫的三轮
  //     都被射频掐断、根本没把它带回候选（2026-11-28 19:57 实测：45 秒三轮全 No candidate，
  //     紧接着无副链时手动扫一次，它 Age 4 秒、信号 -62，好好的）。
  //     这种只冷却 MISS 秒，让同一轮别立刻重选同一个；连错 3 次才升级成硬失败。
  // 曾经的实况：一次超时就按 90 秒硬冷却，把校园网 2.4G 的三个接入点全排空，
  // 日志刷"only cooling candidates → wait out cooldown"，表现就是"明明有信号却一直不出链路"。
  private static final Map<String, Long> bssidFailAt = new HashMap<String, Long>();
  private static final Map<String, Long> bssidMissAt = new HashMap<String, Long>();
  private static final Map<String, Integer> bssidMissCount = new HashMap<String, Integer>();
  private static final long BSSID_COOLDOWN_MS = 90000L;
  private static final long BSSID_MISS_COOLDOWN_MS = 8000L;
  private static final int SOFT_MISS_PROMOTE = 3;
  // 「系统已判定密码失效」这个结论只用来提示，不能变成永久拦截：
  // 每这么多轮（一轮 30 秒 ≈ 5 分钟）放行一次真实申请，避免判据误判把链路锁死。
  private static int credentialBlockRound = 0;
  private static final int CREDENTIAL_FORCE_EVERY = 10;
  // pick() 因为"唯一候选都在冷却"返回 null 时置真：这一轮没得连，下一轮该等久一点，
  // 不必每 6 秒去读一次扫描缓存。
  private static boolean pickBlockedByCooldown;
  // 失败退避与降频扫描的时间基准（elapsedRealtime，不受系统时间改动影响）。
  private static long lastFailAt = 0;
  // 上次主动触发扫描的时刻：选网失败时用它节流，避免每轮都重扫。
  private static long lastScanAt = 0;
  // 上次常规节奏跑 cycle 的时刻，用于让"亮屏立刻重连"不要在定时器刚跑完后重复排一次。
  private static long lastTickCycleAt = 0;
  // 候选池：扫描是采样不是快照，单轮结果必然残缺（见 readScanResults 里的说明）。
  // 扫到过就记住，超过 TTL 没再出现才淘汰，选网一律从池里取。
  private static final Map<String, Scan> pool = new HashMap<String, Scan>();
  private static final Map<String, Long> poolSeen = new HashMap<String, Long>();
  private static final long POOL_TTL_MS = 180000L;

  public static void main(String[] args) {
    Looper.prepare();
    // 第一件事就是留下自己的 PID：面板判"服务在不在"只能靠它。
    // 原来靠 pgrep -f 匹配命令行，在这台机器上根本不可靠——实测
    // `pgrep -f 'DualWifiDaemon$'` 恒失败（toybox 把 cmdline 的尾 NUL 当空格，
    // `$` 锚不上），去掉锚定又会命中 pgrep 自己的命令行（同样含这串字符），
    // 两条路一条恒假、一条恒真，都没有可用性。PID 文件是唯一说得清的判据。
    writePid();
    handler = new Handler(Looper.myLooper());
    try {
      Class<?> at = Class.forName("android.app.ActivityThread");
      Object thread = at.getMethod("systemMain").invoke(null);
      ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
      cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
      wifi = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
      power = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
      holdWifiLock();
      registerScreenOn(ctx);
      handler.post(checkPortal);
      log("daemon start uid=" + android.os.Process.myUid()
          + " minRssi=" + MIN_RSSI + " scanMs=" + SCAN_MS + " notify=" + NOTIFY
          // 熄屏判断全靠 power，它要是不为 null 又恒报"亮着"，整套息屏保护就是死的：
          // 熄屏照样发单 → 系统不处理 → 45 秒超时 → 重发，用户看到的就是"反复重连"。
          // 原来这里不打印，排查时只能猜，所以启动时就把它的状态摊开。
          + " power=" + (power == null ? "null" : (power.isInteractive() ? "interactive" : "asleep")));
      // 启动不先降 mode=0：这里降 0、紧接着 ensureTarget 又升 2，两次写只隔不到一秒，
      // 系统内部要多链路状态刷新时赶不上，之后所有申请单都被静默吞掉（实测这一抖动能让
      // 副链连续失败 3 分钟，手动把 0→2 重写一遍立刻就成）。模式只在真正需要时写：
      // 选网阶段降 0（已有 12 秒停留），建链阶段升 2。
      handler.post(tick);
      Looper.loop();
    } catch (Throwable t) {
      log("FATAL " + t);
      t.printStackTrace();
    }
  }

  /** 息屏不掉线的关键：高性能 WifiLock 会阻止系统在息屏/待机时把 WLAN 挂起。
   *  没有它，任何"息屏后再建第二条链路"的尝试都会被系统的扫描取消打断。 */
  private static void holdWifiLock() {
    try {
      wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "cf:dualwifi");
      wifiLock.setReferenceCounted(false);
      wifiLock.acquire();
      log("wifi lock acquired (high perf)");
    } catch (Throwable t) {
      // 拿不到锁不算致命：只是息屏期建链成功率下降，不能因此不启动守护。
      log("wifi lock failed " + t.getClass().getSimpleName());
    }
  }

  /** 亮屏立刻重建：Doze 会推迟定时器、挂起 WLAN、把扫描打断（Scan aborted -7），
   *  靠 20 秒轮询的话用户亮屏后要干等；监听亮屏才能做到"解锁就已经连上"。 */
  private static void registerScreenOn(Context ctx) {
    try {
      android.content.IntentFilter filter =
          new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON);
      ctx.registerReceiver(new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, android.content.Intent intent) {
          failStreak = 0;          // 休眠期间的失败不算数，立刻解除退避
          lastFailAt = 0;
          // 注册监听时系统可能立刻回放一次亮屏，和常规定时器撞在 1 秒内，
          // 结果是同一个周期连跑两遍、连排两张申请单。刚跑过就不要再排。
          long now = android.os.SystemClock.elapsedRealtime();
          if (now - lastTickCycleAt < 5000) {
            log("screen on → cycle just ran, skip");
            return;
          }
          log("screen on → retry now");
          scheduleCycle(1000);
        }
      }, filter, Context.RECEIVER_EXPORTED);
      log("screen receiver registered");
    } catch (Throwable t) {
      log("screen receiver failed: " + t.getClass().getSimpleName());
    }
  }

  private static final Runnable tick = new Runnable() {
    @Override public void run() {
      // 定时器只负责节奏，绝不碰 multi-internet 模式：
      // 模式只有一个写入口（ensureTarget），两个地方都写就会出现
      // "刚设 mode=2 建链，下一秒被定时器改回 mode=0 把接口拆掉"。
      // 用户点选由 checkPortal（每秒一轮）负责即时响应，这里不再重复判断偏好——
      // 两处都响应会让同一个周期连跑两遍、连排两张申请单（实测）。
      lastTickCycleAt = android.os.SystemClock.elapsedRealtime();
      scheduleCycle(SCAN_SETTLE_MS);
      handler.postDelayed(this, SCAN_MS);
    }
  };

  private static final AtomicBoolean cycling = new AtomicBoolean();
  // 同一时刻只允许一张"待执行的周期"。常规定时器、亮屏广播、失败重扫、冷却等待都会
  // 请求跑一轮；各排各的会出现同一秒跑两遍、间隔被压到 2~5 秒（实测 14:44 那段）。
  // 所有请求统一走 scheduleCycle：谁先排谁生效，后到的直接合并。
  private static final AtomicBoolean cycleScheduled = new AtomicBoolean();

  private static void scheduleCycle(long delayMs) {
    if (!cycleScheduled.compareAndSet(false, true)) return;
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        cycleScheduled.set(false);
        cycleOnce.run();
      }
    }, delayMs);
  }

  private static final Runnable cycleOnce = new Runnable() {    @Override public void run() {
      // 心跳先写，位置在所有 return 之前：进程活着不等于在干活。
      // 2026-11-28 20:22 那个守护卡在一条 su 通知命令上，进程又活了三小时，
      // 日志和状态文件全都停在那一刻，掉线也不会重连；而 wlan1 靠系统自己活着，
      // 从外面看一切正常。面板靠这个文件的新鲜度判断它还在不在干活。
      heartbeat();
      // 同一个周期可能被两条路径同时排进来（常规定时器 + "用户刚点选"），
      // 实测会出现同一秒连跑两遍 cycle、连排两张申请单。只允许一个在跑。
      if (!cycling.compareAndSet(false, true)) return;
      try { cycle(); } catch (Throwable t) { log("cycle err " + t); } finally { cycling.set(false); }
    }
  };

  /** 一个完整周期：读系统数据 → 取交集 → 选网 → 建链/重建。
   *  每轮都要维持目标链路：副链掉线后必须自己回来，不能等用户再去点一次界面。 */
  private static void cycle() {
    cycle(readPreferences());
  }

  /** changed 由调用方判断：checkPortal 已经读过偏好，不能在这里重复读（读到的是已更新的值）。 */
  private static void cycle(boolean changed) {
    readPrimary();
    if (changed) {
      // 只有用户换了目标（SSID/频段/接入点）才释放旧链路。
      // 这里不再把模式降到 0：释放回调后已无申请单，降模式纯属多余，
      // 反而会让系统在 0↔1 之间反复重启并发能力，请求必然赶不上就绪。
      // 重复点同一目标时 already-UP 的链路必须原样保留，否则一拆一建就是"开一个关一个"。
      releaseCurrent();
      log("target changed → release old link");
    }
    if (secondary.get() != null) { sampleStatus(); return; }
    ensureTarget();
  }

  /** 把"副链相关的全部状态"一次性归零。
   *  「主动撤单」(releaseCurrent) 和「被动丢链」(markLost) 清的是同一批东西，
   *  各写一半必然出"secondary 空了、requesting 还是 true"这种死结——
   *  那样下一轮永远不发单，看起来就是"怎么都不连"。所以只留这一份。 */
  private static void clearSecondaryState() {
    secondary.set(null);
    secondaryUpAt = 0;
    capsGoneRounds = 0;
    currentSsid.set("");
    currentBand.set(0);
    secondaryBssid = "";
    targetBssid = "";
    portalNeeded.set(false);
    upNotified.set(false);
    validated = false;
    requesting.set(false);
  }

  /** 副链没了的统一收尾：回调报 onLost 和"巡检发现系统已经不认它"都走这里。
   *  先走 releaseCurrent（撤掉回调 + 清状态），再记日志/通知/写状态——
   *  撤回调这一步不能省：留着注册的话，之后系统真把它彻底拆掉时会再来一次 onLost，
   *  heldCb 还指向它，于是又判一次丢失、再弹一次"已断开"，用户看到的就是反复。 */
  private static void markLost(String why) {
    releaseCurrent();
    log("link lost: " + why);
    // 通知栏里那条"已连接"必须跟着改口，否则断链后它还会骗人说两条都在。
    notifyOnce("dualwifi_up", "双WiFi已断开", "第二条链路已断开，正在自动重连");
    writeStatus("LOST", "", 0, "");
  }

  private static void sampleStatus() {
    readPrimary();
    Network link = secondary.get();
    // cycle() 只在 secondary != null 时调这里；真的为空就直接退出，不要写状态。
    // 副链为空的原因（扫到什么、差多少 dB、是不是未保存）只有 ensureTarget 知道，
    // 在这里补一句空字符串会把它刚写好的解释冲掉——同一个状态两处写，必然有一处是错的。
    if (link == null) return;
    NetworkCapabilities caps = cm.getNetworkCapabilities(link);
    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
      // 句柄还在、系统已经不认它了 —— 这正是"回调没来、链路其实早就没了"的样子。
      // 原来这里直接 return，什么都不做也不写状态，于是状态永远停在 UP：
      // 2026-11-29 01:31:36 系统断开 wlan1（reason=3），守护 12 分钟毫无反应，
      // 面板一直说"已连接"，直到手动重启守护才恢复。断链本身不可怕，
      // 可怕的是"断了但谁都不知道"。所以这里必须当作丢失处理，并且留日志。
      if (secondaryUpAt > 0
          && android.os.SystemClock.elapsedRealtime() - secondaryUpAt < CAPS_GRACE_MS) return;
      if (++capsGoneRounds < CAPS_GONE_ROUNDS) {
        log("secondary capabilities empty (round " + capsGoneRounds + ") → watch one more");
        return;
      }
      markLost("system no longer reports capabilities");
      return;
    }
    capsGoneRounds = 0;
    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
      portalNeeded.set(true);
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else if (portalNeeded.get() && !validated) {
      // Keep a known captive session stable while Android capabilities are temporarily incomplete.
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else {
      portalNeeded.set(false);
      writeStatus(validated ? "UP" : "CHECKING", currentSsid.get(), currentBand.get(), "");
    }
  }

  /** 没有副链时尝试建一条。失败按指数退避，避免弱信号下每 20 秒打一次申请风暴。 */
  private static void ensureTarget() {
    // 一次申请未出结果前不要重复发单；超时由 request() 自己撤回。
    if (requesting.get()) return;
    // 模式位先摆正，跟屏幕亮不亮无关：重启后它复位成 0，摆正要真的走一遍 0→2 再等 5 秒。
    // 等到亮屏时才做，用户拿起手机看到的就是"亮屏后还要干等十几秒才连上"——
    // 开机时屏幕本来就是灭的，等于每次都白等。息屏这里只是摆正模式位，不发任何建链请求。
    // （下面发单前还会再确认一次：中间隔着扫描，模式可能被 Wi-Fi 关开或别的东西复位。）
    final int bootMode = systemMode();
    if (bootMode >= 0 && bootMode != TARGET_MODE) {
      log("system mode=" + bootMode + " ≠ " + TARGET_MODE + " → rewrite, retry after settle");
      rewriteMode();
      return;
    }
    // 息屏（Doze）时系统**根本不处理**第二条链路的申请：同一目标、同样参数，
    // 亮屏发单 2 秒建成，Doze 下发单 30 秒零回调（2026-11-28 实测三轮）。
    // 所以"没建成时在息屏里照样发单"只会攒失败、进冷却；用户一亮屏恰好卡在冷却里，
    // 表现就是"开机之后怎么都不连"。已建成则照旧保持——WiFiLock 让接口不进省电；
    // 万一断了，也等亮屏再补，亮屏广播会立刻触发一轮。
    if (secondary.get() == null && power != null && !power.isInteractive()) {
      long holdNow = android.os.SystemClock.elapsedRealtime();
      if (!"SCREEN_OFF".equals(lastState) || holdNow - lastHoldLogAt > 300000L) {
        log("screen off & no secondary → hold until screen on");
        lastHoldLogAt = holdNow;
        writeStatus("SCREEN_OFF", "", 0, "息屏暂停，亮屏后自动连接");
      }
      return;
    }
    long now = android.os.SystemClock.elapsedRealtime();
    // 刚触发过扫描：等它回来再判。一次扫描 4–6 秒才开始回填，
    // 这段窗口里读到的是上一批结果，判也判不出新东西。
    if (lastScanAt > 0 && now - lastScanAt < 6000) return;
    Saved saved = readSavedNetworks();
    Map<String, Scan> scan = readScanResults();// cmd wifi list-scan-results（顺带更新 scanAllStale）
    healWificondIfStale();                    // 扫描缓存全 >1000s 说明 wificond 卡死，自愈
    log("cycle saved=" + saved.ssids.size() + " scan=" + scan.size()
        + " primary=" + primarySsid + "/" + primaryBand + " secondary=-");

    // 目标频段 = 主网互补（主网 5G→挑 2.4G，主网 2.4G→挑 5G）；主网未知时默认 2.4G。
    int wantBand = primaryBand == BAND_5G ? BAND_2G : primaryBand == BAND_2G ? BAND_5G : BAND_2G;
    String pinnedBssid = secondPref.bssid;
    // 用户点选的接入点连续两次没建成，就这一轮别再 pin 着它。
    // pin 的意思是"优先试用户选的那个"，不是"死磕它"：被 pin 的候选信号门限会放宽 10dB
    // （-70 → -80），于是 -72dBm 的单照样发出去，而系统对多链路候选有自己的门限
    // （实测 -61 被选中、-72 直接丢，日志里 Candidate 出现了却没有 secondaryCmmCandidate），
    // 结果每轮都发一张注定失败的单、白等 45 秒，下一轮还照样 pin 着它——这就是
    // "我点了这个网络，却一直连不上"的死循环。放开之后 pick 按 RSSI 选这个网络里最强的接入点，
    // 用户要的本来就是"这个网络的第二条链路"。
    if (!pinnedBssid.isEmpty() && missedTimes(pinnedBssid) >= 2) {
      log("pinned bssid " + pinnedBssid + " missed " + missedTimes(pinnedBssid)
          + " times → unpin this round, pick by rssi");
      pinnedBssid = "";
    }
    if (secondPref.band != 0 && secondPref.band != primaryBand) {
      wantBand = secondPref.band;
    } else if (secondPref.band != 0) {
      // 点选时的频段就是当时的主网频段？说明主网后来换频段了（界面现在只列互补频段，
      // 这种撞车只可能来自用户在系统设置里换网）。这条偏好已经失效，但不必停住：
      // 停住会让双链一直缺一条，直到用户再点一次。按互补频段继续挑，并丢掉旧接入点
      // （它属于旧频段，在新的目标频段上不可能匹配）。
      log("pref band=" + secondPref.band + " now equals primary=" + primaryBand
          + " → use complementary band " + wantBand + " and drop pinned bssid");
      pinnedBssid = "";
    }
    final Candidate best = pick(saved, scan, wantBand, pinnedBssid);
    if (best == null) {
      if (pickBlockedByCooldown) {
        // 这一轮没得连（唯一候选刚失败），不用每 6 秒去读一次缓存，等冷却快过去再试。
        writeStatus("BACKOFF", "", 0, "接入点刚失败，冷却后再试");
        scheduleCycle(15000);
        return;
      }
      // 本轮扫描里没有候选。分两种情况：池子里最近出现过（采样漏了，扫一次还能等到），
      // 或者压根没出现过（这个频段现在真的没网络）。
      // 扫描与多链路模式无关（mode=2 下实测一次扫描 2.4G/5G 同时返回），
      // 这里不降 mode：频繁改模式会让系统内部状态刷新不过来、把申请单静默吞掉。
      boolean seenRecently = poolHasBand(wantBand, saved);
      if (now - lastScanAt > 15000) {
        lastScanAt = now;
        runCmd("cmd wifi start-scan");
        writeStatus("SCANNING", "", 0, "正在扫描 " + bandName(wantBand) + "，稍后自动连接");
        log("scan for band " + wantBand + (seenRecently ? " (missed in this sample)" : " (nothing seen)"));
        scheduleCycle(6000);
        return;
      }
      // 刚扫过还是没有：只有"这个频段确实没有网络"才算一次失败，采样漏掉不算。
      if (!seenRecently) {
        failStreak++;
        lastFailAt = now;
      }
      boolean autoMode = secondPref.bssid.isEmpty();
      BandReport rep = bandReport(scan, wantBand, saved, secondPref.bssid);
      // 只有"用户点的那条还在扫描结果里"才算他明确在等它。它已经扫不到了还继续说
      // "所选接入点信号不足"，用户就永远不知道旁边还有一条能用的——
      // 2026-11-29 02:16 实测：偏好里钉着 43:e3（早已扫不到），而 -59 的 a3 就在旁边，
      // 面板却只说"信号不足"。扫不到就退回自动口径，把"附近有什么"说出来。
      if (!rep.pinnedSeen) autoMode = true;
      writeStatus("NO_CANDIDATE", "", 0, autoMode
          ? noCandidateNote(rep, wantBand) : "所选接入点当前信号不足，已暂停重试");
      if (autoMode) maybeHintUsable(rep, wantBand);
      return;
    }
    // 有候选了：连续的"没候选"计时归零，下次缺链要重新从零算起。
    noCandidateSince = 0;
    // 连续失败时，这一轮扫到的接入点多半只是采样残留。系统发单只认当前扫描缓存
    // （池子里记着的发不出去），所以先重扫一次，让缓存吐出同频段的其它接入点再挑。
    if (failStreak >= 2 && now - lastScanAt > 10000) {
      lastScanAt = now;
      runCmd("cmd wifi start-scan");
      writeStatus("SCANNING", "", 0, "正在重新扫描 " + bandName(wantBand) + "，换个接入点再试");
      log("failStreak=" + failStreak + " → rescan before re-request");
      scheduleCycle(6000);
      return;
    }
    // 有候选了，但上一轮刚失败：按退避等一会，避免弱信号下反复发单超时。
    // 放在选网之后，退避期不会耽误扫描，亮屏后也能第一时间看到新候选。
    if (failStreak > 0 && now - lastFailAt < backoffMs()) {
      writeStatus("BACKOFF", "", 0, "第 " + failStreak + " 次未建成，稍后自动重试");
      return;
    }
    // 失败过一次之后才查凭据：查一次要跑一遍 dumpsys（约 1 秒），首次没失败过就不必付这个成本。
    // 一旦确认是凭据失效，就**不要再发单**——发出去也是一张注定没有候选的单，
    // 只会再白等 30 秒，还会让界面看起来像"网络有问题"而不是"密码错了"。
    // 判据只用来"提示"，绝不能变成锁：每 CREDENTIAL_FORCE_EVERY 轮放行一次真实申请，
    // 万一 updateNetwork 没能重置系统的禁用状态，链路还有机会靠自己恢复。
    if (failStreak >= 1 && targetDisabledByCredentials(best.ssid)) {
      if (++credentialBlockRound < CREDENTIAL_FORCE_EVERY) {
        writeStatus("NEED_PASSWORD", best.ssid, best.band,
            "系统已判定这个网络的密码失效，请在下面重新输入密码");
        log("credentials disabled by system → ask password, round " + credentialBlockRound);
        scheduleCycle(30000);
        return;
      }
      log("credentials disabled but round=" + credentialBlockRound + " → force one real request");
      credentialBlockRound = 0;
    }
    // 发单前再确认一次（本轮开头已经摆正过一次，中间隔了扫描，可能又被复位）：
    // 只信系统内存里的值——Wi-Fi 关开、上一进程异常退出都会把模式复位，
    // 只把"我设过 2"记在进程里就会误判，发出去的单全部落空。
    final int sysMode = systemMode();
    if (sysMode >= 0 && sysMode != TARGET_MODE) {
      // 直接把 2 再写一遍系统不刷新（实测），必须真的走一遍 0→2 才生效。
      log("system mode=" + sysMode + " ≠ " + TARGET_MODE + " → rewrite, retry after settle");
      // 不在这里排下一轮：rewriteMode 要先把 0 写下去、等 5 秒、再写 2，
      // 从"发现不是 2"算 7 秒等于写完后只等 2 秒就发单——系统还没刷新，单被静默吞掉
      // （2026-11-28 17:31:03 实测：模式 17:30:59 写完，17:31:03 发单，30 秒零回调）。
      rewriteMode();
      return;
    }
    // sysMode=-1 = 没读到。没读到不等于不是 2：不能据此去重写模式，
    // 那会变成"读失败 → 反复 0→2 → 申请单被吞"的死循环（实测发生过）。直接发单。
    if (sysMode < 0) log("system mode unreadable, proceed with request");
    log("sta settle " + STA_READY_MS + "ms before request bssid=" + best.bssid);
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        if (secondary.get() == null && !requesting.get()) request(best, TARGET_MODE);
      }
    }, STA_READY_MS);
  }

  /** 失败退避：20s → 40s → 60s，息屏各加 30 秒（最多 90 秒）。
   *  原实现用 SCAN_MS 左移算，第 3 次失败实际要等 160 秒，用户只看到"半天没反应"；
   *  退避只是防风暴，不是放弃，节奏必须和这里写的一致。 */
  private static long backoffMs() {
    int i = Math.min(Math.max(failStreak, 1), BACKOFF_STEPS_MS.length) - 1;
    long step = BACKOFF_STEPS_MS[i];
    boolean asleep = power != null && !power.isInteractive();
    return asleep ? Math.min(step + 30000L, 90000L) : step;
  }

  /** 建第二条链路：ssid + band + bssid + INTERNET 能力，常驻持有 callback。
   *  形状由 MultiInternetWifiNetworkFactory.isWifiMultiInternetRequest 决定，缺一项就退回普通工厂被拒。 */
  private static void request(final Candidate c, final int mode) {
    releaseCurrent(); // 先撤掉旧的（若有），一次只持有一张申请单
    try {
      WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder();
      b.setSsid(c.ssid);
      b.setBand(c.band);
      if (!"1".equals(readProp("persist.cf.nobssid", ""))) {
        b.setBssid(MacAddress.fromString(c.bssid));
      }
      // BSSID 是唯一能"指定具体接入点"的手段，不能删：
      //   MULTI_AP 模式（mode 2）会把 specifier 里的 SSID 丢弃，选网只按「与主网不同的频段 + 打分」，
      //   选到哪张已保存网络完全不受我们控制（实测申请「沧澜龙的gtpro」，系统连了 WHUT-DORM 的 2.4G）。
      //   只有 specifier 带精确 BSSID 时，WifiConnectivityManager 才把候选硬过滤成该 BSSID 对应的那一个。
      // 代价也必须记住：那个接入点不可用（不在扫描里、或被系统临时拉黑）时代选为空，
      //   系统打一句 localLog("No secondary cmm candidate") 就返回，**logcat 里一个字都没有**，
      //   我们这侧只能看到"发单后 30 秒零回调"。
      // 2026-11-28 我一度以为"带 BSSID 就卡死、删掉就好"：那两组 A/B 其实目标网络都不可用
      //   （密码已失效，系统把它 NETWORK_SELECTION_DISABLED_BY_WRONG_PASSWORD 了），
      //   不带 BSSID 那组是系统 fallback 到同频段别的网络，看着 3 秒成功、连的根本不是目标。
      // 所以卡住的判据不是"带没带 BSSID"，而是"目标网络/接入点此刻可用吗"，见 diagnoseStall()。
      // 这张单被谁接走，只由"形状 + 调用者身份"决定：
      //   MultiInternet 工厂只认「有 INTERNET + 指定了 band + 调用者持 NETWORK_SETTINGS」。
      //   root 跑起来的 app_process 正好持该权限（dumpsys 实测 isFromSetting=true），
      //   所以 band 与 INTERNET 两样**都不能删**——删了就不满足形状，请求退回
      //   WifiNetworkFactory，被它明文 Rejecting 丢掉（16:00 那次就是这么把能成的组合拆散的）。
      // 不要用 setPreferSecondarySta：它是 local-only 路径里"car app 不许抢主接口"的特判，
      // 多网工厂根本不读。实测 true / false 都是 4 秒建成（16:35:25 false → 16:35:29 onAvailable），
      // 而它是隐藏 API，多依赖一个反射就多一个静默失效点，所以不设。
      WifiNetworkSpecifier spec = b.build();
      NetworkRequest req = new NetworkRequest.Builder()
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .setNetworkSpecifier(spec)
          .build();
      log("request spec=" + spec);

      final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback(
          ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        /** 系统明确回答"没有任何工厂能接这张单"。不覆写它，这个回答就会被丢掉，
         *  在我们这一侧看起来和"挂起"一模一样，只能干等满 30 秒——
         *  "被拒"与"没人理"必须分开，否则日志和体感都在说谎。 */
        @Override public void onUnavailable() {
          if (heldCb.get() != this) return;
          log("onUnavailable 系统判定无工厂可满足 ssid=" + c.ssid + " bssid=" + c.bssid);
          heldCb.set(null);
          requesting.set(false);
          targetBssid = "";
          if (secondary.get() != null) return;   // 副链已在，别把这次当成失败
          markBssidFailed(c.bssid);
          failStreak++;
          lastFailAt = android.os.SystemClock.elapsedRealtime();
          writeStatus("FAILED", c.ssid, c.band, "系统拒绝了这次申请，稍后换个接入点重试");
        }

        @Override public void onAvailable(final Network n) {
          if (heldCb.get() != this) return;
          // 假成功：requestNetwork 的语义是"给我一个满足条件的网络"，已有网络满足时
          // 立刻回调，一条新链路都不会建（实测请求与主网同频段时 86ms 就返回，
          // 而 ip addr 里仍然只有一个 wlan）。不校验接口就报"已连接"，
          // 界面会显示一对双链、实际只有一条，这正是"UI 说有、实际没有"的来源。
          if (!secondIfacePresent()) {
            log("onAvailable " + n + " but no second iface → not a real second link");
            requesting.set(false);
            markBssidFailed(c.bssid);
            failStreak++;
            lastFailAt = android.os.SystemClock.elapsedRealtime();
            writeStatus("FAILED", "", 0, "系统返回的是主网络，未建立第二条链路");
            handler.post(new Runnable() {
              @Override public void run() { if (secondary.get() == null) releaseCurrent(); }
            });
            return;
          }
          log("onAvailable " + n + " ssid=" + c.ssid);
          secondary.set(n);
          // 记下建成时刻：sampleStatus 判断"系统已经不认识这个句柄"时，
          // 刚建成的头 20 秒能力还没就绪，不能当成断链误杀。
          secondaryUpAt = android.os.SystemClock.elapsedRealtime();
          capsGoneRounds = 0;
          currentSsid.set(c.ssid);
          currentBand.set(c.band);
          portalNeeded.set(false);
          requesting.set(false);
          targetBssid = "";
          failStreak = 0;
          credentialBlockRound = 0;   // 建起来了就说明凭据没问题，别再拿旧结论拦下一次
          clearBssidMarks(c.bssid);   // 之前那些"错过/失败"的账一笔勾销，别拿旧账挡下一次
          writeStatus("CHECKING", c.ssid, c.band, "");
        }
        @Override public void onLost(Network n) {
          if (heldCb.get() != this) return;
          log("onLost " + n);
          markLost("onLost callback");
          // 自愈：不是立刻重试（避免风暴），交给下一个 tick 统一重选。
        }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities nc) {
          if (heldCb.get() != this || !n.equals(secondary.get())) return;
          if (nc != null && nc.getTransportInfo() instanceof WifiInfo) {
            WifiInfo actual = (WifiInfo) nc.getTransportInfo();
            secondaryBssid = actualBssid(actual);
            if (!secondaryBssid.isEmpty()) {
              currentSsid.set(displaySsid(actual.getSSID()));
              currentBand.set(frequencyBand(actual.getFrequency()));
            }
          }
          validated = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
          boolean needLogin = nc != null
              && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
          if (needLogin) {
            if (portalNeeded.compareAndSet(false, true)) {
              log("portal needed ssid=" + c.ssid);
              if (NOTIFY) {
                notifyOnce("dualwifi_portal", "双WiFi需要登录",
                    "第二链路 " + c.ssid + " 的门户登录已过期，请完成网页登录");
              }
            }
            writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
          } else {
            // 登录完成后 capability 会回落；清掉标志，下次过期才能再提醒。
            portalNeeded.set(false);
            writeStatus(validated ? "UP" : "CHECKING", currentSsid.get(), currentBand.get(), "");
            if (validated && upNotified.compareAndSet(false, true)) {
              // 文案要让用户一眼看出"两条都在、各是什么"，而不是只说有个第二链路。
              notifyOnce("dualwifi_up", "双WiFi已连接 · 两条链路同时在线",
                  bandName(primaryBand) + " " + primarySsid + "  ＋  "
                      + bandName(c.band) + " " + c.ssid + "（已通过联网验证）");
            }
          }
        }
      };
      heldCb.set(cb);
      cm.requestNetwork(req, cb, handler);
      requesting.set(true);
      // 这里原本有一行"发单后 2 秒 cmd wifi start-scan"，别再把它加回来。
      // 2026-11-28 19:52 实测：那条命令在双接口状态下必定被驱动掐断
      // （nl80211 SCAN_ABORTED → wificond: Scan aborted → error -7），
      // 扫描缓存 Age 从 690 涨到 696 纹丝不动，一条结果都没换回来。
      // 同一次实验里关掉多链路、wlan1 消失后立刻重测，同一条命令 Age 变成 4.9 秒，
      // 目标 c4:69:f0:6c:43:e3(2462) 就躺在结果里——扫描本身没毛病，是射频被两条链路占着。
      // 发单后那一刻正是第二接口在创建的时候，最抢不到射频，补扫既拿不到结果，
      // 又会占掉系统自己选网要用的扫描时间。

      // 超时未建起来：撤回申请单，让下一轮重选。
      // 45 秒还没 onAvailable，不是"系统慢"，是这一个窗口里系统扫的那两轮都没带回目标 AP
      // （双接口抢射频时扫描被掐断，每次只回一两条，见 TARGET_MODE 的注释）。
      // 参数齐备时实测 2–4 秒就 onAvailable（16:17:41 → 16:17:43；16:25:51 → 16:25:53），
      // 要等第 2 轮扫描的要 23 秒（19:38:56 → 19:39:19）——45 秒正好容下这两轮。
      // 中途不看接口在不在、也不"重发"：8 秒时接口没出现是正常现象，
      // 早先据此重发只会把正在协商的申请单压在重复单后面，越重发越慢。
      handler.postDelayed(new Runnable() {
        @Override public void run() {
          if (secondary.get() == null && heldCb.get() == cb) {
            log("request timeout, release ssid=" + c.ssid);
            releaseCurrent();
            requesting.set(false);
            // 这里只记"错过"，不判死。静默超时的真实成因是那 45 秒里系统扫的几轮都被射频
            // 掐断、没把目标带回候选（19:57 实测三轮全空，随后手工扫一次它就 Age 4 秒、-62）；
            // 按硬失败记 90 秒会把同频段的接入点一个个排空，越等越连不上。
            markBssidMissed(c.bssid);
            failStreak++;
            lastFailAt = android.os.SystemClock.elapsedRealtime();
            // 超时后立刻问一次"是不是密码失效"：等下一轮选网要先把 90 秒接入点冷却熬过去，
            // 用户会盯着"连接中"干等一分半才看到真正的原因（2026-11-28 实测 18:27:35 超时、
            // 18:29:17 才提示）。这里花 1 秒查一次，把话说到点上。
            if (targetDisabledByCredentials(c.ssid)) {
              writeStatus("NEED_PASSWORD", c.ssid, c.band,
                  "系统已判定这个网络的密码失效，请在下面重新输入密码");
              log("credentials disabled by system → ask password: " + c.ssid);
              return;
            }
            writeStatus("TIMEOUT", "", 0, "副网连接超时，稍后自动重试");
            final int m = systemMode();
            if (failStreak >= 2 && m >= 0 && m != TARGET_MODE) {
              // 只有系统侧的模式确实被复位（Wi-Fi 关开、上次进程异常退出后都出现过）才重写，
              // 且必须真的走一遍 0→2：把 2 再写一遍，系统内部状态不会刷新，申请单照样没人接。
              // m<0 表示没读到，不能当成"不是 2"去重写，否则会变成读写失败的死循环。
              log("system mode=" + m + " → rewrite 0→" + TARGET_MODE);
              rewriteMode();
            }
            if (failStreak == 3) {
              notifyOnce("dualwifi_fail", "双WiFi建链失败",
                  "连续 " + failStreak + " 次未建起第二链路，请检查信号");
            }
          }
        }
      }, REQUEST_TIMEOUT_MS);

      targetBssid = c.bssid;
      writeStatus("REQUESTING", c.ssid, c.band, "已提交给系统，等待第二条链路建立");
      log("requestNetwork ssid=" + c.ssid + " bssid=" + c.bssid
          + " band=" + c.band + " mode=" + mode + " rssi=" + c.rssi);
    } catch (Throwable t) {
      log("request err " + t);
      releaseCurrent();
      failStreak++;
      lastFailAt = android.os.SystemClock.elapsedRealtime();
      writeStatus("FAILED", c.ssid, c.band, "系统未能发起第二条 Wi-Fi 链路");
    }
  }

  /** 系统侧**实际生效**的多链路模式；读不到返回 -1（调用方必须把"读不到"和"不是 2"分开处理）。 */
  private static int systemMode() {
    // dumpsys 里有两行名字几乎一样的值，必须读带 m 前缀的那个：
    //   WifiMultiInternetMode 2                        ← 用户偏好（settings 落盘值）
    //   WifiMultiInternet: mStaConcurrencyMultiInternetMode 0  ← 运行时真正生效的值
    // 只读前者会得到"已经是 2"的假结论：重启后偏好仍是 2，但运行时被复位成 0，
    // MultiInternetWifiNetworkFactory 收下请求就不动，链路永远建不起来
    // （2026-11-28 重启后实测：偏好 2 / 运行态 0 / 每条申请单静默超时）。
    // settings 里也没有对应键（settings get global wifi_multi_internet_mode 返回 null），
    // cmd wifi 也没有 get 子命令，只能从 dumpsys 取这一行。
    try {
      // 不用 grep -m1：它提前关管道后 dumpsys 会往 stderr 吐 "Broken pipe"，
      // 而 stderr 合到同一管道里。逐行精确匹配前缀，多几行也不影响。
      String out = runCmd("dumpsys wifi | grep mStaConcurrencyMultiInternetMode");
      for (String line : out.split("\n")) {
        String t = line.trim();
        if (!t.contains("mStaConcurrencyMultiInternetMode")) continue;
        int sp = t.lastIndexOf(' ');
        if (sp > 0) return Integer.parseInt(t.substring(sp + 1).trim());
      }
    } catch (Throwable ignore) {}
    return -1;
  }

  /** 系统是否已经把这个网络的凭据判为失效（密码错 / 认证失败）。
   *
   *  这不是"猜原因"：MULTI_AP 模式把 specifier 里的 SSID 丢掉、只用 BSSID 硬过滤候选，
   *  被禁用的网络不会进入候选池，WifiConnectivityManager 打一句
   *  localLog("No secondary cmm candidate") 就返回，logcat 一个字都没有——
   *  我们这侧看到的只有"发单后 30 秒零回调"，和"系统还没想好"长得一模一样。
   *  dumpsys 里这一段是唯一能在发单前就问清楚的判据：
   *    Disabled configured networks:
   *      "沧澜龙的gtpro":2 reason=...AUTHENTICATION_FAILURE, count=1; reason=...WRONG_PASSWORD, count=1;
   *  2026-11-28 实测：这个网络的密码早就变了，四次握手超时（断开记录 reason=15）两次，
   *  系统把它禁用，于是所有指定它的申请全部超时，偶尔还会 fallback 到同频段别的网络
   *  "看起来成功"——面板上却显示成用户点的那个名字。 */
  private static boolean targetDisabledByCredentials(String ssid) {
    if (ssid == null || ssid.isEmpty()) return false;
    String out = runCmd("dumpsys wifi | grep -a -A6 'Disabled configured networks'");
    if (out.isEmpty()) return false;               // 一段都没有 = 没有被禁用的网络
    String want = "\"" + ssid + "\"";
    boolean inSection = false;
    for (String line : out.split("\n")) {
      if (line.contains("Disabled configured networks")) { inSection = true; continue; }
      if (!inSection) continue;
      if (!line.contains(want)) continue;
      if (line.contains("WRONG_PASSWORD") || line.contains("AUTHENTICATION_FAILURE")) return true;
    }
    return false;
  }

  /** 把模式真正走一遍 0→2。重复写同一个值系统不刷新内部状态，申请单会继续被静默丢弃。 */
  private static void rewriteMode() {
    runCmd("cmd wifi set-multi-internet-mode 0");
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        runCmd("cmd wifi set-multi-internet-mode " + TARGET_MODE);
        log("mode rewritten 0→" + TARGET_MODE);
        // 既然 0→2 本身要 5 秒，等待就从"写完 2"开始算：写完后系统还要几秒刷新，
        // 早发单会被静默吞掉。这一轮由这里排，调用方不许再抢着排（会排到写 2 之前）。
        scheduleCycle(MODE_REWRITE_SETTLE_MS);
      }
    }, MODE_REWRITE_SETTLE_MS);
  }

  /** 是否真的存在第二块 STA 接口（/sys/class/net 下第二个 wlan*）。
   *  这是"第二条链路真的建起来了"的唯一硬证据：requestNetwork 回调只代表
   *  "有个网络满足条件"，主网自己也能满足，不能拿它当双链成功的判据。 */
  private static boolean secondIfacePresent() {
    String[] names = new java.io.File("/sys/class/net").list();
    if (names == null) return false;
    int n = 0;
    for (String s : names) if (s.startsWith("wlan")) n++;
    return n >= 2;
  }

  private static void markBssidFailed(String bssid) {
    if (bssid == null || bssid.isEmpty()) return;
    String k = bssid.toLowerCase(java.util.Locale.ROOT);
    bssidFailAt.put(k, android.os.SystemClock.elapsedRealtime());
    // 判成硬失败了，软错过的账就没意义了，别让它拖后腿。
    bssidMissAt.remove(k);
    bssidMissCount.remove(k);
  }

  /** 这个接入点已经连续"错过"了几次（静默超时、系统那一轮没把它带回候选）。 */
  private static int missedTimes(String bssid) {
    if (bssid == null || bssid.isEmpty()) return 0;
    Integer n = bssidMissCount.get(bssid.toLowerCase(java.util.Locale.ROOT));
    return n == null ? 0 : n.intValue();
  }

  /** 静默超时：这一轮系统没把目标带回候选。只是短暂让位，不是判它死刑。 */
  private static void markBssidMissed(String bssid) {
    if (bssid == null || bssid.isEmpty()) return;
    String k = bssid.toLowerCase(java.util.Locale.ROOT);
    Integer prev = bssidMissCount.get(k);
    int n = (prev == null ? 0 : prev.intValue()) + 1;
    if (n >= SOFT_MISS_PROMOTE) {
      // 同一个接入点连续错过三次，就不能再怪"没扫到"了，按真连不上处理。
      log("bssid missed " + n + " times in a row → treat as hard failure: " + bssid);
      markBssidFailed(k);
      return;
    }
    bssidMissCount.put(k, Integer.valueOf(n));
    bssidMissAt.put(k, android.os.SystemClock.elapsedRealtime());
  }

  /** 这条链路建成了，说明之前那些"错过"都作废，账本清零。 */
  private static void clearBssidMarks(String bssid) {
    if (bssid == null || bssid.isEmpty()) return;
    String k = bssid.toLowerCase(java.util.Locale.ROOT);
    bssidFailAt.remove(k);
    bssidMissAt.remove(k);
    bssidMissCount.remove(k);
  }

  private static boolean bssidCooling(String bssid) {
    if (bssid == null) return false;
    String k = bssid.toLowerCase(java.util.Locale.ROOT);
    long now = android.os.SystemClock.elapsedRealtime();
    Long hard = bssidFailAt.get(k);
    if (hard != null && now - hard.longValue() < BSSID_COOLDOWN_MS) return true;
    Long soft = bssidMissAt.get(k);
    return soft != null && now - soft.longValue() < BSSID_MISS_COOLDOWN_MS;
  }

  private static void releaseCurrent() {
    ConnectivityManager.NetworkCallback cb = heldCb.getAndSet(null);
    if (cb != null) {
      try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignore) {}
    }
    clearSecondaryState();
  }

  /** 目标频段这一轮到底扫到了什么。只在 pick() 返回 null 时算一次。
   *
   *  为什么要单独算：pick() 的第一行就把"未保存的网络"整类跳过了，于是日志和状态里
   *  只剩一句"没有找到可用的已保存网络"。可实际情况是——附近明明有 `WHUT-ISP -71`
   *  这种点一下就能连的网络（2026-11-29 02:10 实测），用户却只能看到"没找到"，
   *  既不知道有东西可用，也不知道能做什么。这个报告就是为了把"没有"改成"有，但差在哪"。 */
  static final class BandReport {
    int total;                       // 该频段不同 SSID 的数量
    String bestSsid = "";            // 全频段最强的一条
    int bestRssi = -127;
    boolean bestSaved;
    String savedSsid = "";           // 已保存里最强的一条（没有则为空）
    int savedRssi = -127;
    // 用户点选的那条接入点这一轮还在不在扫描结果里。决定"信号不足"和"附近还有别的"
    // 该说哪一句：点的那条还在 → 用户知道自己在等什么；已经扫不到 → 他等的那个没了。
    boolean pinnedSeen;
  }

  private static BandReport bandReport(Map<String, Scan> scan, int band, Saved saved,
      String pinnedBssid) {
    BandReport r = new BandReport();
    // 同 SSID 可能有多个 BSSID，按 SSID 归并取最强，否则一条网络会被数成好几条。
    Map<String, Integer> best = new HashMap<String, Integer>();
    for (Map.Entry<String, Scan> e : scan.entrySet()) {
      Scan s = e.getValue();
      if (s.band != band || s.ssid == null || s.ssid.isEmpty()) continue;
      if (!pinnedBssid.isEmpty() && pinnedBssid.equalsIgnoreCase(s.bssid)) r.pinnedSeen = true;
      Integer old = best.get(s.ssid);
      if (old == null || s.rssi > old.intValue()) best.put(s.ssid, Integer.valueOf(s.rssi));
    }
    r.total = best.size();
    for (Map.Entry<String, Integer> e : best.entrySet()) {
      String ssid = e.getKey();
      int rssi = e.getValue().intValue();
      boolean isSaved = saved.ssids.contains(ssid);
      if (rssi > r.bestRssi) {
        r.bestRssi = rssi;
        r.bestSsid = ssid;
        r.bestSaved = isSaved;
      }
      if (isSaved && rssi > r.savedRssi) {
        r.savedRssi = rssi;
        r.savedSsid = ssid;
      }
    }
    return r;
  }

  /** "这一轮没得连"的人话解释。必须指名道姓说扫到了谁、差在哪，
   *  否则用户对着"没有找到可用的已保存网络"只能自己去系统设置里翻。 */
  private static String noCandidateNote(BandReport r, int band) {
    String b = bandName(band);
    if (r.total == 0) return b + " 这一频段暂时没扫到网络，正在自动重试";
    if (r.savedRssi != -127) {
      return "「" + r.savedSsid + "」信号 " + r.savedRssi + "dBm 偏弱（需 "
          + MIN_RSSI + " 以上），靠近路由器或在下方点选它";
    }
    return "扫到「" + r.bestSsid + "」(" + r.bestRssi + "dBm)，但它不在已保存列表里——在下方点它可手动连接";
  }

  // 连续多久没候选才值得打扰用户。低于这个时长多半是扫描没回填完，提醒了也是白提醒。
  private static final long HINT_AFTER_MS = 180000L;
  // 同一个网络 30 分钟内只提醒一次：提醒的目的是"告诉你有这么个东西"，
  // 不是每轮循环都弹一遍。用户看到了不连，是他自己的选择。
  private static final long HINT_COOLDOWN_MS = 1800000L;
  private static long noCandidateSince = 0;
  private static final Map<String, Long> hintedAt = new HashMap<String, Long>();

  /** 副链一直建不起来、而目标频段确实有东西可用时，主动告诉用户一次。
   *
   *  只提醒、不自动连未保存的网络：开放热点没有身份验证，自动把流量导过去是拿安全换方便，
   *  而且校园网这类连上还要过门户，反而比手动点一下更慢。已保存的网络本来就自动连，
   *  这里补的是"有，但不在你保存过的列表里"这一类。 */
  private static void maybeHintUsable(BandReport r, int band) {
    long now = android.os.SystemClock.elapsedRealtime();
    if (noCandidateSince == 0) noCandidateSince = now;
    if (r.total == 0) return;
    if (now - noCandidateSince < HINT_AFTER_MS) return;
    String key = r.savedRssi != -127 ? r.savedSsid : r.bestSsid;
    Long last = hintedAt.get(key);
    if (last != null && now - last.longValue() < HINT_COOLDOWN_MS) return;
    hintedAt.put(key, Long.valueOf(now));
    log("hint usable " + bandName(band) + " network: " + key + " rssi="
        + (r.savedRssi != -127 ? r.savedRssi : r.bestRssi)
        + (key.equals(r.savedSsid) ? " saved" : " unsaved"));
    if (r.savedRssi != -127) {
      // 有已保存的网络，说明模块自己能连，只是这次信号不够。提醒的价值在"挪位置"，
      // 而不是"你还有别的选择"——别的选择它自己会挑。
      notifyOnce("dualwifi_hint", bandName(band) + " 信号偏弱，暂时连不上",
          "「" + r.savedSsid + "」当前 " + r.savedRssi + "dBm，靠近路由器，或点开面板选别的网络");
    } else {
      // 一条已保存的都没有：模块自己无路可走，用户手里还有牌。
      notifyOnce("dualwifi_hint", "附近有可用的 " + bandName(band) + " 网络",
          "「" + r.bestSsid + "」(" + r.bestRssi + "dBm) 不在已保存列表里，点开面板即可连接");
    }
  }

  /** 按荣耀实证挑第二链路：同 SSID 优先，目标频段内选新鲜且最强的 BSSID。
   *  刚超时过的接入点在冷却期内排到最后：系统对"匹配不上"没有任何回调，
   *  死磕同一个只会一直超时——换同频段另一个接入点往往立刻成立。 */
  private static Candidate pick(Saved saved, Map<String, Scan> scan, int wantBand, String pinnedBssid) {
    pickBlockedByCooldown = false;
    List<Candidate> list = new ArrayList<Candidate>();
    List<Candidate> cooling = new ArrayList<Candidate>();
    for (Map.Entry<String, Scan> e : scan.entrySet()) {
      Scan s = e.getValue();
      String ssid = s.ssid;                              // 键已是 SSID|频段，SSID 存在值里
      if (!saved.ssids.contains(ssid)) continue;         // 未保存 → 会要求输密码，跳过
      if (s.band != wantBand) continue;                  // 只要与目标频段互补的
      if (!secondPref.ssid.isEmpty() && !ssid.equals(secondPref.ssid)) continue;
      if (ssid.equals(primarySsid) && primaryBand == s.band) continue;
      boolean coolingNow = bssidCooling(s.bssid);
      // 用户点选过的接入点优先，但不是死磕：它衰减到扫不到时，同 SSID 同频段的
      // 另一个接入点对用户是同一个网络，应该能顶上，否则永远 NO_CANDIDATE。
      boolean pinned = !coolingNow && !pinnedBssid.isEmpty()
          && pinnedBssid.equalsIgnoreCase(s.bssid);
      // 点选的放宽 10dB（用户明确要它）；自动挑的必须过门槛才发单，弱信号上发单只会超时。
      if (s.rssi < (pinned ? MIN_RSSI - 10 : MIN_RSSI)) continue;
      Candidate c = new Candidate();
      c.ssid = ssid; c.band = s.band; c.rssi = s.rssi; c.bssid = s.bssid;
      c.noPortal = saved.noPortal.contains(ssid);
      c.pinned = pinned;
      if (coolingNow) cooling.add(c); else list.add(c);
    }
    // 冷却期内的接入点不立刻重试：实测同一个 AP 超时后紧接着再发单，连续三次全超时
    // （每次白等 30 秒）。让它冷却，期间靠重扫去发现同频段的其他接入点；
    // 真的只有这一个，冷却结束时它自然回到候选里。
    if (list.isEmpty()) {
      if (cooling.isEmpty()) {
        // 这个频段这一轮压根没有合格候选：交给 ensureTarget 的重扫分支去补扫，
        // 别按"等冷却"处理，否则扫描节奏会被拉到 15 秒一次。
        log("pick null want=" + wantBand + " (no candidate in band)");
        return null;
      }
      log("pick: only cooling candidates for band " + wantBand + " → wait out cooldown");
      pickBlockedByCooldown = true;
      return null;
    }
    if (list.isEmpty()) {
      // 选不到时必须说清"这个频段里到底有什么"，否则只能在设备上重扫一遍靠猜。
      StringBuilder same = new StringBuilder();
      for (Map.Entry<String, Scan> e : scan.entrySet()) {
        Scan s = e.getValue();
        if (s.band != wantBand) continue;
        same.append(s.ssid).append('@').append(s.rssi)
            .append(saved.ssids.contains(s.ssid) ? "" : "#unsaved").append(' ');
      }
      log("pick null want=" + wantBand + " in-band: " + same);
      return null;
    }
    // 荣耀 getBestCandidateBssid() 的判据：异频段 + 30 秒内 + RSSI 最强。
    // 同 SSID 放第一档，是因为用户目标就是校园网自身双连接，不是拿热点绕开。
    java.util.Collections.sort(list, new Comparator<Candidate>() {
      @Override public int compare(Candidate a, Candidate b) {
        boolean aSame = a.ssid.equals(primarySsid);
        boolean bSame = b.ssid.equals(primarySsid);
        if (aSame != bSame) return aSame ? -1 : 1;
        return Integer.compare(score(b), score(a));
      }
    });
    return list.get(0);
  }

  /** 排序分 = 信号 + 点选加权。点选优先但不绝对：同 SSID 的另一条接入点对用户是同一个网络，
   *  信号差 8dB 以上时让更强的那条先上，否则会一直卡在一条正在衰减的接入点上超时。 */
  private static int score(Candidate c) { return c.rssi + (c.pinned ? PINNED_BONUS_DB : 0); }

  // ---- 系统数据读取（只读命令，不改任何配置）----

  /** cmd wifi list-networks: "0  WHUT-DORM  open" / "2  沧澜龙的gtpro  wpa2-psk" */
  private static Saved readSavedNetworks() {
    Saved out = new Saved();
    String raw = runCmd("cmd wifi list-networks");
    for (String line : raw.split("\n")) {
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*\\d+[ \t]+(.+?)[ \t]+(\\S+)\\s*$").matcher(line);
      if (!m.matches()) continue;
      String ssid = m.group(1);
      String sec = m.group(2).toLowerCase(java.util.Locale.ROOT);
      out.ssids.add(ssid);
      // open/owe = 可能有门户；wpa2/wpa3/sae/psk = 无需网页门户
      if (sec.startsWith("wpa") || sec.contains("sae") || sec.contains("psk")) out.noPortal.add(ssid);
    }
    return out;
  }

  // 扫描缓存是否全部陈旧（Age >1000s）：wificond 僵死时 start-scan 会在 ms 内 aborted，
  // 缓存永远停在旧值，导致新网络扫不到、双链选不出。作为自愈判据，不作为否决候选的判据。
  private static boolean scanAllStale = false;
  // 连续多少轮"全陈旧"才认僵死。单看一轮会误判：双链路期间扫描必被掐断，
  // 副链刚掉的那一轮一定是全陈旧，但 wificond 好得很。
  private static int staleRounds = 0;
  private static final int STALE_ROUNDS_TO_HEAL = 3;

  /** cmd wifi list-scan-results: "BSSID  Freq  RSSI(...)  Age  SSID  Flags" */
  private static Map<String, Scan> readScanResults() {
    Map<String, Scan> out = new HashMap<String, Scan>();
    String raw = runCmd("cmd wifi list-scan-results");
    int total = 0, stale = 0;
    for (String line : raw.split("\n")) {
      String[] p = line.trim().split("\\s+");
      if (p.length < 5 || !p[0].matches("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) continue;
      total++;
      // Age 形如 "6.613" 或 ">1000.0"；带 > 或大于 600s 视为陈旧。
      try {
        String age = p[3];
        if (age.startsWith(">") || Double.parseDouble(age) > 600.0) stale++;
      } catch (Throwable ignore) {}
      int freq;
      try { freq = Integer.parseInt(p[1]); } catch (Throwable t) { continue; }
      int band = (freq >= 2400 && freq <= 2500) ? BAND_2G : (freq >= 4900 && freq <= 5900) ? BAND_5G : 0;
      if (band == 0) continue;
      int rssi;
      try { rssi = Integer.parseInt(p[2].split("[()]")[0]); } catch (Throwable t) { continue; }
      // 荣耀 UI 用 30 秒内的 ScanResult；本机 cmd wifi list-scan-results 即使 start-scan
      // 后仍显示 ">1000.0"，不能据此丢弃缓存，否则永远 NO_CANDIDATE。BSSID 才是关键。
      String bssid = p[0];
      // SSID 在 age 之后、flags 之前；可能含空格，取中间段拼接。
      StringBuilder sb = new StringBuilder();
      for (int i = 4; i < p.length - 1; i++) { if (sb.length() > 0) sb.append(' '); sb.append(p[i]); }
      String ssid = sb.toString().trim();
      if (ssid.isEmpty()) continue;
      // 按「SSID + 频段」去重：同一网络的 2.4G 和 5G 必须各自保留，
      // 否则强频段会把弱频段覆盖掉，同网双频(DBS)永远选不出互补候选。
      String key = ssid + "|" + band + "|" + bssid;
      Scan cur = out.get(key);
      if (cur == null || rssi > cur.rssi) {
        Scan s = new Scan(); s.ssid = ssid; s.band = band; s.rssi = rssi; s.bssid = bssid;
        out.put(key, s);
      }
    }
    if (wifi != null) try {
      for (ScanResult ap : wifi.getScanResults()) {
        int band = frequencyBand(ap.frequency);
        if (band == 0 || ap.SSID == null || ap.SSID.isEmpty() || ap.BSSID == null) continue;
        Scan s = new Scan(); s.ssid = ap.SSID; s.band = band; s.rssi = ap.level; s.bssid = ap.BSSID;
        out.put(s.ssid + "|" + s.band + "|" + s.bssid, s);
      }
    } catch (RuntimeException e) { log("scan API unavailable " + e.getClass().getSimpleName()); }
    // 有条目且全部陈旧才算僵死；空列表（无网络）不算，避免误杀。
    scanAllStale = total >= 2 && stale >= total;

    // 扫描是采样，不是快照。信道拥挤时扫描器在每个信道只停几十毫秒，必然漏掉一批接入点：
    // 实测同一套校园网的 47:a3 / 43:e3 / 3b:e3 在三轮扫描里交替出现、从不同时返回，
    // 2.4G 甚至整轮一条都不回。拿单轮结果判断就会得出"这个频段没有候选"的假结论，
    // 于是重扫、再判、再重扫——用户看到的就是卡着不动。
    // 所以留一个候选池：扫到过一次就记住，超过 TTL 没再出现才淘汰。
    long nowMono = android.os.SystemClock.elapsedRealtime();
    for (Scan s : out.values()) {
      pool.put(s.bssid, s);
      poolSeen.put(s.bssid, Long.valueOf(nowMono));
    }
    java.util.Iterator<Map.Entry<String, Long>> it = poolSeen.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<String, Long> e = it.next();
      if (nowMono - e.getValue().longValue() > POOL_TTL_MS) {
        it.remove();
        pool.remove(e.getKey());
      }
    }
    // 返回本轮真实扫到的那份，不是池子：WifiNetworkSpecifier 只拿系统当前扫描缓存
    // 里的接入点去匹配，拿一个"只在池里、系统已经忘了"的 BSSID 发单，系统既不接受
    // 也不拒绝，只能干等满 45 秒。池子的用途是判断"这个频段到底该不该继续扫"。
    return out;
  }

  /** 目标频段最近 60 秒内是否在池里出现过：用来区分"采样漏了"和"真的没有"。 */
  private static boolean poolHasBand(int band, Saved saved) {
    long nowMono = android.os.SystemClock.elapsedRealtime();
    for (Map.Entry<String, Long> e : poolSeen.entrySet()) {
      if (nowMono - e.getValue().longValue() > 60000L) continue;
      Scan s = pool.get(e.getKey());
      if (s != null && s.band == band && saved.ssids.contains(s.ssid)) return true;
    }
    return false;
  }

  /** 扫描缓存全陈旧 → wificond 僵死 → 杀掉让其自启；带 5 分钟冷却，避免反复杀。 */
  private static void healWificondIfStale() {
    if (!scanAllStale) { staleRounds = 0; return; }
    // "一轮全陈旧"不等于僵死。双链路正常工作期间扫描必被射频掐断（19:52 实测 Age 690
    // 且一条不更新），副链一掉，那一刻正好满足"全陈旧 + 无副链"，去杀一个完全正常的
    // wificond 只会白断一次连接。真正的僵死特征是"自己扫也救不回来"，所以要连续几轮
    // 都全陈旧才算——中间只要有一轮 Age 变新，计数就归零。
    staleRounds++;
    if (staleRounds < STALE_ROUNDS_TO_HEAL) {
      log("scan cache stale (round " + staleRounds + "/" + STALE_ROUNDS_TO_HEAL + "), keep watching");
      return;
    }
    long now = System.currentTimeMillis();
    if (now - lastWificondKill < 5 * 60 * 1000L) return;
    // 已有副链在跑就别动扫描服务，避免打断正常连接。
    if (secondary.get() != null) return;
    try {
      String out = runCmd("ps -A -o pid,comm | grep wificond | grep -v grep");
      String[] parts = out.trim().split("\\s+");
      if (parts.length < 1 || !parts[0].matches("\\d+")) return;
      runCmd("kill " + parts[0]);
      lastWificondKill = now;
      staleRounds = 0;
      log("heal: killed stale wificond pid=" + parts[0]);
      notifyOnce("dualwifi_heal", "双WiFi扫描已修复",
          "WiFi 扫描服务卡死，已自动重启，正在重新建链");
    } catch (Throwable t) { log("heal err " + t); }
  }

  private static int frequencyBand(int freq) {
    return freq >= 2400 && freq <= 2500 ? BAND_2G : freq >= 4900 && freq <= 5900 ? BAND_5G : 0;
  }

  private static Object tryInvoke(Object target, String name) {
    try { return target.getClass().getMethod(name).invoke(target); }
    catch (ReflectiveOperationException | SecurityException e) { return null; }
  }

  /**
   * 主网身份只能从"带 isPrimary 标记的 Network"读。
   * 双 STA 下 wifi.getConnectionInfo() 会返回副链信息：照它算 wantBand 会翻频段，
   * 两条链路就会互拆（现象：开 5G 掉 2.4G、开 2.4G 掉 5G）。
   * getConnectionInfo() 只在能确认 isPrimary=true 时才采信（单链路兜底）。
   */
  private static void readPrimary() {
    Network preferredNetwork = null;
    Object preferred = tryInvoke(wifi, "getCurrentNetwork");
    Network marked = null;
    int markedCount = 0;
    Network[] networks = cm.getAllNetworks();
    for (Network n : networks) {
      if (n.equals(secondary.get())) continue;
      NetworkCapabilities nc = cm.getNetworkCapabilities(n);
      if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
      if (n.equals(preferred)) { preferredNetwork = n; break; }
      if (!(nc.getTransportInfo() instanceof WifiInfo)) continue;
      WifiInfo candidate = (WifiInfo) nc.getTransportInfo();
      if (Boolean.TRUE.equals(tryInvoke(candidate, "isPrimary"))) { marked = n; markedCount++; }
    }
    // isPrimary 标记优先于 getCurrentNetwork()：后者在双 STA 下也可能返回副链。
    Network resolved = markedCount == 1 ? marked : preferredNetwork;
    if (resolved == null) return;

    // 先从 resolved 的 TransportInfo 取身份；脱敏时退回 getConnectionInfo，但必须 isPrimary。
    WifiInfo info = null;
    NetworkCapabilities caps = cm.getNetworkCapabilities(resolved);
    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return;
    if (caps.getTransportInfo() instanceof WifiInfo) {
      WifiInfo actual = (WifiInfo) caps.getTransportInfo();
      if (!"<unknown ssid>".equals(actual.getSSID())) info = actual;
    }
    if (info == null) {
      WifiInfo raw = wifi == null ? null : wifi.getConnectionInfo();
      if (raw != null && !Boolean.FALSE.equals(tryInvoke(raw, "isPrimary"))) info = raw;
    }
    if (info == null || info.getNetworkId() < 0) return;

    String ssid = displaySsid(info.getSSID());
    if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) return;
    primarySsid = ssid;
    primaryBssid = actualBssid(info);
    primaryBand = frequencyBand(info.getFrequency());
    primaryNetwork = resolved;
    primaryPortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    primaryValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
  }

  private static String actualBssid(WifiInfo info) {
    String value = info.getBSSID();
    return value == null || "02:00:00:00:00:00".equals(value) ? "" : value;
  }

  private static String displaySsid(String raw) {
    if (raw == null) return "";
    return raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")
        ? raw.substring(1, raw.length() - 1) : raw;
  }

  private static boolean needsPortal(Network network) {
    NetworkCapabilities nc = network == null ? null : cm.getNetworkCapabilities(network);
    return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
  }

  private static final Runnable checkPortal = new Runnable() {
    @Override public void run() {
      try {
        boolean preferencesChanged = readPreferences();
        if (preferencesChanged) cycle(true);
        String previousBssid = primaryBssid;
        boolean previousPortal = primaryPortal, previousValidated = primaryValidated;
        readPrimary();
        if (!previousBssid.equalsIgnoreCase(primaryBssid) || previousPortal != primaryPortal
            || previousValidated != primaryValidated) {
          writeStatus(lastState, lastSsid, lastBand, lastNote);
        }
        for (String role : new String[] {"primary", "secondary"}) {
          for (String mode : new String[] {"browser", "system"}) {
            File marker = new File(STATE_DIR, "portal-" + role + "-" + mode);
            if (!marker.isFile()) continue;
            File claimed = new File(STATE_DIR, "portal-claimed");
            Files.move(marker.toPath(), claimed.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
            boolean isPrimary = "primary".equals(role);
            Network network = isPrimary ? primaryNetwork : secondary.get();
            try {
              String expected = new String(Files.readAllBytes(claimed.toPath()), StandardCharsets.UTF_8);
              if (!expected.isEmpty() && !portalSelectionMatches(new JSONObject(expected), isPrimary, network)) {
                portalResult = "所选 Wi-Fi 已切换或断开，请刷新后重试";
              } else {
                portalResult = "browser".equals(mode) ? openPortalBrowser(network) : openPortal(network);
              }
            } catch (Exception e) { portalResult = "未能处理门户登录请求，请重试"; }
            finally { claimed.delete(); }
            portalTs = System.currentTimeMillis();
            writeStatus(lastState, lastSsid, lastBand, lastNote);
          }
        }
      } catch (Throwable t) { log("portal check failed: " + t.getClass().getSimpleName()); }
      finally { handler.postDelayed(this, 1000); }
    }
  };

  private static boolean portalSelectionMatches(JSONObject expected, boolean primary, Network network) {
    if (network == null) return false;
    NetworkCapabilities nc = cm.getNetworkCapabilities(network);
    if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
    if (primary) {
      return expected.optString("ssid").equals(primarySsid)
          && !primaryBssid.isEmpty() && expected.optString("bssid").equalsIgnoreCase(primaryBssid)
          && expected.optInt("band") == primaryBand;
    }
    // Capabilities queried synchronously may redact WifiInfo. In that case use the last
    // unredacted callback for this exact Network, not the requested candidate's identity.
    if (nc.getTransportInfo() instanceof WifiInfo) {
      WifiInfo actual = (WifiInfo) nc.getTransportInfo();
      String bssid = actualBssid(actual);
      if (!bssid.isEmpty()) return expected.optString("bssid").equalsIgnoreCase(bssid)
          && expected.optString("ssid").equals(displaySsid(actual.getSSID()))
          && expected.optInt("band") == frequencyBand(actual.getFrequency());
    }
    return !secondaryBssid.isEmpty() && expected.optString("bssid").equalsIgnoreCase(secondaryBssid)
        && expected.optString("ssid").equals(currentSsid.get()) && expected.optInt("band") == currentBand.get();
  }

  private static String openPortalBrowser(Network network) {
    if (!needsPortal(network)) return "该链路已断开或已不需要登录";
    // Use Android's configured HTTP probe when present. The browser follows the portal redirect
    // over this exact Network; never pass credentials or guess a portal from the SSID.
    String probe = runArgs("settings", "get", "global", "captive_portal_http_url").trim();
    try {
      java.net.URI url = new java.net.URI(probe);
      if (!"http".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
          || url.getRawUserInfo() != null || url.getRawFragment() != null || probe.length() > 2048) probe = "";
    } catch (java.net.URISyntaxException e) { probe = ""; }
    if (probe.isEmpty()) probe = "http://www.baidu.com/";
    // 起点不能用 gstatic：那是对外可通的地址，校园网关常常直接放行（回 204），
    // 于是系统认为"有门户"、这里却判成"没门户"。国内大站被拦的概率高得多。
    // 但放行同样会发生（第二次打开时百度可能直接通），所以浏览器侧不把"起点自己
    // 回 200"当登录页，另行证伪；这里只负责把候选地址递过去，判定权在那边。
    String result = runArgs("/system/bin/am", "start", "--user", "current",
        "-n", "dualwifi.portal/.PortalActivity", "-a", "dualwifi.portal.OPEN",
        "--el", "networkHandle", Long.toString(network.getNetworkHandle()), "--es", "probeUrl", probe);
    return result.startsWith("Starting: Intent") && !result.contains("Error")
        && !result.contains("Exception") ? "已请求打开内置门户浏览器"
        : "未能打开门户浏览器，请确认已安装独立 APK，或改用系统登录";
  }

  private static String openPortal(Network network) {
    if (!needsPortal(network)) return "该链路已断开或已不需要登录";
    try {
      Method m = ConnectivityManager.class.getMethod("startCaptivePortalApp", Network.class);
      m.invoke(cm, network);
      return "已请求打开系统登录页";
    } catch (ReflectiveOperationException | SecurityException e) {
      return "系统未能打开登录页，请在 Android Wi-Fi 设置中尝试";
    }
  }

  private static boolean readPreferences() {
    try {
      File file = new File(STATE_DIR, "preferences.json");
      JSONObject json = file.isFile()
          ? new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
          : new JSONObject();
      Preference second = Preference.from(json.optJSONObject("secondary"));
      boolean changed = !second.same(secondPref);
      secondPref = second;
      return changed;
    } catch (Exception e) {
      log("preferences unavailable: " + e.getClass().getSimpleName());
      return false;
    }
  }

  private static final class Preference {
    final String ssid;
    final int band;
    final String bssid;
    final String requestId;
    Preference(String ssid, int band) { this(ssid, band, "", ""); }
    Preference(String ssid, int band, String bssid, String requestId) {
      this.ssid = ssid; this.band = band; this.bssid = bssid; this.requestId = requestId;
    }
    static Preference from(JSONObject json) {
      if (json == null) return new Preference("", 0);
      int band = json.optInt("band");
      return new Preference(json.optString("ssid"), band == 1 || band == 2 ? band : 0,
          json.optString("bssid"), json.optString("requestId"));
    }
    boolean same(Preference other) {
      // requestId 只是 WebUI 的确认号，不是配置内容：每点一次都会换一个新 UUID。
      // 把它算进"变了"会让每次点选都拆掉已建好的链路，正是"开一个关一个"的一半原因。
      // 掉线重连由 cycle 每轮自维持，不需要靠 requestId 触发。
      return ssid.equals(other.ssid) && band == other.band && bssid.equalsIgnoreCase(other.bssid);
    }
  }

  /** JSON includes no credentials and is replaced atomically for concurrent WebUI reads. */
  /** 每轮巡检写一次"我还活着"的时间戳。只有一件事是它要回答的：
   *  "守护进程是不是还在干活"——进程在不在是另一回事，进程在也可能已经卡死了。
   *  面板拿它和当前时间比，超过 90 秒没更新就如实说服务没响应，而不是继续显示
   *  一个三小时前写下的"已连接"。只写一个小文件，不碰状态文件（状态文件的 ts 只在
   *  状态变化时才更新，链路稳定时本来就不动，拿它当心跳会恒判死亡）。 */
  private static void heartbeat() {
    try {
      File dir = new File(STATE_DIR);
      if (!dir.exists()) dir.mkdirs();
      Files.write(new File(dir, "hb").toPath(),
          String.valueOf(System.currentTimeMillis() / 1000).getBytes(StandardCharsets.UTF_8));
    } catch (Throwable ignore) {}
  }

  /** 守护自己的 PID，供面板判断"服务在不在"。
   *  进程被 kill 时来不及删，所以读的一方不能只信文件——必须再去问 /proc/&lt;pid&gt; 在不在。
   *  面板侧（webui.sh 快路径与 WebUiCli.status）必须与这里同一口径。 */
  private static void writePid() {
    try {
      File dir = new File(STATE_DIR);
      if (!dir.exists()) dir.mkdirs();
      Files.write(new File(dir, "pid").toPath(),
          String.valueOf(android.os.Process.myPid()).getBytes(StandardCharsets.UTF_8));
    } catch (Throwable t) { log("writePid failed: " + t.getClass().getSimpleName()); }
  }

  private static void writeStatus(String state, String ssid, int band, String note) {
    lastState = state; lastSsid = ssid; lastBand = band; lastNote = note;
    try {
      File dir = new File(STATE_DIR);
      if (!dir.exists()) dir.mkdirs();
      JSONObject json = new JSONObject().put("state", state).put("ssid", ssid).put("band", band)
          .put("primary", primarySsid).put("primaryBand", primaryBand).put("primaryPortal", primaryPortal)
          .put("primaryBssid", primaryBssid).put("primaryValidated", primaryValidated)
          .put("secondaryBssid", secondaryBssid).put("targetBssid", targetBssid)
          .put("failStreak", failStreak).put("ts", System.currentTimeMillis()).put("note", note)
          .put("portalResult", portalResult).put("portalTs", portalTs);
      File temp = new File(dir, "status.json.tmp");
      Files.write(temp.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(temp.toPath(), new File(dir, "status.json").toPath(), StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } catch (Exception e) { log("writeStatus failed: " + e.getClass().getSimpleName()); }
  }

  /** 需要人工介入时才发通知；由调用方保证只在状态切换时调用，否则会重复提醒。 */
  /** 通知必须以 shell(uid 2000) 身份发出：root(uid 0) 与通知归属包 android(uid 1000)
   *  不匹配，系统会直接丢弃、连记录都不留（实测发完 2 秒就查不到），用户永远看不到。
   *  同一 tag 覆盖上一条，所以"断开/重连"天然替换，不会在通知栏堆一列。 */
  private static void notifyOnce(final String tag, final String title, final String text) {
    if (!NOTIFY) return;
    // 通知必须异步，而且不许排队：它要走 su 2000 降权（root 直发会被系统丢弃），
    // 而 su 有可能不返回。2026-11-28 20:22:50 就卡在这里——第二条链路刚建成，
    // 发"双WiFi已连接"通知时命令没回来，主循环永久停在那一行，之后 3 小时日志不写、
    // 状态文件 ts 一动不动、掉线也不会重连；而 wlan1 靠系统自己活着，从外面看一切正常。
    // 通知只是附属品，不能拿主循环去赌它。上一条还没发完就丢弃这一条，不排队、不积压。
    if (!notifying.compareAndSet(false, true)) return;
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        try {
          CommandResult viaShell = runArgsResult("su", "2000", "-c",
              "cmd notification post -t " + shellQuote(title) + " "
                  + shellQuote(tag) + " " + shellQuote(text));
          if (viaShell.exitCode == 0) { log("notify " + tag + " via shell"); return; }
          // 降权不可用时退回 root 直发：本机不会留在通知栏，但至少会弹一下，不能静默失败。
          CommandResult viaRoot = runArgsResult("cmd", "notification", "post", "-t", title, tag, text);
          log("notify " + tag + " fallback exit=" + viaRoot.exitCode);
        } finally {
          notifying.set(false);
        }
      }
    });
    worker.setDaemon(true);
    worker.start();
  }
  private static final java.util.concurrent.atomic.AtomicBoolean notifying =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  private static String shellQuote(String s) {
    return "'" + s.replace("'", "'\\''") + "'";
  }

  // ---- 通用工具 ----

  private static String runCmd(String cmd) { return runArgs("/system/bin/sh", "-c", cmd); }

  private static final class CommandResult {
    final String output;
    final int exitCode;
    CommandResult(String output, int exitCode) { this.output = output; this.exitCode = exitCode; }
  }

  private static String runArgs(String... argv) { return runArgsResult(argv).output; }

  /** 单条外部命令的上限。超了就杀掉、当作失败返回，绝不允许无限等。 */
  private static final long CMD_TIMEOUT_MS = 8000L;

  /**
   * 跑一条外部命令，**必须带超时**。
   *
   * 老实现是「先 readLine 读完流，再 p.waitFor()」，两处都没有上限，只要子进程不输出
   * 又赖着不退出，调用线程就永久卡死。守护只有一条主循环，一卡就是全停：
   * 2026-11-28 20:22:50 建成第二条链路后发 "双WiFi已连接" 通知（走 su 2000），
   * 那条命令没返回，此后 3 小时日志一行不写、状态文件 ts 一动不动——
   * 而 wlan1 靠系统自己活着，看起来一切正常，实际模块已经废了，掉线也不会重连。
   *
   * 所以读流要放到独立线程，主线程只等有限时间；超时就 destroyForcibly 收场。
   */
  private static CommandResult runArgsResult(String... argv) {
    final StringBuffer sb = new StringBuffer();
    Process p = null;
    try {
      p = new ProcessBuilder(argv).redirectErrorStream(true).start();
      final Process proc = p;
      Thread reader = new Thread(new Runnable() {
        @Override public void run() {
          try {
            BufferedReader r = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
          } catch (Throwable ignore) {}
        }
      });
      reader.setDaemon(true);
      reader.start();
      if (!p.waitFor(CMD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        p.destroyForcibly();
        log("command timeout " + CMD_TIMEOUT_MS + "ms: " + argv[0]
            + (argv.length > 1 ? " " + argv[1] : ""));
        return new CommandResult(sb.toString(), -1);
      }
      reader.join(300);   // 让读流线程把尾部写完，别丢掉最后几行
      return new CommandResult(sb.toString(), p.exitValue());
    } catch (Throwable t) {
      if (p != null) p.destroyForcibly();
      log("command failed: " + t.getClass().getSimpleName());
      return new CommandResult(sb.toString(), -1);
    }
  }

  /** 从 config.sh 读一个键的唯一默认行（shell 风格 KEY=VALUE，跳过注释）。 */
  private static String readConf(String key, String def) {
    try {
      BufferedReader r = new BufferedReader(new InputStreamReader(
          new java.io.FileInputStream("/data/adb/modules/dualwifi/config.sh"), "UTF-8"));
      String line;
      while ((line = r.readLine()) != null) {
        String t = line.trim();
        if (t.startsWith("#") || !t.startsWith(key + "=")) continue;
        String v = t.substring(key.length() + 1).trim();
        r.close();
        return v.isEmpty() ? def : v;
      }
      r.close();
    } catch (Throwable ignore) {}
    return def;
  }
  private static int readIntConf(String key, int def) {
    try { return Integer.parseInt(readConf(key, String.valueOf(def))); }
    catch (Throwable t) { return def; }
  }

  // 实验用：读系统属性，删属性即还原（不写死在代码里）。
  private static String readProp(String key, String def) {
    try {
      Class<?> sp = Class.forName("android.os.SystemProperties");
      String v = (String) sp.getMethod("get", String.class).invoke(null, key);
      return (v == null || v.isEmpty()) ? def : v;
    } catch (Throwable t) { return def; }
  }

  private static String bandName(int band) { return band == BAND_2G ? "2.4G" : band == BAND_5G ? "5G" : "?"; }

  private static void log(String s) {
    String ts = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
    System.out.println("[" + TAG + "][" + ts + "] " + s);
    // stdout 重定向到文件时是块缓冲：不 flush 的话日志会延迟几十秒才落盘，
    // 排查时会误判成"守护卡住了"。日志必须行行可见。
    System.out.flush();
  }

  static final class Saved { Set<String> ssids = new HashSet<String>(); Set<String> noPortal = new HashSet<String>(); }
  static final class Scan { String ssid; String bssid; int band; int rssi; }
  static final class Candidate { String ssid; String bssid; int band; int rssi; boolean noPortal; boolean pinned; }
}
