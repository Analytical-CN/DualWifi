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
import android.net.wifi.WifiConfiguration;
import android.net.wifi.ScanResult;
import android.net.MacAddress;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import dualwifi.tunnel.TunnelClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
 * 双 WiFi 常驻守护：默认自动选网建第二条链路，支持 WebUI 选网络和频段。
 * 不读也不保存 Wi-Fi 密码，配网凭据由 Android 管理。
 * 用 requestNetwork + NetworkCallback 并常驻持有回调，避免被系统回收。
 */
public final class DualWifiDaemon {
  private static final String TAG = "DualWifi";
  // 状态与偏好放在模块目录之外：KernelSU 重装/升级会替换整个模块目录，
  // 用户点选的网络和开关会丢失。/data/adb 下的文件不受模块版本影响，卸载由 uninstall.sh 清理。
  private static final String STATE_DIR = "/data/adb/dualwifi";

  /**
   * status.json 的结构版本。改任何字段语义都必须 +1，并在 `文档/状态契约.md` 同步。
   *
   * 契约：守护把已知事实（是否验证、是否需要登录等）原样写出，读方一律读显式字段，
   * 不从状态名反推。同一事实若在两处各算一次，一旦不同步面板就会说谎。
   */
  private static final int SCHEMA = 3;

  // ---- 门户登录由谁处理（/data/adb/dualwifi/portal-owner，由面板写）----
  // system = 系统登录窗（默认）；module = 模块自带浏览器（带账号保险箱，可自动填表）。
  // 系统门户 intent 是隐式的 android.net.conn.CAPTIVE_PORTAL，由包管理器按默认打开方式
  // 选处理者：module 时启用入口别名并写首选 Activity（见 PortalRouting）；
  // 系统门户包全程保持启用，随时可切回。
  private static final File PORTAL_OWNER_FILE = new File(STATE_DIR, "portal-owner");
  private static final String CAPTIVE_PKG = "com.android.captiveportallogin";
  private static volatile String portalOwner = "system";
  /** 已经为哪条链路自动开过登录页（role:handle）。用户关掉后不再纠缠，
   *  直到这条链路断开重连。 */
  private static volatile String autoPortalDoneFor = "";
  private static volatile long lastAutoPortalAt = 0;
  /** 已排定等重试（息屏/60 秒窗口）的 autoOpenPortal 键：稳态兜底每 2 秒会再调一次，
   *  不去重就会每次再排一个延迟任务，几十秒后同时醒来互相开窗。 */
  private static volatile String autoPortalPendingFor = "";
  /** 连续多少轮读不到主网才判定断开：单轮可能只是系统在刷新网络列表。 */
  private static int primaryMissRounds = 0;
  private static final int PRIMARY_MISS_ROUNDS = 2;
  /** 主网最近一次被确认的 SSID（进程内记忆）：主网断开且 WLAN 仍开着时请系统重连它。 */
  private static String lastKnownPrimarySsid = "";
  private static long lastPrimaryReconnectAt = 0;
  private static final long PRIMARY_RECONNECT_GAP_MS = 60000L;
  /** 主网连上后多久仍未通过验证就尝试自动打开门户。只认能力位跳变（enteredPortal /
   *  lostValidated）会漏掉守护重启、开机、本机不派发 CAPTIVE_PORTAL 的场景：那几种情况
   *  从第一轮起就是"未验证"，没有跳变，自动登录永远不会触发。与副链 PORTAL_GUESS_MS 同口径。 */
  private static long primaryUnvalidatedSince = 0;
  private static final long PRIMARY_PORTAL_GUESS_MS = 10000L;

  // 内置规则（不对外开放，避免两份真源）：频段 1=2.4G、2=5G；
  // RSSI 门槛从 config 读取，读不到用默认值。
  private static final int BAND_2G = 1;
  private static final int BAND_5G = 2;
  // 唯一真源 = config.sh；守护直接读它，不经系统属性中转（避免两份真源）。
  private static final int MIN_RSSI = readIntConf("DUALWIFI_MIN_RSSI", -70);
  // 点选过的接入点只加这点 dB 权重，不做绝对第一：信号会衰减，绝对优先会死磕一个
  // 扫不到的接入点白等超时，而同 SSID 更强的那条要等冷却才轮上。
  private static final int PINNED_BONUS_DB = 8;
  // 候选新鲜度上限：系统受理申请后只用自己那轮扫描的候选，缓存里的旧条目一概不算，
  // 超过 60 秒的扫描结果不拿来发单。取 60 秒 = 扫描周期(20s)×3，三轮没再出现即视为扫不到。
  // age 读不到（有的机型恒 >1000.0）记 -1 不当陈旧，否则从"选错"变成"完全不选"。
  private static final long SCAN_TTL_PICK_MS = 60000L;
  private static final long SCAN_MS = readIntConf("DUALWIFI_SCAN_INTERVAL", 20) * 1000L;
  private static final boolean NOTIFY = "1".equals(readConf("DUALWIFI_NOTIFY", "1"));
  // 一轮试探的等待上限：系统在请求到达瞬间发起一轮全频段单次扫描并关联，
  // 这个窗口覆盖"一轮扫描 + 关联 + L3(DHCP)"：太短会在 IP 配置阶段撤掉正在建的连接，
  // 太长只是把一次失败拖成无谓的等待。
  private static final long REQUEST_TIMEOUT_MS = 6500L;
  /** 超时那刻副链接口已出现（系统已选定候选、正在关联/DHCP）→ 再宽限这么久，
   *  不半路撤单；否则会在 L3 配置完成前把正要建成的连接撤掉。每次请求只宽限一次。 */
  private static final long L3_GRACE_MS = 3000L;
  /** 一轮连续快速试探的次数。每次超时立刻撤单重发：release 会删掉该 band 的请求记录，
   *  再次请求即触发新一轮强制扫描。多试几轮把单次申请的随机失败率压下去。 */
  private static final int QUICK_TRIES = 4;
  /** 撤单到重发的间隔：给 ConnectivityService → NetworkFactory 的 release 消息留出执行时间，
   *  否则重发时旧记录还在，setMultiInternetConnectionWorksource 里 "band already requested"
   *  直接 return，不会触发新一轮扫描。 */
  private static final long QUICK_RETRY_DELAY_MS = 600L;
  /** 自己主动 start-scan 之后等结果回来的时间：足够让本轮新结果回填到缓存再读。 */
  private static final long SCAN_REFRESH_WAIT_MS = 2600L;
  // 重写多链路模式后留给系统刷新内部状态的时间：写完立刻发单会被静默吞掉。
  private static final long MODE_REWRITE_SETTLE_MS = 5000L;
  // 退避台阶：失败 1/2/3 次分别等这么久。单次申请能否建成是概率事件——系统那一轮扫描
  // 常被射频掐断，失败多半是这轮运气不好而非信号不行，所以台阶要短、重试才是解法。
  // 不担心请求堆积：每次超时都先 releaseCurrent() 撤单，系统侧同时只有一张申请单。
  private static final long[] BACKOFF_STEPS_MS = {1000L, 2000L, 5000L};
  // 守护先触发扫描，等 2 秒再读；Age 只作观察和日志，不拿它否决缓存。
  private static final long SCAN_SETTLE_MS = 2000L;
  // 切到 mode=2 后要让 wificond 把第二个 STA 接口建出来再发申请单；
  // 切完立刻 request 会因接口未就绪而空等。
  /** 模式摆正后再等一小会儿发单：给 STA 状态一点 settle 即可，
   *  模式重写的等待由 rewriteMode 自己负责，这里不重复扣时间。 */
  private static final long STA_READY_MS = 300L;
  // 并发模式只能取 2：本机多链路工厂只处理 2=MULTI_AP；1=DBS 的请求它收下后从不匹配
  // （第二个接口不会出现），0 是关闭。
  // 硬边界：扫描频段与 mode 无关；扫不到 2.4G 是双接口同时在线时射频掐断了全信道扫描，
  // 不是 mode 的限制。为扫描去改 mode 只会刷新系统内部状态、把正在协商的申请单静默吞掉。
  private static final int TARGET_MODE = 2;

  private static ConnectivityManager cm;
  private static WifiManager wifi;
  private static PowerManager power;
  private static Context ctx;
  // 高性能 WifiLock 让无线接口在息屏期间保持活跃：息屏后系统会把 WLAN 送进省电并挂起，
  // 扫描被打断，第二条链路必然超时。它只解决息屏省电这一种中断，
  // 不解决亮屏时双接口抢射频导致的扫描失败（见 TARGET_MODE 注释）。
  private static WifiManager.WifiLock wifiLock;
  private static Network primaryNetwork;
  private static boolean primaryPortal, primaryValidated;
  private static boolean validated;
  private static Preference secondPref = new Preference("", 0);
  /** 可选开关（preferences.json 顶层 secondaryFallback，默认 false）：所选第二 WiFi 连续
   *  FALLBACK_AFTER_MS 扫不到时，先用其它已保存网络顶上（fallbackActive=true）；所选 SSID
   *  一重新出现在扫描里就释放临时网络、切回所选。关闭时只等所选 SSID（v1.37 行为）。 */
  private static volatile boolean secondaryFallbackPref = false;
  /** 主链路策略（preferences.json 顶层 primaryPolicy）：
   *  system   跟随系统（默认）：主网由系统自由切换，撞频时等系统拆掉再被动重建；
   *  yield    撞频让位：主网频段与副链相同的时候，模块主动释放副链并在互补频段重建；
   *  takeover 接管主链：锁定当前主 WLAN（primaryLock），系统换到别的网时切回。 */
  private static volatile String primaryPolicy = "system";
  private static String primaryLockSsid = "", primaryLockBssid = "";
  private static int primaryLockBand = 0;
  private static long lastLockEnforceAt = 0, lastLockNoteAt = 0;
  /** 上次同步给门户 APK 的静默开关值（null=还没同步过）。 */
  private static String portalSilentSynced = null;
  private static long lastPortalSilentTryAt = 0;
  /** ZUI 自启白名单：加过一次（或确认非 ZUI）后不再重复调用 binder。 */
  private static boolean zuiAutorunDone = false;
  private static long lastZuiAutorunAt = 0;
  /** 通知看护：最近一次通知内容（看护重发用）与 60 秒节流。 */
  private static long lastNotifyWatchAt = 0;
  private static volatile String lastNotifyTitle = "双频并联";
  private static volatile String lastNotifyText = "正在工作";
  private static volatile boolean fallbackPosted = false;
  private static final java.util.concurrent.atomic.AtomicBoolean notifyWatching =
      new java.util.concurrent.atomic.AtomicBoolean(false);
  /** 接管模式配合的框架开关：已连接时关闭「关联网络选择」，系统不会因扫描到别的网络而换主网。
   *  只在内存里生效，重启/Wi-Fi 开关可能复位，所以接管期间定期补设；退出时恢复为默认。 */
  private static boolean assocSelectionOff = false;
  private static long assocSelectionAppliedAt = 0;
  private static final long FALLBACK_AFTER_MS = 90000L;
  private static boolean fallbackActive = false;
  private static long targetMissingSince = 0L;
  /** 回退模式下复查所选 SSID 是否回来：本轮探测发 start-scan 的时刻（0=没有待读结果）。 */
  private static long fallbackProbeAt = 0L;
  private static final long FALLBACK_PROBE_SETTLE_MS = 3500L;
  private static final long FALLBACK_RECHECK_EVERY_MS = 18000L;
  private static long lastFallbackCheckAt = 0L;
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
  /** 副链连上后多久还没通过验证，就当成网关可能在拦，主动打开登录页。
   *  判据用"连上多久还没验证"而非能力位：本机 CAPTIVE_PORTAL 来得晚、留得短，
   *  系统判 captive 后要等一个很长的退避周期才重验，等能力位就是干等。
   *  配套处理见 askSystemToRecheck()。 */
  private static final long PORTAL_GUESS_MS = 10000L;
  /** 请系统重测的最小间隔。sampleStatus 每 2 秒一轮，不节流就成了连续轰炸。 */
  private static final long RECHECK_MIN_GAP_MS = 15000L;
  private static final AtomicReference<ConnectivityManager.NetworkCallback> heldCb =
      new AtomicReference<ConnectivityManager.NetworkCallback>();
  private static final AtomicReference<String> currentSsid = new AtomicReference<String>("");
  private static final AtomicReference<Integer> currentBand = new AtomicReference<Integer>(0);
  // 门户登录会过期：过期时链路对象还在，只是 capability 从 VALIDATED 变成 CAPTIVE_PORTAL。
  private static final AtomicBoolean portalNeeded = new AtomicBoolean(false);
  private static final AtomicBoolean requesting = new AtomicBoolean(false);
  /** 每条链路最近一次请系统重测的时刻 + 是否已有一轮在跑。节流按链路分开：
   *  主链未验证时每 15 秒会把全局配额用掉，副链登录成功后反而发不出重测请求。 */
  private static final java.util.Map<Long, Long> recheckAtByLink =
      new java.util.concurrent.ConcurrentHashMap<Long, Long>();
  private static final AtomicBoolean rechecking = new AtomicBoolean(false);

  // ---- 副链转发（本地代理 / 按 uid 分流）----
  // 规则清单文件：卸载/停守护/进程被杀后重启时的唯一清理凭据，每行 "v4|v6 优先级 uid"。
  private static final File RELAY_RULES_FILE = new File(STATE_DIR, "relay-rules");
  private static final LocalProxy localProxy = new LocalProxy();
  private static volatile RelayPref relayPref = RelayPref.DEFAULT;
  private static volatile String relayError = "";
  private static volatile boolean relayProxyRunning = false;
  private static volatile boolean relaySplitActive = false;
  private static volatile int relayAppliedUids = 0;
  private static String appliedRuleSig = "";
  private static String failedRuleSig = "";
  private static long failedRuleAt = 0;
  private static String lastRuleError = "";
  private static String lastRelaySig = "";

  // ---- 多路径隧道（用户自建服务端；默认关闭，地址/令牌全来自 preferences.json）----
  private static volatile TunnelPref tunnelPref = TunnelPref.DEFAULT;
  private static volatile TunnelClient tunnelClient = null;
  private static volatile String tunnelError = "";
  private static String tunnelActiveSig = "";
  private static String lastTunnelSig = "";
  private static volatile String tunnelCaptureError = "";
  private static final TunCapture.Logger TUN_LOG = new TunCapture.Logger() {
    @Override public void log(String message) { log(message); }
  };

  /** 副链卡在哪一段——给人看的状态，不参与判断。与状态机的 lastState 分开：
   *  lastState 服务代码逻辑，同一个状态可能对应完全不同的处境；这里把用户关心的
   *  四个问题（选没选出目标、系统受理并扫到候选没、验证过没、门户弹出没）一一记录，
   *  由产生事实的那步直接写入，不从别的字段反推。 */
  private static volatile String stage = "IDLE";
  private static volatile long stageSince = 0;
  private static volatile String stageWhy = "";
  /** 主网"需要登录"事件计数。它只用来给自动弹窗做去重键：
   *  主网的 Network 句柄长期不变，按句柄去重会让第二次掉认证永远不弹。 */
  private static volatile int primaryPortalEpoch = 0;

  private static void setStage(String s, String why) {
    if (!s.equals(stage)) {
      stage = s;
      stageSince = System.currentTimeMillis();
    }
    stageWhy = why;
  }
  // 成功提醒去重：一次建链只提醒一次；断开后清掉，下次重连再提醒。
  private static final AtomicBoolean upNotified = new AtomicBoolean(false);
  // wificond 僵死判据：扫描缓存全是 >1000s。
  // 扫描缓存"救一次"的最小间隔。救 = 请求一次重扫，不杀进程——
  // 杀 wificond 会连带关掉整块 Wi-Fi（见 healScanIfStale）。
  private static long lastHealAt = 0;
  private static final long HEAL_COOLDOWN_MS = 10 * 60 * 1000L;
  private static String primarySsid = "", primaryBssid = "", secondaryBssid = "";
  /** 主网身份最后一次被成功读到的时刻（毫秒）。主网几小时不变是正常的，
   *  所以这里记的是"确认时间"而不是"变化时间"——读到了就是又确认了一次。
   *  读方（面板/CLI）用它判断主网那一半信息是不是已经过期，不许拿整个文件的
   *  ts 当主网的新鲜度：副链每轮都在写，主网可能十分钟前就没读到了。 */
  private static volatile long primarySeenAt = 0;
  // 已发单、系统还没回话的目标接入点。面板要能在"协商中"这一段时间里认出
  // "我等的是不是你点的那一条"，否则只能看到一个查不到任何东西的状态文件。
  private static String targetBssid = "";
  /** 上一次为「申请点 ≠ 实际连上的接入点」打过日志时的那张申请单，避免每条 capability 回调都刷一遍。 */
  private static String lastMismatchLogged = "";
  private static int primaryBand = 0;
  /** 主网当前频点（MHz）。定向扫描除了目标频段全信道，还要带上这一个主网信道：
   *  系统 WifiNetworkSelector.getCandidatesFromScan 有硬要求——本批结果里必须含当前主网
   *  BSSID，否则整批候选被清空，不含主网信道的定向扫描因此整批被丢弃。
   *  只加这 1 个信道，不扫整张 5G 表：整表会扫出其它 5G 强信号已保存网络，
   *  系统普通选网会借机换掉主网。 */
  private static volatile int primaryFreq = 0;
  private static int failStreak = 0;
  // 接入点冷却必须分两种，混成一个就会自己把自己锁死：
  //   硬失败——系统明确拒绝（onUnavailable）或"onAvailable 但没有第二接口"的假成功：
  //     这个接入点真的不能要，冷却 90 秒。
  //   软错过——申请静默超时，多半是扫描被射频掐断、没把它带回候选，不是接入点坏了：
  //     只短暂冷却让同一轮别立刻重选它，连续多次才升级成硬失败。
  private static final Map<String, Long> bssidFailAt = new HashMap<String, Long>();
  private static final Map<String, Long> bssidMissAt = new HashMap<String, Long>();
  private static final Map<String, Integer> bssidMissCount = new HashMap<String, Integer>();
  private static final long BSSID_COOLDOWN_MS = 90000L;
  /** 快速重试里的短冷却：只让同一台在下一轮试探前排后，不能长到把快速重试自己挡住。 */
  private static final long BSSID_MISS_COOLDOWN_MS = 500L;
  private static final int SOFT_MISS_PROMOTE = 3;
  /** 本轮连续几次试探没成。0 = 没有在快速重试；
   *  到 QUICK_TRIES 才算一轮真失败（记失败退避、凭据检查、模式检查）。 */
  private static int quickTries = 0;
  /** 上一轮读到的已保存网络集合；快试期间复用，省掉每轮一条 cmd wifi list-networks。 */
  private static Saved savedSnapshot = null;
  /** 上一张申请单的目标。快试期间系统的强制扫描会把旧的目标频段结果覆盖掉，此时 pick
   *  可能返回 null；但重发这张单本身就会让系统再扫一轮——所以重试直接用回它，
   *  不依赖缓存里此刻还有它。 */
  private static Candidate lastTried = null;
  /** 快试轮换：同一轮重试里已经发过单的 BSSID。单轮扫描只带回少数接入点，
   *  固定 pin 同一台时只要这轮没扫到它就整轮白等；换一台本轮没试过的发单，
   *  下一轮强制扫描命中概率更高。quickTries == 0 时清空。 */
  private static final java.util.Set<String> quickTried = new java.util.HashSet<String>();
  /** 发单后隔多久补一轮目标频段定向扫描：给系统登记请求、启动它自己那轮强制扫描留间隔。
   *  见 request() 里的补扫代码段。 */
  private static final long SCAN_FEED_DELAY_MS = 100L;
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
  // ---- 主网保护 ----
  // requestNetwork 带的是 WifiNetworkSpecifier。只要多链路工厂没接这张单（mode 被复位、
  // 工厂刚重启、形状判定临时不满足），就会落到普通 WifiNetworkFactory 手里——那条路径
  // 会把 STA 切到目标网络，先拆掉当前主网。用户看到的就是"WiFi 自己关了/主网掉了"。
  // 无法百分百避免，但能立刻识别并停手：发单后一段时间内主网 SSID 变了，或变成申请的
  // 那个 SSID+频段 → 判定溅出，暂停发单（已建成的副链照旧保持）并通知说明原因。
  private static long lastRequestAt = 0;
  private static String reqPrimarySsid = "";
  private static String reqTargetSsid = "";
  private static String reqTargetBssid = "";
  private static int reqTargetBand = 0;
  private static int reqTargetFreq = 0;
  private static long protectUntil = 0;
  private static final long PROTECT_MS = 5 * 60 * 1000L;
  private static final long SPILL_WINDOW_MS = 30000L;
  // 模式重写保护：写完一次至少等一段冷却；连续几次没让运行时变成目标模式就不再写。
  // 反复 0→2 会把系统的多链路状态刷乱，每次写都可能把正在协商的申请单静默吞掉。
  private static long lastModeRewriteAt = 0;
  private static int modeRewriteFails = 0;
  private static final long MODE_REWRITE_MIN_INTERVAL_MS = 90000L;
  private static final int MODE_REWRITE_MAX_FAILS = 3;
  // 副链刚掉时的短暂等待：那一刻系统正在拆旧接口，立刻发单最容易溅到普通工厂。
  private static long lastLostAt = 0;
  private static final long LOST_GRACE_MS = 5000L;
  // 候选池：扫描是采样不是快照，单轮结果必然残缺（见 readScanResults 里的说明）。
  // 扫到过就记住，超过 TTL 没再出现才淘汰，选网一律从池里取。
  // 并发 Map：scanFeed 的 WifiScanner 回调线程会往池里写（见 onResults），
  // 主线程的 pick/readScanResults 同时读，普通 HashMap 会偶发 ConcurrentModificationException。
  private static final Map<String, Scan> pool = new java.util.concurrent.ConcurrentHashMap<String, Scan>();
  private static final Map<String, Long> poolSeen = new java.util.concurrent.ConcurrentHashMap<String, Long>();
  /** 定向扫描（scanFeed）结果里最近一次看到某个 BSSID 的时刻：缓存里的旧候选
   *  不如刚刚空口上真被扫到的那台可靠，选 pin 时优先用它（12 秒内）。 */
  private static final Map<String, Long> feedSeen = new java.util.concurrent.ConcurrentHashMap<String, Long>();
  private static final long FEED_PRIORITY_MS = 12000L;

  private static boolean feedRecent(String bssid) {
    if (bssid == null) return false;
    Long t = feedSeen.get(bssid);
    return t != null
        && android.os.SystemClock.elapsedRealtime() - t.longValue() < FEED_PRIORITY_MS;
  }
  private static final long POOL_TTL_MS = 180000L;

