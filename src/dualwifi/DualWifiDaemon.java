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
import android.os.IBinder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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

  /**
   * status.json 的结构版本。改任何字段语义都必须 +1，并在 `文档/状态契约.md` 里同步。
   *
   * 为什么要有版本号：2026-12-06 之前，面板靠 `state == 'UP'` 推"已联网"、
   * 靠 `state == 'PORTAL'` 推"需要登录"。守护其实一直知道自己是不是已联网
   * （`validated` 字段）、需不需要登录（`portalNeeded`），但没写出来，
   * 于是面板只能从阶段名反推。同一条事实在两个地方各算一次，只要有一处改动
   * 不同步，面板就开始说谎——当天的"面板说两条实际一条"就是这么来的。
   *
   * 现在契约是：**守护把已经知道的事实原样写下来，读方不许推断**。
   */
  private static final int SCHEMA = 3;

  // ---- 门户登录由谁处理（/data/adb/dualwifi/portal-owner，由面板写）----
  // system = 系统那个登录窗（默认）；module = 模块自带浏览器。
  // 模块浏览器会从保险箱里把账号密码直接填进表单，系统那个在 ZUXOS 上每次都要手打。
  // 系统发门户 intent 是隐式的 android.net.conn.CAPTIVE_PORTAL，由包管理器按默认
  // 打开方式选处理者：选 module 时启用我们的入口别名并写首选 Activity（PortalRouting），
  // 系统门户包全程保持启用、随时可切回；不再 pm disable-user 整个系统包。
  private static final File PORTAL_OWNER_FILE = new File(STATE_DIR, "portal-owner");
  private static final String CAPTIVE_PKG = "com.android.captiveportallogin";
  private static volatile String portalOwner = "system";
  /** 已经为哪一条链路自动开过登录页（role:handle）。用户关掉窗口后不再纠缠，
   *  直到这条链路断开重连。 */
  private static volatile String autoPortalDoneFor = "";
  private static volatile long lastAutoPortalAt = 0;

  // 内置规则（不对外开放，避免两份真源）：
  // 频段: 1=2.4G, 2=5G；RSSI 门槛从 config 由 shell 传入系统属性，读不到用默认。
  private static final int BAND_2G = 1;
  private static final int BAND_5G = 2;
  // 唯一真源 = config.sh；守护直接读它，不经系统属性中转（避免两份真源）。
  private static final int MIN_RSSI = readIntConf("DUALWIFI_MIN_RSSI", -70);
  // 点选过的接入点只加这么多 dB 权重，不做绝对第一：实测点选的那条会衰减、甚至时有时无，
  // 绝对优先会拿 -73 的发单白等 25 秒超时，而同一 SSID、同一频段、-59 的那条要等冷却结束才轮上。
  private static final int PINNED_BONUS_DB = 8;
  // 候选的「新鲜度上限」：超过这么久的扫描结果不许拿来发单。
  // 判据来自现场：系统受理申请后只用它自己那轮扫描的结果选候选，缓存里留着的旧条目
  // 一概不算。2026-12-06 16:24 发单 43:e3(-63)，模块是从缓存里读到的它，
  // 系统随后两轮扫描（16:25:18 / 16:25:38）都没带回这台 → "No secondary cmm candidate"
  // → 白等满 45 秒；而 16:26 同一台机器的 3b:e3(-79) 31 秒就建成了，区别只是
  // 系统那次扫描扫到了它。所以"这条多久之前扫到的"是必须看的，不是形容词。
  // 取 60 秒 = 系统扫描周期(20s) × 3：三轮都没再出现，基本等于已经扫不到。
  // age 读不到（老机型恒为 >1000.0）记 -1，不当陈旧——否则从"选错"变成"完全不选"。
  private static final long SCAN_TTL_PICK_MS = 60000L;
  private static final long SCAN_MS = readIntConf("DUALWIFI_SCAN_INTERVAL", 20) * 1000L;
  private static final boolean NOTIFY = "1".equals(readConf("DUALWIFI_NOTIFY", "1"));
  // 一轮试探的等待上限：系统在请求到达的瞬间就会发起一轮全频段单次扫描
  // （MultiInternetManager.setMultiInternetConnectionWorksource → forceConnectivityScan，
  // dumpsys 实测 02:16:03.36 发单 → 02:16:05.67 出结果，扫到后 ~2 秒关联完成）。
  // 5.5 秒覆盖"一轮扫描 + 关联"，没成说明这一轮没把目标扫进候选。
  // 旧值 45 秒里系统只会多跑两轮周期扫描（间隔 20/40 秒），白白把一次失败拖成 45 秒。
  // 2026-12-17 实测压到 5 秒（测试硬上限）：系统扫描结果在 2.3~2.5 秒回来（dumpsys 实测
  // 20.363 发单 → 20.455/22.702 两批结果）,命中后 ~1 秒 onAvailable（13:18:34 命中 →
  // 13:18:35 建成）；窗口内定向扫描第 1 轮 +2.1s、refill 每轮 +0.65s，4 轮最后一轮
  // 在 ~4.05s 回来、命中就赶在 5 秒内建成。
  // 2026-12-17 13:47 实测：5 秒太紧——候选在 request 后 ~3.4 秒才被选中（39.8 CMD_START_CONNECT），
  // 关联 + DHCP 到 42.2 才 IP 配置成功，5 秒上限正好在 L3 provisioning 时把连接撤掉。
  // 放宽到 6.5 秒（正常路径仍 3~4 秒建成，只有慢 AP 才用得到尾巴）。
  private static final long REQUEST_TIMEOUT_MS = 6500L;
  /** 超时那一刻副链接口已出现（系统已选定候选、正在关联/DHCP）→ 再宽限这么久，
   *  不半路撤单。2026-12-17 13:47 实测：5 秒超时正好在 L3 provisioning 中把连接撤掉，
   *  系统 42.2s 自己完成了 IP 配置。每次请求只宽限一次。 */
  private static final long L3_GRACE_MS = 3000L;
  /** 一轮连续快速试探几次。每次超时立刻撤单重发——重发会再次触发系统强制扫描
   *  （release 会把该 band 的请求记录删掉，再请求就是一次新的 startConnectivityScan）。
   *  单轮命中率实测约四成，4 轮把正常情况下的成功率抬到 80% 以上。 */
  private static final int QUICK_TRIES = 4;
  /** 撤单到重发的间隔：给 ConnectivityService → NetworkFactory 的 release 消息留出执行时间，
   *  否则重发时旧记录还在，setMultiInternetConnectionWorksource 里 "band already requested"
   *  直接 return，不会触发新一轮扫描。 */
  private static final long QUICK_RETRY_DELAY_MS = 600L;
  /** 自己主动 start-scan 之后等结果回来的时间：2026-12-17 实测（连续 5 次 start-scan）
   *  2.4G 条目的 Age 在 2.4 秒内回到 0.2~0.4 秒，2.6 秒足够读到这一轮的新结果。 */
  private static final long SCAN_REFRESH_WAIT_MS = 2600L;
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
  /** 模式已经摆正后再等一小会儿发单：给 STA 状态一点 settle 就够了。
   *  旧值 1.5 秒是给"刚改完模式"留的，现在模式重写由 rewriteMode 自己等 5 秒，
   *  这里再扣 1.5 秒只是把建链时间推过 5 秒目标。 */
  private static final long STA_READY_MS = 300L;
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
  /** 副链连上后多久还没通过验证，就当成"网关可能在拦"，主动打开登录页。
   *
   *  这条判据用的是"连上多久还没验证"这个事实，不是能力位：本机的
   *  NET_CAPABILITY_CAPTIVE_PORTAL 来得晚、留得短，等它就是干等。
   *
   *  2026-12-07 用 dumpsys connectivity 修正了原来的结论（之前写的是
   *  "多链路工厂从来不给副链打 CAPTIVE_PORTAL"）：两条链路都有
   *  firstCaptivePortalDetected，而 firstValidated 比它晚 **605 / 606 秒**。
   *  也就是说系统判了 captive 之后，要等退避周期（实测 600 秒）才重验一次。
   *  这段时间网关可能早就放行了，面板却只能照实说"需要登录"，
   *  用户于是反复点登录、窗口每次闪一下。配套处理见 askSystemToRecheck()。 */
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
  /** 上次请系统重测的时刻 + 是否已有一轮在跑。两个都要，前者节流、后者防并发。 */
  private static volatile long lastRecheckAt = 0;
  private static final AtomicBoolean rechecking = new AtomicBoolean(false);

  /** 副链现在卡在哪一段——给人和面板看的，不参与任何分支判断。
   *
   *  `lastState` 是状态机的状态名（UP / NO_CANDIDATE / BACKOFF …），它服务代码逻辑，
   *  同一个 lastState 可能对应完全不同的处境；而用户问的是「到底哪一段出了问题」，
   *  那是四个问题：① 有没有选出目标接入点 ② 系统受理并扫到候选了吗
   *  ③ 链路通了、验证过了吗 ④ 门户网页弹出来了吗。
   *  所以单独一路记录，四个值一一对应，`stageWhy` 里写当时的证据。
   *
   *  这不是又一份状态：它不从别的字段反推，由产生事实的那一步直接写入。 */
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
  // 扫描缓存"救一次"的最小间隔。救 = 请求一次重扫，不是杀进程：
  // 早先这里是 kill wificond，实测会连 Wi-Fi 一起关掉（见 healScanIfStale）。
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
   *  BSSID，否则整批候选被清空（"Current connected BSSID ... is not in the scan results"，
   *  2026-12-17 13:42 实测）。纯 2.4G 定向扫描永远不含 5G 主网 61:53，整批结果会被整体
   *  丢掉，只有恰好和系统强制扫描同批时侥幸成功（13:40:22、13:42:50 两次，其余全超时）。
   *  带上主网信道后每批自带 61:53 + 2.4G 候选，不再靠竞态。只加这 1 个信道，不扫整张
   *  5G 表：整表会扫出其它 5G 强信号已保存网络，系统普通选网会借机换掉主网（13:22 实况）。 */
  private static volatile int primaryFreq = 0;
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
  /** 快速重试里的短冷却：只为了不在一轮里连续锁死同一台，下一次试探（0.7 秒后）就该能再选。
   *  原值 8 秒会让快速重试被自己的冷却挡住，回落到 15 秒等待。 */
  private static final long BSSID_MISS_COOLDOWN_MS = 500L;
  private static final int SOFT_MISS_PROMOTE = 3;
  /** 本轮连续几个 5.5 秒试探没成。0 = 没有在快速重试；
   *  到 QUICK_TRIES 才算一轮真失败（记失败退避、凭据检查、模式检查）。 */
  private static int quickTries = 0;
  /** 上一轮读到的已保存网络集合；快试期间复用，省掉每轮一条 cmd wifi list-networks。 */
  private static Saved savedSnapshot = null;
  /** 上一张申请单的目标。快试期间系统的强制扫描会把 2.4G 的旧结果覆盖掉（实况：
   *  发单时缓存里有 47:a3、6 秒后 list-scan-results 只剩 5G），此时 pick 返回 null，
   *  但重发这张单本身就会让系统再扫一轮——所以重试直接用回它，不依赖缓存里此刻有它。 */
  private static Candidate lastTried = null;
  /** 快试轮换：同一轮重试里已经发过单的 BSSID。2.4G 一轮扫描只带回 1~2 个 BSS，
   *  固定 pin 最强那台（实况 47:a3）时，只要这轮没扫到它就整轮白等；换一台本轮没试过的
   *  （43:e3 等）发单，下一轮强制扫描命中概率明显更高。quickTries == 0 时清空。 */
  private static final java.util.Set<String> quickTried = new java.util.HashSet<String>();
  /** 发单后隔多久补一轮「目标频段定向扫描」：给系统登记请求、启动它自己那轮强制扫描
   *  留一点间隔。100ms 实测：+104ms 发 → +2276ms 结果带回目标 → +2855ms onAvailable。
   *  见 request() 里补扫代码段。 */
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
  // ---- 主网保护（2026-12-03）----
  // requestNetwork 带的是 WifiNetworkSpecifier。只要多链路工厂没接这张单（mode 被系统复位、
  // 工厂刚重启、形状判定临时不满足），它就会落到普通 WifiNetworkFactory 手里——那条路径的
  // 语义是"把 STA 切到你要的网络"，系统会先拆掉当前主网再去连目标。用户看到的就是
  // "WiFi 自己关了 / 主网掉了"，而且正好发生在自动重连前后。
  // 我们没法保证百分百不溅出去，能做的是立刻认出来并停手：
  //   发单后 30 秒内主网 SSID 变了，或主网变成了我们申请的那个 SSID+频段 → 判定溅出，
  //   5 分钟内不再发单（已建成的副链照旧保持），并发一条通知说明原因。
  private static long lastRequestAt = 0;
  private static String reqPrimarySsid = "";
  private static String reqTargetSsid = "";
  private static String reqTargetBssid = "";
  private static int reqTargetBand = 0;
  private static int reqTargetFreq = 0;
  private static long protectUntil = 0;
  private static final long PROTECT_MS = 5 * 60 * 1000L;
  private static final long SPILL_WINDOW_MS = 30000L;
  // 模式重写保护：写完一次至少等 90 秒；连续 3 次没让运行时变成 2 就不再写。
  // 反复 0→2 本身会把系统的多链路状态刷乱，而每次写都会把正在协商的申请单静默吞掉。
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
      initScanFeed();
      registerScreenOn(ctx);
      refreshPortalOwner();
      enforcePortalOwner();
      retireLegacyNotifications();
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
          // 亮屏是唯一能确认"用户在场"的时刻，模式重写的失败计数在这里归零重来：
          // 系统可能只是当时没接受，不该因为那几次就把这一整段会话判死。
          modeRewriteFails = 0;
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
      quickTries = 0;
      lastTried = null;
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
    autoPortalDoneFor = "";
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
    // 还没通过验证：看一眼网关是不是其实已经放行，是的话请系统立刻重测一次。
    // 不这么做就得等 NetworkMonitor 的退避周期（本机实测 600 秒），
    // 那段时间面板只能说"需要登录"，用户就会反复点登录、每次窗口闪一下。
    if (!validated) askSystemToRecheck(link);
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
      portalNeeded.set(true);
      setStage("PORTAL", currentSsid.get() + " 的网关要求网页登录");
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else if (portalNeeded.get() && !validated) {
      // Keep a known captive session stable while Android capabilities are temporarily incomplete.
      setStage("PORTAL", currentSsid.get() + " 的网关要求网页登录");
      writeStatus("PORTAL", currentSsid.get(), currentBand.get(), "second link needs portal login");
    } else {
      portalNeeded.set(false);
      writeStatus(validated ? "UP" : "CHECKING", currentSsid.get(), currentBand.get(), "");
      setStage(validated ? "ONLINE" : "CONNECTED",
          validated ? "" : currentSsid.get() + " 已连上，系统还没验证通过");
      // 副链连上了、系统也跑过验证，却一直没通过 —— 那就是有东西在拦。
      // 这个 ROM 不给副链打 CAPTIVE_PORTAL（见 PORTAL_GUESS_MS 的注释），等那个位
      // 就是永远不弹；这里改成按「连上多久还没验证」这个事实来触发，由浏览器里的
      // 探测回答「是哪一页」。autoOpenPortal 自带三道闸（每条链路一次 / 60 秒窗口 /
      // 非模块接管不动），不会变成反复弹窗。
      if (!validated && secondaryUpAt > 0
          && android.os.SystemClock.elapsedRealtime() - secondaryUpAt > PORTAL_GUESS_MS) {
        autoOpenPortal("secondary", link);
      }
    }
  }

  /** 没有副链时尝试建一条。失败按指数退避，避免弱信号下每 20 秒打一次申请风暴。 */
  private static void ensureTarget() {
    // 一次申请未出结果前不要重复发单；超时由 request() 自己撤回。
    if (requesting.get()) return;
    long guardNow = android.os.SystemClock.elapsedRealtime();
    // 只断了不到 5 秒：系统还在拆旧接口，这时候发单最容易被普通工厂接走、顺手把主网也换了。
    if (lastLostAt > 0 && guardNow - lastLostAt < LOST_GRACE_MS) {
      writeStatus("RECONNECTING", "", 0, "链路刚断开，等系统收尾后再重连");
      scheduleCycle(LOST_GRACE_MS);
      return;
    }
    // 上一次发单把主网带走了：这段时间一条单都不发，宁可不建副链。
    if (protectUntil > guardNow) {
      long minutes = (protectUntil - guardNow) / 60000L + 1;
      writeStatus("PROTECTED", "", 0, "为保护主网络，已暂停建链约 " + minutes + " 分钟");
      scheduleCycle(30000);
      return;
    }
    // 模式位先摆正，跟屏幕亮不亮无关：重启后它复位成 0，摆正要真的走一遍 0→2 再等 5 秒。
    // 等到亮屏时才做，用户拿起手机看到的就是"亮屏后还要干等十几秒才连上"——
    // 开机时屏幕本来就是灭的，等于每次都白等。息屏这里只是摆正模式位，不发任何建链请求。
    // （下面发单前还会再确认一次：中间隔着扫描，模式可能被 Wi-Fi 关开或别的东西复位。）
    final int bootMode = systemMode();
    if (bootMode >= 0 && bootMode != TARGET_MODE) {
      if (modeRewriteFails >= MODE_REWRITE_MAX_FAILS) {
        // 连写三次运行时还是不是 2：停手。继续 0→2 只会把系统的多链路状态越搅越乱，
        // 而每一次写都可能把已经建好的链路和正在协商的申请单一起吞掉。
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
    // 刚触发过扫描：等它回来再判。2026-12-17 实测 start-scan 的结果 2.4 秒内就回到缓存
    // （5 次连续实测 Age 0.18~0.46 秒），等 SCAN_REFRESH_WAIT_MS 即可，6 秒只是白等。
    // 等够后要自己把 cycle 排回来：只 return 不重排会被拖到 20 秒定时器下一拍。
    if (lastScanAt > 0 && now - lastScanAt < SCAN_REFRESH_WAIT_MS) {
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
    setStage("SEARCHING", "在 " + bandName(wantBand) + " 里找 "
        + (secondPref.ssid.isEmpty() ? "已保存网络" : secondPref.ssid) + " 的接入点");
    Candidate picked = pick(saved, scan, wantBand, pinnedBssid);
    // 刚在定向扫描结果里出现过的接入点比缓存里的旧候选可靠（缓存可能是几十秒前的采样）。
    // 当前 pick 到的不在 feedSeen 里时，改用最近 12 秒扫到的那台做 pin。
    if (picked == null || !feedRecent(picked.bssid)) {
      Candidate fresh = pickFromPool(saved, wantBand, pinnedBssid, true);
      if (fresh != null && (picked == null || !fresh.bssid.equalsIgnoreCase(picked.bssid))) {
        log("prefer freshly scanned " + fresh.bssid + " (" + fresh.rssi + ") over "
            + (picked == null ? "null" : picked.bssid));
        picked = fresh;
      }
    }
    if (picked == null) {
      // 扫描缓存里这个频段是空的（系统强制扫描把 2.4G 结果冲掉、或 app 扫描被驱动 abort）。
      // 池子里最近 3 分钟扫到过的候选照样可以发单：发单本身会让系统再强制扫一轮，
      // 成败靠这一轮扫描，不依赖缓存里此刻有没有它。没这个兜底，扫描一坏就永远卡在 NO_CANDIDATE。
      Candidate fromPool = pickFromPool(saved, wantBand, pinnedBssid, false);
      if (fromPool != null) {
        picked = fromPool;
        log("pick from pool (scan cache has no band " + wantBand + " result) bssid="
            + picked.bssid + " rssi=" + picked.rssi);
      }
    }
    if (picked == null && quickTries > 0 && lastTried != null
        && lastTried.band == wantBand && !bssidHardCooling(lastTried.bssid)) {
      // 快试期间系统那轮扫描会把 2.4G 旧结果覆盖掉（实况 11:23:11 pick null；
      // 发单时缓存里还有 47:a3、-58）。重发这张单本身就会触发系统新一轮扫描，
      // 所以就用回上一张单的目标，不等缓存再"长出"它来。
      picked = lastTried;
      log("quick retry use last candidate " + picked.bssid + " band " + wantBand);
    }
    final Candidate best = picked;
    if (best == null) {
      if (pickBlockedByCooldown) {
        // 这一轮没得连（唯一候选刚失败），不用每 6 秒去读一次缓存，等冷却快过去再试。
        setStage("SEARCHING", bandName(wantBand) + " 的候选刚失败过，正在等它冷却");
        writeStatus("BACKOFF", "", 0, "接入点刚失败，冷却后再试");
        scheduleCycle(15000);
        return;
      }
      // 本轮扫描里没有候选。分两种情况：池子里最近出现过（采样漏了，扫一次还能等到），
      // 或者压根没出现过（这个频段现在真的没网络）。
      // 扫描与多链路模式无关（mode=2 下实测一次扫描 2.4G/5G 同时返回），
      // 这里不降 mode：频繁改模式会让系统内部状态刷新不过来、把申请单静默吞掉。
      boolean seenRecently = poolHasBand(wantBand, saved);
      // 这两句话必须分开说：一个是"扫描器采样漏了，再等一会"，一个是
      // "这个频段上现在真的没有这个网络"——后者用户该做的是换个网络，
      // 一直等下去不会有结果。2026-12-06 16:01 实测就是这样：2.4G 上只剩
      // 「沧澜龙的gtpro」，WHUT-DORM 的 47:a3 整轮都不在，而此时面板若只说
      // "正在扫描"，用户会以为是模块坏了。
      String want = secondPref.ssid.isEmpty() ? "已保存网络" : secondPref.ssid;
      setStage("SEARCHING", seenRecently
          ? "最近一分钟扫到过 " + bandName(wantBand) + " 的 " + want + "，这一轮采样漏了，正在重扫"
          : "最近一分钟内 " + bandName(wantBand) + " 频段上没有 " + want + " 的信号");
      // 「这一轮有什么、目标最后一次扫到是多久前」只算一次，扫描与没候选两条路径共用同一句。
      // 原来扫描那条写的是"正在扫描，稍后自动连接"，比没候选那条还含糊——
      // 用户看到的正是"一直在扫描"，却不知道目标已经几十秒没被扫到了。
      BandReport rep = bandReport(scan, wantBand, saved, secondPref.bssid);
      boolean autoMode = secondPref.bssid.isEmpty() || !rep.pinnedSeen;
      String note = noCandidateNote(rep, wantBand, newestSavedAgeMs(scan, wantBand, saved));
      // 30 秒一次，不是 15 秒：双接口同时在线时全信道扫描抢不到射频，扫一次必被驱动掐断
      // （error -7），扫得越勤越容易让主网的连接跟着抖。少扫一次的代价只是晚建十几秒。
      // 只扫目标频段（互补频段），绝不再用 `cmd wifi start-scan` 全信道扫描：
      // 2026-12-17 13:22:42 这里一次全信道 start-scan 扫出了 5G 上 -34dBm 的已保存网络
      // 「沧澜龙的gtpro」，AllSingleScanListener 的普通选网当场把主网从 WHUT-DORM 切过去
      // （dumpsys: connectToNetwork(primary): Connect to 沧澜龙的gtpro from WHUT-DORM）。
      // 只扫目标频段时扫不到主网 5G 的强网络，系统无从把主网换走。
      if (now - lastScanAt > 30000) {
        lastScanAt = now;
        scanFeed(wantBand, 0);
        writeStatus("SCANNING", "", 0, note);
        log("scan for band " + wantBand + (seenRecently ? " (missed in this sample)" : " (nothing seen)"));
        scheduleCycle(SCAN_REFRESH_WAIT_MS + 100);
        return;
      }
      // 刚扫过还是没有：只有"这个频段确实没有网络"才算一次失败，采样漏掉不算。
      // 30 秒才记一次：现在 6 秒就回来复查一次，每轮都 ++ 会让 failStreak/backoff 虚高。
      if (!seenRecently && now - lastFailAt > 30000) {
        failStreak++;
        lastFailAt = now;
      }
      // 只有"用户点的那条还在扫描结果里"才算他明确在等它。它已经扫不到了还继续说
      // "所选接入点信号不足"，用户就永远不知道旁边还有一条能用的——
      // 2026-11-29 02:16 实测：偏好里钉着 43:e3（早已扫不到），而 -59 的 a3 就在旁边，
      // 面板却只说"信号不足"。扫不到就退回自动口径，把"附近有什么"说出来。
      writeStatus("NO_CANDIDATE", "", 0, autoMode ? note : "所选接入点当前信号不足，已暂停重试");
      if (autoMode) maybeHintUsable(rep, wantBand);
      // 刚扫过还没结果/这一轮采样没扫到：6 秒后回来再看，别干等 20 秒的常规 tick。
      // （若已过 30 秒，上面会走补扫分支；这里只负责短间隔复查。）
      scheduleCycle(6000);
      return;
    }
    // 有候选了：连续的"没候选"计时归零，下次缺链要重新从零算起。
    noCandidateSince = 0;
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
      writeStatus("BACKOFF", "", 0, "第 " + failStreak + " 次未建成，稍后自动重试");
      // 退避到点就回来，别干等 20 秒的常规 tick。
      scheduleCycle(Math.max(500L, backoffMs() - (now - lastFailAt)));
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
      modeRewriteFails++;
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

  // ---- 发单窗口内的目标频段定向补扫（2026-12-17）----
  // 系统为 MultiInternet 请求自己发起的 forceConnectivityScan（type=2 全信道）在 2.4G 上
  // 命中率很低：dumpsys 13:02:58~13:03:17 连续 5 轮都只剩 5G 低信号被过滤 →
  // "No secondary cmm candidate"，请求在 2.4 秒扫描回来后就没人再给它喂候选。
  // 反过来，本进程在请求活跃窗口内用 WifiScanner 对目标频段发一轮高精度定向扫描
  // （type=2，channels=该频段 13/25 个信道），结果会经系统 AllSingleScanListener
  // 进入多网匹配：ProbeFeed 实测 13:14 pin 43:e3，请求后 +104ms 发 2.4G 全信道扫描，
  // +2276ms 结果带回 43:e3/3b:e3 → +2855ms onAvailable，全程 2.9 秒建成。
  // 旧办法 `cmd wifi start-scan` 是 shell 侧全信道扫描：要 2.3~2.5 秒、受 app 扫描规则限制，
  // 且实测 13:11 四轮全等满 4 秒超时。所以改为守护自己调 WifiScanner。
  private static final int[] SCAN_CHANNELS_2G = {
      2412, 2417, 2422, 2427, 2432, 2437, 2442, 2447, 2452, 2457, 2462, 2467, 2472};
  private static final int[] SCAN_CHANNELS_5G = {
      5180, 5200, 5220, 5240, 5260, 5280, 5300, 5320,
      5500, 5520, 5540, 5560, 5580, 5600, 5620, 5640, 5660, 5680, 5700, 5720,
      5745, 5765, 5785, 5805, 5825};
  private static Object scanFeedScanner;
  private static Object scanFeedListener;
  private static boolean scanFeedInitDone = false;
  /** 每张申请单最多补几轮定向扫描（含首发）。2026-12-17 13:29 实测（ProbeFeed2）：
   *  请求窗口内 13 信道 type=2 第一轮排在系统强制扫描后 ~2.1s 回来，refill（onResults
   *  后 250ms 再发）每轮 ~0.65s 回来，3 轮里第 2 轮扫到 47:a3、第 3 轮扫到 43:e3。
   *  但单信道（2462）在请求活跃期间 4/4 返回 total=0（被系统正在跑的全信道扫描合并掉），
   *  所以窗口内一律扫目标频段全信道，不用单信道。每轮结果约 2~4 条、随机漏 AP，
   *  靠多轮 + 换 pin 累计命中。 */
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
    // reportEvents = 3（REPORT_EVENT_AFTER_EACH_SCAN | REPORT_EVENT_FULL_SCAN_RESULT），
    // 必须带 FULL_SCAN_RESULT：系统 AllSingleScanListener 靠 onFullResult 逐条收集结果，
    // 再在 onResults 时一并交给 handleScanResults 做多网匹配。之前设 0 时系统日志是
    // "Empty connectivity scan result / No candidates"（13:33:05 实测），我们的扫描
    // 结果全部被丢弃，等于白扫。系统的 startForcedSingleScan 同样用 reportEvents = 3。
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
                // 请求还活跃、还没建成：再补一轮（250ms 后发，~0.65s 回来），
                // 多给系统几次把目标 BSS 带进候选的机会。
                if (heldCb.get() != null && secondary.get() == null && scanFeedLeft > 0) {
                  scanFeedLeft--;
                  log("scan feed refill (left=" + scanFeedLeft + ")");
                  // 不能立刻再发：onResults 回调时系统那轮的 single scan 请求还没清干净，
                  // 立即 startScan 会被吞掉没有回调（2026-12-17 13:18 实测 refill 0 响应）。
                  // 250ms 后发，ProbeFeed2 实测每轮 ~0.65s 回来。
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
                  // 4 轮定向扫描全跑完、从没见过目标 BSSID，副接口也没起 → 这单系统选不出
                  // 候选（系统自己那几轮也没扫到它）。别等满 6.5 秒超时，立刻撤单换候选。
                  // 2026-12-17 实测失败轮目标 AP 早已衰减扫不到，白等 6.5 秒把均时拖到 12 秒。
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
   *  窗口内一律用该频段全信道（2.4G 13 个 / 5G 25 个）：单信道请求在请求活跃期间会被
   *  系统正在跑的全信道强制扫描合并、4/4 返回 total=0（13:28 实测），所以不按 freq 缩。 */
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
    // 反射不可用时不退回 `cmd wifi start-scan`：那是 shell 全信道扫描，会扫出 5G 上更强的
    // 已保存网络，系统普通选网会借此换掉主网（2026-12-17 13:22 实况）。宁可这一轮等
    // 系统自己的强制扫描，也不动主网。
    log("scan feed unavailable (WifiScanner reflection failed) → rely on system scan");
  }

  /** 一次发单尝试失败（超时 / 定向扫描 4 轮都没见目标）的收尾：撤单、记短冷却、
   *  按快试协议排下一轮；连续 QUICK_TRIES 次都不成才进失败账本/凭据检查/退避。 */
  private static void failAttempt(final Candidate c) {
    log("request timeout, release ssid=" + c.ssid + " try=" + (quickTries + 1) + "/" + QUICK_TRIES);
    releaseCurrent();
    requesting.set(false);
    // 只记一个 0.5 秒的短冷却（让下一轮 0.7 秒后能再选），不记"错过"账本：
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
    // 一整轮失败后立刻问一次"是不是密码失效"：等下一轮选网要先把接入点冷却熬过去，
    // 用户会盯着"连接中"干等一分半才看到真正的原因（2026-11-28 实测 18:27:35 超时、
    // 18:29:17 才提示）。这里花 1 秒查一次，把话说到点上。
    if (targetDisabledByCredentials(c.ssid)) {
      setStage("BLOCKED", "系统判定 " + c.ssid + " 的密码失效");
      writeStatus("NEED_PASSWORD", c.ssid, c.band,
          "系统已判定这个网络的密码失效，请在下面重新输入密码");
      log("credentials disabled by system → ask password: " + c.ssid);
      return;
    }
    // 超时的真实含义：这几轮系统扫描都没带回这台接入点，请求本身是被受理的。
    // 旧文案只说"连接超时"，用户就去查信号、查网络质量——方向全错。
    setStage("BLOCKED", "请求已被系统受理，但连续 " + QUICK_TRIES + " 轮扫描都没把 "
        + c.bssid + " 扫进候选");
    writeStatus("TIMEOUT", "", 0, "连续 " + QUICK_TRIES + " 轮扫描没扫到这台接入点，稍后换台重试");
    final int m = systemMode();
    if (failStreak >= 2 && m >= 0 && m != TARGET_MODE) {
      // 只有系统侧的模式确实被复位（Wi-Fi 关开、上次进程异常退出后都出现过）才重写，
      // 且必须真的走一遍 0→2：把 2 再写一遍，系统内部状态不会刷新，申请单照样没人接。
      // m<0 表示没读到，不能当成"不是 2"去重写，否则会变成读写失败的死循环。
      log("system mode=" + m + " → rewrite 0→" + TARGET_MODE);
      rewriteMode();
    }
    if (failStreak == 3) {
      notifyOnce("fail", "双WiFi建链失败",
          "连续 " + failStreak + " 次未建起第二链路，请检查信号");
    }
    // 失败退避很短（1~5 秒），别等 20 秒的常规 tick 才回来。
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
      // 2026-12-06 又试过一次"同 SSID 时不 pin 接入点"，结论是**不许**：
      // 多网工厂（mode 2）会把 specifier 里的 SSID 一起忽略，选网只看"与主网不同频段 + 打分"。
      // 实测请求 WHUT-DORM/2.4G，系统连了信号更强的「沧澜龙的gtpro」，3 秒"成功"但连错了网。
      // 所以 BSSID 必须钉死——它是唯一让系统只在这个接入点上选网的手段。
      // 代价（已知，接受）：目标 AP 必须出现在系统自己的扫描结果里，否则这张单无人接，
      // 只能等满超时再换下一个接入点重试。见 request timeout 那段。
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
      // 第②段开始：单子交给系统了，等它扫到候选并关联。
      // 把"这条扫描结果多旧"写进阶段说明：超时的时候这一项直接回答
      // "是发出去的单没人接，还是我发的时候它就已经扫不到了"。
      setStage("REQUESTED", c.ssid + " " + c.bssid + " " + c.rssi + "dBm"
          + (c.ageMs >= 0 ? "（" + (c.ageMs / 1000) + " 秒前扫到）" : "（扫描时间未知）"));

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
          quickTries = 0;
          markBssidFailed(c.bssid);
          failStreak++;
          lastFailAt = android.os.SystemClock.elapsedRealtime();
          setStage("BLOCKED", "系统判定没有任何工厂能满足这张单（形状或权限不对）");
          writeStatus("FAILED", c.ssid, c.band, "系统拒绝了这次申请，稍后换个接入点重试");
        }

        @Override public void onAvailable(final Network n) {
          if (heldCb.get() != this) return;
          // 系统把**主网本身**当"满足条件的网络"直接回给我们。requestNetwork 的语义就是
          // "给我一个满足条件的网络"，主网自己当然满足。判"有没有第二个 wlan 接口"还不够：
          // 双链路期间 wlan1 本来就在，拿主网对象当副链会让面板显示两条、实际只有一条。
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
          // 假成功：requestNetwork 的语义是"给我一个满足条件的网络"，已有网络满足时
          // 立刻回调，一条新链路都不会建（实测请求与主网同频段时 86ms 就返回，
          // 而 ip addr 里仍然只有一个 wlan）。不校验接口就报"已连接"，
          // 界面会显示一对双链、实际只有一条，这正是"UI 说有、实际没有"的来源。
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
          // 第③段：链路通了，接下来是"系统验证 + 门户"。这两件事在 caps 回调里分开记。
          setStage("CONNECTED", c.ssid + " " + c.bssid + " → 等系统验证");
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
            // 系统可能无视 specifier 里的 SSID（2026-12-06 实测：请求 WHUT-DORM，
            // 系统给了打分更高的「沧澜龙的gtpro」）。不校验就会把"连错网络"当成"建成副链"：
            // 面板显示两条链路，实际连的根本不是用户要的那个。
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
            // 申请时 pin 了具体接入点，但多链路工厂并不总按它过滤。2026-12-04 实测：
            // 请求 c4:69:f0:6c:43:e3(2412)，系统关联的是同 SSID、同频段的 47:a3，
            // 随后 ConnectivityService 因「specifier changed」打一条 WTF（am_wtf 里可见）。
            // 两个 AP 在同一个 10.78/15 子网、同一网关，用户完全无感，链路也照常 VALIDATED，
            // 所以这不是故障，不改 BSSID pin（去掉它系统会连到别的 SSID，更糟）。
            // 记一行日志，免得以后看到 WTF 又当成掉线去查。一次请求只记一次。
            if (!targetBssid.isEmpty() && !secondaryBssid.isEmpty()
                && !targetBssid.equalsIgnoreCase(secondaryBssid)
                && !targetBssid.equalsIgnoreCase(lastMismatchLogged)) {
              lastMismatchLogged = targetBssid;
              log("bssid differs: requested " + targetBssid + " actual " + secondaryBssid
                  + " (same ssid/band, system picked another AP)");
            }
          }
          validated = nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
          boolean needLogin = nc != null
              && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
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
            portalNeeded.set(false);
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
        }
      };
      heldCb.set(cb);
      cm.requestNetwork(req, cb, handler);
      requesting.set(true);
      scanFeedLeft = SCAN_FEED_MAX - 1;   // 100ms 后的首发算第 1 轮，之后 onResults 里再补
      // 请求已提交给系统（活跃窗口 ~4 秒）。系统为这张单发起的 forceConnectivityScan（type=2）
      // 实测在 2.4G 上经常扫不出 WHUT-DORM（2026-12-17 dumpsys：连续 5 轮 only 5G low-signal
      // filtered → "No secondary cmm candidate"）；而本进程在窗口内发一轮目标频段定向扫描
      // （type=2，WifiScanner 直调，见 scanFeed()），结果经 AllSingleScanListener 进入
      // 多网匹配：ProbeFeed 实测 +2.18s 结果带回目标 → +0.58s 后 onAvailable，2.9 秒建成。
      // 旧办法 `cmd wifi start-scan`（shell 全信道）实测 4 轮全部等满 4 秒超时，已替换。
      // 只在无副链的发单窗口补扫：双接口在线时驱动会掐断扫描（旧记录 Scan aborted -7）。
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
      // 一轮试探的时间到了：撤单。
      // 超时还没 onAvailable，不是"系统慢"，是这一轮（系统强制扫描 + 我们的定向扫描）
      // 都没把目标 AP 筛成候选（或者在候选里被系统门限丢掉）。
      // 这时最快让它重扫的办法就是撤单再发：release 会把该 band 的请求记录删掉，
      // 下一张单又触发一次 startConnectivityScan → forceConnectivityScan 并再补一轮定向扫描。
      // 一轮连续 QUICK_TRIES 次全失败才算真失败，进失败账本/凭据检查/退避。
      // 例外：超时那一刻副链接口已经出现（系统已选定候选、正在关联/DHCP）→ 说明这单被系统
      // 接受了、只是 L3 慢：再宽限 L3_GRACE_MS（只一次），别把要成的连接半路撤掉
      // （2026-12-17 13:47 实测 5 秒超时正好在 IP 配置前把连接撤了）。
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

  /** systemMode 的短缓存：一次 dumpsys wifi 的输出有 1MB 以上，每个周期要读两次
   *  （ensureTarget 开头一次、发单前再确认一次），快速重试时每 6 秒就来一遍，
   *  全耗在命令行上。1.5 秒内复用同一个值；模式重写后立刻失效。 */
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
        if (sp > 0) { resolved = Integer.parseInt(t.substring(sp + 1).trim()); break; }
      }
    } catch (Throwable ignore) {}
    modeCacheAt = cacheNow;
    modeCacheValue = resolved;
    return resolved;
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
    // 节流：一次 0→2 会让系统重建并发状态、把在跑的扫描和申请单一起清掉，
    // 间隔太密等于每隔半分钟给 Wi-Fi 栈来一次急停。90 秒是"够修好一次、又不会来回折腾"。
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

  /** 第二块 STA 接口已经 up（系统已选定候选、开始关联/拿地址）——才说明这单被系统接受、
   *  正在建副链。不能拿 secondIfacePresent() 顶替：接口在守护停掉/断链后仍可能残留（down
   *  状态还在 /sys/class/net 里），拿"存在"当"正在连"会每次都误判（2026-12-17 14:00 实测
   *  宽限白等 3 秒、提前换候选永不触发）。 */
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

  /** 一次快试超时：只让这台接入点在 0.5 秒里排后，不记"错过"账本也不升级硬失败。
   *  这是"这一轮扫描没扫到它"，实际成因多半是 2.4G 采样漏了，下一轮重发会再触发一次系统扫描。 */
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
  /** 目标网络最新一条扫描结果有多旧（毫秒，-1 = 一条都没有）。
   *  这是"信号弱"和"这轮没扫到"的唯一分界：前者该挪位置，后者只能再扫。 */
  private static long newestSavedAgeMs(Map<String, Scan> scan, int band, Saved saved) {
    long newest = -1;
    for (Scan s : scan.values()) {
      if (s.band != band || s.ageMs < 0) continue;
      if (!saved.ssids.contains(s.ssid)) continue;
      if (!secondPref.ssid.isEmpty() && !s.ssid.equals(secondPref.ssid)) continue;
      if (newest < 0 || s.ageMs < newest) newest = s.ageMs;
    }
    return newest;
  }

  private static String noCandidateNote(BandReport r, int band, long newestAgeMs) {
    String b = bandName(band);
    if (r.total == 0) return b + " 这一频段暂时没扫到网络，正在自动重试";
    // 「有记录」和「此刻扫得到」是两件事。缓存能留几分钟，里面躺着早就不在的接入点；
    // 拿它去说「信号偏弱」，用户会跑去挪位置，而真正的原因是这一轮扫描没把它带回来。
    // 2026-12-06 16:31 实测：缓存里那条 WHUT-DORM 2.4G 已经是 269 秒前的，
    // 而同一时刻这台设备一轮全信道扫描只回 3 个 BSS（周围实际有 7 个以上）。
    if (newestAgeMs >= 0 && newestAgeMs > SCAN_TTL_PICK_MS) {
      String who = !r.savedSsid.isEmpty() ? r.savedSsid : r.bestSsid;
      return "「" + who + "」最后一次扫到是 " + (newestAgeMs / 1000)
          + " 秒前，这轮扫描没带回它，正在重扫";
    }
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
      if (!secondPref.ssid.isEmpty() && !ssid.equals(secondPref.ssid)) continue;
      if (ssid.equals(primarySsid) && primaryBand == s.band) continue;
      // 新鲜度门（判据见 SCAN_TTL_PICK_MS）：系统发单后只认它自己那轮扫描，
      // 缓存里留着、系统已经扫不到的接入点，发出去就是白等满 45 秒。
      if (s.ageMs >= 0 && s.ageMs > SCAN_TTL_PICK_MS) { staleSkipped++; continue; }
      boolean coolingNow = bssidCooling(s.bssid);
      // 用户点选的是「这个网络」，不是「这台路由器」。
      // 2026-12-06 15:46 实测（这条改动就是那次失败换来的）：偏好里钉着 43:e3(-65)，
      // 同 SSID 的 47:a3(-61) 就在旁边。旧代码按 BSSID 给 43:e3 加 8dB 加权，于是发单
      // pin 了 43:e3；系统受理了请求，但发单后那两轮扫描没带回它（2.4G 边缘 + 扫描被
      // 两条链路抢射频掐断），系统日志是 `AllSingleScanListener: No secondary cmm
      // candidate`，白等满 45 秒才换台重试，用户看到的就是「第二条链路建不起来」。
      // 加权改成按 SSID：选中同 SSID 里信号最好的那台，同一子网同一网关，用户无感；
      // 「不连错 SSID」这条边界由发单后的 WRONG SSID 校验兜住，与这里无关。
      boolean pinnedSsid = !secondPref.ssid.isEmpty() && ssid.equals(secondPref.ssid);
      boolean pinned = !coolingNow && pinnedSsid;
      // 点选的放宽 10dB（用户明确要它）；自动挑的必须过门槛才发单，弱信号上发单只会超时。
      // 放宽也按**SSID**算：校园网 2.4G 边缘覆盖常态就是 -68 ~ -75，按 -70 卡等于把它挡在门外。
      if (s.rssi < (pinnedSsid ? MIN_RSSI - 10 : MIN_RSSI)) continue;
      Candidate c = new Candidate();
      c.ssid = ssid; c.band = s.band; c.freq = s.freq; c.rssi = s.rssi; c.bssid = s.bssid;
      c.ageMs = s.ageMs;
      c.noPortal = saved.noPortal.contains(ssid);
      c.pinned = pinned;
      if (coolingNow) cooling.add(c); else list.add(c);
    }
    // 冷却期内的接入点不立刻重试：实测同一个 AP 超时后紧接着再发单，连续三次全超时
    // （每次白等 30 秒）。让它冷却，期间靠重扫去发现同频段的其他接入点；
    // 真的只有这一个，冷却结束时它自然回到候选里。
    if (list.isEmpty()) {
      // 选不到时必须说清"这个频段里到底有什么、各自多旧"——
      // 否则只能在设备上重扫一遍靠猜，而这正是"改了十几版不知道在改什么"的来源。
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
      // 快速重试期间：候选都在 0.5 秒的短冷却里，也不能停 15 秒——下一张单会触发系统
      // 再做一轮强制扫描，这正是快重试的全部价值。硬失败（90 秒）的不碰；
      // 多台接入点时优先试最久没试过的那台，实现轮换。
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
    // 荣耀 getBestCandidateBssid() 的判据：异频段 + 30 秒内 + RSSI 最强。
    // 同 SSID 放第一档，是因为用户目标就是校园网自身双连接，不是拿热点绕开。
    // 快试轮换排最前：这一轮已经用过的 BSSID 让给没试过的（见 quickTried 注释）。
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

  /** 扫描缓存里没有候选时的兜底：从候选池（最近 3 分钟扫到过）里按同一套规则选。
   *  池里的条目 ageMs 不可知，传 -1；发单只是"请求系统再扫一轮"，由 5 秒试探兜底，
   *  所以不需要它此刻还在缓存里。 */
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

  /** 排序分 = 信号 + 点选网络加权。
   *  加权属于「这个 SSID」，不属于某一台物理接入点：同 SSID 的两台在同一个子网、
   *  同一个网关，系统连哪台用户都无感；而给某一台加权重，只会把一条边缘 AP 顶到前面，
   *  发出去的单系统扫不到，白等 45 秒（2026-12-06 15:46 实况）。 */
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
      // 同一段顺带算成 ageMs 供选网用：这就是"这条结果离现在多久"的唯一来源。
      // ">1000.0" 记 -1（未知）而不是记成很旧——有的机型这个字段恒为 >1000.0，
      // 当陈旧处理会让 pick 永远没候选，从"选错"变成"完全不选"，更糟。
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
        // 上面那份带的是系统原样的 Age，比这里反推的更可信：已经有就不覆盖。
        // 原来这里是直接 put，会把刚扫到的新 RSSI/新时间冲成缓存里的旧值——
        // 选网读到的永远是"看起来还行、其实早就不在"的那一条。
        if (out.containsKey(key)) continue;
        Scan s = new Scan(); s.ssid = ap.SSID; s.band = band; s.freq = ap.frequency; s.rssi = ap.level; s.bssid = ap.BSSID;
        // ScanResult.timestamp 是 elapseRealtimeNanos/1000（微秒），只用来回答"多久之前"。
        if (ap.timestamp > 0 && ap.timestamp <= nowUs) s.ageMs = (nowUs - ap.timestamp) / 1000L;
        out.put(key, s);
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

  /** 扫描缓存长时间没更新 → 只"请求重扫 + 提示一次"，**绝不杀 wificond、绝不关开 Wi-Fi**。
   *
   *  旧实现在这里 `kill wificond` 让它自启。2026-12-03 核实：这条命令会**连带关掉整块 Wi-Fi**
   *  （`cmd wifi status` 变 `Wifi is disabled`，模块自己的文档里也早写过），主网当场断掉。
   *  为了修一份扫描缓存，把用户正在用的主网搭进去，代价完全不成比例——这正是
   *  "WiFi 莫名奇妙关了、尤其自动重连前后"最确定的来源之一：双链路期间扫描必被射频掐断，
   *  缓存 Age 一路涨到上千秒，副链一掉就连续三轮满足"全陈旧 + 无副链"，然后就把 Wi-Fi 杀了。
   *  现在这条路只剩无损动作：一次 start-scan（带 10 分钟冷却）+ 一条通知。 */
  private static void healScanIfStale() {
    if (!scanAllStale) { staleRounds = 0; return; }
    // "一轮全陈旧"不等于僵死。双链路正常工作期间扫描必被射频掐断（19:52 实测 Age 690
    // 且一条不更新），副链一掉，那一刻正好满足"全陈旧 + 无副链"，去动一个完全正常的
    // 扫描服务只会白断一次连接。真正的僵死特征是"自己扫也救不回来"，所以要连续几轮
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
    // 所在 5G 上更强的已保存网络，系统普通选网会借此把主网换走（2026-12-17 13:22 实况）。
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
    primaryFreq = info.getFrequency();
    boolean wasPortal = primaryPortal;
    primaryNetwork = resolved;
    primaryPortal = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
    primaryValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    // 主网也会卡在旧的 CAPTIVE_PORTAL 上：2026-12-17 01:09 现场——WHUT-DORM 5G 登录成功
    // 已加载 success.html，但系统未重验，面板主网一直「门户认证中」，点进去是百度。
    // 主网未验证时同样请系统重测（只在前置探针判「已放行」时发，不替系统下结论）。
    if (!primaryValidated) askSystemToRecheck(resolved);
    // 读到即确认。主网身份会几小时不变，这里记的是"最后一次确认"的时间；
    // 只有它才代表主网那半边信息还新鲜，文件整体的 ts 不能代替。
    primarySeenAt = System.currentTimeMillis();
    detectPrimarySpill();
    // 主网刚进入"要登录"：owner=module 时自动开自家登录页。
    // 只在 false→true 这一下动手，不然每一轮 2 秒的巡检都会试图再开一次。
    // epoch 每跳变一次加一：主网的 Network 句柄长期不变，若按句柄去重，
    // 第一次登录过期后就再也不会弹（同一张网第二次掉认证）。
    if (!wasPortal && primaryPortal) {
      primaryPortalEpoch++;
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
    // 「主网连着的是我们申请的那一个接入点」是唯一无歧义的证据。只看 SSID+频段不够：
    // 同 SSID 双频时，主网自己被 MBB 挪到目标频段，长得一模一样，会把正常行为判成破坏。
    // 同 SSID 双频时主网自己会被 MBB 挪到另一个频段的接入点，甚至正好挪到我们申请的那个——
    // 它仍然是同一张网、同一个子网，用户完全无感，不能算"被抢走"。
    boolean sameSsid = !reqPrimarySsid.isEmpty() && reqPrimarySsid.equals(reqTargetSsid);
    boolean hijacked = !sameSsid && !reqTargetBssid.isEmpty()
        && reqTargetBssid.equalsIgnoreCase(primaryBssid);
    // 主网 SSID 在发单后 30 秒内被换成别的网络：同样是这张单把 STA 切走了。
    boolean swapped = !reqPrimarySsid.isEmpty() && !primarySsid.equals(reqPrimarySsid);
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

  private static final Runnable checkPortal = new Runnable() {
    @Override public void run() {
      try {
        // 面板切换门户归属只写文件 + 由 WebUiCli 当场应用路由；守护这里同步内存里的
        // portalOwner，否则自动开窗仍按开机时的旧值判断，切了 ownership 也不生效。
        refreshPortalOwner();
        boolean preferencesChanged = readPreferences();
        if (preferencesChanged) cycle(true);
        String previousBssid = primaryBssid;
        String previousSsid = primarySsid;
        boolean previousPortal = primaryPortal, previousValidated = primaryValidated;
        readPrimary();
        if (!previousBssid.equalsIgnoreCase(primaryBssid) || previousPortal != primaryPortal
            || previousValidated != primaryValidated) {
          writeStatus(lastState, lastSsid, lastBand, lastNote);
        }
        // 主网一就位/换了就立刻建副链，不等 20 秒的常规定时器：
        // 用户体感里"连上主网后 5 秒第二条链路就出现"全靠这一步。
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
                portalResult = "browser".equals(mode) ? openPortalBrowser(network) : openPortal(network);
              }
            } catch (Exception e) { portalResult = "未能处理门户登录请求，请重试"; }
            finally { claimed.delete(); }
            portalTs = System.currentTimeMillis();
            writeStatus(lastState, lastSsid, lastBand, lastNote);
          }
        }
      } catch (Throwable t) { log("portal check failed: " + t.getClass().getSimpleName()); }
      // 2 秒一轮，不是 1 秒：这一轮里要读一次偏好、跑一遍 getAllNetworks + 反射，
      // 一秒一次纯属拿系统服务换"点选快半秒"。2 秒对手点来说仍然是无感的。
      finally { handler.postDelayed(this, 2000); }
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
    // BSSID 只在两边都拿得到时才拿来否决。系统脱敏时它会是空串，拿空串去和点选的
    // 接入点比，结论永远是"所选 Wi-Fi 已切换"，用户就永远点不开登录页——
    // 这正是"门户登录还是不行"里最憋屈的一种：明明什么都没变，却被告知变了。
    if (!wantBssid.isEmpty() && !bssid.isEmpty() && !wantBssid.equalsIgnoreCase(bssid)) return false;
    return true;
  }

  private static void refreshPortalOwner() {
    try {
      String s = PORTAL_OWNER_FILE.isFile()
          ? new String(Files.readAllBytes(PORTAL_OWNER_FILE.toPath()), StandardCharsets.UTF_8).trim()
          : "";
      String owner = "module".equals(s) ? "module" : "system";
      if (!owner.equals(portalOwner)) log("portal owner → " + owner);
      portalOwner = owner;
    } catch (Exception e) { portalOwner = "system"; }
  }

  /** 把「门户归属」落到系统路由上（开机时应用一次；面板切换由 WebUiCli 当场应用）。
   *
   *  系统门户登录是隐式 intent android.net.conn.CAPTIVE_PORTAL，由包管理器按“默认
   *  打开方式”解析。module 时启用入口别名 PortalEntry + 写首选 Activity；system 时
   *  清首选 + 停用别名。系统门户包始终保持启用（旧版本曾整包禁用，这里顺手恢复），
   *  不再依赖联想 ROM 的包名，也不会出现卸载后系统弹不出登录页。 */
  private static void enforcePortalOwner() {
    boolean module = "module".equals(portalOwner);
    try {
      String out = runCmd("pm " + (module ? "enable" : "disable")
          + " --user 0 " + PortalRouting.ENTRY_COMPONENT + " 2>&1");
      // 升级兼容：旧版本选 module 时曾 pm disable-user 系统包。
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
    if (!"module".equals(portalOwner) || network == null) return;
    if (power != null && !power.isInteractive()) return;
    final String key = "primary".equals(role)
        ? "primary:" + primaryPortalEpoch
        : role + ":" + network.getNetworkHandle();
    if (key.equals(autoPortalDoneFor)) return;
    long now = System.currentTimeMillis();
    // 两条链路同时要登录时，开一个就够了；另一个等用户处理完再说。
    if (now - lastAutoPortalAt < 60_000L) return;
    autoPortalDoneFor = key;
    lastAutoPortalAt = now;
    handler.postDelayed(new Runnable() {
      @Override public void run() {
        try {
          String result = openPortalBrowser(network);
          portalResult = result;
          portalTs = System.currentTimeMillis();
          writeStatus(lastState, lastSsid, lastBand, lastNote);
          log("auto portal " + role + " → " + result);
        } catch (Throwable t) { log("auto portal " + role + " err " + t.getClass().getSimpleName()); }
      }
    }, 800);   // 等系统把这条链路的门户标记稳定下来再开
  }

  /** 网关已经放行、系统却还没认的时候，请系统立刻重测一次。
   *
   *  为什么需要它：本机的 NetworkMonitor 把链路判成 captive 之后，要等退避周期
   *  （实测 600 秒）才会再验。用户登录成功到面板变"在线"之间隔着这 10 分钟，
   *  这期间面板只能照实说"需要登录"，用户就会反复点登录——每次窗口闪一下。
   *
   *  做的事只有一个：**报告"网关已经放行"、请系统立刻重测**，不替系统下结论。
   *  - 只有 probeSaysOpen 判断「网关已经放行」才发；它拿不到结论（超时/异常）就不发；
   *  - 必须传 true。2026-12-17 反编译本机 `ConnectivityService.handleReportNetworkConnectivity`
   *    证实：`if (z == nai.isValidated()) return;`——未验证时传 false 与当前状态相同，
   *    系统直接返回、一次 forceReevaluation 都不会发生（实测连发 3 次 CAPTIVE_PORTAL 纹丝不动）。
   *    传 true = 报告"探针确认这条链路能上网"，系统才跑 NetworkMonitor.forceReevaluation，
   *    VALIDATED 仍由系统验证后给出。这与系统 CaptivePortalLogin 登录成功后的调用一致；
   *  - 15 秒最多一次，且同一时刻只允许一轮，不会变成连续轰炸。
   */
  private static void askSystemToRecheck(final Network link) {
    if (link == null) return;
    long now = android.os.SystemClock.elapsedRealtime();
    if (now - lastRecheckAt < RECHECK_MIN_GAP_MS) return;
    if (!rechecking.compareAndSet(false, true)) return;
    lastRecheckAt = now;
    new Thread(new Runnable() {
      @Override public void run() {
        try {
          if (!probeSaysOpen(link)) return;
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

  /** 在指定链路上判断「网关是否已经放行」——只用于决定要不要请系统重测，
   *  **不是**替系统宣布通过（关窗只认 VALIDATED）。
   *
   *  为什么不再固定探 gstatic：2026-12-17 00:59 现场——校园网登录成功后百度直通 200，
   *  gstatic 的 generate_204 在国内校园网常拿不到 204（被 DNS/网关挡），
   *  于是重测请求一次也发不出去，系统一直停在 CAPTIVE_PORTAL，面板一直写
   *  「门户认证中」，用户点进去还只看到百度。现在与门户浏览器同一条判据：
   *   - 起点优先用系统配置的 captive_portal_http_url，没有就用 baidu；
   *   - 204 → 已放行；跨站 3xx → 被带到登录页（还在拦）；
   *   - 200 → 查同一站点的 favicon：回 HTML 说明是网关替换，回图片才算正常；
   *   - 其余/异常一律「不知道」→ 不发请求。 */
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

  private static String openPortalBrowser(Network network) {
    // 不能再用 CAPTIVE_PORTAL 能力位当开门条件：那只是系统验证结果的瞬时快照，
    // 用户点"网页登录"到这里隔了 1～2 秒（还可能正撞上系统重验），那一刻能力位经常是空的。
    // 按它拦人，用户看到的就是"点了没反应 / 提示已不需要登录"，而网关其实还在拦。
    // 判据只留"这条网络还在"，门户到底有没有，交给浏览器里的探测去回答。
    if (network == null) return "该链路已断开，请刷新后重试";
    NetworkCapabilities nc = cm.getNetworkCapabilities(network);
    if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
      return "该链路已断开，请刷新后重试";
    }
    // 系统已经验证通过：这条路能上网，没有可登录的东西。
    // 以前不判这一条，窗口照开，浏览器里的探针立刻回 204、两次确认后自己关掉，
    // 用户看到的就是"点登录，闪一下，什么都没发生"（2026-12-07 17:21 的现场）。
    // VALIDATED 不是瞬时快照里那种模棱两可的位：它只由系统验证给出，为真就是真通过。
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
    // 起点不能用 gstatic：那是对外可通的地址，校园网关常常直接放行（回 204），
    // 于是系统认为"有门户"、这里却判成"没门户"。国内大站被拦的概率高得多。
    // 但放行同样会发生（第二次打开时百度可能直接通），所以浏览器侧不把"起点自己
    // 回 200"当登录页，另行证伪；这里只负责把候选地址递过去，判定权在那边。
    String result = runArgs("/system/bin/am", "start", "--user", "current",
        "-n", "dualwifi.portal/.PortalActivity", "-a", "dualwifi.portal.OPEN",
        "--el", "networkHandle", Long.toString(network.getNetworkHandle()), "--es", "probeUrl", probe);
    if (launched(result)) return "已请求打开内置门户浏览器";
    // 打不开最常见的原因不是"没装"，而是升级后旧包还占着包名 / 开机时装包失败了。
    // 这里补一次覆盖安装再重试，别让用户对着"请确认已安装独立 APK"无从下手。
    log("portal activity launch failed: " + result.trim());
    if (installPortalApk() && launched(result = runArgs("/system/bin/am", "start", "--user", "current",
        "-n", "dualwifi.portal/.PortalActivity", "-a", "dualwifi.portal.OPEN",
        "--el", "networkHandle", Long.toString(network.getNetworkHandle()), "--es", "probeUrl", probe))) {
      return "已更新门户浏览器并打开";
    }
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
      return "系统此时没有把这条链路标为待登录，请改用网页登录（内置浏览器）";
    }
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

  /** 记录副链这一轮的结论，然后交给 publish() 落盘。
   *
   *  签名保持四个参数是为了不动 30 多个调用点；但语义已经变了：
   *  这里只**记录**，不负责序列化。serialize 只有 publish() 一处。
   *
   *  为什么非要把这两件事分开：原来每个调用点都自己拼一份 JSON，
   *  于是"副链是否已验证"这种事实在不同路径上被写成不同的样子——
   *  有的写进 state，有的干脆没写，面板只能靠猜。现在所有事实都是守护的
   *  静态字段，publish() 一次性读出来，读方不需要推断任何东西。 */
  private static void writeStatus(String state, String ssid, int band, String note) {
    lastState = state; lastSsid = ssid; lastBand = band; lastNote = note;
    publish();
  }

  /** 状态稳定时的最小落盘间隔。旧写法每 2 秒巡检都重写一遍几乎相同的
   *  status.json（建 JSON + 写临时文件 + rename），一天上万次；现在内容不变时
   *  只按这个周期补写一次主网确认时间。变化永远立刻写，不受它限制。 */
  private static final long PUBLISH_REFRESH_MS = 60_000L;
  /** 上次真正落盘的状态内容签名（不含 ts 字段）。 */
  private static String lastPublishedSig = "";
  /** 顶层 ts 的含义是"这份快照最后一次状态变化"：只在签名变化时前进。 */
  private static long lastStatusChangedAt = 0L;
  private static long lastPublishedAt = 0L;

  /** status.json 的唯一序列化点。
   *
   *  契约（详见 `文档/状态契约.md`）：
   *    schema            结构版本，字段语义一变就要 +1
   *    ts                这份快照最后一次状态变化的时间（不是心跳），内容不变就不前进
   *    phase             副链状态机的阶段，只描述"在做什么"，不描述"连上没有"
   *    primaryLink       {present,ssid,band,bssid,validated,portal,ts}
   *    secondaryLink     {present,ssid,band,bssid,targetBssid,validated,portal}
   *
   *  读方一律读这些**显式字段**，不许再从 phase 反推。反过来，
   *  平铺的 state/ssid/band/primary/primaryBand… 只留给 v1.12 及以前的面板，
   *  它们不再更新语义，v1.14 删除。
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

  /** 通知栏里永远只有一条模块通知，所有状态共用一个 tag。
   *
   *  `cmd notification post` 的通知 id 恒为 2020，唯一键是 (pkg, id, tag)——tag 不同就是
   *  不同通知，互不覆盖。早先每个语义各占一个 tag（up/hint/portal/fail/heal/spill），
   *  于是"双WiFi已连接""双WiFi需要登录""5G 信号偏弱"三行并排挂着，谁也不退场；
   *  实测本机（Android 16 / ZUI）的 `cmd notification` 根本没有 cancel 子命令，post 也没有
   *  超时参数，发出去就撤不回来，只能用户手划。所以唯一根治办法是共用一个 tag：
   *  后一条就地覆盖前一条，通知栏里永远只有"现在是什么状态"。
   *
   *  代价是同一时刻只能表达一件事——这本来就是通知栏该有的样子。 */
  private static final String NOTIFY_TAG = "dualwifi";

  /** 需要人工介入时才发通知；由调用方保证只在状态切换时调用，否则会重复提醒。
   *  label 只用于日志区分来源，真正写进通知栏的 tag 一律是 NOTIFY_TAG。 */
  private static void notifyOnce(final String label, final String title, final String text) {
    if (!NOTIFY) return;
    // 通知必须异步：它要走 su 2000 降权（root 直发会被系统丢弃），而 su 有可能不返回。
    // 2026-11-28 20:22:50 就卡在这里——第二条链路刚建成，发"双WiFi已连接"时命令没回来，
    // 主循环永久停在那一行，之后 3 小时日志不写、掉线也不重连。
    // 但"异步"不等于"可以乱序或丢最新"：早先的写法是上一条没发完就直接丢弃这一条，
    // 结果"已断开"被丢掉、"已连接"随后发出，通知栏开始说谎。现在改成只保留最新一条待发：
    // 正在发的照发，发完立刻接着发最新的，中间的旧状态被覆盖掉——不积压、不丢最终状态。
    notifyPending.set(new String[] {label, title, text});
    if (!notifying.compareAndSet(false, true)) return;
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        while (true) {
          String[] job = notifyPending.getAndSet(null);
          if (job != null) {
            try {
              CommandResult viaShell = runArgsResult("su", "2000", "-c",
                  "cmd notification post -t " + shellQuote(job[1]) + " "
                      + NOTIFY_TAG + " " + shellQuote(job[2]));
              if (viaShell.exitCode == 0) { log("notify " + job[0] + " via shell"); continue; }
              // 降权不可用时退回 root 直发：本机不会留在通知栏，但至少会弹一下，不能静默失败。
              CommandResult viaRoot = runArgsResult("cmd", "notification", "post", "-t", job[1], NOTIFY_TAG, job[2]);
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

  /** 清掉旧版本留下的多条通知。
   *
   *  旧版每个语义一个 tag，那些通知已经在通知栏里了；本机 `cmd notification` 没有 cancel，
   *  程序化撤销只有 `snooze` 一条路（推到很远的将来，通知栏里就看不见了）。
   *  只处理壳包名下的 dualwifi*，且跳过当前的统一 tag —— 不能把自己刚发的状态通知也藏了。
   *  解析失败直接放弃：清理是锦上添花，绝不能影响建链。 */
  private static void retireLegacyNotifications() {
    Thread worker = new Thread(new Runnable() {
      @Override public void run() {
        try {
          String out = runArgs("su", "2000", "-c", "cmd notification list");
          for (String raw : out.split("\n")) {
            String key = raw.trim();
            String[] f = key.split("\\|");
            // 0|com.android.shell|2020|dualwifi_up|2000
            if (f.length < 5 || !"com.android.shell".equals(f[1])) continue;
            String tag = f[3];
            if (!tag.startsWith("dualwifi") || NOTIFY_TAG.equals(tag)) continue;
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
  /** ageMs = 这条扫描结果离现在多久（-1 = 系统没给，别当成"新鲜"）。freq = 频点（MHz），
   *  发单窗口内的补扫靠它做「只扫目标那一个信道」的定向扫描。 */
  static final class Scan { String ssid; String bssid; int band; int freq; int rssi; long ageMs = -1; }
  static final class Candidate { String ssid; String bssid; int band; int freq; int rssi; long ageMs = -1; boolean noPortal; boolean pinned; }
}
