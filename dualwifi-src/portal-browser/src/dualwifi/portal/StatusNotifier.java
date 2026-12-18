package dualwifi.portal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 模块状态常驻通知：守护（root）每次状态变化广播一次，这里用模块自己的应用身份发一条
 * ongoing 通知（setOngoing(true)）。
 *  - ongoing：通知栏里不能被划掉（和常驻应用/服务应用的通知一样），不再需要"被划掉后轮询补回"；
 *  - 通知由 system_server 持有：本进程发完即可退出，不常驻进程、也不用前台服务；
 *  - onlyAlertOnce：状态更新就地覆盖，不重复响铃/弹横幅。
 * 只接受持有 DUMP 权限（system/root）的发送方（清单里声明），普通应用无法伪造。
 */
public final class StatusNotifier extends BroadcastReceiver {
  static final String ACTION = "dualwifi.portal.STATUS";
  static final String TAG = "dualwifi";
  static final int ID = 2020;
  static final String CHANNEL = "dualwifi-status";

  @Override public void onReceive(Context context, Intent intent) {
    if (intent == null || !ACTION.equals(intent.getAction())) return;
    String title = intent.getStringExtra("title");
    String text = intent.getStringExtra("text");
    if (title == null || title.isEmpty()) title = "双频并联";
    if (text == null) text = "";
    NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm == null) return;
    try {
      nm.notify(TAG, ID, buildNotification(context, title, text));
    } catch (Throwable t) {
      android.util.Log.w("PortalStatus", "notify failed: " + t.getClass().getSimpleName());
    }
  }

  /** 通知本体唯一构造点：接收器（兜底）与前台服务共用。ongoing + onlyAlertOnce。 */
  static Notification buildNotification(Context context, String title, String text) throws Throwable {
    NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm != null && Build.VERSION.SDK_INT >= 26) {
      NotificationChannel ch = new NotificationChannel(
          CHANNEL, "双频并联状态", NotificationManager.IMPORTANCE_LOW);
      ch.setDescription("双链路当前状态（常驻）");
      ch.setShowBadge(false);
      ch.setSound(null, null);
      nm.createNotificationChannel(ch);
    }
    Notification.Builder b = Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
    b.setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(new Notification.BigTextStyle().bigText(text))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setVisibility(Notification.VISIBILITY_PUBLIC);
    PendingIntent launch = managerIntent(context);
    if (launch != null) b.setContentIntent(launch);
    return b.build();
  }

  /** 点通知回到管理器（面板所在），与 PortalActivity 收窗回面板同一套已知包名。 */
  private static PendingIntent managerIntent(Context context) {
    try {
      String[] pkgs = {"com.sukisu.ultra", "com.rifsxd.ksunext", "me.weishu.kernelsu",
          "com.dergoogler.mmrl", "com.dergoogler.mmrl.wx"};
      for (String pkg : pkgs) {
        Intent it = context.getPackageManager().getLaunchIntentForPackage(pkg);
        if (it != null) {
          it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
          int flags = PendingIntent.FLAG_UPDATE_CURRENT;
          if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
          return PendingIntent.getActivity(context, 0, it, flags);
        }
      }
    } catch (Throwable ignore) { }
    return null;
  }
}
