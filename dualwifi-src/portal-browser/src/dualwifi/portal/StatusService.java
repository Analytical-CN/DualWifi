package dualwifi.portal;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * 常驻状态通知服务（前台服务）：像常驻应用那样持有一条 ongoing 通知，滑不掉、清除全部也留；
 * 进程被系统回收后由 START_STICKY 拉起并恢复通知。守护用 `am start-foreground-service`
 * 启动或就地更新（只改 title/text，不重建通知、不重复响铃）。
 */
public final class StatusService extends Service {
  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    String title = intent == null ? null : intent.getStringExtra("title");
    String text = intent == null ? null : intent.getStringExtra("text");
    if (title == null || title.isEmpty()) title = "双频并联";
    if (text == null) text = "正在工作";
    try {
      Notification n = StatusNotifier.buildNotification(this, title, text);
      startForeground(StatusNotifier.ID, n);
    } catch (Throwable t) {
      android.util.Log.w("PortalStatus", "foreground notify failed: " + t.getClass().getSimpleName());
    }
    return START_STICKY;
  }

  @Override public IBinder onBind(Intent intent) { return null; }
}
