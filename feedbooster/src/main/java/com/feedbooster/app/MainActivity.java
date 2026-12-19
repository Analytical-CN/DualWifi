package com.feedbooster.app;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/** FeedBooster：在本机运行多路径隧道服务端的配置与状态页面。 */
public final class MainActivity extends Activity {
  private static final int C_BG = 0xFFF3F5F9;
  private static final int C_SOFT = 0xFFF3F5F9;
  private static final int C_CARD = 0xFFFFFFFF;
  private static final int C_STROKE = 0xFFE2E8F1;
  private static final int C_TEXT = 0xFF162033;
  private static final int C_SUB = 0xFF5E6D85;
  private static final int C_ACCENT = 0xFF2457D6;
  private static final int C_OK = 0xFF12805C;
  private static final int C_STOP = 0xFF8A97AB;
  private static final int C_ERR = 0xFFC0392B;

  private final Handler handler = new Handler(Looper.getMainLooper());
  private TextView tvState;
  private TextView tvMeta;
  private TextView tvAddr;
  private TextView tvLog;
  private TextView tvTokenHint;
  private TextView tvError;
  private EditText portEdit;
  private EditText tokenEdit;

  private final Runnable refreshTask = new Runnable() {
    @Override public void run() {
      refresh();
      handler.postDelayed(this, 1200L);
    }
  };

  @Override protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    Window w = getWindow();
    w.setStatusBarColor(C_BG);
    if (Build.VERSION.SDK_INT >= 23) {
      w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
    }
    setContentView(buildUi());

    SharedPreferences p = TunnelService.prefs(this);
    int savedPort = p.getInt(TunnelService.KEY_PORT, TunnelService.DEFAULT_PORT);
    if (savedPort < TunnelService.MIN_PORT || savedPort > TunnelService.MAX_PORT) {
      savedPort = TunnelService.DEFAULT_PORT;
    }
    portEdit.setText(String.valueOf(savedPort));

