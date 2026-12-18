package com.feedbooster.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** 开机/更新后尝试拉起前台服务；未配置令牌时不启动。 */
public final class BootReceiver extends BroadcastReceiver {
  @Override public void onReceive(Context context, Intent intent) {
    if (context == null || intent == null) return;
    String action = intent.getAction();
    if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
        && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
        && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
      return;
    }
    if (!TunnelService.hasToken(context)) return;
    try {
      Intent i = new Intent(context, TunnelService.class);
      if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i);
      else context.startService(i);
    } catch (Throwable t) {
      Log.w("FeedBooster", "boot start failed: " + t.getClass().getSimpleName());
    }
  }
}
