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
 * 系统门户登录窗的"默认打开方式"切换。
 *
 * 系统 ConnectivityService 发的是隐式 intent {@code android.net.conn.CAPTIVE_PORTAL}
 * （+ CATEGORY_DEFAULT，不带包名），由包管理器按默认打开方式解析；处理者因 ROM 而异，
 * 不能写死成某个包名。
 * 入口别名 PortalEntry 在 manifest 里默认 enabled=false；Android 16 起
 * android:priority 被按 0 处理，两个处理者并存只会弹选择器，无法靠优先级胜出。
 * 故接管时由 root 调隐藏接口 IPackageManager.addPreferredActivity 把我们的别名写为首选，
 * 交还时停用别名并清掉首选。系统门户包全程启用，随时可切回。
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
    // 先清掉已写入的首选，避免同一 filter 重复累积。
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