    refresh();
    if (TunnelService.hasToken(this) && !TunnelService.isRunning()) {
      TunnelService.start(this, savedPort, null);
    }
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      try {
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
      } catch (Throwable ignore) { }
    }
  }

  @Override protected void onResume() {
    super.onResume();
    handler.removeCallbacks(refreshTask);
    handler.post(refreshTask);
  }

  @Override protected void onPause() {
    handler.removeCallbacks(refreshTask);
    super.onPause();
  }

  private View buildUi() {
    ScrollView scroll = new ScrollView(this);
    scroll.setFillViewport(true);
    scroll.setBackgroundColor(C_BG);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(20), dp(22), dp(20), dp(28));
    scroll.addView(root, new ScrollView.LayoutParams(
        ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

    TextView title = new TextView(this);
    title.setText("FeedBooster");
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setTextColor(C_TEXT);
    root.addView(title);

    TextView sub = new TextView(this);
    sub.setText("多路径隧道服务端 · 让双 Wi-Fi 设备的两条链路同时可用");
    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    sub.setTextColor(C_SUB);
    sub.setPadding(0, dp(4), 0, dp(18));
    root.addView(sub);

    // 状态卡片
    LinearLayout statusCard = card();
    TextView stLabel = caption("运行状态");
    statusCard.addView(stLabel);
    tvState = new TextView(this);
    tvState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    tvState.setTypeface(Typeface.DEFAULT_BOLD);
    tvState.setTextColor(C_STOP);
    tvState.setPadding(0, dp(2), 0, dp(4));
    statusCard.addView(tvState);
    tvMeta = new TextView(this);
    tvMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    tvMeta.setTextColor(C_TEXT);
    statusCard.addView(tvMeta);
    tvAddr = new TextView(this);
    tvAddr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    tvAddr.setTextColor(C_SUB);
    tvAddr.setPadding(0, dp(8), 0, 0);
    tvAddr.setTypeface(Typeface.MONOSPACE);
    statusCard.addView(tvAddr);
    root.addView(statusCard);

    // 支持开发卡片（醒目，置于状态卡与配置卡之间）
    root.addView(buildDonateCard());

    // 配置卡片
    LinearLayout configCard = card();
    configCard.addView(caption("监听端口（1024–65535）"));
    portEdit = new EditText(this);
    portEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
    portEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    portEdit.setTextColor(C_TEXT);
    portEdit.setSingleLine(true);
    configCard.addView(portEdit);

    configCard.addView(caption("访问令牌（只保存在本机）"));
    tokenEdit = new EditText(this);
    tokenEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    tokenEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    tokenEdit.setTextColor(C_TEXT);
    tokenEdit.setSingleLine(true);
    configCard.addView(tokenEdit);

    tvTokenHint = new TextView(this);
    tvTokenHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    tvTokenHint.setTextColor(C_SUB);
    tvTokenHint.setPadding(0, dp(2), 0, dp(8));
    configCard.addView(tvTokenHint);

    tvError = new TextView(this);
    tvError.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    tvError.setTextColor(C_ERR);
    tvError.setVisibility(View.GONE);
    configCard.addView(tvError);

    LinearLayout buttons = new LinearLayout(this);
    buttons.setOrientation(LinearLayout.HORIZONTAL);
    buttons.setPadding(0, dp(10), 0, 0);

    Button save = new Button(this);
    save.setText("保存并启动");
    save.setAllCaps(false);
    save.setTextColor(0xFFFFFFFF);
    save.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    save.setTypeface(Typeface.DEFAULT_BOLD);
    save.setBackground(roundRect(C_ACCENT, 0, 12));
    save.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { saveAndStart(); }
    });
    LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(48), 1f);
    lp1.setMargins(0, 0, dp(6), 0);
    buttons.addView(save, lp1);

    Button stop = new Button(this);
    stop.setText("停止服务");
    stop.setAllCaps(false);
    stop.setTextColor(C_TEXT);
    stop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
    stop.setBackground(roundRect(C_CARD, C_STROKE, 12));
    stop.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { stopService(); }
    });
    LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(48), 1f);
    lp2.setMargins(dp(6), 0, 0, 0);
    buttons.addView(stop, lp2);
    configCard.addView(buttons);
    root.addView(configCard);

    // 日志卡片
    LinearLayout logCard = card();
    logCard.addView(caption("最近日志"));
    tvLog = new TextView(this);
    tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    tvLog.setTextColor(0xFF334155);
    tvLog.setTypeface(Typeface.MONOSPACE);
    tvLog.setLineSpacing(dp(2), 1f);
    tvLog.setPadding(0, dp(4), 0, 0);
    logCard.addView(tvLog);
    root.addView(logCard);

    // 关于卡片：hero + 分组行（版式框架同模块面板关于卡，视觉沿用本页卡片体系）
    root.addView(buildAboutCard());

    return scroll;
  }

  /** 关于卡片：图标 + 名称 + 版本 + 一句说明，下面按「开发者 / 项目信息 / 致谢」分组。 */
  private LinearLayout buildAboutCard() {
    LinearLayout card = card();

    ImageView icon = new ImageView(this);
    icon.setImageResource(R.drawable.ic_launcher);
    icon.setContentDescription("FeedBooster 图标");
    LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(56), dp(56));
    ilp.gravity = Gravity.CENTER_HORIZONTAL;
    ilp.setMargins(0, dp(4), 0, dp(8));
    card.addView(icon, ilp);

    TextView title = new TextView(this);
    title.setText("FeedBooster");
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setTextColor(C_TEXT);
    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    tlp.gravity = Gravity.CENTER_HORIZONTAL;
    card.addView(title, tlp);

    String ver = appVersion();
    if (!ver.isEmpty()) {
      TextView verTv = new TextView(this);
      verTv.setText("v" + ver);
      verTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
      verTv.setTextColor(C_SUB);
      verTv.setPadding(0, dp(2), 0, 0);
      LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
      vlp.gravity = Gravity.CENTER_HORIZONTAL;
      card.addView(verTv, vlp);
    }

    TextView tag = new TextView(this);
    tag.setText("多路径隧道服务端 · 让两条链路同时可用");
    tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    tag.setTextColor(C_SUB);
    tag.setPadding(0, dp(3), 0, dp(12));
    LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    glp.gravity = Gravity.CENTER_HORIZONTAL;
    card.addView(tag, glp);

    View divider = new View(this);
    divider.setBackgroundColor(C_STROKE);
    card.addView(divider, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

    aboutGroup(card, "开发者");
    card.addView(aboutItem("Analytical_CN", "项目发起人 · 守护逻辑 / 面板", null));

    aboutGroup(card, "项目信息");
    card.addView(aboutItem("GitHub 仓库", "github.com/Analytical-CN/DualWifi",
        "https://github.com/Analytical-CN/DualWifi"));
    card.addView(aboutItem("问题反馈", "在仓库提交 Issue，附机型与复现步骤",
        "https://github.com/Analytical-CN/DualWifi/issues"));
    card.addView(aboutItem("开源许可", "AGPL-3.0 · 点按查看许可全文",
        "https://github.com/Analytical-CN/DualWifi/blob/main/LICENSE"));
    card.addView(aboutRow("支持开发", "如果它帮到了你 · 点按查看收款码", new Runnable() {
      @Override public void run() { showDonateDialog(); }
    }));

    aboutGroup(card, "致谢");
    card.addView(aboutItem("hev-socks5-tunnel", "TUN 转发组件 · MIT（客户端侧）", null));

    TextView note = new TextView(this);
    note.setText("令牌与配置只保存在本机，安装包不内置任何服务器地址或令牌；把客户端的隧道服务器地址设为上方本机地址、端口与令牌保持一致即可。"
        + " 服务以常驻通知前台服务运行，系统回收后自动恢复。\n\n"
        + "本应用作为网络服务运行时，对应源码见 github.com/Analytical-CN/DualWifi（AGPL-3.0 第 13 条）。"
        + "如果 FeedBooster 帮到了你，欢迎支持开发，请作者喝杯咖啡。");
    note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    note.setTextColor(C_SUB);
    note.setLineSpacing(dp(2), 1f);
    note.setPadding(0, dp(12), 0, 0);
    card.addView(note);

    return card;
  }

  private void aboutGroup(LinearLayout card, String name) {
    TextView g = new TextView(this);
    g.setText(name);
    g.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    g.setTypeface(Typeface.DEFAULT_BOLD);
    g.setTextColor(C_SUB);
    g.setPadding(dp(2), dp(14), dp(2), dp(2));
    card.addView(g);
  }

  private LinearLayout aboutItem(String title, String sub, final String url) {
    return aboutRow(title, sub, url == null ? null : new Runnable() {
      @Override public void run() { openUrl(url); }
    });
  }

  private LinearLayout aboutRow(String title, String sub, final Runnable action) {
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setPadding(dp(12), dp(10), dp(12), dp(10));
    row.setBackground(roundRect(C_SOFT, 0, 12));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, dp(6), 0, 0);
    row.setLayoutParams(lp);

    LinearLayout text = new LinearLayout(this);
    text.setOrientation(LinearLayout.VERTICAL);
    TextView t = new TextView(this);
    t.setText(title);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    t.setTypeface(Typeface.DEFAULT_BOLD);
    t.setTextColor(C_TEXT);
    TextView s = new TextView(this);
    s.setText(sub);
    s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    s.setTextColor(C_SUB);
    s.setPadding(0, dp(2), 0, 0);
    s.setLineSpacing(dp(1), 1f);
    text.addView(t);
    text.addView(s);
    row.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

    if (action != null) {
      TextView go = new TextView(this);
      go.setText("›");
      go.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
      go.setTextColor(C_SUB);
      row.addView(go);
      row.setClickable(true);
      row.setFocusable(true);
      row.setOnClickListener(new View.OnClickListener() {
        @Override public void onClick(View v) { action.run(); }
      });
    }
    return row;
  }

  /** 支持开发卡片：微信绿渐变底，左侧文字 + 右侧二维码缩略图，点按放大。 */
  private LinearLayout buildDonateCard() {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.HORIZONTAL);
    card.setGravity(Gravity.CENTER_VERTICAL);
    card.setPadding(dp(16), dp(14), dp(14), dp(14));
    GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
        new int[]{0xFF07C160, 0xFF059B4C});
    bg.setCornerRadius(dp(18));
    card.setBackground(bg);
    card.setElevation(dp(3));
    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    clp.setMargins(0, 0, 0, dp(14));
    card.setLayoutParams(clp);

    LinearLayout text = new LinearLayout(this);
    text.setOrientation(LinearLayout.VERTICAL);
    TextView t = new TextView(this);
    t.setText("支持开发");
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
    t.setTypeface(Typeface.DEFAULT_BOLD);
    t.setTextColor(Color.WHITE);
    text.addView(t);
    TextView s = new TextView(this);
    s.setText("如果 FeedBooster 对你有用，\n欢迎扫码请开发者喝杯咖啡");
    s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    s.setTextColor(0xEEFFFFFF);
    s.setPadding(0, dp(4), 0, 0);
    s.setLineSpacing(dp(2), 1f);
    text.addView(s);
    TextView hint = new TextView(this);
    hint.setText("微信扫码 · 点按放大二维码  ›");
    hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    hint.setTextColor(0xCCFFFFFF);
    hint.setPadding(0, dp(8), 0, 0);
    text.addView(hint);
    card.addView(text, new LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

    ImageView qr = new ImageView(this);
    qr.setImageResource(R.drawable.donate_qr);
    qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
    qr.setBackground(roundRect(Color.WHITE, 0, 12));
    int pad = dp(4);
    qr.setPadding(pad, pad, pad, pad);
    LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(dp(92), dp(92));
    qlp.setMargins(dp(12), 0, 0, 0);
    card.addView(qr, qlp);

    View.OnClickListener open = new View.OnClickListener() {
      @Override public void onClick(View v) { showDonateDialog(); }
    };
    card.setOnClickListener(open);
    qr.setOnClickListener(open);
    return card;
  }

  /** 点击放大收款二维码的弹窗；点任意处关闭。 */
  private void showDonateDialog() {
    final Dialog d = new Dialog(this);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    box.setGravity(Gravity.CENTER_HORIZONTAL);
    box.setPadding(dp(18), dp(18), dp(18), dp(16));
    box.setBackground(roundRect(C_CARD, 0, 20));

    TextView t = new TextView(this);
    t.setText("支持开发");
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
    t.setTypeface(Typeface.DEFAULT_BOLD);
    t.setTextColor(C_TEXT);
    box.addView(t);

    TextView s = new TextView(this);
    s.setText("微信扫码，或截屏后在微信里长按识别");
    s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    s.setTextColor(C_SUB);
    s.setPadding(0, dp(4), 0, dp(10));
    box.addView(s);

    DisplayMetrics dm = getResources().getDisplayMetrics();
    int w = (int) (dm.widthPixels * 0.80f);
    int maxH = (int) (dm.heightPixels * 0.58f);
    int imgW = w - dp(36);
    int imgH = Math.min((int) (imgW * 1.3617f), maxH);
    ImageView qr = new ImageView(this);
    qr.setImageResource(R.drawable.donate_qr);
    qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
    box.addView(qr, new LinearLayout.LayoutParams(imgW, imgH));

    TextView foot = new TextView(this);
    foot.setText("感谢支持 · Analytical_CN");
    foot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    foot.setTextColor(C_SUB);
    foot.setPadding(0, dp(8), 0, 0);
    box.addView(foot);

    box.setOnClickListener(new View.OnClickListener() {
      @Override public void onClick(View v) { d.dismiss(); }
    });

    d.setContentView(box);
    Window dw = d.getWindow();
    if (dw != null) {
      dw.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
      WindowManager.LayoutParams lp = dw.getAttributes();
      lp.width = w;
      dw.setAttributes(lp);
    }
    d.show();
  }

  private void openUrl(String url) {
    if (url == null || !url.startsWith("https://github.com/Analytical-CN/DualWifi")) return;
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (Throwable t) {
      Toast.makeText(this, "无法打开链接：" + url, Toast.LENGTH_LONG).show();
    }
  }

  private String appVersion() {
    try {
      String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
      return v == null ? "" : v;
    } catch (Throwable t) { return ""; }
  }

  private TextView caption(String s) {
    TextView tv = new TextView(this);
    tv.setText(s);
    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    tv.setTextColor(C_SUB);
    tv.setPadding(0, 0, 0, dp(4));
    return tv;
  }

  private LinearLayout card() {
    LinearLayout c = new LinearLayout(this);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setPadding(dp(16), dp(14), dp(16), dp(14));
    c.setBackground(roundRect(C_CARD, C_STROKE, 18));
    c.setElevation(dp(2));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 0, 0, dp(14));
    c.setLayoutParams(lp);
    return c;
  }

  private GradientDrawable roundRect(int fill, int stroke, float radiusDp) {
    GradientDrawable g = new GradientDrawable();
    g.setColor(fill);
    g.setCornerRadius(dp((int) radiusDp));
    if (stroke != 0) g.setStroke(dp(1), stroke);
    return g;
  }

  private int dp(int v) {
    return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
        getResources().getDisplayMetrics()));
  }

  private void saveAndStart() {
    String portText = portEdit.getText().toString().trim();
    int port;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException e) {
      showError("端口需为 1024–65535 的整数");
      return;
    }
    if (port < TunnelService.MIN_PORT || port > TunnelService.MAX_PORT) {
      showError("端口需为 1024–65535 的整数");
      return;
    }
    SharedPreferences p = TunnelService.prefs(this);
    String typed = tokenEdit.getText().toString();
    String token = typed.isEmpty() ? p.getString(TunnelService.KEY_TOKEN, "") : typed;
    if (!TunnelService.validToken(token)) {
      showError("请填写 1–128 位访问令牌（字母、数字和 . _ ~ + / = -）");
      return;
    }
    p.edit().putInt(TunnelService.KEY_PORT, port).putString(TunnelService.KEY_TOKEN, token).apply();
    tokenEdit.setText("");
    tvError.setVisibility(View.GONE);
    hideKeyboard();
    TunnelService.start(this, port, token);
    Toast.makeText(this, "已保存并启动", Toast.LENGTH_SHORT).show();
    refresh();
  }

  private void stopService() {
    try {
      stopService(new Intent(this, TunnelService.class));
      Toast.makeText(this, "已停止服务", Toast.LENGTH_SHORT).show();
    } catch (Throwable t) {
      showError("停止失败：" + t.getClass().getSimpleName());
    }
    refresh();
  }

  private void showError(String msg) {
    tvError.setText(msg);
    tvError.setVisibility(View.VISIBLE);
  }

  private void hideKeyboard() {
    try {
      InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
      if (imm != null) imm.hideSoftInputFromWindow(tokenEdit.getWindowToken(), 0);
    } catch (Throwable ignore) { }
  }

  private void refresh() {
    boolean running = TunnelService.isRunning();
    tvState.setText(running ? "● 运行中" : "● 已停止");
    tvState.setTextColor(running ? C_OK : C_STOP);

    SharedPreferences p = TunnelService.prefs(this);
    int port = running ? TunnelService.listeningPort()
        : p.getInt(TunnelService.KEY_PORT, TunnelService.DEFAULT_PORT);
    if (running) {
      tvMeta.setText("监听 0.0.0.0:" + port + " · 当前会话 " + TunnelService.sessions());
    } else {
      String err = TunnelService.lastError();
      tvMeta.setText("未运行 · 端口 " + port + (err == null || err.isEmpty() ? "" : " · " + err));
    }

    String addr = localAddresses();
    tvAddr.setText(addr.isEmpty() ? "本机地址：暂无可用 IPv4 地址" : "本机地址：\n" + addr);

    String log = TunnelService.recentLog();
    if (log == null || log.isEmpty()) {
      tvLog.setText("（暂无日志）");
    } else {
      String[] lines = log.split("\n");
      int start = Math.max(0, lines.length - 12);
      StringBuilder sb = new StringBuilder();
      for (int i = start; i < lines.length; i++) {
        if (sb.length() > 0) sb.append('\n');
        sb.append(lines[i]);
      }
      tvLog.setText(sb.toString());
    }

    boolean has = TunnelService.hasToken(this);
    tvTokenHint.setText(has ? "已保存令牌（不回显）；留空保持不变" : "尚未配置令牌，请填写");
    tokenEdit.setHint(has ? "已保存，留空保持不变" : "填写访问令牌");
  }

  private String localAddresses() {
    List<String> out = new ArrayList<>();
    try {
      Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
      if (nis != null) {
        for (NetworkInterface ni : Collections.list(nis)) {
          if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
          for (InetAddress a : Collections.list(ni.getInetAddresses())) {
            if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
              out.add(ni.getName() + "  " + a.getHostAddress());
            }
          }
        }
      }
    } catch (Throwable ignore) { }
    StringBuilder sb = new StringBuilder();
    for (String s : out) {
      if (sb.length() > 0) sb.append('\n');
      sb.append(s);
    }
    return sb.toString();
  }
}
