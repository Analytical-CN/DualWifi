package probe;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.MacAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Handler;
import android.os.Looper;

/**
 * 一次性验证程序，不参与模块运行。
 * 目的只有一个：用同一个请求参数，分别在 uid 0 和 uid 2000 下发起建链，
 * 看系统是否因为发起者身份不同而接受/丢弃。跑完即可删除。
 */
public class ReqProbe {

  public static void main(String[] args) {
    Looper.prepare();
    final String ssid = args.length > 0 ? args[0] : "WHUT-DORM";
    String bssidArg = args.length > 1 ? args[1] : "";
    final int band = args.length > 2 ? Integer.parseInt(args[2]) : 1;
    final String bssid = bssidArg.isEmpty() ? null : bssidArg;
    final Handler h = new Handler(Looper.myLooper());
    final long t0 = android.os.SystemClock.elapsedRealtime();

    try {
      Class<?> at = Class.forName("android.app.ActivityThread");
      Object thread = at.getMethod("systemMain").invoke(null);
      Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
      ConnectivityManager cm =
          (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);

      WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder();
      b.setSsid(ssid);
      b.setBand(band);
      if (bssid != null) b.setBssid(MacAddress.fromString(bssid));

      NetworkRequest req = new NetworkRequest.Builder()
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
          .setNetworkSpecifier(b.build())
          .build();

      p("start uid=" + android.os.Process.myUid()
          + " ssid=" + ssid + " bssid=" + (bssid == null ? "(none)" : bssid) + " band=" + band);

      cm.requestNetwork(req, new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) {
          p("AVAILABLE after " + (android.os.SystemClock.elapsedRealtime() - t0) + "ms " + n);
          h.postDelayed(new Runnable() {
            @Override public void run() { p("end"); System.exit(0); }
          }, 3000);
        }
        @Override public void onUnavailable() {
          p("UNAVAILABLE after " + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
          System.exit(0);
        }
        @Override public void onLost(Network n) { p("LOST " + n); }
      }, h);

      h.postDelayed(new Runnable() {
        @Override public void run() { p("TIMEOUT 45s"); System.exit(0); }
      }, 45000);

      Looper.loop();
    } catch (Throwable t) {
      p("ERR " + t);
    }
  }

  private static void p(String s) {
    System.out.println("PROBE " + s);
    System.out.flush();
  }
}