  public static void main(String[] args) {
    Looper.prepare();
    // 第一件事留下自己的 PID：面板判"服务在不在"靠它。不用 pgrep 匹配命令行——
    // 那在这台机器上不可靠，PID 文件才是明确的判据。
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
      initScanFeed();
      registerScreenOn(ctx);
      refreshPortalOwner();
      ensureNotifyPermission();
      // 启动即有常驻通知（前台服务起来），不用等第一次状态变化。
      notifyOnce("init", "双频并联", "服务已启动，正在工作");
      enforcePortalOwner();
      retireLegacyNotifications();
      WebUiCli.useContext(ctx);
      // 上一次进程若被强杀，可能留下分流规则或 TUN 策略路由；先清干净再开始新一轮。
      removeSplitRules();
      TunCapture.cleanupResidual(TUN_LOG);
      Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
        @Override public void run() {
          try { localProxy.stop(); } catch (Throwable ignore) { }
          try { removeSplitRules(); } catch (Throwable ignore) { }
          try { TunCapture.cleanupResidual(TUN_LOG); } catch (Throwable ignore) { }
          try { stopTunnelClient(); } catch (Throwable ignore) { }
        }
      }, "dualwifi-relay-cleanup"));
      startCommandChannel();
      // 通知看护从 60 秒后开始算：启动瞬间门户 APK 可能还没装好（ensure_portal_app 在守护之后），
      // 先让 notifyOnce("init") 自己走完拉起/降级，避免同一秒两次并发拉服务。
      lastNotifyWatchAt = android.os.SystemClock.elapsedRealtime();
      handler.post(checkPortal);
      log("daemon start uid=" + android.os.Process.myUid()
          + " minRssi=" + MIN_RSSI + " scanMs=" + SCAN_MS + " notify=" + NOTIFY
          // 熄屏判断全靠 power：它若为 null 又恒报"亮着"，整套息屏保护就失效
          // （息屏照样发单 → 系统不处理 → 超时 → 重发）。启动时摊开它的状态便于确认。
          + " power=" + (power == null ? "null" : (power.isInteractive() ? "interactive" : "asleep")));
      // 启动不先降 mode=0：紧接着 ensureTarget 又升 2，两次写间隔太短会让系统
      // 多链路状态刷新不过来，之后申请单被静默吞掉。模式只在真正需要时写：
      // 选网阶段降 0，建链阶段升 2。
      handler.post(tick);
      Looper.loop();
    } catch (Throwable t) {
      log("FATAL " + t);
      t.printStackTrace();
    }
  }

  /** Android 13+ 状态通知要运行时权限；模块浏览器装好却没授权，通知会静默消失。
   *  root 直接授予一次（幂等）；仅在缺权限时补，已有权限无副作用。 */
  private static void ensureNotifyPermission() {
    try {
      runCmd("pm grant dualwifi.portal android.permission.POST_NOTIFICATIONS");
      // 后台启动/前台服务豁免：ZUI（联想拯救者，设备 Y700）自启管理只认系统豁免位，不认 pm grant 之外的口头约定。
      for (String op : new String[] {"START_FOREGROUND", "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND"}) {
        runCmd("cmd appops set dualwifi.portal " + op + " allow");
      }
      runCmd("cmd deviceidle whitelist +dualwifi.portal");
    } catch (Throwable ignore) { }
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

  /** 亮屏立刻重建：Doze 会推迟定时器、挂起 WLAN、打断扫描，靠轮询用户亮屏后要干等；
   *  监听亮屏才能做到解锁即连上。 */
  private static void registerScreenOn(Context ctx) {
    try {
      android.content.IntentFilter filter =
          new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON);
      ctx.registerReceiver(new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, android.content.Intent intent) {
          failStreak = 0;          // 休眠期间的失败不算数，立刻解除退避
          lastFailAt = 0;
          // 亮屏是唯一能确认"用户在场"的时刻，模式重写失败计数在这里归零：
          // 系统可能只是当时没接受，不该因那几次就把整段会话判死。
          modeRewriteFails = 0;
          // 注册监听时系统可能立刻回放一次亮屏，和常规定时器撞在一起会让同一周期
          // 连跑两遍、排两张申请单。刚跑过就不要再排。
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
      // 定时器只负责节奏，绝不碰 multi-internet 模式：模式只有一个写入口（ensureTarget），
      // 两处都写会出现刚设 mode=2 建链、下一秒被定时器改回 0 把接口拆掉。
      // 用户点选由 checkPortal 即时响应，这里不重复判断偏好——两处响应会让同一周期
      // 连跑两遍、连排两张申请单。
      lastTickCycleAt = android.os.SystemClock.elapsedRealtime();
      scheduleCycle(SCAN_SETTLE_MS);
      handler.postDelayed(this, SCAN_MS);
    }
  };

  private static final AtomicBoolean cycling = new AtomicBoolean();
  // 同一时刻只允许一张"待执行的周期"。常规定时器、亮屏广播、失败重扫、冷却等待都会
  // 请求跑一轮；各排各的会让同一秒跑两遍、间隔被压得过短。统一走 scheduleCycle 合并。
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
      // 心跳先写，位置在所有 return 之前：进程活着不等于在干活——
      // 进程可能卡在一条外部命令上，日志和状态文件停在那一刻，掉线也不重连。
      // 面板靠这个文件的新鲜度判断它还在不在干活。
      heartbeat();
      // 同一个周期可能被两条路径同时排进来（常规定时器 + "用户刚点选"），
      // 会出现同一秒连跑两遍 cycle、连排两张申请单。只允许一个在跑。
      if (!cycling.compareAndSet(false, true)) return;
      try { cycle(); } catch (Throwable t) { log("cycle err " + t); } finally { cycling.set(false); }
    }
  };

  /** 一个完整周期：读系统数据 → 取交集 → 选网 → 建链/重建。
   *  每轮都要维持目标链路：副链掉线后必须自己回来，不能等用户再去点一次界面。 */
  private static void cycle() {
    cycle(readPreferences());
  }

  /** changed 由调用方判断：checkPortal 已读过偏好，这里不能重复读（读到的是已更新的值）。 */
  private static void cycle(boolean changed) {
    readPrimary();
    if (changed) {
      // 偏好变了说明 WebUiCli 刚动过已保存配置（输密码/点选），已保存列表的缓存立刻作废。
      invalidateSavedCache();
      // 只有用户换了目标（SSID/频段/接入点）才释放旧链路。
      // 这里不再把模式降到 0：释放回调后已无申请单，降模式纯属多余，
      // 反而会让系统在 0↔1 之间反复重启并发能力，请求必然赶不上就绪。
      // 重复点同一目标时 already-UP 的链路必须原样保留，否则一拆一建就是"开一个关一个"。
      fallbackActive = false;
      targetMissingSince = 0;
      fallbackProbeAt = 0;
      releaseCurrent();
      quickTries = 0;
      lastTried = null;
      log("target changed → release old link");
    }
    // 关掉“等不到临时换网”时，正在用的临时网络立即撤掉，回到只等所选 SSID。
    if (fallbackActive && !secondaryFallbackPref) {
      fallbackActive = false;
      targetMissingSince = 0;
      fallbackProbeAt = 0;
      quickTries = 0;
      lastTried = null;
      log("secondary fallback turned off → release fallback link");
      releaseCurrent();
    }
    // 回退模式：定期探测所选 SSID 是否回来，回来就释放临时网络，本周期立刻重新选它。
    if (fallbackActive && secondaryFallbackPref) recheckPreferredTarget();
    // 主网被系统换到与当前副链相同的频段（例如主网从 5G 换到 2.4G 的另一个网络）：
    // 双 STA 并发要求两条链路分属互补频段，系统接下来必然把副链踢掉。
    // 仅「撞频让位」与「接管主链」模式主动先释放再按新互补频段重建；默认（跟随系统）
    // 保持旧行为：不干预主网，等系统拆掉副链后按原有自愈流程重建。
    if (!"system".equals(primaryPolicy)
        && secondary.get() != null && primaryBand != 0 && currentBand.get() == primaryBand) {
      log("primary policy=" + primaryPolicy + ": primary band now " + bandName(primaryBand)
          + " equals secondary band → release and repick complementary band");
      releaseCurrent();
      lastLostAt = 0;              // 主动让位，不用等系统拆接口的收尾缓冲
      quickTries = 0;
      lastTried = null;
      writeStatus("RECONNECTING", "", 0, "主网频段已变化，正在互补频段重建扩展链路");
      scheduleCycle(300);
      return;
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
    // 只清副链自己的去重键：主链的 "primary:<epoch>" 不能被副链释放顺手清掉，
    // 否则主链静默登录还没完成时副链一掉，同一轮主链过期会被当成新事件再开一次窗。
    if (autoPortalDoneFor.startsWith("secondary:")) autoPortalDoneFor = "";
    portalNeeded.set(false);
    upNotified.set(false);
    validated = false;
    requesting.set(false);
    setStage("SEARCHING", "");
  }

  /** 副链没了的统一收尾：回调报 onLost 和"巡检发现系统已经不认它"都走这里。
   *  先走 releaseCurrent（撤掉回调 + 清状态），再记日志/通知/写状态——
   *  撤回调这一步不能省：留着注册的话，之后系统真把它彻底拆掉时会再来一次 onLost，
   *  heldCb 还指向它，于是又判一次丢失、再弹一次"已断开"，用户看到的就是反复。 */
  private static void markLost(String why) {
    releaseCurrent();
    quickTries = 0;
    lastTried = null;
    lastLostAt = android.os.SystemClock.elapsedRealtime();
    log("link lost: " + why);
    // 通知栏里那条"已连接"必须跟着改口，否则断链后它还会骗人说两条都在。
    notifyOnce("lost", "双WiFi已断开", "第二条链路已断开，正在自动重连");
    writeStatus("LOST", "", 0, "");
  }

  /** 回退模式复查：双接口同时在线时系统不做常规扫描（实测缓存 Age 只涨不新），
   *  所以按间隔主动要一轮 start-scan，几秒后读结果——看到所选 SSID 就释放临时链路切回。 */
  private static void recheckPreferredTarget() {
    if (!secondaryFallbackPref || secondPref.ssid.isEmpty()) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (fallbackProbeAt == 0L) {
      if (now - lastFallbackCheckAt < FALLBACK_RECHECK_EVERY_MS) return;
      lastFallbackCheckAt = now;
      fallbackProbeAt = now;
      log("fallback recheck: start-scan looking for " + secondPref.ssid);
      runCmd("cmd wifi start-scan");
      handler.postDelayed(new Runnable() {
        @Override public void run() { scheduleCycle(0); }
      }, FALLBACK_PROBE_SETTLE_MS);
      return;
    }
    if (now - fallbackProbeAt < FALLBACK_PROBE_SETTLE_MS - 500L) return;
    fallbackProbeAt = 0L;
    Map<String, Scan> scan = readScanResults();
    int wantBand = secondPref.band != 0 ? secondPref.band
        : (primaryBand == BAND_5G ? BAND_2G : BAND_5G);
    for (Scan sc : scan.values()) {
      if (!sc.ssid.equals(secondPref.ssid) || sc.band != wantBand) continue;
      if (sc.ageMs >= 0 && sc.ageMs > SCAN_TTL_PICK_MS) continue;
      if (sc.rssi < MIN_RSSI - 10) continue;
      log("preferred target " + secondPref.ssid + " is back (" + sc.bssid + " " + sc.rssi
          + ") → release fallback link and switch back");
      fallbackActive = false;
      targetMissingSince = 0;
      fallbackProbeAt = 0;
      quickTries = 0;
      lastTried = null;
      releaseCurrent();
      scheduleCycle(200);
      return;
    }
    log("fallback recheck: " + secondPref.ssid + " still not seen");
  }

  private static void sampleStatus() {
    // 主网刚在 cycle() 开头读过（同一轮，间隔毫秒级）。这里不再读第二次：
    // 每读一次就是一轮 getAllNetworks + 反射，纯属重复 binder。只有 sampleStatus 被
    // cycle() 调用这一条路径，所以"读过"是这里的入口保证。
    Network link = secondary.get();
    // cycle() 只在 secondary != null 时调这里；真的为空就直接退出，不要写状态。
    // 副链为空的原因（扫到什么、差多少 dB、是不是未保存）只有 ensureTarget 知道，
    // 在这里补一句空字符串会把它刚写好的解释冲掉——同一个状态两处写，必然有一处是错的。
    if (link == null) return;
    NetworkCapabilities caps = cm.getNetworkCapabilities(link);
    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
      // 句柄还在、系统已经不认它了 —— 这正是"回调没来、链路其实早就没了"的样子。
      // 必须当作丢失处理并留日志：否则状态永远停在 UP，"断了但谁都不知道"最危险。
      if (secondaryUpAt > 0
          && android.os.SystemClock.elapsedRealtime() - secondaryUpAt < CAPS_GRACE_MS) {
        logTransition("secondary.caps", "startup-grace",
            "secondary caps unavailable within startup grace (ssid=" + currentSsid.get() + ")");
        return;
      }
      if (++capsGoneRounds < CAPS_GONE_ROUNDS) {
        log("secondary capabilities empty (round " + capsGoneRounds + ") → watch one more");
        return;
      }
      markLost("system no longer reports capabilities");
      return;
    }
    capsGoneRounds = 0;
    logTransition("secondary.caps", "ok", "");
    boolean wasSecondaryValidated = validated;
    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    if (wasSecondaryValidated != validated) {
      log("[wifi] secondary validated " + wasSecondaryValidated + "→" + validated
          + " ssid=" + currentSsid.get() + "/" + bandName(currentBand.get()));
    }
    // 还没通过验证：看网关是不是其实已经放行，是的话请系统立刻重测一次。
    // 否则要等 NetworkMonitor 的长退避周期，那段时间面板只能说"需要登录"，用户反复点登录。
    if (!validated) askSystemToRecheck(link);
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
      if (!portalNeeded.getAndSet(true)) {
        log("[portal] secondary marked captive: " + currentSsid.get() + "/"
            + bandName(currentBand.get()) + " validated=" + validated);
      }
      setStage("PORTAL", currentSsid.get() + " 的网关要求网页登录");
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else if (portalNeeded.get() && !validated) {
      // Keep a known captive session stable while Android capabilities are temporarily incomplete.
      setStage("PORTAL", currentSsid.get() + " 的网关要求网页登录");
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else {
      if (portalNeeded.getAndSet(false)) {
        log("[portal] secondary portal flag cleared: " + currentSsid.get()
            + " validated=" + validated);
      }
      writeStatus(validated ? "UP" : "CHECKING", currentSsid.get(), currentBand.get(), "");
      setStage(validated ? "ONLINE" : "CONNECTED",
          validated ? "" : currentSsid.get() + " 已连上，系统还没验证通过");
      // 副链连上、系统也验证过却一直没通过，就是有东西在拦。按"连上多久还没验证"
      // 触发而非能力位——本 ROM 给副链打的 CAPTIVE_PORTAL 来得晚、留得短，等它就是干等。
      // autoOpenPortal 自带三道闸（每条链路一次/60 秒窗口/非模块接管不动），不会反复弹窗。
      if (!validated && secondaryUpAt > 0
          && android.os.SystemClock.elapsedRealtime() - secondaryUpAt > PORTAL_GUESS_MS) {
        logTransition("secondary.portalGuess", currentSsid.get() + "|" + secondaryUpAt,
            "secondary up " + ((android.os.SystemClock.elapsedRealtime() - secondaryUpAt) / 1000)
                + "s without validation → try auto portal");
        autoOpenPortal("secondary", link);
      }
    }
  }

  /** 没有副链时尝试建一条。失败按指数退避，避免弱信号下每 20 秒打一次申请风暴。 */
  private static void ensureTarget() {
    // 一次申请未出结果前不要重复发单；超时由 request() 自己撤回。
    if (requesting.get()) return;
    long guardNow = android.os.SystemClock.elapsedRealtime();
    // 刚断链时系统还在拆旧接口，此刻发单最容易被普通工厂接走、顺手把主网也换了。
    if (lastLostAt > 0 && guardNow - lastLostAt < LOST_GRACE_MS) {
      logTransition("ensure.grace", "wait|" + lastLostAt,
          "link lost grace: waiting for system to finish old teardown ("
              + ((guardNow - lastLostAt) / 1000) + "s/" + (LOST_GRACE_MS / 1000) + "s)");
      writeStatus("RECONNECTING", "", 0, "链路刚断开，等系统收尾后再重连");
      scheduleCycle(LOST_GRACE_MS);
      return;
    }
    // 上一次发单把主网带走了：这段时间一条单都不发，宁可不建副链。
    if (protectUntil > guardNow) {
      long minutes = (protectUntil - guardNow) / 60000L + 1;
      logTransition("ensure.protected", String.valueOf(protectUntil),
          "primary protect window active (~" + minutes + " min left): no new request");
      writeStatus("PROTECTED", "", 0, "为保护主网络，已暂停建链约 " + minutes + " 分钟");
      scheduleCycle(30000);
      return;
    }
    // 模式位先摆正，与亮屏无关：重启后它复位成 0，摆正要真的走一遍 0→2 再等待。
    // 等到亮屏才做会让用户亮屏后还要干等；开机时屏幕本来就是灭的。
    // 息屏这里只摆正模式位、不发建链请求。（发单前还会再确认一次：中间隔着扫描，
    // 模式可能被 Wi-Fi 关开或别的东西复位。）
    final int bootMode = systemMode();
    if (bootMode >= 0 && bootMode != TARGET_MODE) {
      if (modeRewriteFails >= MODE_REWRITE_MAX_FAILS) {
        // 连写多次运行时仍不是目标模式：停手。继续 0→2 只会把多链路状态越搅越乱，
        // 每次写都可能把已建成的链路和正在协商的申请单一起吞掉。
        log("mode still " + bootMode + " after " + modeRewriteFails + " rewrites → stop rewriting");
        writeStatus("MODE_BLOCKED", "", 0, "系统未接受双链路模式，稍后自动重试");
        scheduleCycle(60000);
        return;
      }
      modeRewriteFails++;
      log("system mode=" + bootMode + " ≠ " + TARGET_MODE
          + " → rewrite (attempt " + modeRewriteFails + ")");
      rewriteMode();
      return;
    }
    // 息屏（Doze）时系统根本不处理第二条链路的申请：同样参数亮屏很快建成，
    // Doze 下发单只会攒失败、进冷却；用户一亮屏恰好卡在冷却里就一直连不上。
    // 已建成的照旧保持（WiFiLock 让接口不进省电），断了也等亮屏再补。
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
    // 刚触发过扫描：等结果回填缓存再判。等够后要自己把 cycle 排回来——
    // 只 return 不重排会被拖到常规定时器下一拍。
    if (lastScanAt > 0 && now - lastScanAt < SCAN_REFRESH_WAIT_MS) {
      logTransition("ensure.scanWait", String.valueOf(lastScanAt),
          "waiting for scan cache refill (" + (SCAN_REFRESH_WAIT_MS - (now - lastScanAt)) + "ms)");
      scheduleCycle(SCAN_REFRESH_WAIT_MS - (now - lastScanAt) + 100);
      return;
    }
    Saved saved = (quickTries > 0 && savedSnapshot != null) ? savedSnapshot : readSavedNetworks();
    if (quickTries == 0) savedSnapshot = saved;   // 快试期间 5 秒内不会再保存网络，复用上一轮
    Map<String, Scan> scan = readScanResults();// cmd wifi list-scan-results（顺带更新 scanAllStale）
    healScanIfStale();                        // 扫描缓存长时间没更新 → 只请求重扫，绝不杀进程
    log("cycle saved=" + saved.ssids.size() + " scan=" + scan.size()
        + " primary=" + primarySsid + "/" + primaryBand + " secondary=-");

    // 目标频段 = 主网互补（主网 5G→挑 2.4G，主网 2.4G→挑 5G）；主网未知时默认 2.4G。
    int wantBand = primaryBand == BAND_5G ? BAND_2G : primaryBand == BAND_2G ? BAND_5G : BAND_2G;
    String pinnedBssid = secondPref.bssid;
    // 用户点选的接入点连续两次没建成，这一轮别再 pin 着它。pin 是"优先试用户选的"，
    // 不是"死磕它"：pin 会放宽信号门限，弱信号单照样发出去，而系统对多链路候选有自己
    // 的门限，结果每轮发一张注定失败的单白等超时。放开后按 RSSI 选这个网络里最强的
    // 接入点——用户要的本来就是"这个网络的第二条链路"。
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
    setStage("SEARCHING", "在 " + bandName(wantBand) + " 里找 "
        + (secondPref.ssid.isEmpty() ? "已保存网络" : secondPref.ssid) + " 的接入点");
    Candidate picked = pick(saved, scan, wantBand, pinnedBssid);
    String pickVia = "scan-cache";
    // 刚在定向扫描结果里出现过的接入点比缓存旧候选可靠（缓存可能是几十秒前的采样）。
    // 当前 pick 到的不在 feedSeen 里时，改用最近扫到的那台做 pin。
    if (picked == null || !feedRecent(picked.bssid)) {
      Candidate fresh = pickFromPool(saved, wantBand, pinnedBssid, true);
      if (fresh != null && (picked == null || !fresh.bssid.equalsIgnoreCase(picked.bssid))) {
        log("prefer freshly scanned " + fresh.bssid + " (" + fresh.rssi + ") over "
            + (picked == null ? "null" : picked.bssid));
        picked = fresh;
        pickVia = "fresh-feed";
      }
    }
    if (picked == null) {
      // 扫描缓存里这个频段是空的（强制扫描把结果冲掉、或 app 扫描被驱动 abort）。
      // 池子里最近扫到过的候选照样可以发单：发单本身会让系统再强制扫一轮，
      // 成败靠这一轮扫描，不依赖缓存此刻有没有它。没这个兜底，扫描一坏就永远卡在 NO_CANDIDATE。
      Candidate fromPool = pickFromPool(saved, wantBand, pinnedBssid, false);
      if (fromPool != null) {
        picked = fromPool;
        pickVia = "pool";
        log("pick from pool (scan cache has no band " + wantBand + " result) bssid="
            + picked.bssid + " rssi=" + picked.rssi);
      }
    }
    if (picked == null && quickTries > 0 && lastTried != null
        && lastTried.band == wantBand && !bssidHardCooling(lastTried.bssid)) {
      // 快试期间系统那轮扫描会把旧结果覆盖掉。重发这张单本身就会触发新一轮扫描，
      // 所以用回上一张单的目标，不等缓存再"长出"它来。
      picked = lastTried;
      pickVia = "quick-last";
      log("quick retry use last candidate " + picked.bssid + " band " + wantBand);
    }
    final Candidate best = picked;
    if (best == null) {
      if (pickBlockedByCooldown) {
        // 这一轮没得连（唯一候选刚失败），等冷却快过去再试，不必频繁读缓存。
        logTransition("ensure.nocand", "cooldown|" + wantBand,
            "no candidate for " + bandName(wantBand) + ": only APs in cooldown, wait 15s");
        setStage("SEARCHING", bandName(wantBand) + " 的候选刚失败过，正在等它冷却");
        writeStatus("BACKOFF", "", 0, "接入点刚失败，冷却后再试");
        scheduleCycle(15000);
        return;
      }
      // 可选“等不到临时换网”：仅当用户开关开启时，所选 SSID 连续 FALLBACK_AFTER_MS 扫不到
      // 才放宽到其它已保存网络顶上（fallbackActive）；所选 SSID 一回来就切回（recheck）。
      if (secondaryFallbackPref && !fallbackActive && !secondPref.ssid.isEmpty()) {
        if (targetMissingSince == 0) targetMissingSince = now;
        if (now - targetMissingSince >= FALLBACK_AFTER_MS) {
          log("selected target " + secondPref.ssid + " unavailable " + (now - targetMissingSince)
              + "ms → fallback to any saved network (will switch back when it returns)");
          fallbackActive = true;
          targetMissingSince = 0;
          lastFallbackCheckAt = 0;
          scheduleCycle(200);
          return;
        }
        logTransition("ensure.fallbackWait", secondPref.ssid + "|" + targetMissingSince,
            "selected " + secondPref.ssid + " missing "
                + ((now - targetMissingSince) / 1000) + "s/"
                + (FALLBACK_AFTER_MS / 1000) + "s before temporary fallback");
      }
      // 本轮扫描里没有候选。分两种情况：池子里最近出现过（采样漏了，再扫还能等到），
      // 或压根没出现过（这个频段现在真的没这个网络）。
      // 扫描与多链路模式无关，这里不降 mode：频繁改模式会让系统内部状态刷新不过来、
      // 把申请单静默吞掉。
      boolean seenRecently = poolHasBand(wantBand, saved);
      // 两句话必须分开说："采样漏了再等一会"和"这频段现在真没这个网络"是两回事，
      // 后者用户该做的是换个网络，一直等不会有结果；含糊地说"正在扫描"只会让人以为模块坏了。
      String want = secondPref.ssid.isEmpty() ? "已保存网络" : secondPref.ssid;
      setStage("SEARCHING", seenRecently
          ? "最近一分钟扫到过 " + bandName(wantBand) + " 的 " + want + "，这一轮采样漏了，正在重扫"
          : "最近一分钟内 " + bandName(wantBand) + " 频段上没有 " + want + " 的信号");
      // "这一轮有什么、目标最后一次扫到是多久前"只算一次，扫描与没候选两条路径共用同一句，
      // 让用户看到具体原因，而不是含糊的"正在扫描"。
      BandReport rep = bandReport(scan, wantBand, saved, secondPref.bssid, secondPref.ssid);
      boolean autoMode = secondPref.bssid.isEmpty() || !rep.pinnedSeen;
      String note = noCandidateNote(rep, wantBand, newestSavedAgeMs(scan, wantBand, saved));
      // 点选的那台接入点还在扫描里、却没选出候选：只有信号低于放宽门限才算"信号不足"，
      // 其它情形（同 SSID 被主网占着、正在冷却）不扣这顶帽子。
      String pinnedNote = rep.wantRssi != -127 && rep.wantRssi < MIN_RSSI - 10
          ? "所选接入点信号 " + rep.wantRssi + "dBm 低于下限（" + (MIN_RSSI - 10) + "），靠近路由器再试"
          : "所选接入点这一轮没能发单，稍后自动重试";
      logTransition("ensure.nocand", note + "|auto=" + autoMode + "|seen=" + seenRecently
              + "|band=" + wantBand,
          "no candidate for " + bandName(wantBand) + " (auto=" + autoMode
              + ", seenRecently=" + seenRecently + ", failStreak=" + failStreak + "): " + note);
      // 扫描节流：双接口同时在线时全信道扫描抢不到射频、必被驱动掐断，扫得越勤
      // 越容易让主网连接跟着抖。只扫目标频段，绝不用全信道 start-scan：后者会扫出主网
      // 所在频段上更强的已保存网络，系统普通选网会借机把主网换走。
      if (now - lastScanAt > 30000) {
        lastScanAt = now;
        scanFeed(wantBand, 0);
        writeStatus("SCANNING", "", 0, note);
        log("scan for band " + wantBand + (seenRecently ? " (missed in this sample)" : " (nothing seen)"));
        scheduleCycle(SCAN_REFRESH_WAIT_MS + 100);
        return;
      }
      // 刚扫过还是没有：只有"这个频段确实没有网络"才算一次失败，采样漏掉不算。
      // 复查间隔短，失败计数要节流，否则 failStreak/backoff 虚高。
      if (!seenRecently && now - lastFailAt > 30000) {
        failStreak++;
        lastFailAt = now;
      }
      // 只有"用户点的那条还在扫描结果里"才算他明确在等它。扫不到了还继续说"信号不足"，
      // 用户就永远不知道旁边还有能用的——退回自动口径，把"附近有什么"说出来。
      writeStatus("NO_CANDIDATE", "", 0, autoMode ? note : pinnedNote);
      if (autoMode) maybeHintUsable(rep, wantBand);
      // 刚扫过还没结果/采样没扫到：短间隔回来再看，别干等常规 tick。
      // （若已过了补扫阈值，上面会走补扫分支；这里只负责短间隔复查。）
      scheduleCycle(6000);
      return;
    }
    // 有候选了：连续的"没候选"计时归零，下次缺链要重新从零算起。
    noCandidateSince = 0;
    targetMissingSince = 0;
    logTransition("ensure.nocand", "ok", "");
    logTransition("ensure.target", best.ssid + "|" + best.bssid + "|" + best.band + "|" + best.rssi,
        "candidate chosen via " + pickVia + ": " + best.ssid + "/" + bandName(best.band)
            + " bssid=" + best.bssid + " rssi=" + best.rssi
            + " age=" + (best.ageMs >= 0 ? (best.ageMs / 1000) + "s" : "?")
            + " quickTries=" + quickTries + " failStreak=" + failStreak);
    // 连续失败时，这一轮扫到的接入点多半只是采样残留。系统发单只认当前扫描缓存
    // （池子里记着的发不出去），所以先重扫一次，让缓存吐出同频段的其它接入点再挑。
    if (failStreak >= 2 && now - lastScanAt > 10000) {
      lastScanAt = now;
      // 同样只扫目标频段，理由同上（全信道扫到主网强网络会让系统换主网）。
      scanFeed(wantBand, 0);
      writeStatus("SCANNING", "", 0, "正在重新扫描 " + bandName(wantBand) + "，换个接入点再试");
      log("failStreak=" + failStreak + " → rescan before re-request");
      scheduleCycle(SCAN_REFRESH_WAIT_MS + 100);
      return;
    }
    // 有候选了，但上一轮刚失败：按退避等一会，避免弱信号下反复发单超时。
    // 放在选网之后，退避期不会耽误扫描，亮屏后也能第一时间看到新候选。
    if (failStreak > 0 && now - lastFailAt < backoffMs()) {
      logTransition("ensure.backoff", failStreak + "|" + lastFailAt,
          "backoff after " + failStreak + " failures: "
              + (backoffMs() - (now - lastFailAt)) + "ms left (target=" + best.bssid + ")");
      writeStatus("BACKOFF", "", 0, "第 " + failStreak + " 次未建成，稍后自动重试");
      // 退避到点就回来，别干等 20 秒的常规 tick。
      scheduleCycle(Math.max(500L, backoffMs() - (now - lastFailAt)));
      return;
    }
    // 失败过一次之后才查凭据：查一次要跑 dumpsys，首次没失败过就不必付这个成本。
    // 一旦确认凭据失效就不再发单——发出去也是没有候选的单，只会白等还让界面看起来像
    // "网络有问题"而不是"密码错了"。判据只用来提示，每若干轮放行一次真实申请，
    // 避免误判把链路永久锁死。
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
    // 发单前再确认一次模式（本轮开头摆正过，中间隔了扫描可能又被复位）：只信系统内存里的值。
    // Wi-Fi 关开、进程异常退出都会复位模式，只凭"我设过 2"的进程内记录会误判、发单落空。
    final int sysMode = systemMode();
    if (sysMode >= 0 && sysMode != TARGET_MODE) {
      // 直接把 2 再写一遍系统不刷新，必须真的走一遍 0→2 才生效。
      modeRewriteFails++;
      log("system mode=" + sysMode + " ≠ " + TARGET_MODE + " → rewrite, retry after settle");
      // 不在这里排下一轮：rewriteMode 要先写 0、等待、再写 2。太早发单时系统还没刷新，
      // 单会被静默吞掉；下一轮由 rewriteMode 自己排。
      rewriteMode();
      return;
    }
    // sysMode=-1 = 没读到。没读到不等于不是 2：不能据此重写模式，
    // 否则会变成"读失败 → 反复 0→2 → 申请单被吞"的死循环。直接发单。
    if (sysMode < 0) log("system mode unreadable, proceed with request");
    // 没有主网时绝不发单：requestNetwork 的语义是"给我一个满足条件的网络"，
    // 在没有任何 Wi-Fi 主链路的情况下，系统会把申请目标直接升成主网——
    // 用户随后在系统设置里连自己的网，看到的就是"连上又掉"的拉锯。
    if (primaryNetwork == null) {
      log("no primary wifi network resolved → wait, skip request (band=" + wantBand + ")");
      writeStatus("WAIT_PRIMARY", "", 0, "主网未连接，先不建副链，等主网回来");
      scheduleCycle(10000);
      return;
    }
    log("sta settle " + STA_READY_MS + "ms before request bssid=" + best.bssid);
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        if (secondary.get() == null && !requesting.get()) request(best, TARGET_MODE);
        else log("request skipped after settle: "
            + (secondary.get() != null ? "secondary already present" : "request already in flight")
            + " target=" + best.bssid);
      }
    }, STA_READY_MS);
  }

  /** 失败退避：按 BACKOFF_STEPS_MS 分级，息屏各加一段（有上限）。
   *  退避只是防风暴、不是放弃，节奏必须和这里写的一致。 */
  private static long backoffMs() {
    int i = Math.min(Math.max(failStreak, 1), BACKOFF_STEPS_MS.length) - 1;
    long step = BACKOFF_STEPS_MS[i];
    boolean asleep = power != null && !power.isInteractive();
    return asleep ? Math.min(step + 30000L, 90000L) : step;
  }

  // ---- 发单窗口内的目标频段定向补扫 ----
  // 系统为 MultiInternet 请求自己发起的 forceConnectivityScan（type=2 全信道）在目标频段
  // 命中率很低：扫到后没人再给它喂候选，请求就超时。
  // 本进程在请求活跃窗口内用 WifiScanner 对目标频段发高精度定向扫描（type=2），结果经
  // 系统 AllSingleScanListener 进入多网匹配，明显提高命中。不用 `cmd wifi start-scan`
  // （shell 全信道扫描，更慢且受 app 扫描规则限制），由守护自己调 WifiScanner。
  private static final int[] SCAN_CHANNELS_2G = {
      2412, 2417, 2422, 2427, 2432, 2437, 2442, 2447, 2452, 2457, 2462, 2467, 2472};
  private static final int[] SCAN_CHANNELS_5G = {
      5180, 5200, 5220, 5240, 5260, 5280, 5300, 5320,
      5500, 5520, 5540, 5560, 5580, 5600, 5620, 5640, 5660, 5680, 5700, 5720,
      5745, 5765, 5785, 5805, 5825};
  private static Object scanFeedScanner;
  private static Object scanFeedListener;
  private static boolean scanFeedInitDone = false;
  /** 每张申请单最多补几轮定向扫描（含首发）。窗口内一律扫目标频段全信道：
   *  单信道请求会被系统正在跑的全信道扫描合并掉，拿不到结果。
   *  每轮结果随机漏 AP，靠多轮 + 换 pin 累计命中。 */
  private static int scanFeedLeft = 0;
  private static final int SCAN_FEED_MAX = 4;
  private static final long SCAN_FEED_REFILL_MS = 250L;
  /** 本次请求的定向扫描里是否见过 targetBssid（onFullResult 命中时置真）。 */
  private static final AtomicBoolean feedSawTarget = new AtomicBoolean(false);
  /** 本次请求已发出的定向扫描轮数（含首发与 refill）。 */
  private static final java.util.concurrent.atomic.AtomicInteger feedRounds =
      new java.util.concurrent.atomic.AtomicInteger();
  /** 当前请求的候选；4 轮扫描都没见目标时提前放弃要用它。 */
  private static volatile Candidate reqCand;

  /** 一次初始化：反射拿 WifiScanner（隐藏类，android.jar 里没有）并构造两套定向扫描设置
   *  与一个复用的 ScanListener（每张单都新建 listener 会在系统里积一堆 binder 代理）。
   *  初始化失败只记日志，scanFeed() 会退回 `cmd wifi start-scan`，不能让守护起不来。 */
  private static synchronized void initScanFeed() {
    if (scanFeedInitDone) return;
    scanFeedInitDone = true;
    try {
      IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
          .getMethod("getService", String.class).invoke(null, "wifiscanner");
      Class<?> iwCls = Class.forName("android.net.wifi.IWifiScanner");
      Object svc = Class.forName("android.net.wifi.IWifiScanner$Stub")
          .getMethod("asInterface", IBinder.class).invoke(null, binder);
      Class<?> wsCls = Class.forName("android.net.wifi.WifiScanner");
      scanFeedScanner = wsCls.getConstructor(Context.class, iwCls).newInstance(ctx, svc);
      scanFeedListener = newScanFeedListener();
      log("scan feed ready: WifiScanner type=2 channels="
          + SCAN_CHANNELS_2G.length + "/" + SCAN_CHANNELS_5G.length + "+primary");
    } catch (Throwable t) {
      scanFeedScanner = null;
      scanFeedListener = null;
      log("scan feed init failed: " + t + " → rely on system scan");
    }
  }

  /** 一轮定向扫描的设置：目标频段全信道 + 主网当前信道（见 primaryFreq 注释）。
   *  每次现拼（只有几个 int 反射赋值），主网换信道后立刻跟着变。 */
  private static Object buildScanFeedSettings(int band) throws Exception {
    int[] base = band == BAND_5G ? SCAN_CHANNELS_5G : SCAN_CHANNELS_2G;
    int main = primaryFreq;
    boolean add = main > 0 && frequencyBand(main) != band;
    if (add) {
      for (int f : base) if (f == main) { add = false; break; }
    }
    int[] freqs = base;
    if (add) {
      freqs = new int[base.length + 1];
      System.arraycopy(base, 0, freqs, 0, base.length);
      freqs[base.length] = main;
    }
    return buildScanSettings(freqs);
  }

  private static Object buildScanSettings(int[] freqs) throws Exception {
    Class<?> ssCls = Class.forName("android.net.wifi.WifiScanner$ScanSettings");
    Object ss = ssCls.getConstructor().newInstance();
    ssCls.getField("type").set(ss, Integer.valueOf(2));      // SCAN_TYPE_HIGH_ACCURACY
    ssCls.getField("band").set(ss, Integer.valueOf(0));       // 0 = 按 channels 来
    Class<?> csCls = Class.forName("android.net.wifi.WifiScanner$ChannelSpec");
    Object csArr = Array.newInstance(csCls, freqs.length);
    for (int i = 0; i < freqs.length; i++) {
      Array.set(csArr, i, csCls.getConstructor(int.class)
          .newInstance(Integer.valueOf(freqs[i])));
    }
    ssCls.getField("channels").set(ss, csArr);
    // reportEvents = 3（AFTER_EACH_SCAN | FULL_SCAN_RESULT）：必须带 FULL_SCAN_RESULT，
    // 系统 AllSingleScanListener 靠 onFullResult 逐条收集结果，再在 onResults 时交给
    // handleScanResults 做多网匹配；不带则扫描结果被整体丢弃，等于白扫。
    ssCls.getField("reportEvents").set(ss, Integer.valueOf(3));
    return ss;
  }

  private static final java.util.concurrent.atomic.AtomicInteger feedTotalN =
      new java.util.concurrent.atomic.AtomicInteger();
  private static final java.util.concurrent.atomic.AtomicInteger feedHitN =
      new java.util.concurrent.atomic.AtomicInteger();

  /** 定向扫描收到的单条结果（onFullResult）：进候选池 + 记录有没有当前 pin 的 BSSID。
   *  候选池要收：`cmd wifi list-scan-results` 那份缓存只由系统的 startScan 更新，
   *  WifiScanner 直调的结果不进它；不收池的话，环境里刚出现的接入点会让 pick 永远 null。 */
  private static void noteFeedResult(ScanResult r) {
    if (r == null) return;
    feedTotalN.incrementAndGet();
    String pin = targetBssid;
    if (pin != null && !pin.isEmpty() && pin.equalsIgnoreCase(r.BSSID)) {
      feedHitN.incrementAndGet();
      feedSawTarget.set(true);
    }
    int fb = frequencyBand(r.frequency);
    if (fb == 0 || r.SSID == null || r.SSID.isEmpty()
        || r.BSSID == null || r.BSSID.isEmpty()) return;
    Scan s = new Scan();
    s.ssid = r.SSID; s.bssid = r.BSSID; s.band = fb; s.freq = r.frequency;
    s.rssi = r.level; s.ageMs = 0;
    long nowMono = android.os.SystemClock.elapsedRealtime();
    pool.put(s.bssid, s);
    poolSeen.put(s.bssid, Long.valueOf(nowMono));
    feedSeen.put(s.bssid, Long.valueOf(nowMono));
  }

  /** 回调只写一行诊断日志（本轮结果总数、有没有当前 pin 的那个 BSSID），其余不动。 */
  private static Object newScanFeedListener() {
    try {
      Class<?> slCls = Class.forName("android.net.wifi.WifiScanner$ScanListener");
      return Proxy.newProxyInstance(DualWifiDaemon.class.getClassLoader(),
          new Class[] {slCls}, new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
              String n = m.getName();
              if (n.equals("hashCode")) return Integer.valueOf(System.identityHashCode(proxy));
              if (n.equals("equals")) return Boolean.valueOf(proxy == a[0]);
              if (n.equals("toString")) return "DualWifiScanFeed";
              if (n.equals("onFullResult")) {
                try { noteFeedResult((ScanResult) a[0]); } catch (Throwable ignore) {}
              } else if (n.equals("onResults")) {
                // reportEvents = 3 时每条结果都走 onFullResult；onResults 只当"本轮结束"的信号：
                // 打印本轮统计并安排补扫。
                int total = feedTotalN.getAndSet(0);
                int hit = feedHitN.getAndSet(0);
                log("scan feed results total=" + total + " targetSeen=" + (hit > 0));
                // 请求还活跃、还没建成：再补一轮，多给系统几次把目标 BSS 带进候选的机会。
                if (heldCb.get() != null && secondary.get() == null && scanFeedLeft > 0) {
                  scanFeedLeft--;
                  log("scan feed refill (left=" + scanFeedLeft + ")");
                  // 不能立刻再发：onResults 时系统那轮 single scan 请求还没清干净，
                  // 立即 startScan 会被吞掉、没有回调。延后一点再发。
                  handler.postDelayed(new Runnable() {
                    @Override public void run() {
                      if (heldCb.get() != null && secondary.get() == null) {
                        scanFeed(reqTargetBand, reqTargetFreq);
                      }
                    }
                  }, SCAN_FEED_REFILL_MS);
                } else if (heldCb.get() != null && secondary.get() == null
                    && feedRounds.get() >= SCAN_FEED_MAX && !feedSawTarget.get()
                    && !secondIfaceUp()) {
                  // 定向扫描全跑完、从没见过目标 BSSID，副接口也没起 → 这单系统选不出
                  // 候选（系统自己那几轮也没扫到它）。别等满超时，立刻撤单换候选。
                  final Candidate c = reqCand;
                  if (c != null) {
                    log("scan feed: " + SCAN_FEED_MAX + " rounds never saw " + c.bssid
                        + " → early retry (skip timeout wait)");
                    failAttempt(c);
                  }
                }
              } else if (n.equals("onFailure")) {
                log("scan feed onFailure " + a[0] + " " + a[1]);
              }
              return null;
            }
          });
    } catch (Throwable t) {
      log("scan feed listener failed: " + t);
      return null;
    }
  }

  /** 向目标频段发一轮定向单次扫描，让结果在请求还活跃时喂给系统的多网匹配。
   *  窗口内一律用该频段全信道：单信道请求会被系统正在跑的全信道扫描合并、拿不到结果，
   *  所以不按 freq 缩。 */
  private static void scanFeed(int band, int freq) {
    if (!scanFeedInitDone) initScanFeed();
    if (scanFeedScanner != null && scanFeedListener != null) {
      try {
        Object ss = buildScanFeedSettings(band);
        Class<?> ssCls = Class.forName("android.net.wifi.WifiScanner$ScanSettings");
        Class<?> slCls = Class.forName("android.net.wifi.WifiScanner$ScanListener");
        scanFeedScanner.getClass().getMethod("startScan", ssCls, slCls)
            .invoke(scanFeedScanner, ss, scanFeedListener);
        feedRounds.incrementAndGet();
        return;
      } catch (Throwable t) {
        log("scan feed call failed: " + t);
      }
    }
    // 反射不可用时不退回 `cmd wifi start-scan`：那是 shell 全信道扫描，会扫出主网频段上
    // 更强的已保存网络，系统普通选网会借此换掉主网。宁可这一轮等系统自己的强制扫描。
    log("scan feed unavailable (WifiScanner reflection failed) → rely on system scan");
  }

  /** 一次发单尝试失败（超时 / 定向扫描 4 轮都没见目标）的收尾：撤单、记短冷却、
   *  按快试协议排下一轮；连续 QUICK_TRIES 次都不成才进失败账本/凭据检查/退避。 */
  private static void failAttempt(final Candidate c) {
    log("request timeout, release ssid=" + c.ssid + " try=" + (quickTries + 1) + "/" + QUICK_TRIES);
    releaseCurrent();
    requesting.set(false);
    // 密码错时系统不会向这张单回调"认证失败"，只会把网络记进禁选账本
    // （Disabled configured networks：WRONG_PASSWORD / AUTHENTICATION_FAILURE）。
    // 发单前 ensureTarget 已用同一判据挡过（failStreak≥1 时账本里有它就不会发单），
    // 所以第一次超时后仍命中的凭据失效就是刚才这次尝试造成的：立刻提示重输密码，
    // 不再陪跑满 QUICK_TRIES 轮（约 30 秒）才告诉用户。
    if (targetDisabledByCredentials(c.ssid)) {
      quickTries = 0;
      markBssidMissed(c.bssid);
      failStreak++;
      lastFailAt = android.os.SystemClock.elapsedRealtime();
      setStage("BLOCKED", "系统判定 " + c.ssid + " 的密码失效");
      writeStatus("NEED_PASSWORD", c.ssid, c.band,
          "系统已判定这个网络的密码失效，请在下面重新输入密码");
      log("credentials disabled by system (first timeout) → ask password: " + c.ssid);
      return;
    }
    // 只记一个短冷却（让下一轮能再选），不记"错过"账本：
    // 单轮没扫到是采样问题，不是这台接入点坏了。
    quickMiss(c.bssid);
    quickTries++;
    if (quickTries < QUICK_TRIES) {
      setStage("SEARCHING", "本轮扫描没带回 " + c.bssid + "，立即重试（"
          + quickTries + "/" + QUICK_TRIES + "）");
      writeStatus("REQUESTING", c.ssid, c.band, "本轮没扫到目标，正在立即重试");
      scheduleCycle(QUICK_RETRY_DELAY_MS);
      return;
    }
    quickTries = 0;
    // 一整轮快速试探都没成，这时才记"错过"，进失败账本。
    // 静默超时的真实成因是那几轮扫描都被射频掐断、没把目标带回候选；
    // 按硬失败记 90 秒会把同频段的接入点一个个排空，越等越连不上。
    markBssidMissed(c.bssid);
    failStreak++;
    lastFailAt = android.os.SystemClock.elapsedRealtime();
    // 超时的含义：这几轮系统扫描都没带回这台接入点，请求本身是被受理的。
    // 文案要点明这点，别让用户误以为是信号或网络质量问题。
    setStage("BLOCKED", "请求已被系统受理，但连续 " + QUICK_TRIES + " 轮扫描都没把 "
        + c.bssid + " 扫进候选");
    writeStatus("TIMEOUT", "", 0, "连续 " + QUICK_TRIES + " 轮扫描没扫到这台接入点，稍后换台重试");
    final int m = systemMode();
    if (failStreak >= 2 && m >= 0 && m != TARGET_MODE) {
      // 只有系统侧模式确实被复位才重写，且必须真的走一遍 0→2：把 2 再写一遍
      // 系统内部状态不刷新，申请单照样没人接。m<0 表示没读到，不能当成"不是 2"去重写。
      log("system mode=" + m + " → rewrite 0→" + TARGET_MODE);
      rewriteMode();
    }
    if (failStreak == 3) {
      notifyOnce("fail", "双WiFi建链失败",
          "连续 " + failStreak + " 次未建起第二链路，请检查信号");
    }
    // 失败退避很短，别等常规 tick 才回来。
    scheduleCycle(2000);
  }

  /** 建第二条链路：ssid + band + bssid + INTERNET 能力，常驻持有 callback。
   *  形状由 MultiInternetWifiNetworkFactory.isWifiMultiInternetRequest 决定，缺一项就退回普通工厂被拒。 */
  private static void request(final Candidate c, final int mode) {
    releaseCurrent(); // 先撤掉旧的（若有），一次只持有一张申请单
    lastTried = c;    // 快试兜底：下一轮缓存里没它时用回这张单的目标
    // 快试轮换账本：新的一轮（quickTries==0）从空集合开始，记下这张单的 BSSID，
    // 重试时优先换本轮没试过的接入点。
    if (quickTries == 0) quickTried.clear();
    quickTried.add(c.bssid.toLowerCase(java.util.Locale.ROOT));
    // 记下发单时刻与当时的主网：detectPrimarySpill() 靠这两个值判断这张单有没有
    // 溅到普通工厂、把主网换掉。
    lastRequestAt = android.os.SystemClock.elapsedRealtime();
    reqPrimarySsid = primarySsid;
    reqTargetSsid = c.ssid;
    reqTargetBssid = c.bssid;
    reqTargetBand = c.band;
    reqTargetFreq = c.freq;
    reqCand = c;
    feedSawTarget.set(false);
    feedRounds.set(0);
    lastMismatchLogged = "";
    try {
      WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder();
      b.setSsid(c.ssid);
      b.setBand(c.band);
      // BSSID 必须钉死：多网工厂（mode 2）会忽略 specifier 里的 SSID，选网只看
      // "与主网不同频段 + 打分"，不钉就会连到别的（可能更强）网络、看似成功却连错网。
      // BSSID 是唯一让系统只在这个接入点上选网的手段。代价：目标 AP 必须出现在系统
      // 自己的扫描结果里，否则这张单无人接，只能等超时再换接入点重试。
      if (!"1".equals(readProp("persist.cf.nobssid", ""))) {
        b.setBssid(MacAddress.fromString(c.bssid));
      }
      // BSSID 是唯一能"指定具体接入点"的手段：多网工厂会丢弃 specifier 里的 SSID，选到哪张
      // 已保存网络不受我们控制；只有带精确 BSSID 时，WifiConnectivityManager 才把候选
      // 硬过滤成那一个。代价：接入点不可用（不在扫描里或被临时拉黑）时，系统只记一条
      // 内部日志就返回，logcat 看不到，我们这侧只看到"发单后零回调"。卡住的判据不是
      // "带没带 BSSID"，而是"目标网络/接入点此刻可用吗"，见 diagnoseStall()。
      // 这张单被谁接走只由"形状 + 调用者身份"决定：多链路工厂只认有 INTERNET、指定了 band、
      // 调用者持 NETWORK_SETTINGS 三项齐全（root 起的 app_process 正好有该权限）。
      // 所以 band 与 INTERNET 都不能删，否则退回普通工厂被拒。
      // 不设 setPreferSecondarySta：那是 local-only 路径的特判，多网工厂不读，
      // 且是隐藏 API，多一个反射就多一个静默失效点。
      WifiNetworkSpecifier spec = b.build();
      NetworkRequest req = new NetworkRequest.Builder()
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .setNetworkSpecifier(spec)
          .build();
      log("request spec=" + spec);
      // 单子交给系统了，等它扫到候选并关联。把扫描结果的新旧写进阶段说明：
      // 超时时这一项能区分"单没人接"还是"发单时就已经扫不到"。
      setStage("REQUESTED", c.ssid + " " + c.bssid + " " + c.rssi + "dBm"
          + (c.ageMs >= 0 ? "（" + (c.ageMs / 1000) + " 秒前扫到）" : "（扫描时间未知）"));

      final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback(
          ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        /** 系统明确回答"没有任何工厂能接这张单"。不覆写它就和"挂起"无从区分，
         *  只能干等超时——"被拒"与"没人理"必须分开，否则日志和体感都在说谎。 */
        @Override public void onUnavailable() {
          if (heldCb.get() != this) return;
          log("onUnavailable 系统判定无工厂可满足 ssid=" + c.ssid + " bssid=" + c.bssid);
          heldCb.set(null);
          requesting.set(false);
          targetBssid = "";
          if (secondary.get() != null) {
            log("onUnavailable ignored: secondary already established target=" + c.bssid);
            return;
          }   // 副链已在，别把这次当成失败
          quickTries = 0;
          markBssidFailed(c.bssid);
          failStreak++;
          lastFailAt = android.os.SystemClock.elapsedRealtime();
          setStage("BLOCKED", "系统判定没有任何工厂能满足这张单（形状或权限不对）");
          writeStatus("FAILED", c.ssid, c.band, "系统拒绝了这次申请，稍后换个接入点重试");
        }

        @Override public void onAvailable(final Network n) {
          if (heldCb.get() != this) return;
          // 系统可能把主网本身当"满足条件的网络"回给我们——requestNetwork 的语义就是
          // "给我一个满足条件的网络"，主网自己当然满足。拿主网对象当副链会让面板显示
          // 两条、实际只有一条。
          if (n.equals(primaryNetwork)) {
            log("onAvailable is the primary network → reject");
            releaseCurrent();
            quickTries = 0;
            markBssidFailed(c.bssid);
            failStreak++;
            lastFailAt = android.os.SystemClock.elapsedRealtime();
            writeStatus("FAILED", "", 0, "系统返回的是主网络，未建立第二条链路");
            return;
          }
          // 假成功：已有网络满足条件时 requestNetwork 立刻回调，一条新链路都不会建。
          // 不校验接口就报"已连接"，界面显示一对双链、实际只有一条——
          // 这正是"UI 说有、实际没有"的来源。
          if (!secondIfacePresent()) {
            log("onAvailable " + n + " but no second iface → not a real second link");
            requesting.set(false);
            quickTries = 0;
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
          // 链路通了，接下来是"系统验证 + 门户"，这两件事在 caps 回调里分开记。
          setStage("CONNECTED", c.ssid + " " + c.bssid + " → 等系统验证");
          secondary.set(n);
          // 记下建成时刻：sampleStatus 判断"系统已经不认识这个句柄"时，
          // 刚建成的头一段时间能力还没就绪，不能当成断链误杀。
          secondaryUpAt = android.os.SystemClock.elapsedRealtime();
          capsGoneRounds = 0;
          currentSsid.set(c.ssid);
          currentBand.set(c.band);
          portalNeeded.set(false);
          requesting.set(false);
          targetBssid = "";
          failStreak = 0;
          quickTries = 0;             // 建成了，快速重试计数归零
          lastTried = null;
          modeRewriteFails = 0;       // 模式是好的，别把之前的失败记在它头上
          lastRequestAt = 0;          // 真建成了，这张单没有溅出去，别再拿它当嫌疑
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
            // 系统可能无视 specifier 里的 SSID，连到打分更高的别的网络。不校验就会把
            // "连错网络"当成"建成副链"：面板显示两条，实际连的不是用户要的那个。
            // 空串和 <unknown ssid> 是系统脱敏，不能当证据，只在拿到明确值时才否决。
            String actualSsid = displaySsid(actual.getSSID());
            if (!actualSsid.isEmpty() && !actualSsid.startsWith("<")
                && !actualSsid.equals(c.ssid)) {
              log("WRONG SSID: requested " + c.ssid + " actual " + actualSsid + " → release");
              quickTries = 0;
              markBssidFailed(c.bssid);
              failStreak++;
              lastFailAt = android.os.SystemClock.elapsedRealtime();
              writeStatus("FAILED", "", 0, "系统连到了别的网络，正在重试");
              handler.post(new Runnable() {
                @Override public void run() {
                  if (n.equals(secondary.get())) releaseCurrent();
                }
              });
              return;
            }
            secondaryBssid = actualBssid(actual);
            if (!secondaryBssid.isEmpty()) {
              currentSsid.set(displaySsid(actual.getSSID()));
              currentBand.set(frequencyBand(actual.getFrequency()));
            }
            // 申请时 pin 了具体接入点，但多链路工厂并不总按它过滤，可能关联到同 SSID、
            // 同频段的另一台，随后系统因"specifier changed"打一条 WTF。两个 AP 在同一子网、
            // 同一网关，用户无感，链路照常 VALIDATED，所以这不是故障，不改 BSSID pin
            // （去掉它系统会连到别的 SSID，更糟）。记一行日志免得把 WTF 又当成掉线去查；
            // 一次请求只记一次。
            if (!targetBssid.isEmpty() && !secondaryBssid.isEmpty()
                && !targetBssid.equalsIgnoreCase(secondaryBssid)
                && !targetBssid.equalsIgnoreCase(lastMismatchLogged)) {
              lastMismatchLogged = targetBssid;
              log("bssid differs: requested " + targetBssid + " actual " + secondaryBssid
                  + " (same ssid/band, system picked another AP)");
            }
          }
          boolean prevValidated = validated;
          boolean prevPortalNeeded = portalNeeded.get();
          validated = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
          boolean needLogin = nc != null
              && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
          if (prevValidated != validated || prevPortalNeeded != needLogin) {
            log("[wifi] secondary caps changed: " + c.ssid + "/" + bandName(currentBand.get())
                + " validated " + prevValidated + "→" + validated
                + " portal " + prevPortalNeeded + "→" + needLogin);
          }
          if (needLogin) {
            setStage("PORTAL", c.ssid + " 的网关要求网页登录");
            if (portalNeeded.compareAndSet(false, true)) {
              log("portal needed ssid=" + c.ssid);
              // 选了「模块接管」就直接把自家登录页推到前台：它带密码保险箱，
              // 页面里的表单一出现就会被填好，用户只需点登录。
              autoOpenPortal("secondary", n);
              if (NOTIFY) {
                notifyOnce("portal", "双WiFi需要登录",
                    "第二链路 " + c.ssid + " 的门户登录已过期，请完成网页登录");
              }
            }
            writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
          } else {
            // 登录完成后 capability 会回落；清掉标志，下次过期才能再提醒。
            if (portalNeeded.getAndSet(false)) {
              log("[portal] secondary portal cleared: " + c.ssid + " validated=" + validated);
            }
            writeStatus(validated ? "UP" : "CHECKING", currentSsid.get(), currentBand.get(), "");
            setStage(validated ? "ONLINE" : "CONNECTED",
                validated ? "" : c.ssid + " 已连上，系统还没验证通过");
            if (validated && upNotified.compareAndSet(false, true)) {
              // 文案要让用户一眼看出"两条都在、各是什么"，而不是只说有个第二链路。
              notifyOnce("up", "双WiFi已连接 · 两条链路同时在线",
                  bandName(primaryBand) + " " + primarySsid + "  ＋  "
                      + bandName(c.band) + " " + c.ssid + "（已通过联网验证）");
            }
          }
          // 验证/门户状态可能在这一刻变化：同步代理与分流规则（只在状态变化时真正动手）。
          syncRelay();
        }
      };
      heldCb.set(cb);
      cm.requestNetwork(req, cb, handler);
      requesting.set(true);
      scanFeedLeft = SCAN_FEED_MAX - 1;   // 100ms 后的首发算第 1 轮，之后 onResults 里再补
      // 请求活跃窗口内补一轮目标频段定向扫描：系统自己的全信道扫描在目标频段命中率低，
      // 本进程用 WifiScanner 直调（见 scanFeed()）把结果喂进多网匹配，提高命中。
      // 只在无副链时补扫：双接口在线时驱动会掐断扫描。
      handler.postDelayed(new Runnable() {
        @Override public void run() {
          if (heldCb.get() == cb && secondary.get() == null) {
            log("request active → direct scan " + bandName(c.band)
                + " freq=" + c.freq + " (feed candidate)");
            lastScanAt = android.os.SystemClock.elapsedRealtime();
            scanFeed(c.band, c.freq);
          }
        }
      }, SCAN_FEED_DELAY_MS);
      // 一轮试探时间到：超时还没 onAvailable，通常不是系统慢，而是这一轮扫描没把目标
      // 筛成候选。撤单再发是最快的重扫办法：release 删掉该 band 记录，下一张单又触发
      // 一次强制扫描。连续 QUICK_TRIES 次全失败才算真失败，进账本/凭据检查/退避。
      // 例外：超时那刻副链接口已出现（正在关联/DHCP）→ 说明这单被接受、只是 L3 慢，
      // 宽限一次 L3_GRACE_MS，别把要成的连接半路撤掉。
      handler.postDelayed(new Runnable() {
        private boolean l3Extended = false;
        @Override public void run() {
          if (secondary.get() == null && heldCb.get() == cb) {
            if (!l3Extended && secondIfaceUp()) {
              l3Extended = true;
              log("request timeout but secondary iface is up (L3 in progress) → wait "
                  + L3_GRACE_MS + "ms");
              handler.postDelayed(this, L3_GRACE_MS);
              return;
            }
            failAttempt(c);
          }
        }
      }, REQUEST_TIMEOUT_MS);

      targetBssid = c.bssid;
      writeStatus("REQUESTING", c.ssid, c.band, "已提交给系统，等待第二条链路建立");
      log("requestNetwork ssid=" + c.ssid + " bssid=" + c.bssid
          + " band=" + c.band + " mode=" + mode + " rssi=" + c.rssi
          + " try=" + (quickTries + 1) + "/" + QUICK_TRIES
          + " age=" + (c.ageMs >= 0 ? (c.ageMs / 1000) + "s" : "?"));
    } catch (Throwable t) {
      log("request err " + t);
      releaseCurrent();
      failStreak++;
      lastFailAt = android.os.SystemClock.elapsedRealtime();
      writeStatus("FAILED", c.ssid, c.band, "系统未能发起第二条 Wi-Fi 链路");
    }
  }

  /** systemMode 的短缓存：dumpsys wifi 输出很大，每个周期要读两次（开头一次、
   *  发单前再确认一次），快速重试时更频繁，全耗在命令行上。短时间内复用同一个值，
   *  模式重写后立刻失效。 */
  private static long modeCacheAt = 0;
  private static int modeCacheValue = -1;

  /** 系统侧**实际生效**的多链路模式；读不到返回 -1（调用方必须把"读不到"和"不是 2"分开处理）。 */
  private static int systemMode() {
    long cacheNow = android.os.SystemClock.elapsedRealtime();
    if (modeCacheAt > 0 && cacheNow - modeCacheAt < 3000L) return modeCacheValue;
    int resolved = -1;
    // dumpsys 里有两行名字几乎一样的值，必须读带 m 前缀的那个：
    //   WifiMultiInternetMode 2                        ← 用户偏好（settings 落盘值）
    //   WifiMultiInternet: mStaConcurrencyMultiInternetMode 0  ← 运行时真正生效的值
    // 只读前者会得到"已经是 2"的假结论：重启后偏好仍是 2，但运行时可能被复位成 0，
    // MultiInternetWifiNetworkFactory 收下请求就不动，链路永远建不起来。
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
        if (sp > 0) { resolved = Integer.parseInt(t.substring(sp + 1).trim()); break; }
      }
    } catch (Throwable ignore) {}
    modeCacheAt = cacheNow;
    modeCacheValue = resolved;
    return resolved;
  }

  /** 系统是否已把这个网络的凭据判为失效（密码错 / 认证失败）。
   *
   *  这不是猜原因：MULTI_AP 模式只用 BSSID 硬过滤，被禁用的网络不会进候选池，系统只记
   *  一条内部日志就返回，logcat 看不到——我们这侧只看到"发单后零回调"，和"系统还没
   *  想好"无从区分。dumpsys 的 Disabled configured networks 段是发单前唯一能问清的判据。 */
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
    // 节流：一次 0→2 会让系统重建并发状态、把在跑的扫描和申请单一起清掉，
    // 间隔太密等于反复给 Wi-Fi 栈急停；冷却时长取"够修好一次、又不来回折腾"。
    long now = android.os.SystemClock.elapsedRealtime();
    long since = now - lastModeRewriteAt;
    if (lastModeRewriteAt > 0 && since < MODE_REWRITE_MIN_INTERVAL_MS) {
      long wait = MODE_REWRITE_MIN_INTERVAL_MS - since;
      log("mode rewrite throttled, next attempt in " + (wait / 1000) + "s");
      scheduleCycle(wait);
      return;
    }
    lastModeRewriteAt = now;
    modeCacheAt = 0;                     // 模式正在改，缓存作废
    runCmd("cmd wifi set-multi-internet-mode 0");
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        runCmd("cmd wifi set-multi-internet-mode " + TARGET_MODE);
        modeCacheAt = 0;                 // 写完 2 后立刻重新读，别拿旧缓存判"没生效"
        log("mode rewritten 0→" + TARGET_MODE);
        // 等待从"写完 2"开始算：写完后系统还要几秒刷新，早发单会被静默吞掉。
        // 这一轮由这里排，调用方不许再抢着排（会排到写 2 之前）。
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

  /** 第二块 STA 接口已经 up（系统已选定候选、开始关联/拿地址）——才说明这单被接受、
   *  正在建副链。不能拿 secondIfacePresent() 顶替：接口在守护停掉/断链后仍可能残留
   *  （down 状态还在 /sys/class/net 里），拿"存在"当"正在连"会误判。 */
  private static boolean secondIfaceUp() {
    String[] names = new java.io.File("/sys/class/net").list();
    if (names == null) return false;
    int up = 0;
    for (String s : names) {
      if (!s.startsWith("wlan")) continue;
      try {
        byte[] b = java.nio.file.Files.readAllBytes(
            java.nio.file.Paths.get("/sys/class/net/" + s + "/operstate"));
        if ("up".equals(new String(b, "UTF-8").trim())) up++;
      } catch (Throwable ignore) {}
    }
    return up >= 2;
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

  /** 一次快试超时：只让这台接入点短暂排后，不记"错过"账本也不升级硬失败。
   *  这是"这一轮扫描没扫到它"，成因多半是采样漏了，下一轮重发会再触发一次系统扫描。 */
  private static void quickMiss(String bssid) {
    if (bssid == null || bssid.isEmpty()) return;
    bssidMissAt.put(bssid.toLowerCase(java.util.Locale.ROOT),
        android.os.SystemClock.elapsedRealtime());
  }

  /** 这条链路建成了，说明之前那些"错过"都作废，账本清零。 */
  private static void clearBssidMarks(String bssid) {
    if (bssid == null || bssid.isEmpty()) return;
    String k = bssid.toLowerCase(java.util.Locale.ROOT);
    bssidFailAt.remove(k);
    bssidMissAt.remove(k);
    bssidMissCount.remove(k);
  }

  /** 硬失败冷却（90 秒）：系统明确拒绝过、或连到了别的网络。 */
  private static boolean bssidHardCooling(String bssid) {
    if (bssid == null) return false;
    Long hard = bssidFailAt.get(bssid.toLowerCase(java.util.Locale.ROOT));
    return hard != null
        && android.os.SystemClock.elapsedRealtime() - hard.longValue() < BSSID_COOLDOWN_MS;
  }

  private static boolean bssidCooling(String bssid) {
    if (bssid == null) return false;
    if (bssidHardCooling(bssid)) return true;
    Long soft = bssidMissAt.get(bssid.toLowerCase(java.util.Locale.ROOT));
    return soft != null && android.os.SystemClock.elapsedRealtime() - soft.longValue()
        < BSSID_MISS_COOLDOWN_MS;
  }

  private static void releaseCurrent() {
    ConnectivityManager.NetworkCallback cb = heldCb.getAndSet(null);
    if (cb != null || secondary.get() != null || requesting.get()) {
      log("[wifi] release current link: ssid="
          + (currentSsid.get().isEmpty() ? "-" : currentSsid.get() + "/" + bandName(currentBand.get()))
          + " bssid=" + (secondaryBssid.isEmpty() ? "-" : secondaryBssid)
          + " callback=" + (cb != null) + " pending=" + requesting.get());
    }
    if (cb != null) {
      try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignore) {}
    }
    clearSecondaryState();
    syncRelay();
  }

  /** 目标频段这一轮到底扫到了什么，只在 pick() 返回 null 时算一次。
   *  pick() 会整类跳过未保存网络，日志只剩"没找到可用的已保存网络"，可附近可能就有
   *  点一下就能连的网络。这个报告把"没有"改成"有，但差在哪"。 */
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
    // 用户点选的目标 SSID（没点选为空）在本轮目标频段里的出现情况。
    // pick() 只认这个 SSID，归因也必须先看它——不能拿"已保存里最强的一条"去说信号偏弱。
    String wantSsid = "";
    boolean wantSeen;
    int wantRssi = -127;
  }

  private static BandReport bandReport(Map<String, Scan> scan, int band, Saved saved,
      String pinnedBssid, String wantSsid) {
    BandReport r = new BandReport();
    r.wantSsid = wantSsid == null ? "" : wantSsid;
    // 同 SSID 可能有多个 BSSID，按 SSID 归并取最强，否则一条网络会被数成好几条。
    Map<String, Integer> best = new HashMap<String, Integer>();
    for (Map.Entry<String, Scan> e : scan.entrySet()) {
      Scan s = e.getValue();
      if (s.band != band || s.ssid == null || s.ssid.isEmpty()) continue;
      if (!pinnedBssid.isEmpty() && pinnedBssid.equalsIgnoreCase(s.bssid)) r.pinnedSeen = true;
      if (!r.wantSsid.isEmpty() && r.wantSsid.equals(s.ssid)) {
        r.wantSeen = true;
        if (s.rssi > r.wantRssi) r.wantRssi = s.rssi;
      }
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

  /** "这一轮没得连"的人话解释：指名扫到了谁、差在哪，不让用户自己去系统设置里翻。 */
  /** 目标网络最新一条扫描结果有多旧（毫秒，-1 = 没有）。
   *  这是"信号弱"（该挪位置）和"这轮没扫到"（只能再扫）的分界。 */
  private static long newestSavedAgeMs(Map<String, Scan> scan, int band, Saved saved) {
    long newest = -1;
    for (Scan s : scan.values()) {
      if (s.band != band || s.ageMs < 0) continue;
      if (!saved.ssids.contains(s.ssid)) continue;
      if (!fallbackActive && !secondPref.ssid.isEmpty() && !s.ssid.equals(secondPref.ssid)) continue;
      if (newest < 0 || s.ageMs < newest) newest = s.ageMs;
    }
    return newest;
  }

  private static String noCandidateNote(BandReport r, int band, long newestAgeMs) {
    String b = bandName(band);
    if (r.total == 0) return b + " 这一频段暂时没扫到网络，正在自动重试";
    // 用户点选过目标：pick() 只认这个 SSID，别的网络再强也不是候选。归因必须先说他选的那个。
    // 2026-12-18 实测反例：点选 WHUT-WLAN（本轮采样没扫到），状态却写
    // 「沧澜龙的gtpro」-19dBm 偏弱（需 -70 以上）——名字不是他选的，数字还自相矛盾。
    if (!secondPref.ssid.isEmpty()) {
      if (!r.wantSeen) {
        return "你选中的「" + secondPref.ssid + "」这一轮没扫到，正在重扫；"
            + "也可以点列表里的其他网络改选";
      }
      if (r.wantRssi < MIN_RSSI - 10) {
        return "「" + secondPref.ssid + "」信号 " + r.wantRssi + "dBm，低于下限 "
            + (MIN_RSSI - 10) + "，靠近路由器再试";
      }
      // 扫到了、信号也够却仍没候选：只剩主网占用同频或接入点在冷却这类原因，这一层不编。
      return "「" + secondPref.ssid + "」信号 " + r.wantRssi + "dBm 已达标，暂时还不能发单，稍后自动重试";
    }
    // "有记录"和"此刻扫得到"是两件事：缓存能留几分钟，里面躺着早就不在的接入点。
    // 拿它说"信号偏弱"会让用户去挪位置，而真正原因是这轮扫描没把它带回来。
    if (newestAgeMs >= 0 && newestAgeMs > SCAN_TTL_PICK_MS) {
      String who = !r.savedSsid.isEmpty() ? r.savedSsid : r.bestSsid;
      return "「" + who + "」最后一次扫到是 " + (newestAgeMs / 1000)
          + " 秒前，这轮扫描没带回它，正在重扫";
    }
    if (r.savedRssi != -127) {
      // 只有真的低于门槛才叫"偏弱"。够强还选不出来是别的原因（例如同 SSID 正被主网占着），
      // 照旧说"偏弱"会让用户白跑一趟去挪位置。
      if (r.savedRssi < MIN_RSSI) {
        return "「" + r.savedSsid + "」信号 " + r.savedRssi + "dBm 偏弱（需 "
            + MIN_RSSI + " 以上），靠近路由器或在下方点选它";
      }
      return "「" + r.savedSsid + "」信号 " + r.savedRssi + "dBm 已达标，但这一轮没能发单，稍后自动重试";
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
    // 已保存的网络信号够强却仍没连上，说明缺链的原因不是信号——发"信号偏弱"是编原因。
    if (r.savedRssi != -127 && r.savedRssi >= MIN_RSSI) return;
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
      notifyOnce("hint", bandName(band) + " 信号偏弱，暂时连不上",
          "「" + r.savedSsid + "」当前 " + r.savedRssi + "dBm，靠近路由器，或点开面板选别的网络");
    } else {
      // 一条已保存的都没有：模块自己无路可走，用户手里还有牌。
      notifyOnce("hint", "附近有可用的 " + bandName(band) + " 网络",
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
    int staleSkipped = 0;
    for (Map.Entry<String, Scan> e : scan.entrySet()) {
      Scan s = e.getValue();
      String ssid = s.ssid;                              // 键已是 SSID|频段，SSID 存在值里
      if (!saved.ssids.contains(ssid)) continue;         // 未保存 → 会要求输密码，跳过
      if (s.band != wantBand) continue;                  // 只要与目标频段互补的
      // 回退模式：目标持续不可用时放宽到任意已保存网络（仍按常规 RSSI 门槛，不加点选加权）。
      // 用户点选的 SSID 才连；只有开启“等不到临时换网”且已进入回退模式时才放宽到其它已保存网络。
      if (!fallbackActive && !secondPref.ssid.isEmpty() && !ssid.equals(secondPref.ssid)) continue;
      if (ssid.equals(primarySsid) && primaryBand == s.band) continue;
      // 新鲜度门（判据见 SCAN_TTL_PICK_MS）：系统发单后只认它自己那轮扫描，
      // 缓存里留着、系统已经扫不到的接入点，发出去就是白等超时。
      if (s.ageMs >= 0 && s.ageMs > SCAN_TTL_PICK_MS) { staleSkipped++; continue; }
      boolean coolingNow = bssidCooling(s.bssid);
      // 用户点选的是"这个网络"，不是"这台路由器"。加权按 SSID：选中同 SSID 里信号最好的
      // 那台，同一子网同一网关用户无感；按 BSSID 加权会死磕一台边缘 AP，系统扫不到、
      // 白等超时。"不连错 SSID"由发单后的 WRONG SSID 校验兜住，与这里无关。
      boolean pinnedSsid = !secondPref.ssid.isEmpty() && ssid.equals(secondPref.ssid);
      boolean pinned = !coolingNow && pinnedSsid;
      // 点选的放宽门限（用户明确要它）；自动挑的必须过门槛才发单，弱信号发单只会超时。
      // 放宽也按 SSID 算，否则边缘覆盖的网络会被默认门限挡在门外。
      if (s.rssi < (pinnedSsid ? MIN_RSSI - 10 : MIN_RSSI)) continue;
      Candidate c = new Candidate();
      c.ssid = ssid; c.band = s.band; c.freq = s.freq; c.rssi = s.rssi; c.bssid = s.bssid;
      c.ageMs = s.ageMs;
      c.noPortal = saved.noPortal.contains(ssid);
      c.pinned = pinned;
      if (coolingNow) cooling.add(c); else list.add(c);
    }
    // 冷却期内的接入点不立刻重试：紧接着再发单往往连续超时。让它冷却，期间靠重扫
    // 发现同频段其他接入点；真的只有这一个，冷却结束时它自然回到候选里。
    if (list.isEmpty()) {
      // 选不到时必须说清"这个频段里到底有什么、各自多旧"，否则只能靠猜。
      StringBuilder inBand = new StringBuilder();
      for (Map.Entry<String, Scan> e : scan.entrySet()) {
        Scan s = e.getValue();
        if (s.band != wantBand) continue;
        inBand.append(s.ssid).append('@').append(s.rssi)
            .append(s.ageMs >= 0 ? ("/" + (s.ageMs / 1000) + "s") : "/age?")
            .append(saved.ssids.contains(s.ssid) ? "" : "#unsaved").append(' ');
      }
      if (cooling.isEmpty()) {
        // 这个频段这一轮压根没有合格候选：交给 ensureTarget 的重扫分支去补扫，
        // 别按"等冷却"处理，否则扫描节奏会被拉到 15 秒一次。
        log("pick null want=" + wantBand + " (no fresh candidate, staleSkipped=" + staleSkipped
            + ") in-band: " + inBand);
        return null;
      }
      // 快试期间候选都在短冷却里也不能久等——下一张单会触发系统再做一轮强制扫描，
      // 这正是快重试的价值。硬失败的不碰；多台接入点时优先试最久没试过的那台，实现轮换。
      if (quickTries > 0) {
        Candidate retry = null;
        long oldest = Long.MAX_VALUE;
        for (Candidate cc : cooling) {
          if (bssidHardCooling(cc.bssid)) continue;
          Long missAt = bssidMissAt.get(cc.bssid.toLowerCase(java.util.Locale.ROOT));
          long at = missAt == null ? 0 : missAt.longValue();
          if (retry == null || at < oldest) { retry = cc; oldest = at; }
        }
        if (retry != null) {
          log("quick retry with candidate " + retry.bssid + " band " + wantBand);
          return retry;
        }
      }
      log("pick: only cooling candidates for band " + wantBand + " → wait out cooldown");
      pickBlockedByCooldown = true;
      return null;
    }
    // 排序：同 SSID 优先（用户目标就是该网络自身双连接，不是拿热点绕开），
    // 快试轮换里已试过的 BSSID 让给没试过的（见 quickTried 注释），其余按分数取最强。
    java.util.Collections.sort(list, new Comparator<Candidate>() {
      @Override public int compare(Candidate a, Candidate b) {
        boolean aTried = quickTriedBssid(a.bssid);
        boolean bTried = quickTriedBssid(b.bssid);
        if (aTried != bTried) return aTried ? 1 : -1;
        boolean aSame = a.ssid.equals(primarySsid);
        boolean bSame = b.ssid.equals(primarySsid);
        if (aSame != bSame) return aSame ? -1 : 1;
        // 刚被定向扫描扫到的接入点优先：下一轮扫描最可能再把它带回来。
        boolean aFeed = feedRecent(a.bssid);
        boolean bFeed = feedRecent(b.bssid);
        if (aFeed != bFeed) return aFeed ? -1 : 1;
        return Integer.compare(score(b), score(a));
      }
    });
    return list.get(0);
  }

  /** 扫描缓存没候选时的兜底：从候选池（最近扫到过）里按同一套规则选。
   *  池里的 ageMs 不可知，传 -1；发单只是请求系统再扫一轮、由试探超时兜底，
   *  不需要它此刻还在缓存里。 */
  private static Candidate pickFromPool(Saved saved, int wantBand, String pinnedBssid,
      boolean onlyRecent) {
    List<Candidate> list = new ArrayList<Candidate>();
    long nowMono = android.os.SystemClock.elapsedRealtime();
    for (Map.Entry<String, Scan> e : pool.entrySet()) {
      Scan s = e.getValue();
      Long seen = poolSeen.get(s.bssid);
      if (seen == null || nowMono - seen.longValue() > POOL_TTL_MS) continue;
      if (onlyRecent && !feedRecent(s.bssid)) continue;
      if (!saved.ssids.contains(s.ssid)) continue;
      if (s.band != wantBand) continue;
      if (!secondPref.ssid.isEmpty() && !s.ssid.equals(secondPref.ssid)) continue;
      if (s.ssid.equals(primarySsid) && primaryBand == s.band) continue;
      if (bssidHardCooling(s.bssid)) continue;
      boolean pinnedSsid = !secondPref.ssid.isEmpty() && s.ssid.equals(secondPref.ssid);
      if (s.rssi < (pinnedSsid ? MIN_RSSI - 10 : MIN_RSSI)) continue;
      Candidate c = new Candidate();
      c.ssid = s.ssid; c.band = s.band; c.freq = s.freq; c.rssi = s.rssi; c.bssid = s.bssid;
      c.ageMs = -1;
      c.noPortal = saved.noPortal.contains(s.ssid);
      c.pinned = pinnedSsid;
      list.add(c);
    }
    if (list.isEmpty()) return null;
    java.util.Collections.sort(list, new Comparator<Candidate>() {
      @Override public int compare(Candidate a, Candidate b) {
        boolean aTried = quickTriedBssid(a.bssid);
        boolean bTried = quickTriedBssid(b.bssid);
        if (aTried != bTried) return aTried ? 1 : -1;
        boolean aSame = a.ssid.equals(primarySsid);
        boolean bSame = b.ssid.equals(primarySsid);
        if (aSame != bSame) return aSame ? -1 : 1;
        // 刚被定向扫描扫到的接入点优先：下一轮扫描最可能再把它带回来。
        boolean aFeed = feedRecent(a.bssid);
        boolean bFeed = feedRecent(b.bssid);
        if (aFeed != bFeed) return aFeed ? -1 : 1;
        return Integer.compare(score(b), score(a));
      }
    });
    return list.get(0);
  }

  /** 这一轮快试里是否已给这个 BSSID 发过单（轮换排序用；不在快试期恒为 false）。 */
  private static boolean quickTriedBssid(String bssid) {
    return quickTries > 0 && bssid != null
        && quickTried.contains(bssid.toLowerCase(java.util.Locale.ROOT));
  }

  /** 排序分 = 信号 + 点选网络加权。加权属于 SSID、不属于某台物理接入点：同 SSID 两台
   *  在同一子网同网关，系统连哪台用户都无感；给单台加权只会把一条边缘 AP 顶到前面，
   *  发出去的单系统扫不到、白等超时。 */
  private static int score(Candidate c) { return c.rssi + (c.pinned ? PINNED_BONUS_DB : 0); }

  // ---- 系统数据读取（只读命令，不改任何配置）----

  /** cmd wifi list-networks 输出的行格式：`序号  SSID  安全类型`（SSID 可含空格）。 */
  private static final java.util.regex.Pattern SAVED_LINE =
      java.util.regex.Pattern.compile("^\\s*\\d+[ \t]+(.+?)[ \t]+(\\S+)\\s*$");

  /** 已保存网络列表的缓存：这份数据只在用户保存/忘记/点选网络时变，缺链空转时却
   *  每 6 秒 fork 一次 `cmd wifi list-networks`。缓存 30 秒，不新鲜最多 30 秒；
   *  偏好变了（WebUiCli 刚 add/update 过配置）立刻失效，不等 TTL。 */
  private static final long SAVED_TTL_MS = 30000L;
  private static Saved savedCache = null;
  private static long savedCacheAt = 0L;

  private static void invalidateSavedCache() { savedCache = null; }

  /** cmd wifi list-networks：每行 "序号  SSID  安全类型"；安全类型用来判断是否需要网页门户。 */
  private static Saved readSavedNetworks() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (savedCache != null && now - savedCacheAt < SAVED_TTL_MS) return savedCache;
    Saved out = new Saved();
    String raw = runCmd("cmd wifi list-networks");
    for (String line : raw.split("\n")) {
      java.util.regex.Matcher m = SAVED_LINE.matcher(line);
      if (!m.matches()) continue;
      String ssid = m.group(1);
      String sec = m.group(2).toLowerCase(java.util.Locale.ROOT);
      out.ssids.add(ssid);
      // open/owe = 可能有门户；wpa2/wpa3/sae/psk = 无需网页门户
      if (sec.startsWith("wpa") || sec.contains("sae") || sec.contains("psk")) out.noPortal.add(ssid);
    }
    savedCache = out;
    savedCacheAt = now;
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
      // 顺带把 Age 算成 ageMs 供选网用：这是"这条结果离现在多久"的唯一来源。
      // 带 > 或超阈值记 -1（未知）而不是记成很旧：有的机型该字段恒为 >1000.0，
      // 当陈旧处理会让 pick 永远没候选，从"选错"变成"完全不选"。
      long ageMs = -1;
      try {
        String age = p[3];
        if (age.startsWith(">")) { stale++; }
        else {
          double sec = Double.parseDouble(age);
          if (sec > 600.0) stale++;
          ageMs = (long) (sec * 1000.0);
        }
      } catch (Throwable ignore) {}
      int freq;
      try { freq = Integer.parseInt(p[1]); } catch (Throwable t) { continue; }
      int band = (freq >= 2400 && freq <= 2500) ? BAND_2G : (freq >= 4900 && freq <= 5900) ? BAND_5G : 0;
      if (band == 0) continue;
      int rssi;
      try { rssi = Integer.parseInt(p[2].split("[()]")[0]); } catch (Throwable t) { continue; }
      // 有些机型即使 start-scan 后 Age 仍显示 ">1000.0"，不能据此丢弃缓存，
      // 否则永远 NO_CANDIDATE。BSSID 才是关键。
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
        Scan s = new Scan(); s.ssid = ssid; s.band = band; s.freq = freq; s.rssi = rssi; s.bssid = bssid;
        s.ageMs = ageMs;
        out.put(key, s);
      }
    }
    if (wifi != null) try {
      long nowUs = android.os.SystemClock.elapsedRealtimeNanos() / 1000L;
      for (ScanResult ap : wifi.getScanResults()) {
        int band = frequencyBand(ap.frequency);
        if (band == 0 || ap.SSID == null || ap.SSID.isEmpty() || ap.BSSID == null) continue;
        String key = ap.SSID + "|" + band + "|" + ap.BSSID;
        // 上面那份带的是系统原样的 Age，比这里反推的更可信：已经有就不覆盖，
        // 否则会把刚扫到的新 RSSI/新时间冲成缓存里的旧值，选网读到失效条目。
        if (out.containsKey(key)) continue;
        Scan s = new Scan(); s.ssid = ap.SSID; s.band = band; s.freq = ap.frequency; s.rssi = ap.level; s.bssid = ap.BSSID;
        // ScanResult.timestamp 是 elapseRealtimeNanos/1000（微秒），只用来回答"多久之前"。
        if (ap.timestamp > 0 && ap.timestamp <= nowUs) s.ageMs = (nowUs - ap.timestamp) / 1000L;
        out.put(key, s);
      }
    } catch (RuntimeException e) { log("scan API unavailable " + e.getClass().getSimpleName()); }
    // 有条目且全部陈旧才算僵死；空列表（无网络）不算，避免误杀。
    scanAllStale = total >= 2 && stale >= total;

    // 扫描是采样不是快照：信道拥挤时每信道只停几十毫秒，必然漏掉一批接入点，
    // 同一批 AP 在几轮里交替出现。拿单轮结果判断会得出"这个频段没有候选"的假结论，
    // 于是反复重扫、卡着不动。所以留候选池：扫到过就记住，超过 TTL 没再出现才淘汰。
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
    // 返回本轮真实扫到的那份，不是池子：WifiNetworkSpecifier 只匹配系统当前扫描缓存里的
    // 接入点，拿"只在池里、系统已经忘了"的 BSSID 发单，系统既不接受也不拒绝、只能干等超时。
    // 池子的用途是判断"这个频段该不该继续扫"。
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

  /** 扫描缓存长时间没更新 → 只请求重扫 + 提示一次，绝不杀 wificond、绝不关开 Wi-Fi。
   *
   *  硬边界：杀 wificond 会连带关掉整块 Wi-Fi、把用户正在用的主网一起断掉，
   *  为修一份缓存搭进主网代价完全不成比例。双链路期间扫描本就会被射频掐断、缓存陈旧，
   *  那是正常现象，不是僵死。现在只剩无损动作：一次补扫（带冷却）+ 一条通知。 */
  private static void healScanIfStale() {
    if (!scanAllStale) { staleRounds = 0; return; }
    // "一轮全陈旧"不等于僵死：双链路正常工作时扫描会被射频掐断，副链一掉那一刻
    // 正好满足"全陈旧 + 无副链"。真正僵死是"自己扫也救不回来"，所以要连续几轮
    // 都全陈旧才算——中间只要有一轮 Age 变新，计数就归零。
    staleRounds++;
    if (staleRounds < STALE_ROUNDS_TO_HEAL) {
      log("scan cache stale (round " + staleRounds + "/" + STALE_ROUNDS_TO_HEAL + "), keep watching");
      return;
    }
    // 已有副链在跑就别动扫描节奏，避免打断正常连接。
    if (secondary.get() != null) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastHealAt < HEAL_COOLDOWN_MS) return;
    lastHealAt = now;
    staleRounds = 0;
    lastScanAt = now;
    // 只扫非主网频段（与选网同一互补规则），不做全信道 start-scan：全信道会扫到主网
    // 所在频段上更强的已保存网络，系统普通选网会借此把主网换走。
    scanFeed(primaryBand == BAND_5G ? BAND_2G : BAND_5G, 0);
    log("scan cache stale " + STALE_ROUNDS_TO_HEAL + " rounds → request one scan (no kill)");
    notifyOnce("heal", "双WiFi正在恢复扫描",
        "扫描结果长时间没更新，已请求系统重新扫描；Wi-Fi 连接不受影响");
  }

  private static int frequencyBand(int freq) {
    return freq >= 2400 && freq <= 2500 ? BAND_2G : freq >= 4900 && freq <= 5900 ? BAND_5G : 0;
  }

  private static Object tryInvoke(Object target, String name) {
    try { return target.getClass().getMethod(name).invoke(target); }
    catch (ReflectiveOperationException | SecurityException e) { return null; }
  }

  /** 把 config.sh 的 DUALWIFI_SILENT_PORTAL 同步给门户 APK 的私有标记文件：
   *  系统自己发 CAPTIVE_PORTAL 拉起门户时没有 extra，Activity 只能读这个值决定是否静默。
   *  不走广播同步——root 发出的广播冷启动应用会被联想 ZuiAutoRunManager 拦掉
   *  （"isAllowStart not allow start callingPackage = null"），实测收不到；
   *  直接写 /data/data/dualwifi.portal/files/portal-silent（内容 "1"/"0"），
   *  临时文件写完 chown 成应用 uid 再原子改名，只读文件判断门户装载状态，
   *  不依赖 PackageManager 的包可见性。只在值变化或文件缺失时写一次。 */
  private static void syncPortalSilentConfig() {
    String value = "1".equals(readConf("DUALWIFI_SILENT_PORTAL", "1")) ? "1" : "0";
    if (value.equals(portalSilentSynced)) return;
    java.io.File dir = new java.io.File("/data/data/dualwifi.portal/files");
    if (!dir.isDirectory()) {
      logTransition("portal.silent.dir", "pending",
          "[portal] silent config sync pending: portal app files dir not present yet");
      return;   // 门户 APK 还没装好，装好后的下一轮再同步
    }
    logTransition("portal.silent.dir", "ok", "");
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastPortalSilentTryAt < 30000L) return;
    lastPortalSilentTryAt = now;
    java.io.File tmp = new java.io.File(dir, "portal-silent.tmp");
    java.io.File target = new java.io.File(dir, "portal-silent");
    try {
      java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
      try {
        out.write(value.getBytes("UTF-8"));
        out.getFD().sync();
      } finally { out.close(); }
      String uid = runArgs("/system/bin/stat", "-c", "%u", dir.getAbsolutePath()).trim();
      if (!uid.matches("[0-9]+")) {
        tmp.delete();
        log("portal silent config: owner uid unknown, retry later");
        return;
      }
      runArgs("/system/bin/chown", uid + ":" + uid, tmp.getAbsolutePath());
      runArgs("/system/bin/chmod", "644", tmp.getAbsolutePath());
      if (!tmp.renameTo(target)) {
        tmp.delete();
        log("portal silent config: rename failed");
        return;
      }
      portalSilentSynced = value;
      lastPortalSilentTryAt = 0;   // 成功即清零：改配置下一次巡检立刻生效，30 秒节流只用于失败重试
      log("portal silent config → " + value + " (file)");
    } catch (Throwable t) {
      log("portal silent config failed: " + t.getClass().getSimpleName());
    }
  }

  /** 框架级配合：接管期间把「已连接时的网络选择」关掉（AOSP 的 associated network selection）。
   *  作用：已连上主网时，即使扫到更强的其它 Wi-Fi 或同 SSID 的另一频段，系统也不主动换网；
   *  不影响已连接网络的正常收发，也不改动任何已保存网络；主网断开后的正常选网仍走系统默认。
   *  该开关是运行时状态，重启/部分 ROM 的 Wi-Fi 开关可能复位，所以接管期间每 5 分钟补设一次；
   *  退出接管（或停用/卸载还原）立刻设回默认 0。失败只记日志，不影响守护主流程。 */
  private static void syncTakeoverAssocSelection() {
    boolean want = "takeover".equals(primaryPolicy);
    long now = android.os.SystemClock.elapsedRealtime();
    if (want) {
      if (assocSelectionOff && now - assocSelectionAppliedAt < 300000L) return;
      boolean periodic = assocSelectionOff;
      assocSelectionAppliedAt = now;
      runCmd("cmd wifi set-network-selection-config enabled enabled -a 2");
      if (!assocSelectionOff) log("takeover: associated network selection disabled (-a 2)");
      else if (periodic) log("takeover: re-applied associated network selection off (periodic 5min)");
      assocSelectionOff = true;
    } else if (assocSelectionOff) {
      assocSelectionOff = false;
      assocSelectionAppliedAt = 0;
      runCmd("cmd wifi set-network-selection-config enabled enabled -a 0");
      log("takeover off: associated network selection restored (-a 0)");
    }
  }

  /** 接管主链：系统把主网换到别的 Wi-Fi 时切回锁定的主网。
   *
   *  只在锁定的接入点当前扫得到时才动手：锁定网络不在附近时若强行 connect，会把
   *  正在兜底的主网踢掉、直接失去主网（副链未必承载全部流量），所以先保留现状并记日志。
   *  切回用系统自己的 enableNetwork(netId, attemptConnect=true)，不自己写配置、不改密码。 */
  private static void enforcePrimaryLock() {
    if (!"takeover".equals(primaryPolicy) || primaryLockSsid.isEmpty()) return;
    if (primarySsid.isEmpty()) return;
    boolean locked = primaryLockSsid.equals(primarySsid)
        && (primaryLockBssid.isEmpty() || primaryBssid.isEmpty()
            || primaryLockBssid.equalsIgnoreCase(primaryBssid));
    if (locked) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastLockEnforceAt < 10000L) return;
    boolean visible = false, checked = false;
    try {
      List<ScanResult> results = wifi.getScanResults();
      if (results != null) {
        checked = true;
        for (ScanResult ap : results) {
          if (ap == null || ap.SSID == null || !primaryLockSsid.equals(ap.SSID)) continue;
          if (!primaryLockBssid.isEmpty() && ap.BSSID != null
              && !primaryLockBssid.equalsIgnoreCase(ap.BSSID)) continue;
          if (primaryLockBand != 0 && frequencyBand(ap.frequency) != primaryLockBand) continue;
          visible = true;
          break;
        }
      }
    } catch (Throwable ignore) { }
    if (checked && !visible) {
      if (now - lastLockNoteAt > 60000L) {
        lastLockNoteAt = now;
        log("primary lock: primary is " + primarySsid + "/" + primaryBand
            + " not locked " + primaryLockSsid + "/" + primaryLockBand
            + " but locked AP not visible → keep current");
      }
      return;
    }
    lastLockEnforceAt = now;
    log("primary lock: system changed primary to " + primarySsid + "/" + primaryBand
        + " → switch back to " + primaryLockSsid + "/" + primaryLockBand);
    if (!reconnectSavedPrimary(primaryLockSsid)) {
      log("primary lock: failed to switch back to " + primaryLockSsid);
    } else {
      log("[wifi] primary lock: switch-back requested → " + primaryLockSsid
          + "/" + bandName(primaryLockBand));
    }
  }

  private static boolean reconnectSavedPrimary(String ssid) {
    try {
      List<WifiConfiguration> profiles = wifi.getConfiguredNetworks();
      if (profiles == null) {
        log("primary lock: configured networks unavailable");
        return false;
      }
      WifiConfiguration target = null;
      for (WifiConfiguration c : profiles) {
        if (c == null || c.networkId < 0) continue;
        if (!ssid.equals(displaySsid(c.SSID))) continue;
        target = c;
        break;
      }
      if (target == null) {
        log("primary lock: saved profile not found for " + ssid);
        return false;
      }
      Object ok = WifiManager.class.getMethod("enableNetwork", int.class, boolean.class)
          .invoke(wifi, target.networkId, Boolean.TRUE);
      boolean enabled = Boolean.TRUE.equals(ok);
      if (!enabled) log("primary lock: enableNetwork returned false for " + ssid);
      return enabled;
    } catch (Throwable t) {
      log("primary lock: enableNetwork failed " + t.getClass().getSimpleName());
      return false;
    }
  }

  /** 读不到主网（四种失败路径共用）：累计连续失败轮数，达到阈值才清空主网状态。
   *  旧实现只 return 保留旧身份，面板与自愈会把"主网已断开"当成"还在线"
   *  （见 `文档/状态契约.md` 已知偏差 1）；同时也会让 ensureTarget 对着失效句柄
   *  继续发副链单、detectPrimarySpill 拿旧主网当基准。单轮读不到可能只是系统在
   *  刷新网络列表，所以连续两轮（约 4 秒）才判断开，并请系统重连上次确认过的校园网。 */
  private static void primaryUnavailable(String state, String message) {
    logTransition("primary.read", state, message);
    if (primaryMissRounds < PRIMARY_MISS_ROUNDS) primaryMissRounds++;
    if (primaryMissRounds < PRIMARY_MISS_ROUNDS) return;
    clearPrimaryState();
    maybeReconnectPrimary(state);
  }

  /** 连续读不到主网后清空主网状态：断开的网不能继续顶着旧身份参与发单、状态与去重。 */
  private static void clearPrimaryState() {
    if (primarySsid.isEmpty() && primaryNetwork == null) return;
    log("[wifi] primary gone: was " + primarySsid + "/" + bandName(primaryBand)
        + " bssid=" + (primaryBssid.isEmpty() ? "-" : primaryBssid)
        + " validated=" + primaryValidated + " portal=" + primaryPortal + " → clear");
    primaryNetwork = null;
    primaryValidated = false;
    primaryPortal = false;
    primarySsid = "";
    primaryBssid = "";
    primaryBand = 0;
    primaryFreq = 0;
    primarySeenAt = 0;
    primaryUnvalidatedSince = 0;
    writeStatus(lastState, lastSsid, lastBand, lastNote);
  }

  /** 主网缺失自愈：系统自动选网在多链路模式下并不总能自己把主网连回来。
   *  只在 WLAN 仍启用、没有任何主网、且记住过主网 SSID 时，按 60 秒间隔请系统
   *  重连它（enableNetwork，不新增/修改/删除任何已保存网络）。息屏不动，等亮屏再试。 */
  private static void maybeReconnectPrimary(String missState) {
    if (primaryNetwork != null) return;
    if (wifi == null || !wifi.isWifiEnabled()) return;
    if (power != null && !power.isInteractive()) return;
    if (lastKnownPrimarySsid.isEmpty()) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (lastPrimaryReconnectAt > 0 && now - lastPrimaryReconnectAt < PRIMARY_RECONNECT_GAP_MS) return;
    lastPrimaryReconnectAt = now;
    boolean ok = reconnectSavedPrimary(lastKnownPrimarySsid);
    logTransition("primary.reconnect", (ok ? "requested|" : "failed|") + lastKnownPrimarySsid,
        ok ? "primary missing (" + missState + ") → asked system to reconnect "
            + lastKnownPrimarySsid
            : "primary missing (" + missState + ") → reconnect request failed for "
                + lastKnownPrimarySsid);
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
    if (resolved == null) {
      primaryUnavailable("missing-resolve",
          "primary read: no primary Wi-Fi network resolved");
      return;
    }

    // 先从 resolved 的 TransportInfo 取身份；脱敏时退回 getConnectionInfo，但必须 isPrimary。
    WifiInfo info = null;
    NetworkCapabilities caps = cm.getNetworkCapabilities(resolved);
    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
      primaryUnavailable("missing-caps",
          "primary read: primary network capabilities unavailable (not Wi-Fi)");
      return;
    }
    if (caps.getTransportInfo() instanceof WifiInfo) {
      WifiInfo actual = (WifiInfo) caps.getTransportInfo();
      if (!"<unknown ssid>".equals(actual.getSSID())) info = actual;
    }
    if (info == null) {
      WifiInfo raw = wifi == null ? null : wifi.getConnectionInfo();
      if (raw != null && !Boolean.FALSE.equals(tryInvoke(raw, "isPrimary"))) info = raw;
    }
    if (info == null || info.getNetworkId() < 0) {
      primaryUnavailable("missing-info",
          "primary read: no usable primary WifiInfo (networkId="
              + (info == null ? "null" : String.valueOf(info.getNetworkId())) + ")");
      return;
    }

    String ssid = displaySsid(info.getSSID());
    if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
      primaryUnavailable("missing-ssid",
          "primary read: primary SSID unavailable (masked/unknown)");
      return;
    }
    String wasSsid = primarySsid;
    String wasBssid = primaryBssid;
    int wasBand = primaryBand;
    primarySsid = ssid;
    primaryBssid = actualBssid(info);
    primaryBand = frequencyBand(info.getFrequency());
    primaryFreq = info.getFrequency();
    boolean wasPortal = primaryPortal;
    boolean wasValidated = primaryValidated;
    primaryNetwork = resolved;
    primaryPortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    primaryValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    primaryMissRounds = 0;
    lastKnownPrimarySsid = ssid;
    // 稳态兜底计时：从第一次读到"未验证"开始算，验证通过就归零。
    long monoNow = android.os.SystemClock.elapsedRealtime();
    if (primaryValidated) primaryUnvalidatedSince = 0;
    else if (primaryUnvalidatedSince == 0) primaryUnvalidatedSince = monoNow;
    if (!wasSsid.equals(primarySsid) || !wasBssid.equalsIgnoreCase(primaryBssid)
        || wasBand != primaryBand) {
      log("[wifi] primary link changed: "
          + (wasSsid.isEmpty() ? "-" : wasSsid + "/" + bandName(wasBand))
          + " bssid=" + (wasBssid.isEmpty() ? "-" : wasBssid) + " → "
          + primarySsid + "/" + bandName(primaryBand)
          + " bssid=" + (primaryBssid.isEmpty() ? "-" : primaryBssid));
    }
    if (wasPortal != primaryPortal || wasValidated != primaryValidated) {
      log("[wifi] primary caps changed: " + primarySsid + "/" + bandName(primaryBand)
          + " validated " + wasValidated + "→" + primaryValidated
          + " portal " + wasPortal + "→" + primaryPortal);
    }
    logTransition("primary.read", "ok|" + primarySsid + "|" + primaryBssid + "|" + primaryBand,
        "primary read ok: " + primarySsid + "/" + bandName(primaryBand)
            + " bssid=" + (primaryBssid.isEmpty() ? "-" : primaryBssid)
            + " validated=" + primaryValidated + " portal=" + primaryPortal
            + " owner=" + portalOwner + " policy=" + primaryPolicy);
    // 主网也会卡在旧的 CAPTIVE_PORTAL 上：登录成功但系统未重验，面板一直显示"门户认证中"。
    // 主网未验证时同样请系统重测（只在探针判"已放行"时发，不替系统下结论）。
    if (!primaryValidated) askSystemToRecheck(resolved);
    // 读到即确认。主网身份会几小时不变，这里记的是"最后一次确认"的时间；
    // 只有它才代表主网那半边信息还新鲜，文件整体的 ts 不能代替。
    primarySeenAt = System.currentTimeMillis();
    detectPrimarySpill();
    // 主网刚进入"要登录"：owner=module 时自动开自家登录页。两种入口都算过期的同一件事：
    //  ① CAPTIVE_PORTAL 能力位 false→true；
    //  ② 已连上时 VALIDATED 从 true 掉回 false（本机"Wi-Fi 图标变!"常常只有这一位变化，
    //     系统不会给 CAPTIVE_PORTAL；只认①的话模块永远等不到触发，不会静默重登）。
    // epoch 每次跳变加一：主网 Network 句柄长期不变，按句柄去重会让第二次掉认证不再弹。
    boolean enteredPortal = !wasPortal && primaryPortal;
    boolean lostValidated = wasValidated && !primaryValidated;
    if (enteredPortal || lostValidated) {
      if (lostValidated && !enteredPortal) {
        log("primary valid lost " + primarySsid + "/" + primaryBand + " → auto portal");
      } else if (enteredPortal) {
        log("[portal] primary captive portal detected " + primarySsid + "/"
            + bandName(primaryBand) + " → auto portal");
      }
      primaryPortalEpoch++;
      autoOpenPortal("primary", resolved);
    }
    // 稳态兜底：只认能力位跳变会漏掉守护重启、开机、本机不派发 CAPTIVE_PORTAL 的情形——
    // 那些场景从第一轮起就是"未验证"，没有跳变，门户过期后自动重登永远不会触发。
    // 与副链同口径：连上 10 秒仍未验证就试一次（autoOpenPortal 自带每链路一次 + 60 秒窗口 + 息屏顺延）。
    if (!primaryValidated && primaryUnvalidatedSince > 0
        && monoNow - primaryUnvalidatedSince > PRIMARY_PORTAL_GUESS_MS) {
      logTransition("primary.portalGuess", primarySsid + "|" + primaryUnvalidatedSince,
          "primary unvalidated " + ((monoNow - primaryUnvalidatedSince) / 1000)
              + "s without validation → try auto portal");
      autoOpenPortal("primary", resolved);
    }
  }

  /** 发单之后主网被换掉了吗——这是申请单溅到普通工厂的指纹。
   *
   *  正常的多链路工厂只增一条链路，主网一动不动。一旦这张单被 WifiNetworkFactory 接走，
   *  它会先把 STA 切到目标网络：主网 SSID 直接变成我们申请的那个，或者干脆换成别的。
   *  用户体感就是"Wi-Fi 自己关了/掉了"，而且总发生在自动重连前后。
   *
   *  我们没法阻止系统这么做，但必须立刻停手：5 分钟内不再发单（已建的副链照旧保持），
   *  并告诉用户发生了什么，而不是让它一轮一轮地拆主网。 */
  private static void detectPrimarySpill() {
    if (lastRequestAt == 0 || primarySsid.isEmpty()) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastRequestAt > SPILL_WINDOW_MS) return;
    // "主网连着我们申请的接入点"是唯一无歧义的证据。只看 SSID+频段不够：
    // 同 SSID 双频时主网可能被 MBB 挪到目标频段甚至那个接入点，仍是同一张网、同一子网，
    // 用户无感，不能算"被抢走"。
    boolean sameSsid = !reqPrimarySsid.isEmpty() && reqPrimarySsid.equals(reqTargetSsid);
    boolean hijacked = !sameSsid && !reqTargetBssid.isEmpty()
        && reqTargetBssid.equalsIgnoreCase(primaryBssid);
    // 主网 SSID 在发单后被换成别的网络：同样是这张单把 STA 切走了。
    // 读不到主网（主网消失，primarySsid 已清空）不算"被换走"，那是断网不是这张单的指纹。
    boolean swapped = !reqPrimarySsid.isEmpty() && !primarySsid.isEmpty()
        && !primarySsid.equals(reqPrimarySsid);
    if (!hijacked && !swapped) return;
    lastRequestAt = 0;
    protectUntil = now + PROTECT_MS;
    log("PRIMARY SPILL: primary now " + primarySsid + "/" + primaryBand
        + " (was " + reqPrimarySsid + "), our request was " + reqTargetSsid + "/" + reqTargetBand
        + " → pause 5min");
    notifyOnce("spill", "副链已暂停，保护主网络",
        "检测到建链申请影响了主网络，已暂停 5 分钟；主网络连接已交还系统");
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

  /** 门户巡检周期：无人操作时也在跑的常态心跳。常规定时器（tick）20 秒一轮、亮屏广播、
   *  失败重扫都是额外的触发；这一条决定了空转时的唤醒频率。不许为了让某项操作快一点点
   *  就把它调密——操作响应有各自的即时路径。 */
  private static final long CHECK_PORTAL_MS = 2000L;

  private static final Runnable checkPortal = new Runnable() {
    @Override public void run() {
      try {
        // 面板切换门户归属只写文件 + 由 WebUiCli 当场应用路由；守护这里同步内存里的
        // portalOwner，否则自动开窗仍按开机时的旧值判断，切了 ownership 也不生效。
        refreshPortalOwner();
        boolean preferencesChanged = readPreferences();
        syncPortalSilentConfig();
        syncTakeoverAssocSelection();
        ensureZuiAutorunWhitelist();
        watchStatusNotification();
        if (preferencesChanged) cycle(true);
        String previousBssid = primaryBssid;
        String previousSsid = primarySsid;
        boolean previousPortal = primaryPortal, previousValidated = primaryValidated;
        readPrimary();
        enforcePrimaryLock();
        if (!previousBssid.equalsIgnoreCase(primaryBssid) || previousPortal != primaryPortal
            || previousValidated != primaryValidated) {
          writeStatus(lastState, lastSsid, lastBand, lastNote);
        }
        // 主网一就位/换了就立刻建副链，不等常规定时器——
        // 用户"连上主网后很快第二条链路就出现"的体验全靠这一步。
        if (secondary.get() == null && !requesting.get()
            && (!previousSsid.equals(primarySsid) || !previousBssid.equalsIgnoreCase(primaryBssid))) {
          log("primary changed " + previousSsid + " → " + primarySsid + "/" + primaryBand
              + " → immediate cycle");
          scheduleCycle(250);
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
                portalResult = "browser".equals(mode) ? openPortalBrowser(network, false) : openPortal(network);
              }
            } catch (Exception e) {
              log("[portal] marker processing failed role=" + role + " mode=" + mode
                  + ": " + e.getClass().getSimpleName());
              portalResult = "未能处理门户登录请求，请重试";
            }
            finally { claimed.delete(); }
            portalTs = System.currentTimeMillis();
            log("[portal] manual request role=" + role + " mode=" + mode + " → " + portalResult);
            writeStatus(lastState, lastSsid, lastBand, lastNote);
          }
        }
        // 2 秒巡检的兜底同步：验证/门户/偏好变化都可能让转发状态需要变；
        // syncRelay 自身按状态签名短路，稳态下不执行任何 ip 命令。
        syncRelay();
      } catch (Throwable t) { log("portal check failed: " + t.getClass().getSimpleName()); }
      // 巡检周期不宜过短：每轮要读偏好、跑 getAllNetworks + 反射，过密只是拿系统服务
      // 换取几乎无感的响应速度。
      finally { handler.postDelayed(this, CHECK_PORTAL_MS); }
    }
  };

  private static boolean portalSelectionMatches(JSONObject expected, boolean primary, Network network) {
    if (network == null) return false;
    NetworkCapabilities nc = cm.getNetworkCapabilities(network);
    if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false;
    String wantSsid = expected.optString("ssid");
    String wantBssid = expected.optString("bssid");
    int wantBand = expected.optInt("band");
    String ssid;
    String bssid;
    int band;
    if (primary) {
      ssid = primarySsid; bssid = primaryBssid; band = primaryBand;
    } else {
      ssid = currentSsid.get(); bssid = secondaryBssid; band = currentBand.get();
      // 同步查能力时 WifiInfo 常被脱敏，那就用这个 Network 上一次未脱敏的回调结果。
      if (nc.getTransportInfo() instanceof WifiInfo) {
        WifiInfo actual = (WifiInfo) nc.getTransportInfo();
        String actualB = actualBssid(actual);
        if (!actualB.isEmpty()) {
          bssid = actualB;
          ssid = displaySsid(actual.getSSID());
          band = frequencyBand(actual.getFrequency());
        }
      }
    }
    if (!wantSsid.isEmpty() && !wantSsid.equals(ssid)) return false;
    if (wantBand != 0 && band != 0 && wantBand != band) return false;
    // BSSID 只在两边都拿得到时才拿来否决：系统脱敏时它是空串，拿空串比结论永远是
    // "已切换"，用户就永远点不开登录页——明明什么都没变，却被告知变了。
    if (!wantBssid.isEmpty() && !bssid.isEmpty() && !wantBssid.equalsIgnoreCase(bssid)) return false;
    return true;
  }

  /** 门户归属文件的读取缓存：巡检每 2 秒跑一次，这个文件通常几小时不变。
   *  只认 (存在, 长度, mtime) 三元组，没变就不读盘、不建字符串；变了立刻重读。
   *  WebUiCli 写它是原子替换（tmp → rename），mtime 一定前进，不会漏读。
   *  mtime 被文件系统截到毫秒级，但这是人手点的操作，两次写之间至少隔一次 JVM 启动（~1s）。 */
  private static boolean portalOwnerSeen = false;
  private static long portalOwnerLen = -1L, portalOwnerMtime = -1L;

  private static void refreshPortalOwner() {
    try {
      boolean exists = PORTAL_OWNER_FILE.isFile();
      long len = exists ? PORTAL_OWNER_FILE.length() : -1L;
      long mtime = exists ? PORTAL_OWNER_FILE.lastModified() : -1L;
      if (exists == portalOwnerSeen && len == portalOwnerLen && mtime == portalOwnerMtime) return;
      portalOwnerSeen = exists;
      portalOwnerLen = len;
      portalOwnerMtime = mtime;
      String s = exists
          ? new String(Files.readAllBytes(PORTAL_OWNER_FILE.toPath()), StandardCharsets.UTF_8).trim()
          : "";
      String owner = "module".equals(s) ? "module" : "system";
      if (!owner.equals(portalOwner)) log("portal owner → " + owner);
      portalOwner = owner;
      logTransition("portal.owner.read", "ok", "");
    } catch (Exception e) {
      // 读坏了把缓存清掉，下一轮重试；不能把"读失败"缓存成"没变"。
      portalOwnerSeen = false;
      portalOwnerLen = -1L;
      portalOwnerMtime = -1L;
      portalOwner = "system";
      logTransition("portal.owner.read", "error:" + e.getClass().getSimpleName(),
          "[portal] portal owner file read failed: " + e.getClass().getSimpleName()
              + " → fallback system");
    }
  }

  /** 把"门户归属"落到系统路由上（开机时应用一次；面板切换由 WebUiCli 当场应用）。
   *
   *  系统门户登录是隐式 intent android.net.conn.CAPTIVE_PORTAL，由包管理器按默认打开方式
   *  解析：module 时启用入口别名并写首选 Activity，system 时清首选、停用别名。
   *  硬边界：系统门户包必须保持启用（这里显式恢复），既不能依赖具体 ROM 的包名，
   *  也要保证卸载后系统仍能弹出登录页。 */
  private static void enforcePortalOwner() {
    boolean module = "module".equals(portalOwner);
    try {
      String out = runCmd("pm " + (module ? "enable" : "disable")
          + " --user 0 " + PortalRouting.ENTRY_COMPONENT + " 2>&1");
      // 系统门户包始终保持启用，避免被旧配置禁用后无法登录。
      runCmd("pm enable --user 0 " + CAPTIVE_PKG + " 2>&1");
      if (module) PortalRouting.preferOurs(ctx);
      else PortalRouting.releaseOurs();
      String route = PortalRouting.currentHandler(ctx);
      boolean ours = route.startsWith(PortalRouting.PORTAL_PACKAGE + "/");
      if (module && !ours) {
        // 首选没生效就收回别名：两个处理者并存只会弹选择器。
        runCmd("pm disable --user 0 " + PortalRouting.ENTRY_COMPONENT + " 2>&1");
      }
      log("portal owner=" + portalOwner + " route=" + route
          + " entry=" + out.trim() + (ours == module ? "" : " (apply failed)"));
    } catch (Throwable t) {
      log("portal owner apply failed: " + t.getClass().getSimpleName() + " " + t.getMessage());
      if (module) {
        try { runCmd("pm disable --user 0 " + PortalRouting.ENTRY_COMPONENT + " 2>&1"); }
        catch (Throwable ignored) { }
      }
    }
  }

  /** 需要网页登录时把模块浏览器推到前台（只在 owner=module 时）。
   *
   *  每条链路只自动开一次：用户把窗口关掉，就说明他想自己处理，再弹就是骚扰。
   *  息屏时不抢前台——登录本来就要人操作，等亮屏后那次回调再说。 */
  private static void autoOpenPortal(final String role, final Network network) {
    if (!"module".equals(portalOwner) || network == null) {
      logTransition("auto.portal.owner", portalOwner + "|" + (network == null),
          "[portal] auto portal skipped (" + role + "): owner=" + portalOwner
              + " network=" + (network == null ? "null" : "ok"));
      return;
    }
    logTransition("auto.portal.owner", "", "");
    // 延迟/排队重试的这次触发可能已经过时：链路恢复验证或已断开时不要再开窗（否则静默
    // 脚本会白跑一趟、还占一条 60 秒窗口）。判定只信系统能力，不猜页面。
    NetworkCapabilities ncNow = cm.getNetworkCapabilities(network);
    if (ncNow == null || !ncNow.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        || ncNow.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
      log("auto portal skip (" + role + "): link validated or gone");
      return;
    }
    // 同一条链路的事件只自动开一次；已经排定重试的也不再排（主网稳态兜底每 2 秒会再调一次，
    // 不去重会每次再排一个延迟任务，几十秒后一起醒来互相开窗）。
    // 主链按"本轮未验证周期的起点"去重：同一轮掉认证里，能力位跳变和 10 秒稳态兜底
    // 会先后进来，必须共用一个键，否则同一次过期会被开两次窗；验证恢复后再掉
    // （primaryUnvalidatedSince 重新计时）自然得到新键，能再次自动登录。
    final String key = "primary".equals(role)
        ? "primary:" + primaryUnvalidatedSince
        : role + ":" + network.getNetworkHandle();
    if (key.equals(autoPortalDoneFor) || key.equals(autoPortalPendingFor)) return;
    // 息屏不抢前台，但也不能把这次过期信号扔掉：稍后再试，否则亮屏后再无跳变就永不自动开。
    if (power != null && !power.isInteractive()) {
      autoPortalPendingFor = key;
      logTransition("auto.portal.screen", role, "auto portal deferred: screen off");
      retryAutoPortal(role, network, key, 30000L);
      return;
    }
    long now = System.currentTimeMillis();
    // 两条链路同时要登录时，开一个就够了；另一个不能直接丢弃（会被 60 秒窗口吞掉、之后
    // 又没有新跳变），排到窗口结束后再尝试。
    long since = now - lastAutoPortalAt;
    if (since < 60_000L) {
      autoPortalPendingFor = key;
      logTransition("auto.portal.throttle", role + "|" + lastAutoPortalAt,
          "[portal] auto portal " + role + " deferred: 60s window, retry in "
              + ((60_000L - since + 999L) / 1000L) + "s");
      retryAutoPortal(role, network, key, 60_000L - since);
      return;
    }
    autoPortalPendingFor = "";
    autoPortalDoneFor = key;
    lastAutoPortalAt = now;
    log("[portal] auto portal " + role + " scheduled: silent="
        + "1".equals(readConf("DUALWIFI_SILENT_PORTAL", "1"))
        + " handle=" + network.getNetworkHandle()
        + " ssid=" + ("primary".equals(role) ? primarySsid : currentSsid.get()));
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        try {
          // 有保存的门户账号时先走静默登录（后台 WebView 自动填表+提交，不弹窗）；15 秒未验证
          // 再回退打开可视化窗口。DUALWIFI_SILENT_PORTAL=0 可关掉静默先试。
          boolean silent = "1".equals(readConf("DUALWIFI_SILENT_PORTAL", "1"));
          final long targetHandle = network.getNetworkHandle();
          String result = openPortalBrowser(network, silent);
          portalResult = result;
          portalTs = System.currentTimeMillis();
          writeStatus(lastState, lastSsid, lastBand, lastNote);
          log("auto portal " + role + (silent ? " (silent)" : "") + " → " + result);
          if (silent) {
            // 静默打开后网关放行 → 系统 NetworkMonitor 的重验有长退避，守护这边的常规重测
            // 又被 15 秒节流卡着，实测系统验证常在 15 秒检查点前后才回来（2026-12-23 02:23
            // 提交成功后 13 秒才 VALIDATED，刚好被 15 秒检查判失败、弹出了可见窗口）。
            // 静默窗口内 6/12/18 秒各主动重测一次，并把失败回退放宽到 25 秒。
            nudgeSilentRecheck(network, 0);
            handler.postDelayed(new Runnable() {
              @Override public void run() {
                try {
                  // 必须查这次发起登录的那条链路，不能固定查副链：主链静默登录失败时
                  // 副链若已验证就会误判成"已成功"，可见回退窗口永远不弹。
                  Network ns = null;
                  try { ns = Network.fromNetworkHandle(targetHandle); } catch (Throwable ignore) { }
                  if (ns == null) ns = network;
                  NetworkCapabilities nc = cm.getNetworkCapabilities(ns);
                  if (nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    log("[portal] silent portal validated (" + role + ") ssid=" + currentSsid.get());
                    return;
                  }
                  if (nc == null) {
                    log("[portal] silent portal target gone (" + role + ") handle=" + targetHandle);
                    return;
                  }
                  log("[portal] silent check (" + role + ") after 25s: validated=false portal="
                      + nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                      + " handle=" + targetHandle);
                  log("silent portal not validated in 25s (" + role + ") → open visible window");
                  String r = openPortalBrowser(ns, false);
                  portalResult = r;
                  portalTs = System.currentTimeMillis();
                  writeStatus(lastState, lastSsid, lastBand, lastNote);
                  log("silent fallback (" + role + ") → " + r);
                } catch (Throwable t) { log("silent check err " + t.getClass().getSimpleName()); }
              }
            }, 25000L);
          }
        } catch (Throwable t) { log("auto portal " + role + " err " + t.getClass().getSimpleName()); }
      }
    }, 800);   // 等系统把这条链路的门户标记稳定下来再开
  }

  /** 静默窗口内的主动重测：每 6 秒一轮、最多 3 轮，链路一旦 VALIDATED 立即停。
   *  网关已放行后系统仍可能卡在 NetworkMonitor 的验证退避里，单靠常规 15 秒节流不够。 */
  private static void nudgeSilentRecheck(final Network network, final int round) {
    if (round >= 3) return;
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        NetworkCapabilities nc = network == null ? null : cm.getNetworkCapabilities(network);
        if (nc == null || nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return;
        askSystemToRecheck(network, true);
        nudgeSilentRecheck(network, round + 1);
      }
    }, 6000L);
  }

  /** 排定一次 autoOpenPortal 重试：到了先把排队标记清掉（否则重入时会被自己挡住），
   *  再按最新状态重判。息屏/60 秒窗口两处共用。 */
  private static void retryAutoPortal(final String role, final Network network,
      final String key, long delayMs) {
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        if (key.equals(autoPortalPendingFor)) autoPortalPendingFor = "";
        autoOpenPortal(role, network);
      }
    }, delayMs);
  }

  /** 网关已放行、系统却还没认时，请系统立刻重测一次。
   *
   *  本机 NetworkMonitor 把链路判成 captive 后要等一个很长的退避周期才重验，
   *  这段时间面板只能说"需要登录"，用户反复点登录。
   *
   *  只报告"网关已放行"、请系统重测，不替系统下结论：
   *  - 只有 probeSaysOpen 判断已放行才发，拿不到结论就不发；
   *  - 硬边界：必须传 true。ConnectivityService 收到与当前状态相同的值会直接返回、
   *    一次重验都不发生；传 true 才会触发 NetworkMonitor.forceReevaluation，
   *    VALIDATED 仍由系统验证后给出。这与系统登录成功后的调用一致；
   *  - 有最小间隔且同时只允许一轮，不变成连续轰炸。
   */
  private static void askSystemToRecheck(final Network link) { askSystemToRecheck(link, false); }

  /** force=true 跳过 15 秒常规节流（仅用于静默登录后的集中重测窗口），仍保持单并发。 */
  private static void askSystemToRecheck(final Network link, boolean force) {
    if (link == null) return;
    long now = android.os.SystemClock.elapsedRealtime();
    // 节流按链路句柄算：主链和副链同时未验证时各有一份 15 秒配额，不互相饿死。
    Long prevAt = recheckAtByLink.get(Long.valueOf(link.getNetworkHandle()));
    if (!force && prevAt != null && now - prevAt.longValue() < RECHECK_MIN_GAP_MS) return;
    if (!rechecking.compareAndSet(false, true)) return;
    recheckAtByLink.put(Long.valueOf(link.getNetworkHandle()), Long.valueOf(now));
    new Thread(new Runnable() {
      @Override public void run() {
        try {
          if (!probeSaysOpen(link)) {
            logTransition("recheck." + link.getNetworkHandle(), "closed",
                "re-evaluate skipped: gateway probe still intercepted " + link);
            return;
          }
          logTransition("recheck." + link.getNetworkHandle(), "open", "");
          Method m = ConnectivityManager.class.getMethod(
              "reportNetworkConnectivity", Network.class, boolean.class);
          m.invoke(cm, link, Boolean.TRUE);
          log("gateway already open → asked system to re-evaluate " + link);
        } catch (Throwable t) {
          log("re-evaluate request failed: " + t.getClass().getSimpleName());
        } finally {
          rechecking.set(false);
        }
      }
    }, "dualwifi-recheck").start();
  }

  /** 在指定链路上判断"网关是否已放行"——只用于决定是否请系统重测，不是替系统宣布通过
   *  （关窗只认 VALIDATED）。起点优先用系统配置的 captive_portal_http_url，没有就用国内大站；
   *  不用 gstatic：它在国内校园网常拿不到 204，会让重测请求发不出去。
   *  - 204 → 已放行；跨站 3xx → 被带到登录页（还在拦）；
   *  - 200 → 查同一站点的 favicon：回 HTML 是网关替换，回图片才算正常；
   *  - 其余/异常一律"不知道" → 不发请求。 */
  private static boolean probeSaysOpen(Network link) {
    String start = "http://www.baidu.com/";
    try {
      String configured = runArgs("settings", "get", "global", "captive_portal_http_url").trim();
      if (configured.startsWith("http://") || configured.startsWith("https://")) start = configured;
    } catch (Throwable ignore) {}
    String current = start;
    boolean escaped = false;
    for (int hop = 0; hop < 4; hop++) {
      java.net.HttpURLConnection c = null;
      try {
        c = (java.net.HttpURLConnection) link.openConnection(new java.net.URL(current));
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setConnectTimeout(4000);
        c.setReadTimeout(4000);
        c.setRequestMethod("GET");
        c.setRequestProperty("Connection", "close");
        int code = c.getResponseCode();
        if (code == 204) return true;
        if (code >= 300 && code < 400) {
          String loc = c.getHeaderField("Location");
          if (loc == null) return false;
          String next = new java.net.URI(current).resolve(loc).toASCIIString();
          if (!next.startsWith("http://") && !next.startsWith("https://")) return false;
          if (!sameSiteUrl(current, next)) escaped = true;
          current = next;
          continue;
        }
        if (code == 200) {
          if (escaped) return false;
          if (faviconIsHtml(link, current)) return false;
          return true;
        }
        return false;
      } catch (Throwable t) {
        return false;
      } finally {
        if (c != null) c.disconnect();
      }
    }
    return false;
  }

  private static boolean sameSiteUrl(String a, String b) {
    try {
      String ha = new java.net.URI(a).getHost();
      String hb = new java.net.URI(b).getHost();
      if (ha == null || hb == null) return false;
      ha = ha.toLowerCase(java.util.Locale.ROOT);
      hb = hb.toLowerCase(java.util.Locale.ROOT);
      if (ha.equals(hb)) return true;
      String[] pa = ha.split("\\.");
      String[] pb = hb.split("\\.");
      return pa.length >= 2 && pb.length >= 2
          && pa[pa.length - 2].equals(pb[pb.length - 2])
          && pa[pa.length - 1].equals(pb[pb.length - 1]);
    } catch (Throwable t) {
      return false;
    }
  }

  /** 正常站点的 /favicon.ico 回图片；网关劫持时同一站点回的是登录 HTML。 */
  private static boolean faviconIsHtml(Network link, String page) {
    java.net.HttpURLConnection c = null;
    try {
      java.net.URI base = new java.net.URI(page);
      if (base.getScheme() == null || base.getRawAuthority() == null) return false;
      java.net.URL icon = new java.net.URL(
          base.getScheme() + "://" + base.getRawAuthority() + "/favicon.ico");
      c = (java.net.HttpURLConnection) link.openConnection(icon);
      c.setInstanceFollowRedirects(false);
      c.setUseCaches(false);
      c.setConnectTimeout(4000);
      c.setReadTimeout(4000);
      c.setRequestMethod("GET");
      c.setRequestProperty("Connection", "close");
      if (c.getResponseCode() != 200) return false;
      try (java.io.InputStream in = c.getInputStream()) {
        byte[] head = new byte[512];
        int n = in.read(head);
        if (n <= 0) return false;
        String text = new String(head, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim();
        return text.startsWith("<");
      }
    } catch (Throwable t) {
      return false;
    } finally {
      if (c != null) c.disconnect();
    }
  }

  private static String openPortalBrowser(Network network, boolean silent) {
    // 不用 CAPTIVE_PORTAL 能力位当开门条件：那只是验证结果的瞬时快照，用户点进来时
    // 经常已经变空，按它拦人就是"点了没反应"，而网关其实还在拦。
    // 判据只留"这条网络还在"，门户到底有没有交给浏览器里的探测回答。
    if (network == null) {
      log("[portal] browser skipped: network is null (silent=" + silent + ")");
      return "该链路已断开，请刷新后重试";
    }
    NetworkCapabilities nc = cm.getNetworkCapabilities(network);
    if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
      log("[portal] browser skipped: link capabilities gone/not wifi handle="
          + network.getNetworkHandle());
      return "该链路已断开，请刷新后重试";
    }
    // 系统已验证通过：这条路能上网，没有可登录的东西。不判这条窗口也会开，
    // 浏览器探针立刻回 204、两次确认后自己关掉，用户看到的就是"点登录闪一下、什么都没发生"。
    // VALIDATED 只由系统验证给出，为真就是真通过，不像能力位那样模棱两可。
    if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
      log("portal skipped: link already validated");
      return "这条链路已验证可用，无需登录";
    }
    // Use Android's configured HTTP probe when present. The browser follows the portal redirect
    // over this exact Network; never pass credentials or guess a portal from the SSID.
    String probe = runArgs("settings", "get", "global", "captive_portal_http_url").trim();
    try {
      java.net.URI url = new java.net.URI(probe);
      if (!"http".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
          || url.getRawUserInfo() != null || url.getRawFragment() != null || probe.length() > 2048) probe = "";
    } catch (java.net.URISyntaxException e) { probe = ""; }
    if (probe.isEmpty()) probe = "http://www.baidu.com/";
    // 起点不用 gstatic：那是对外可通地址，校园网关常直接回 204，与"有门户"的判定矛盾。
    // 国内大站被拦概率高，但放行同样会发生，所以浏览器侧不把"起点自己回 200"当登录页，
    // 另行证伪；这里只把候选地址递过去，判定权在那边。
    // silent=true：后台静默登录（有保存的门户账号时，不进浏览器窗口）；失败由调用方回退可视化窗口。
    java.util.List<String> am = new java.util.ArrayList<String>();
    java.util.Collections.addAll(am, "/system/bin/am", "start", "--user", "current",
        "-n", "dualwifi.portal/.PortalActivity", "-a", "dualwifi.portal.OPEN",
        "--el", "networkHandle", Long.toString(network.getNetworkHandle()), "--es", "probeUrl", probe);
    if (silent) { am.add("--ez"); am.add("silent"); am.add("true"); }
    String[] amArgs = am.toArray(new String[0]);
    String okText = silent ? "已尝试静默登录门户" : "已请求打开内置门户浏览器";
    log("[portal] browser launch silent=" + silent + " handle=" + network.getNetworkHandle());
    String result = runArgs(amArgs);
    if (launched(result)) {
      log("[portal] browser launched silent=" + silent + " handle=" + network.getNetworkHandle());
      return okText;
    }
    // 打不开最常见的原因不是没装，而是升级后旧包占着包名 / 开机时装包失败。
    // 补一次覆盖安装再重试，别让用户对着安装提示无从下手。
    log("portal activity launch failed: " + result.trim());
    if (installPortalApk() && launched(result = runArgs(amArgs))) {
      log("[portal] browser launched after apk reinstall silent=" + silent);
      return silent ? "已尝试静默登录门户" : "已更新门户浏览器并打开";
    }
    log("[portal] browser launch failed permanently silent=" + silent);
    return "未能打开门户浏览器，请重启模块后再试，或改用系统登录";
  }

  private static boolean launched(String result) {
    return result.startsWith("Starting: Intent") && !result.contains("Error")
        && !result.contains("Exception");
  }

  /** 用模块里自带的那份 APK 覆盖安装。10 分钟最多一次：装包会占住 PackageManager 几秒，
   *  失败还被反复调用只会让面板一直转圈。 */
  private static long lastPortalInstallAt = 0;
  private static boolean installPortalApk() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastPortalInstallAt < 600000L) return false;
    lastPortalInstallAt = now;
    File apk = new File("/data/adb/modules/dualwifi/files/portal.apk");
    if (!apk.isFile() || apk.length() < 1024) {
      log("portal apk missing at " + apk);
      return false;
    }
    String out = runCmd("pm install -r " + apk.getAbsolutePath());
    boolean ok = out.toLowerCase(java.util.Locale.ROOT).contains("success");
    log("portal apk install: " + (ok ? "success" : out.trim()));
    return ok;
  }

  private static String openPortal(Network network) {
    if (network == null || !needsPortal(network)) {
      // 系统登录页只认"系统自己也认为需要登录"，能力位一没就调不起来。
      // 这不该说成"已不需要登录"——绝大多数时候是系统还没验到，换成内置浏览器才对。
      log("[portal] system portal skipped: link does not flag captive portal");
      return "系统此时没有把这条链路标为待登录，请改用网页登录（内置浏览器）";
    }
    try {
      Method m = ConnectivityManager.class.getMethod("startCaptivePortalApp", Network.class);
      m.invoke(cm, network);
      log("[portal] system portal app started handle=" + network.getNetworkHandle());
      return "已请求打开系统登录页";
    } catch (ReflectiveOperationException | SecurityException e) {
      log("[portal] system portal open failed: " + e.getClass().getSimpleName());
      return "系统未能打开登录页，请在 Android Wi-Fi 设置中尝试";
    }
  }

  /** preferences.json 的读取缓存：巡检每 2 秒调一次，文件只有用户点选时才变。
   *  按 (存在, 长度, mtime) 判，没变就不再读盘、不再解析 JSON、不再分配 Preference。 */
  private static boolean prefSeen = false;
  private static long prefLen = -1L, prefMtime = -1L;

  private static boolean readPreferences() {
    try {
      File file = new File(STATE_DIR, "preferences.json");
      boolean exists = file.isFile();
      long len = exists ? file.length() : -1L;
      long mtime = exists ? file.lastModified() : -1L;
      if (exists == prefSeen && len == prefLen && mtime == prefMtime) return false;
      prefSeen = exists;
      prefLen = len;
      prefMtime = mtime;
      JSONObject json = exists
          ? new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
          : new JSONObject();
      Preference second = Preference.from(json.optJSONObject("secondary"));
      boolean changed = !second.same(secondPref);
      secondPref = second;
      // relay 配置用默认值兜底；解析失败（文件写坏）保持上一份可用配置，不静默改用户设置。
      relayPref = RelayPref.from(json);
      tunnelPref = TunnelPref.from(json);
      boolean fb = json.optBoolean("secondaryFallback", false);
      if (fb != secondaryFallbackPref) {
        secondaryFallbackPref = fb;
        log("secondary fallback " + (fb ? "on" : "off"));
      }
      String pp = json.optString("primaryPolicy", "system");
      if (!"yield".equals(pp) && !"takeover".equals(pp)) pp = "system";
      if (!pp.equals(primaryPolicy)) {
        primaryPolicy = pp;
        log("primary policy " + pp);
      }
      JSONObject lock = json.optJSONObject("primaryLock");
      if ("takeover".equals(primaryPolicy) && lock != null) {
        String ls = lock.optString("ssid", "");
        int lb = lock.optInt("band", 0);
        primaryLockSsid = ls;
        primaryLockBssid = lock.optString("bssid", "");
        primaryLockBand = lb == 1 || lb == 2 ? lb : 0;
      } else if (!"takeover".equals(primaryPolicy)) {
        primaryLockSsid = "";
        primaryLockBssid = "";
        primaryLockBand = 0;
      }
      return changed;
    } catch (Exception e) {
      // 读坏了不能把坏状态记进缓存：下一轮必须重读，否则用户改了目标也永远看不见。
      prefSeen = false;
      prefLen = -1L;
      prefMtime = -1L;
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
      // requestId 只是 WebUI 的确认号，不是配置内容（每点一次换一个 UUID）。
      // 把它算进"变了"会让每次点选都拆掉已建好的链路。掉线重连由 cycle 每轮自维持，
      // 不需要靠 requestId 触发。
      return ssid.equals(other.ssid) && band == other.band && bssid.equalsIgnoreCase(other.bssid);
    }
  }

  // ---- 副链转发：本地代理出口与按 uid 策略路由 ----

  private static final class RelayPref {
    static final int MAX_APPS = 32;
    static final RelayPref DEFAULT =
        new RelayPref(false, LocalProxy.DEFAULT_PORT, false, new ArrayList<String>());
    final boolean proxy;
    final int port;
    final boolean split;
    final List<String> apps;

    RelayPref(boolean proxy, int port, boolean split, List<String> apps) {
      this.proxy = proxy;
      this.port = port;
      this.split = split;
      this.apps = apps;
    }

    static RelayPref from(JSONObject prefs) {
      JSONObject r = prefs == null ? null : prefs.optJSONObject("relay");
      if (r == null) return DEFAULT;
      boolean proxy = r.optBoolean("proxy", false);
      int port = r.optInt("port", LocalProxy.DEFAULT_PORT);
      if (port < LocalProxy.MIN_PORT || port > LocalProxy.MAX_PORT) port = LocalProxy.DEFAULT_PORT;
      boolean split = r.optBoolean("split", false);
      List<String> apps = new ArrayList<>();
      JSONArray arr = r.optJSONArray("apps");
      if (arr != null) {
        for (int i = 0; i < arr.length() && apps.size() < MAX_APPS; i++) {
          String p = arr.optString(i, "");
          if (validRelayPackage(p) && !apps.contains(p)) apps.add(p);
        }
      }
      return new RelayPref(proxy, port, split, apps);
    }
  }

  private static boolean validRelayPackage(String p) {
    return p != null && p.length() <= 128 && p.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");
  }

  /** 清掉规则时并发失败的残留：只在副链就绪状态变化或配置变化时执行，不进入每 2 秒热路径。 */
  private static void syncRelay() {
    if (handler == null) return;
    RelayPref rp = relayPref;
    Network link = secondary.get();
    // 只认"链路在 + 系统已验证 + 没被门户拦住"这一个条件；不知道（false）就不启用。
    boolean ready = link != null && validated && !portalNeeded.get();
    String error = "";

    boolean wasProxyRunning = relayProxyRunning;
    boolean wantProxy = rp.proxy && ready;
    if (wantProxy && tunnelPref.enabled && tunnelPref.localPort == rp.port) {
      wantProxy = false;
      error = "本地端口与多路径隧道冲突（" + rp.port + "）";
    }
    if (wantProxy) {
      try {
        localProxy.ensure(link, rp.port);
        if (!wasProxyRunning) log("relay proxy listening on 127.0.0.1:" + rp.port);
        relayProxyRunning = true;
      } catch (Throwable t) {
        localProxy.stop();
        if (wasProxyRunning) log("relay proxy stop (rebind failed)");
        relayProxyRunning = false;
        error = "代理端口 " + rp.port + " 无法监听（被占用或无权限）";
      }
    } else {
      localProxy.stop();
      if (wasProxyRunning) log("relay proxy stopped");
      relayProxyRunning = false;
    }

    if (rp.split && ready) {
      List<Integer> uids = resolveRelayUids(rp.apps);
      if (uids.isEmpty()) {
        removeSplitRules();
        if (!rp.apps.isEmpty()) error = "所选应用未安装或不可用，分流未启用";
      } else {
        String iface = "";
        try {
          android.net.LinkProperties lp = cm.getLinkProperties(link);
          if (lp != null) iface = lp.getInterfaceName();
        } catch (Throwable ignore) { }
        String sig = iface + "|" + uids;
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        if (relaySplitActive && sig.equals(appliedRuleSig)) {
          // 同一张规则表且已生效：不重复执行任何命令。
        } else if (sig.equals(failedRuleSig) && nowElapsed - failedRuleAt < 30000L) {
          error = lastRuleError;   // 同条件失败后 30 秒内不重试，避免每轮空跑 ip 进程
        } else {
          String why = applySplitRules(iface, uids, sig);
          if (why.isEmpty()) {
            failedRuleSig = "";
            lastRuleError = "";
            log("split rules applied iface=" + iface + " uids=" + uids.size()
                + " v6=" + tableHasV6Default(iface));
          } else {
            failedRuleSig = sig;
            failedRuleAt = nowElapsed;
            lastRuleError = why;
            error = why;
          }
        }
      }
    } else {
      removeSplitRules();
    }

    relayError = error;
    // 只有对外可见的转发状态变化时才触发一次 publish（避免每 2 秒重写状态文件）。
    String view = rp.proxy + "|" + rp.port + "|" + rp.split + "|" + rp.apps + "|"
        + relayProxyRunning + "|" + relaySplitActive + "|" + relayAppliedUids + "|" + error;
    if (!view.equals(lastRelaySig)) {
      lastRelaySig = view;
      publish();
    }
    // 转发/链路状态变化都可能影响隧道（副链是否可作第二条路径、端口冲突）；
    // syncTunnel 稳态只比字段，不建连、不执行命令。
    syncTunnel();
  }

  // ---- 多路径隧道配置与启停（服务器地址/端口/令牌由用户填写，仓库不内置任何默认值）----

  private static final class TunnelPref {
    static final TunnelPref DEFAULT =
        new TunnelPref(false, "", 0, "", TunnelClient.DEFAULT_LOCAL_PORT, false,
            new ArrayList<String>());
    final boolean enabled;
    final String host;
    final int port;
    final String token;
    final int localPort;
    /** 是否由 root TUN 接管所选应用（不占系统 VPN 槽位）。 */
    final boolean capture;
    final List<String> captureApps;

    TunnelPref(boolean enabled, String host, int port, String token, int localPort,
        boolean capture, List<String> captureApps) {
      this.enabled = enabled;
      this.host = host;
      this.port = port;
      this.token = token;
      this.localPort = localPort;
      this.capture = capture;
      this.captureApps = captureApps;
    }

    static TunnelPref from(JSONObject prefs) {
      JSONObject t = prefs == null ? null : prefs.optJSONObject("tunnel");
      if (t == null) return DEFAULT;
      boolean enabled = t.optBoolean("enabled", false);
      String host = t.optString("host", "").trim();
      if (!validTunnelHost(host)) host = "";
      int port = t.optInt("port", 0);
      if (port < 1 || port > 65535) port = 0;
      String token = t.optString("token", "");
      if (!validTunnelToken(token)) token = "";
      int localPort = t.optInt("localPort", TunnelClient.DEFAULT_LOCAL_PORT);
      if (localPort < LocalProxy.MIN_PORT || localPort > LocalProxy.MAX_PORT) {
        localPort = TunnelClient.DEFAULT_LOCAL_PORT;
      }
      boolean capture = t.optBoolean("capture", false);
      List<String> captureApps = new ArrayList<>();
      JSONArray capArr = t.optJSONArray("captureApps");
      if (capArr != null) {
        for (int i = 0; i < capArr.length() && captureApps.size() < RelayPref.MAX_APPS; i++) {
          String pkg = capArr.optString(i, "");
          if (validRelayPackage(pkg) && !captureApps.contains(pkg)) captureApps.add(pkg);
        }
      }
      return new TunnelPref(enabled, host, port, token, localPort, capture, captureApps);
    }

    boolean configured() { return !host.isEmpty() && port > 0 && !token.isEmpty(); }
  }

  private static boolean validTunnelHost(String h) {
    return h != null && h.length() <= 253
        && h.matches("[A-Za-z0-9_:]([A-Za-z0-9._:-]{0,251}[A-Za-z0-9_:])?");
  }

  private static boolean validTunnelToken(String t) {
    return t != null && t.matches("[A-Za-z0-9._~+/=-]{1,128}");
  }

  /**
   * 主路径优先绑主网 Network（避免系统默认网络被热点/副链抢走），主网连不上目标时退回系统默认网络；
   * 第二条路径绑定扩展 WLAN，解析也走它的 DNS。
   */
  private static final TunnelClient.PathOpener TUNNEL_OPENER = new TunnelClient.PathOpener() {
    @Override public Socket open(int pathIndex, String host, int port) throws IOException {
      if (pathIndex == 0) {
        Network p = primaryWifiForTunnel();
        if (p != null) {
          Socket s = new Socket();
          try {
            s.setTcpNoDelay(true);
            connectBound(s, p, host, port);
            s.setKeepAlive(true);
            log("tunnel path0 via " + p + " iface=" + netIface(p));
            return s;
          } catch (IOException e) {
            try { s.close(); } catch (Throwable ignore) { }
            // 主网连不上目标（例如不同网段被门户拦住）时退回旧行为：系统默认网络。
            log("tunnel primary path failed, fall back to default: " + e.getClass().getSimpleName()
                + " net=" + p + " iface=" + netIface(p));
          }
        }
        return openDefault(host, port);
      }
      Socket s = new Socket();
      try {
        s.setTcpNoDelay(true);
        if (pathIndex == 1) {
          Network link = secondary.get();
          if (link == null || !validated || portalNeeded.get()) {
            throw new IOException("secondary link not ready");
          }
          connectBound(s, link, host, port);
        } else {
          s.connect(new InetSocketAddress(host, port), 6000);
        }
        s.setKeepAlive(true);
        return s;
      } catch (IOException e) {
        try { s.close(); } catch (Throwable ignore) { }
        throw e;
      }
    }
  };

  private static String netIface(Network n) {
    try {
      android.net.LinkProperties lp = cm.getLinkProperties(n);
      return lp == null ? "?" : String.valueOf(lp.getInterfaceName());
    } catch (Throwable t) {
      return "?";
    }
  }

  /** 实时取主网 Wi-Fi 的 Network（排除扩展链路 secondary）；避免读到切换后失效的旧主网句柄。 */
  private static Network primaryWifiForTunnel() {
    Network sec = secondary.get();
    Network best = null;
    try {
      for (Network n : cm.getAllNetworks()) {
        if (n.equals(sec)) continue;
        NetworkCapabilities nc = cm.getNetworkCapabilities(n);
        if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
        if (best == null) best = n;
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return n;
      }
    } catch (Throwable ignore) { }
    return best;
  }

  /** 用指定 Network 出站并解析：socket 绑定该网络，域名解析走同一网络 DNS；逐个地址尝试。 */
  private static void connectBound(Socket s, Network link, String host, int port) throws IOException {
    link.bindSocket(s);
    InetAddress[] addrs = link.getAllByName(host);
    IOException last = null;
    for (InetAddress addr : addrs) {
      try {
        s.connect(new InetSocketAddress(addr, port), 6000);
        last = null;
        break;
      } catch (IOException e) {
        last = e;
      }
    }
    if (last != null) throw last;
  }

  private static Socket openDefault(String host, int port) throws IOException {
    Socket s = new Socket();
    try {
      s.setTcpNoDelay(true);
      s.connect(new InetSocketAddress(host, port), 6000);
      s.setKeepAlive(true);
      return s;
    } catch (IOException e) {
      try { s.close(); } catch (Throwable ignore) { }
      throw e;
    }
  }

  /** 多路径隧道启停：只有用户配置完整且启用才起客户端；稳态只比较字段，不做事。 */
  private static void syncTunnel() {
    if (handler == null) return;
    TunnelPref tp = tunnelPref;
    Network link = secondary.get();
    boolean alt = link != null && validated && !portalNeeded.get();
    String error = "";
    boolean want = tp.enabled && tp.configured();
    if (tp.enabled && !tp.configured()) {
      error = "请先填写隧道服务器地址、端口和令牌并保存";
    }
    if (want && relayPref.proxy && relayPref.port == tp.localPort) {
      want = false;
      error = "本地端口与副链代理端口冲突（" + tp.localPort + "）";
    }
    if (want) {
      String sig = tp.host + "|" + tp.port + "|" + tp.token + "|" + tp.localPort;
      if (tunnelClient == null || !sig.equals(tunnelActiveSig)) {
        stopTunnelClient();
        try {
          TunnelClient c = new TunnelClient(tp.host, tp.port, tp.token, tp.localPort, TUNNEL_OPENER);
          c.start();
          tunnelClient = c;
          tunnelActiveSig = sig;
          log("tunnel start server=" + tp.host + ":" + tp.port + " local=" + tp.localPort);
        } catch (Throwable t) {
          tunnelActiveSig = "";
          error = "隧道配置无效："
              + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
      }
      TunnelClient c = tunnelClient;
      if (c != null) c.setAltAvailable(alt);
    } else {
      if (tunnelClient != null) log("tunnel stop");
      stopTunnelClient();
    }
    tunnelError = error;
    syncTunCapture();
    String view = buildTunnelView().toString();
    if (!view.equals(lastTunnelSig)) {
      lastTunnelSig = view;
      publish();
    }
  }

  private static void stopTunnelClient() {
    TunnelClient c = tunnelClient;
    tunnelClient = null;
    tunnelActiveSig = "";
    if (c != null) {
      try { c.stop(); } catch (Throwable ignore) { }
    }
  }

  /** 对外状态：绝不包含令牌原文，只给 hasToken。 */
  private static JSONObject buildTunnelView() {
    TunnelPref tp = tunnelPref;
    TunnelClient c = tunnelClient;
    TunnelClient.Snapshot snap = c == null ? null : c.snapshot();
    String err = tunnelError;
    if (err.isEmpty() && snap != null) err = snap.error;
    try {
      return new JSONObject()
          .put("enabled", tp.enabled)
          .put("host", tp.host)
          .put("port", tp.port)
          .put("localPort", tp.localPort)
          .put("hasToken", !tp.token.isEmpty())
          .put("state", snap == null ? "off" : snap.state)
          .put("paths", snap == null ? 0 : snap.paths)
          .put("localRunning", snap != null && snap.localRunning)
          .put("error", err == null ? "" : err)
          .put("capture", tp.capture)
          .put("captureApps", new JSONArray(tp.captureApps))
          .put("captureActive", TunCapture.active())
          .put("captureUidCount", TunCapture.uidCount())
          .put("captureError", tunnelCaptureError == null ? "" : tunnelCaptureError);
    } catch (Throwable t) {
      return new JSONObject();
    }
  }

  /** 隧道 → TUN 接管：只有隧道配置完整且已连通时才对所选普通应用（uid 10000–19999）生效。 */
  private static void syncTunCapture() {
    TunnelPref tp = tunnelPref;
    TunnelClient c = tunnelClient;
    TunnelClient.Snapshot snap = c == null ? null : c.snapshot();
    boolean tunnelUp = snap != null && "up".equals(snap.state) && snap.localRunning;
    if (!tp.capture) {
      TunCapture.sync(false, 0, new ArrayList<Integer>(), TUN_LOG);
      tunnelCaptureError = "";
      return;
    }
    String error = "";
    List<Integer> uids = new ArrayList<Integer>();
    if (!tp.enabled || !tp.configured()) {
      error = "先开启多路径隧道并填好服务器配置，再接管应用";
    } else if (tunnelUp) {
      if (tp.captureApps.isEmpty()) {
        error = "还没有选择要接管的应用";
      } else {
        for (int uid : resolveRelayUids(tp.captureApps)) {
          if (uid >= 10000 && uid < 20000 && !uids.contains(uid)) uids.add(uid);
        }
        if (uids.isEmpty()) error = "所选应用不可用（只支持普通应用）";
      }
    }
    if (!error.isEmpty()) {
      TunCapture.sync(false, 0, new ArrayList<Integer>(), TUN_LOG);
      tunnelCaptureError = error;
      return;
    }
    boolean want = tunnelUp && !uids.isEmpty();
    TunCapture.sync(want, tp.localPort, uids, TUN_LOG);
    tunnelCaptureError = TunCapture.error();
  }

  private static List<Integer> resolveRelayUids(List<String> apps) {
    List<Integer> out = new ArrayList<>();
    if (apps == null || apps.isEmpty() || ctx == null) return out;
    try {
      android.content.pm.PackageManager pm = ctx.getPackageManager();
      if (pm == null) return out;
      for (String pkg : apps) {
        try {
          int uid = pm.getPackageUid(pkg, 0);
          if (uid >= 0 && !out.contains(uid)) out.add(uid);
        } catch (Throwable ignore) {
          // 已卸载/不可见的包跳过；其余应用照常分流。
        }
      }
    } catch (Throwable ignore) { }
    return out;
  }

  /** 应用分流规则（成功返回空串；失败返回给用户看的原因，且保证不留半套规则）。 */
  private static String applySplitRules(String iface, List<Integer> uids, String sig) {
    removeSplitRules();
    if (iface == null || iface.isEmpty()) return "扩展链路接口未就绪，分流未启用";
    // 路由表由 netd 按接口名维护：没有默认路由就不能把流量往这边送（否则等于断网）。
    boolean hasDefault = false;
    CommandResult rt = runArgsResult("/system/bin/ip", "route", "show", "table", iface);
    if (rt.exitCode == 0) {
      for (String line : rt.output.split("\n")) {
        if (line.startsWith("default ")) { hasDefault = true; break; }
      }
    }
    if (!hasDefault) return "扩展链路还没有默认路由，分流未启用";
    int priority = pickFreeRulePriority();
    if (priority < 0) return "找不到可用的策略路由优先级，分流未启用";
    // IPv6 只在副链自身有默认路由时才同步；否则全局 IPv6 仍走原出口，不制造黑洞。
    boolean v6 = tableHasV6Default(iface);
    List<String> added = new ArrayList<>();
    boolean ok = true;
    for (int uid : uids) {
      if (!addSplitRule(false, priority, uid, iface)) { ok = false; break; }
      added.add("v4 " + priority + " " + uid);
    }
    if (ok && v6) {
      for (int uid : uids) {
        if (!addSplitRule(true, priority, uid, iface)) { ok = false; break; }
        added.add("v6 " + priority + " " + uid);
      }
    }
    if (!ok || !writeRuleLines(added)) {
      deleteRuleLines(added);
      return "分流规则写入失败，已撤销";
    }
    appliedRuleSig = sig;
    relaySplitActive = true;
    relayAppliedUids = uids.size();
    return "";
  }

  /** 按清单删掉我们加的全部策略路由，并把清单文件清掉（可重入、无清单时零开销）。 */
  private static void removeSplitRules() {
    try {
      if (RELAY_RULES_FILE.isFile()) {
        List<String> lines = Files.readAllLines(RELAY_RULES_FILE.toPath(), StandardCharsets.UTF_8);
        deleteRuleLines(lines);
        RELAY_RULES_FILE.delete();
      }
    } catch (Throwable ignore) { }
    appliedRuleSig = "";
    relaySplitActive = false;
    relayAppliedUids = 0;
    failedRuleSig = "";
  }

  private static void deleteRuleLines(List<String> lines) {
    if (lines == null) return;
    for (String line : lines) {
      String[] f = line == null ? new String[0] : line.trim().split("\\s+");
      if (f.length != 3) continue;
      boolean v6 = "v6".equals(f[0]);
      int p, u;
      try {
        p = Integer.parseInt(f[1]);
        u = Integer.parseInt(f[2]);
      } catch (NumberFormatException e) { continue; }
      deleteSplitRule(v6, p, u);
    }
  }

  private static boolean writeRuleLines(List<String> lines) {
    try {
      if (lines == null || lines.isEmpty()) {
        RELAY_RULES_FILE.delete();
        return true;
      }
      StringBuilder sb = new StringBuilder();
      for (String line : lines) sb.append(line).append('\n');
      File tmp = new File(STATE_DIR, "relay-rules.tmp");
      Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(tmp.toPath(), RELAY_RULES_FILE.toPath(), StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
      return true;
    } catch (Throwable t) {
      return false;
    }
  }

  private static boolean addSplitRule(boolean v6, int priority, int uid, String iface) {
    String p = String.valueOf(priority);
    String u = uid + "-" + uid;
    CommandResult r = v6
        ? runArgsResult("/system/bin/ip", "-6", "rule", "add", "priority", p,
            "uidrange", u, "fwmark", "0/0xffffffff", "lookup", iface)
        : runArgsResult("/system/bin/ip", "rule", "add", "priority", p,
            "uidrange", u, "fwmark", "0/0xffffffff", "lookup", iface);
    return r.exitCode == 0;
  }

  private static void deleteSplitRule(boolean v6, int priority, int uid) {
    String p = String.valueOf(priority);
    String u = uid + "-" + uid;
    // 删除不带 lookup：副链已断开时接口表名可能已不存在，只按优先级 + uidrange + fwmark 精确删。
    if (v6) {
      runArgsResult("/system/bin/ip", "-6", "rule", "del", "priority", p,
          "uidrange", u, "fwmark", "0/0xffffffff");
    } else {
      runArgsResult("/system/bin/ip", "rule", "del", "priority", p,
          "uidrange", u, "fwmark", "0/0xffffffff");
    }
  }

  private static int pickFreeRulePriority() {
    Set<Integer> used = new HashSet<>();
    CommandResult r = runArgsResult("/system/bin/ip", "rule", "show");
    if (r.exitCode != 0) return -1;
    for (String line : r.output.split("\n")) {
      int colon = line.indexOf(':');
      if (colon <= 0) continue;
      try {
        used.add(Integer.valueOf(Integer.parseInt(line.substring(0, colon).trim())));
      } catch (NumberFormatException ignore) { }
    }
    // 落在 netd 的 0 / 10000 / 11000+ 规则之前：只影响选中 uid 且 fwmark 为 0 的未绑定流量。
    for (int p = 9000; p >= 8000; p--) if (!used.contains(Integer.valueOf(p))) return p;
    return -1;
  }

  private static boolean tableHasV6Default(String iface) {
    CommandResult r = runArgsResult("/system/bin/ip", "-6", "route", "show", "table", iface);
    if (r.exitCode != 0) return false;
    for (String line : r.output.split("\n")) {
      if (line.startsWith("default ")) return true;
    }
    return false;
  }

  /** JSON includes no credentials and is replaced atomically for concurrent WebUI reads. */
  /** 每轮巡检写一次"我还活着"的时间戳，只回答一个问题：守护是不是还在干活——
   *  进程在不等于在干活，可能已经卡死。面板超过一定时间没更新就如实说服务没响应，
   *  而不是继续显示旧的"已连接"。只写小文件，不碰状态文件（它的 ts 只在状态变化时更新，
   *  链路稳定时本就不动，拿它当心跳会恒判死亡）。 */
  private static void heartbeat() {
    try {
      File dir = new File(STATE_DIR);
      if (!dir.exists()) dir.mkdirs();
      Files.write(new File(dir, "hb").toPath(),
          String.valueOf(System.currentTimeMillis() / 1000).getBytes(StandardCharsets.UTF_8));
      // 面板 shell 判心跳新鲜度时读 /proc/uptime 与这里比对（内建 read，不 fork date）；
      // 额外写一份开机经过秒数，旧读者继续读 hb（epoch 秒）。
      Files.write(new File(dir, "hb_up").toPath(),
          String.valueOf(android.os.SystemClock.elapsedRealtime() / 1000L)
              .getBytes(StandardCharsets.UTF_8));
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

  /** 记录副链这一轮的结论，交给 publish() 落盘。这里只记录、不序列化，
   *  serialize 只有 publish() 一处。分开是为了让"副链是否已验证"这类事实只有一处写入：
   *  若各调用点自己拼 JSON，同一事实会被写成不同样子，面板只能靠猜。
   *  现在所有事实都是静态字段，publish() 一次性读出，读方无需推断。 */
  private static void writeStatus(String state, String ssid, int band, String note) {
    lastState = state; lastSsid = ssid; lastBand = band; lastNote = note;
    publish();
  }

  /** 状态稳定时的最小落盘间隔：内容不变时只按这个周期补写一次主网确认时间，
   *  避免每轮巡检都重写几乎相同的文件。变化永远立刻写，不受它限制。 */
  private static final long PUBLISH_REFRESH_MS = 60_000L;
  /** 上次真正落盘的状态内容签名（不含 ts 字段）。 */
  private static String lastPublishedSig = "";
  /** 顶层 ts 的含义是"这份快照最后一次状态变化"：只在签名变化时前进。 */
  private static long lastStatusChangedAt = 0L;
  private static long lastPublishedAt = 0L;

  /** status.json 的唯一序列化点。契约（详见 `文档/状态契约.md`）：
   *    schema         结构版本，字段语义一变就 +1
   *    ts             快照最后一次状态变化的时间（不是心跳），内容不变就不前进
   *    phase          副链状态机阶段，只描述"在做什么"，不描述"连上没有"
   *    primaryLink    {present,ssid,band,bssid,validated,portal,ts}
   *    secondaryLink  {present,ssid,band,bssid,targetBssid,validated,portal}
   *  读方一律读这些显式字段，不许从 phase 反推；平铺的 state/ssid/band/primary 等键
   *  只为旧面板保留，不再承载新语义。
   */
  private static void publish() {
    try {
      File dir = new File(STATE_DIR);
      if (!dir.exists()) dir.mkdirs();
      long now = System.currentTimeMillis();
      // 主网身份一旦读到就长期有效（几小时不变是常态），primarySeenAt 记"最后一次确认"。
      // 副链的新鲜度就是本次快照：present=false 表示这一轮确实没有第二条链路。
      // 两个 ts 先占 0 用来算内容签名，写盘前再填真实时间：时间戳每轮都变，
      // 把它算进签名的话"内容没变"永远测不出来。
      JSONObject primaryLink = new JSONObject()
          .put("present", !primarySsid.isEmpty() && primaryBand != 0)
          .put("ssid", primarySsid).put("band", primaryBand).put("bssid", primaryBssid)
          .put("validated", primaryValidated).put("portal", primaryPortal)
          .put("ts", 0);
      JSONObject secondaryLink = new JSONObject()
          .put("present", secondary.get() != null)
          .put("ssid", lastSsid).put("band", lastBand).put("bssid", secondaryBssid)
          .put("targetBssid", targetBssid)
          .put("validated", validated).put("portal", portalNeeded.get());
      JSONObject relayView = new JSONObject()
          .put("proxyEnabled", relayPref.proxy).put("port", relayPref.port)
          .put("proxyRunning", relayProxyRunning && localProxy.isRunning())
          .put("splitEnabled", relayPref.split).put("apps", new JSONArray(relayPref.apps))
          .put("splitActive", relaySplitActive).put("splitUidCount", relayAppliedUids)
          .put("error", relayError);
      JSONObject tunnelView = buildTunnelView();
      JSONObject fallbackView = new JSONObject()
          .put("enabled", secondaryFallbackPref)
          .put("active", fallbackActive);
      JSONObject primaryControlView = new JSONObject()
          .put("policy", primaryPolicy)
          .put("lockSsid", primaryLockSsid)
          .put("lockBssid", primaryLockBssid)
          .put("lockBand", primaryLockBand);
      JSONObject json = new JSONObject()
          .put("schema", SCHEMA)
          .put("writer", android.os.Process.myPid())
          .put("ts", 0)
          .put("phase", lastState).put("note", lastNote)
          .put("stage", stage).put("stageSince", stageSince).put("stageWhy", stageWhy)
          .put("primaryLink", primaryLink)
          .put("secondaryLink", secondaryLink)
          .put("failStreak", failStreak)
          .put("portalResult", portalResult).put("portalTs", portalTs)
          .put("portalOwner", portalOwner)
          .put("relay", relayView)
          .put("tunnel", tunnelView)
          .put("fallback", fallbackView)
          .put("primaryControl", primaryControlView)
          // ---- v1.12 兼容键：只给旧面板/旧 CLI 读，不再承载新语义 ----
          .put("state", lastState).put("ssid", lastSsid).put("band", lastBand)
          .put("primary", primarySsid).put("primaryBand", primaryBand)
          .put("primaryBssid", primaryBssid)
          .put("primaryValidated", primaryValidated).put("primaryPortal", primaryPortal)
          .put("secondaryBssid", secondaryBssid).put("targetBssid", targetBssid);
      String sig = json.toString();
      boolean changed = !sig.equals(lastPublishedSig);
      if (!changed && now - lastPublishedAt < PUBLISH_REFRESH_MS) return;
      long changedAt = changed ? now : lastStatusChangedAt;
      primaryLink.put("ts", primarySeenAt);
      json.put("ts", changedAt);
      File temp = new File(dir, "status.json.tmp");
      Files.write(temp.toPath(), json.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(temp.toPath(), new File(dir, "status.json").toPath(), StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
      // 写成功后才记账：落盘失败时下一轮还会重试，不会白等一个刷新周期。
      lastPublishedSig = sig;
      lastStatusChangedAt = changedAt;
      lastPublishedAt = now;
    } catch (Exception e) { log("publish failed: " + e.getClass().getSimpleName()); }
  }

  /** 把门户应用加入 ZUI 自启白名单（仅 ZUI 存在 zuisecurity 服务时生效）。
   *  ZuiAmAutoRunManager 会拦 am start-foreground-service 拉起的双频并联门户；
   *  白名单包含该包后放行。开机后门户 APK 由 ensure_portal_app 装好（目录出现）才写，
   *  避免给不存在的包留条目；失败 30 秒后重试，成功/非 ZUI 后本进程不再调用。 */
  private static void ensureZuiAutorunWhitelist() {
    if (zuiAutorunDone || !NOTIFY) return;
    if (!new java.io.File("/data/data/dualwifi.portal").isDirectory()) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastZuiAutorunAt < 30000L) return;
    lastZuiAutorunAt = now;
    String r = ZuiAutorun.ensure();
    if (r.startsWith("err:")) {
      logTransition("zui.autorun", r, "[zui] autorun whitelist failed: " + r + " (retry in 30s)");
      return;
    }
    zuiAutorunDone = true;
    if (!"non-zui".equals(r)) {
      logTransition("zui.autorun", r, "[zui] autorun whitelist → " + r);
    }
  }

  /** 门户应用主进程还在不在：/proc/<pid>/cmdline 里以包名开头。
   *  不看通知本身——通知在进程死后仍可能挂着旧内容，看进程才是真实状态。 */
  private static boolean portalProcessAlive() {
    String[] names = new File("/proc").list();
    if (names == null) return false;
    for (String n : names) {
      if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
      java.io.FileInputStream in = null;
      try {
        in = new java.io.FileInputStream("/proc/" + n + "/cmdline");
        byte[] buf = new byte[128];
        int len = in.read(buf);
        if (len <= 0) continue;
        String cmd = new String(buf, 0, len, "UTF-8");
        if (cmd.startsWith("dualwifi.portal")) return true;
      } catch (Throwable ignore) {
      } finally {
        if (in != null) try { in.close(); } catch (Throwable ignore) { }
      }
    }
    return false;
  }

  /** 降级通知（com.android.shell 发的可划掉通知）此刻还在不在。snooze 过的不会出现在列表里。 */
  private static boolean shellNotificationPresent() {
    try {
      String out = runArgs("su", "2000", "-c", "cmd notification list");
      for (String raw : out.split("\n")) {
        String[] f = raw.trim().split("\\|");
        if (f.length >= 5 && "com.android.shell".equals(f[1]) && NOTIFY_TAG.equals(f[3])) return true;
      }
    } catch (Throwable ignore) { }
    return false;
  }

  /** 收起不驻留进程的降级通知（cmd notification 没有 cancel，snooze 推到很远的将来）。
   *  前台服务通知恢复后旧壳包同 tag 的那条还挂着会变两条，必然要收。 */
  private static void snoozeShellFallback() {
    try {
      String out = runArgs("su", "2000", "-c", "cmd notification list");
      for (String raw : out.split("\n")) {
        String[] f = raw.trim().split("\\|");
        if (f.length >= 5 && "com.android.shell".equals(f[1]) && NOTIFY_TAG.equals(f[3])) {
          runArgsResult("su", "2000", "-c",
              "cmd notification snooze --for 315360000000 " + shellQuote(raw.trim()));
          log("snoozed shell fallback notification");
        }
      }
    } catch (Throwable ignore) { }
  }

  /** 常驻通知看护：每 60 秒确认门户进程还在（每 2 秒巡检调用，内部节流）。
   *  被系统清理 / 覆盖安装杀掉后重新尝试拉起前台服务（ZUI 依赖自启白名单放行，
   *  普通 ROM 直接成功）；拉不起至少保证降级通知没丢——用户清过通知栏也能补回当前状态。 */
  private static void watchStatusNotification() {
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastNotifyWatchAt < 60000L) return;
    lastNotifyWatchAt = now;
    if (!NOTIFY) return;
    if (portalProcessAlive()) {
      logTransition("notify.watch", "portal", "");
      return;
    }
    if (!notifyWatching.compareAndSet(false, true)) return;
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        try {
          String title = lastNotifyTitle;
          String text = lastNotifyText;
          CommandResult viaApp = runArgsResult("/system/bin/am", "start-foreground-service",
              "--user", "0", "-n", "dualwifi.portal/.StatusService",
              "--es", "title", title, "--es", "text", text);
          if (viaApp.exitCode == 0 && !viaApp.output.contains("Error")
              && !viaApp.output.contains("Exception")) {
            if (fallbackPosted) { fallbackPosted = false; snoozeShellFallback(); }
            logTransition("notify.watch", "restarted",
                "[notify] portal process gone → StatusService restarted");
            return;
          }
          if (!shellNotificationPresent()) {
            CommandResult fb = runArgsResult("su", "2000", "-c",
                "cmd notification post -t " + shellQuote(title) + " " + NOTIFY_TAG + " " + shellQuote(text));
            if (fb.exitCode == 0) fallbackPosted = true;
            logTransition("notify.watch", "shell",
                "[notify] portal restart blocked; fallback notification re-posted");
          } else {
            logTransition("notify.watch", "blocked",
                "[notify] portal restart blocked; fallback notification still present");
          }
        } catch (Throwable t) {
          log("notify watch err " + t.getClass().getSimpleName());
        } finally {
          notifyWatching.set(false);
        }
      }
    }, "dualwifi-notify-watch");
    worker.setDaemon(true);
    worker.start();
  }

  /** 通知栏永远只有一条模块通知，所有状态共用一个 tag。
   *  cmd notification post 的通知 id 固定，唯一键是 (pkg, id, tag)——tag 不同就是不同通知、
   *  互不覆盖。且本机 cmd notification 没有 cancel 子命令，发出去撤不回来，
   *  所以只能共用 tag：后一条就地覆盖前一条，通知栏里永远只有"现在是什么状态"。
   *  代价是同一时刻只能表达一件事——这本来就是通知栏该有的样子。 */
  private static final String NOTIFY_TAG = "dualwifi";

  /** 需要人工介入时才发通知；由调用方保证只在状态切换时调用，否则会重复提醒。
   *  label 只用于日志区分来源，真正写进通知栏的 tag 一律是 NOTIFY_TAG。 */
  private static void notifyOnce(final String label, final String title, final String text) {
    if (!NOTIFY) return;
    lastNotifyTitle = title;
    lastNotifyText = text;
    // 通知必须异步：它要走 su 降权（root 直发会被系统丢弃），而 su 可能不返回，
    // 同步发会把主循环一起卡死。但异步不能乱序或丢最新：只保留最新一条待发，
    // 正在发的照发、发完接着发最新的，中间旧状态被覆盖——不积压、不丢最终状态。
    notifyPending.set(new String[] {label, title, text});
    if (!notifying.compareAndSet(false, true)) return;
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        while (true) {
          String[] job = notifyPending.getAndSet(null);
          if (job != null) {
            try {
              // 常驻通知由模块自己的 portal APK 前台服务持有（ongoing + FGS：滑不掉、清除全部也留，
              // 像常驻应用那样；进程被回收 START_STICKY 自动拉起）。这里负责启动/就地更新；
              // 进程被杀后由 watchStatusNotification 定时看护补拉（ZUI 需 ZuiAutorun 白名单放行，
              // 直接广播会被自启管理拦，所以统一用 start-foreground-service）。
              CommandResult viaApp = runArgsResult("/system/bin/am", "start-foreground-service",
                  "--user", "0", "-n", "dualwifi.portal/.StatusService",
                  "--es", "title", job[1], "--es", "text", job[2]);
              if (viaApp.exitCode == 0 && !viaApp.output.contains("Error")
                  && !viaApp.output.contains("Exception")) {
                if (fallbackPosted) { fallbackPosted = false; snoozeShellFallback(); }
                log("notify " + job[0] + " via app");
                continue;
              }
              log("notify app path failed: " + viaApp.output.trim());
              // 模块浏览器没装/被停用/启动被系统拦：退回 cmd notification post（可被划掉，降级路径）。
              CommandResult viaShell = runArgsResult("su", "2000", "-c",
                  "cmd notification post -t " + shellQuote(job[1]) + " "
                      + NOTIFY_TAG + " " + shellQuote(job[2]));
              if (viaShell.exitCode == 0) {
                fallbackPosted = true;
                log("notify " + job[0] + " via shell fallback");
                continue;
              }
              CommandResult viaRoot = runArgsResult("cmd", "notification", "post", "-t", job[1], NOTIFY_TAG, job[2]);
              if (viaRoot.exitCode == 0) fallbackPosted = true;
              log("notify " + job[0] + " fallback exit=" + viaRoot.exitCode);
            } catch (Throwable t) { log("notify " + job[0] + " err " + t.getClass().getSimpleName()); }
            continue;
          }
          notifying.set(false);
          if (notifyPending.get() == null) return;   // 真的没活了
          if (!notifying.compareAndSet(false, true)) return; // 别人抢到线程，交给它
        }
      }
    });
    worker.setDaemon(true);
    worker.start();
  }
  private static final java.util.concurrent.atomic.AtomicBoolean notifying =
      new java.util.concurrent.atomic.AtomicBoolean(false);
  /** 只保留最后一条待发通知；旧状态没有价值，通知栏只需要"现在"。 */
  private static final java.util.concurrent.atomic.AtomicReference<String[]> notifyPending =
      new java.util.concurrent.atomic.AtomicReference<>();

  /** 清掉旧版本留下的多条通知。本机 cmd notification 没有 cancel，程序化撤销只能
   *  snooze（推到很远的将来）。只处理壳包名下的旧 dualwifi* tag，跳过当前统一 tag
   *  ——不能把自己刚发的状态通知也藏了。解析失败直接放弃：清理绝不能影响建链。 */
  private static void retireLegacyNotifications() {
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        try {
          String out = runArgs("su", "2000", "-c", "cmd notification list");
          for (String raw : out.split("\n")) {
            String key = raw.trim();
            String[] f = key.split("\\|");
            // 列格式：序号|包名|通知id|tag|用户
            if (f.length < 5 || !"com.android.shell".equals(f[1])) continue;
            String tag = f[3];
            // 旧实现走的 shell 通知（含 tag=dualwifi）一律收起；现在的常驻通知由模块浏览器
            // 自己持有，包名不再是 com.android.shell（上面只筛 shell 的就是旧的）。
            if (!tag.startsWith("dualwifi")) continue;
            runArgsResult("su", "2000", "-c",
                "cmd notification snooze --for 315360000000 " + shellQuote(key));
            log("retired legacy notification " + tag);
          }
        } catch (Throwable t) { log("retire notify skipped: " + t.getClass().getSimpleName()); }
      }
    });
    worker.setDaemon(true);
    worker.start();
  }

  private static String shellQuote(String s) {
    return "'" + s.replace("'", "'\\''") + "'";
  }

  // ---- 通用工具 ----

  private static String runCmd(String cmd) { return runArgs("/system/bin/sh", "-c", cmd); }

  // ---- 面板命令通道 ----
  /** 面板操作经 FIFO 交给本进程执行：每次起 JVM 约 1 秒，常驻通道把它缩成一次往返。
   *  空闲时只有一个线程阻塞在读上，不轮询、不唤醒；协议见 webui.sh 的 via_channel。 */
  private static final String CHANNEL_FIFO = "request.fifo";
  private static final String CHANNEL_TOKEN = "[A-Za-z0-9._-]{1,64}";

  private static void startCommandChannel() {
    final File dir = new File(STATE_DIR);
    final File reqDir = new File(dir, "req");
    final File respDir = new File(dir, "resp");
    try {
      reqDir.mkdirs();
      respDir.mkdirs();
      File fifo = new File(dir, CHANNEL_FIFO);
      boolean ready = fifo.exists()
          && Files.readAttributes(fifo.toPath(), BasicFileAttributes.class).isOther();
      if (!ready) {
        fifo.delete();
        CommandResult made = runArgsResult("mkfifo", fifo.getAbsolutePath());
        if (made.exitCode != 0) {
          log("channel mkfifo failed exit=" + made.exitCode);
          return;
        }
      }
      clearChannelDir(reqDir);
      clearChannelDir(respDir);
      final RandomAccessFile reader = new RandomAccessFile(fifo, "rw");
      Thread worker = new Thread(new Runnable() {
        @Override public void run() {
          // O_RDWR 打开：读端永不 EOF，也不用写端关闭后重开。
          try (RandomAccessFile in = reader) {
            ByteArrayOutputStream line = new ByteArrayOutputStream(64);
            int b;
            while ((b = in.read()) != -1) {
              if (b != '\n') { if (line.size() < 256) line.write(b); continue; }
              String tok = new String(line.toByteArray(), StandardCharsets.UTF_8).trim();
              line.reset();
              if (tok.isEmpty()) continue;
              try { handleChannelRequest(reqDir, respDir, tok); }
              catch (Throwable t) { log("channel handle failed: " + t.getClass().getSimpleName()); }
            }
          } catch (Throwable t) { log("channel loop ended: " + t.getClass().getSimpleName()); }
        }
      }, "dualwifi-channel");
      worker.setDaemon(true);
      worker.start();
    } catch (Throwable t) { log("channel unavailable: " + t.getClass().getSimpleName()); }
  }

  /** 请求文件 = NUL 分隔的 argv + 空字段终止 + 原样 stdin；响应写同名响应 FIFO。 */
  private static void handleChannelRequest(File reqDir, File respDir, String tok) throws Exception {
    if (!tok.matches(CHANNEL_TOKEN)) return;
    File req = new File(reqDir, tok);
    File resp = new File(respDir, tok);
    String reply;
    try {
      byte[] data = req.isFile() ? Files.readAllBytes(req.toPath()) : new byte[0];
      req.delete();
      java.util.List<String> argv = new java.util.ArrayList<>();
      int start = 0, stdinFrom = data.length;
      for (int i = 0; i < data.length; i++) {
        if (data[i] != 0) continue;
        String field = new String(data, start, i - start, StandardCharsets.UTF_8);
        start = i + 1;
        if (field.isEmpty()) { stdinFrom = start; break; }
        argv.add(field);
      }
      if (argv.isEmpty()) throw new IllegalArgumentException("empty request");
      byte[] stdin = Arrays.copyOfRange(data, stdinFrom, data.length);
      reply = WebUiCli.run(argv.toArray(new String[0]), stdin);
      // 面板改完转发设置立刻在主循环同步一次，不用等下一次 2 秒巡检。
      if (argv.get(0).startsWith("relay-") || argv.get(0).startsWith("tunnel-")) {
        final Handler h = handler;
        if (h != null) h.post(new Runnable() {
          @Override public void run() { readPreferences(); syncRelay(); syncTunnel(); }
        });
      } else if ("connect".equals(argv.get(0)) || "apply".equals(argv.get(0))) {
        // 用户点选网络：WebUiCli 已写好 preferences.json，立刻触发周期，不等 2 秒巡检。
        // 目标变了必须先 readPreferences 再 cycle(true) 释放旧链路（cycle() 内再读已是旧值，changed=false）。
        final Handler h = handler;
        if (h != null) h.post(new Runnable() {
          @Override public void run() {
            if (readPreferences()) cycle(true);
            else scheduleCycle(80);
          }
        });
      } else if (argv.get(0).startsWith("secondary-fallback")
          || argv.get(0).startsWith("primary-policy")) {
        final Handler h = handler;
        if (h != null) h.post(new Runnable() {
          @Override public void run() { readPreferences(); scheduleCycle(150); }
        });
      }
    } catch (Throwable t) {
      reply = "{\"ok\":false,\"error\":\"internal:" + t.getClass().getSimpleName() + "\"}";
    }
    // 客户端可能已超时退出并删了 FIFO：不存在就别创建普通文件，响应丢了无妨。
    if (!resp.exists()) return;
    try (RandomAccessFile out = new RandomAccessFile(resp, "rw")) {
      out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
    } catch (Throwable t) { log("channel reply failed: " + t.getClass().getSimpleName()); }
  }

  private static void clearChannelDir(File dir) {
    File[] files = dir.listFiles();
    if (files == null) return;
    for (File f : files) f.delete();
  }

  private static final class CommandResult {
    final String output;
    final int exitCode;
    CommandResult(String output, int exitCode) { this.output = output; this.exitCode = exitCode; }
  }

  private static String runArgs(String... argv) { return runArgsResult(argv).output; }

  /** 单条外部命令的上限。超了就杀掉、当作失败返回，绝不允许无限等。 */
  private static final long CMD_TIMEOUT_MS = 8000L;

  /** 跑一条外部命令，必须带超时。硬边界：读流和等待都不能无上限——子进程不输出又不退出
   *  会让调用线程永久卡死，而守护只有一条主循环，一卡全停（日志不写、掉线不重连，
   *  接口靠系统自己活着，外观一切正常）。所以读流放独立线程，主线程只等有限时间，
   *  超时就强制杀掉。 */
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

  /** 状态跳变去重表：自愈/门户巡检每 2 秒一轮，分支日志若每轮都打会淹没真正的事件；
   *  同一个 key 只在状态值变化时记一行（恢复也记），稳态零输出。 */
  private static final java.util.Map<String, String> logTransitions =
      new java.util.concurrent.ConcurrentHashMap<String, String>();

  /** 记录一次状态变化：state 与上次相同则不输出；message 传空串表示只更新状态、不写日志。 */
  private static void logTransition(String key, String state, String message) {
    String value = state == null ? "" : state;
    String prev = logTransitions.put(key, value);
    if (prev == null ? !value.isEmpty() : !prev.equals(value)) {
      if (message != null && !message.isEmpty()) log(message);
    }
  }

  private static void log(String s) {
    // 带月日的时间戳：跨天排查时只有 HH:mm:ss 分不清是哪一天；格式与门户文件日志对齐。
    String ts = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
        .format(new java.util.Date());
    System.out.println("[" + TAG + "][" + ts + "] " + s);
    // stdout 重定向到文件时是块缓冲：不 flush 日志会迟迟不落盘，排查时误判成"守护卡住了"。
    // 日志必须行行可见。
    System.out.flush();
  }

  static final class Saved { Set<String> ssids = new HashSet<String>(); Set<String> noPortal = new HashSet<String>(); }
  /** ageMs = 这条扫描结果离现在多久（-1 = 系统没给，别当成"新鲜"）。freq = 频点（MHz）。 */
  static final class Scan { String ssid; String bssid; int band; int freq; int rssi; long ageMs = -1; }
  static final class Candidate { String ssid; String bssid; int band; int freq; int rssi; long ageMs = -1; boolean noPortal; boolean pinned; }
}
