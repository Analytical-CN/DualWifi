package dualwifi;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ResolveInfo;
import android.os.IBinder;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 系统门户登录窗的“默认打开方式”切换。
 *
 * 系统 ConnectivityService.startCaptivePortalAppInternal 发的是**隐式** intent
 * {@code android.net.conn.CAPTIVE_PORTAL}（+ CATEGORY_DEFAULT，不带包名），由包管理器
 * 按默认打开方式解析。AOSP 默认只有 com.android.captiveportallogin 声明它；vivo 等
 * ROM 可能换成自己的门户/浏览器，所以不能把处理者写死成某个包名。
 *
 * 应用侧在 manifest 里声明一个 enabled=false 的入口别名 PortalEntry。Android 16 实测
 * activity intent-filter 的 android:priority 会被系统按 0 处理，两个处理者并存时
 * 只会弹选择器（ResolverActivity），不能靠优先级自动胜出。所以模块接管时由 root
 * 调隐藏接口 IPackageManager.addPreferredActivity，把“首选 Activity”写成我们的别名；
 * 交还系统时停用别名并清掉我们的首选。系统门户包全程保持启用，随时可以切回，
 * 也不再依赖“整包禁用某个联想 ROM 的包名”。
 */
final class PortalRouting {
  private PortalRouting() {}

  static final String ACTION_CAPTIVE_PORTAL = "android.net.conn.CAPTIVE_PORTAL";
  static final String PORTAL_PACKAGE = "dualwifi.portal";
  static final String ENTRY_CLASS = "dualwifi.portal.PortalEntry";
  static final String ENTRY_COMPONENT = PORTAL_PACKAGE + "/" + ENTRY_CLASS;
  /** 系统默认处理者的候选 match 值（ACTION + CATEGORY_DEFAULT）：ResolveInfo.match。 */
  private static final int DEFAULT_MATCH = 0x108000;

  /** 当前系统会把门户 intent 交给谁；返回 "pkg/cls"，解析不到返回空串。 */
  static String currentHandler(Context ctx) {
    try {
      Intent intent = new Intent(ACTION_CAPTIVE_PORTAL);
      intent.addCategory(Intent.CATEGORY_DEFAULT);
      ResolveInfo ri = ctx.getPackageManager().resolveActivity(intent, 0);
      if (ri == null || ri.activityInfo == null) return "";
      return ri.activityInfo.packageName + "/" + ri.activityInfo.name;
    } catch (Throwable t) {
      return "";
    }
  }

  /** 写入首选 Activity：系统门户 intent 直接落到我们的入口别名。
   *  前提：别名已通过 pm enable 启用（否则候选列表里没有我们）。 */
  static void preferOurs(Context ctx) throws Exception {
    Intent intent = new Intent(ACTION_CAPTIVE_PORTAL);
    intent.addCategory(Intent.CATEGORY_DEFAULT);
    List<ResolveInfo> candidates = ctx.getPackageManager().queryIntentActivities(intent, 0);
    if (candidates == null || candidates.isEmpty()) {
      throw new IllegalStateException("no captive portal handler");
    }
    List<ComponentName> set = new ArrayList<>();
    int match = 0;
    boolean hasOurs = false;
    ComponentName ours = new ComponentName(PORTAL_PACKAGE, ENTRY_CLASS);
    for (ResolveInfo ri : candidates) {
      if (ri.activityInfo == null) continue;
      ComponentName cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);
      set.add(cn);
      if (ours.equals(cn)) hasOurs = true;
      if (match == 0 && ri.match != 0) match = ri.match;
    }
    if (!hasOurs) throw new IllegalStateException("portal entry not enabled");
    if (match == 0) match = DEFAULT_MATCH;

    Object pm = packageManager();
    Class<?> ipm = Class.forName("android.content.pm.IPackageManager");
    // 先清掉我们以前写入的首选，避免同一 filter 重复累积。
    clearPreferred(ipm, pm);
    IntentFilter filter = new IntentFilter(ACTION_CAPTIVE_PORTAL);
    filter.addCategory(Intent.CATEGORY_DEFAULT);
    boolean invoked = false;
    for (Method m : ipm.getDeclaredMethods()) {
      if (!"addPreferredActivity".equals(m.getName())) continue;
      Class<?>[] types = m.getParameterTypes();
      if (types.length < 4) continue;
      Object[] args = new Object[types.length];
      args[0] = filter;
      args[1] = match;
      args[2] = set.toArray(new ComponentName[0]);
      args[3] = ours;
      boolean ok = true;
      for (int i = 4; i < types.length; i++) {
        if (types[i] == int.class) args[i] = 0;              // userId = 0（当前用户）
        else if (types[i] == boolean.class) args[i] = false; // 仅当前用户，不写“上一个用户”
        else { ok = false; break; }
      }
      if (!ok) continue;
      m.invoke(pm, args);
      invoked = true;
      break;
    }
    if (!invoked) throw new IllegalStateException("addPreferredActivity unavailable");
  }

  /** 去掉我们写入的首选 Activity（调用方负责停用别名）。 */
  static void releaseOurs() throws Exception {
    Object pm = packageManager();
    clearPreferred(Class.forName("android.content.pm.IPackageManager"), pm);
  }

  private static void clearPreferred(Class<?> ipm, Object pm) throws Exception {
    Method clear = ipm.getMethod("clearPackagePreferredActivities", String.class);
    clear.invoke(pm, PORTAL_PACKAGE);
  }

  private static Object packageManager() throws Exception {
    Class<?> sm = Class.forName("android.os.ServiceManager");
    IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "package");
    if (binder == null) throw new IllegalStateException("package service unavailable");
    Class<?> stub = Class.forName("android.content.pm.IPackageManager$Stub");
    return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
  }
}
