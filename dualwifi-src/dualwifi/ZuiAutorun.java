package dualwifi;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;

/**
 * ZUI（联想拯救者）自启管理白名单适配：把模块自带门户应用加入系统自启白名单。
 *
 * 背景：守护用 am start-foreground-service 拉起 dualwifi.portal/.StatusService 维持常驻通知，
 * 但 ZUI 的 ZuiAmAutoRunManager 会按自启白名单拦掉来自 com.android.shell 的拉起
 * （日志 isAllowStart not allow start callingPackage = com.android.shell targetPackage = dualwifi.portal）。
 * 系统通过 zuisecurity 服务提供 getAutorunWhiteList / setAutorunWhiteList；列表包含目标包即放行。
 *
 * 只在存在 zuisecurity 服务的 ROM（ZUI）上生效：其它系统 getService 返回 null，直接跳过。
 * 全部通过反射访问隐藏接口，不引入编译期依赖；任何异常吞掉只回状态字符串，绝不影响主流程。
 * 卸载/还原由 service.sh restore 调用 dualwifi.ZuiAutorun remove 把本包从白名单移除。
 */
public final class ZuiAutorun {
  static final String PORTAL = "dualwifi.portal";
  private static final String SERVICE = "zuisecurity";

  private ZuiAutorun() { }

  /** 把门户应用加入 ZUI 自启白名单（幂等）。
   *  返回：present 已在白名单 / added 本次已加入 / non-zui 无该服务 /
   *  err:异常名 失败（调用方按需重试）。 */
  public static String ensure() {
    return update(true);
  }

  /** 从 ZUI 自启白名单移除门户应用（卸载/还原用；幂等）。
   *  返回：absent 不在白名单 / removed 本次已移除 / non-zui / err:异常名。 */
  public static String remove() {
    return update(false);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static String update(boolean add) {
    exemptHiddenApi();
    try {
      Class<?> sm = Class.forName("android.os.ServiceManager");
      Object binder = sm.getMethod("getService", String.class).invoke(null, SERVICE);
      if (binder == null) return "non-zui";
      Class<?> stub = Class.forName("android.app.IZuiSecurityService$Stub");
      Object svc = stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
          .invoke(null, binder);
      Class<?> iface = Class.forName("android.app.IZuiSecurityService");
      List list = (List) iface.getMethod("getAutorunWhiteList").invoke(svc);
      if (list == null) list = new ArrayList();
      boolean has = list.contains(PORTAL);
      if (add) {
        if (has) return "present";
        List next = new ArrayList(list);
        next.add(PORTAL);
        iface.getMethod("setAutorunWhiteList", List.class).invoke(svc, next);
        return "added";
      }
      if (!has) return "absent";
      List next = new ArrayList(list);
      while (next.remove(PORTAL)) { }
      iface.getMethod("setAutorunWhiteList", List.class).invoke(svc, next);
      return "removed";
    } catch (Throwable t) {
      return "err:" + unwrap(t).getClass().getSimpleName();
    }
  }

  private static Throwable unwrap(Throwable t) {
    if (t instanceof InvocationTargetException) {
      Throwable c = ((InvocationTargetException) t).getTargetException();
      if (c != null) return c;
    }
    return t;
  }

  private static void exemptHiddenApi() {
    try {
      Class<?> vm = Class.forName("dalvik.system.VMRuntime");
      Object rt = vm.getMethod("getRuntime").invoke(null);
      vm.getMethod("setHiddenApiExemptions", String[].class).invoke(rt, (Object) new String[] {"L"});
    } catch (Throwable ignore) { }
  }

  public static void main(String[] args) {
    String cmd = args.length > 0 ? args[0] : "ensure";
    String out = "remove".equals(cmd) ? remove() : ensure();
    System.out.println("zui_autorun=" + out);
  }
}
