package com.hyb.jumpguard;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 核心：监听前台应用切换，识别「自动跳转」，立即回退并要求单独授权。
 */
public class GuardService extends AccessibilityService implements SensorEventListener {

    public static volatile GuardService INSTANCE;
    private static final String TAG = "JumpGuard";

    private static final String CHANNEL = "jump_prompt";
    private static final int NOTIF_ID = 2001;

    private final Handler main = new Handler(Looper.getMainLooper());

    private SensorManager sensors;
    private WindowManager wm;

    /** 当前前台包名与进入时间（elapsedRealtime） */
    private String fgPkg;
    private long fgSince;

    private long lastClickAt;
    private long lastShakeAt;
    private float shakeThresholdCache = 3.2f;
    private long shakeThresholdAt;
    /** 全屏触摸信号（比点击事件更可靠） */
    private long lastTouchAt;
    private boolean touchSeen;
    private boolean clickSeen;

    /** 我们自己放行的目标，避免二次拦截 */
    private String bypassPkg;
    private long bypassUntil;

    /** 同一组跳转的短时间重复告警抑制 */
    private final Map<String, Integer> hits = new HashMap<>();
    private long lastHitAt;

    /** 最近来过的应用（用于识别「返回上一级」，返回不算跳转） */
    private final java.util.LinkedHashMap<String, Long> recent =
            new java.util.LinkedHashMap<>();

    private Set<String> launcherPkgs;
    private boolean launcherReportsClicks;
    private Map<String, String> labelCache = new HashMap<>();

    private View overlay;
    private Runnable pendingBack1;
    private Runnable pendingBack2;
    private String backTarget;
    private final Runnable hideOverlayTask = new Runnable() {
        @Override
        public void run() {
            removeOverlay();
        }
    };

    /* ================= 生命周期 ================= */

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        Prefs.installCrashHandler(this);
        KeepAliveService.start(this);
        Diag.init(this);
        android.util.Log.i(TAG, "service connected, overlay=" + Settings.canDrawOverlays(this));
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                setServiceInfo(info);
            }
        } catch (Exception ignored) {
        }
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensors != null) {
            Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) {
                sensors.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME, 0);
            }
        }
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        createChannel();
    }

    @Override
    public void onDestroy() {
        INSTANCE = null;
        KeepAliveService.stop(this);
        if (sensors != null) {
            try {
                sensors.unregisterListener(this);
            } catch (Exception ignored) {
            }
        }
        removeOverlay();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }

    /* ================= 传感器：摇一摇 ================= */

    @Override
    public void onSensorChanged(SensorEvent event) {
        try {
            if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) {
                return;
            }
            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];
            double mag = Math.sqrt(x * x + y * y + z * z);
            double net = Math.abs(mag - SensorManager.GRAVITY_EARTH);
            if (net > shakeThreshold()) {
                lastShakeAt = SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 阈值缓存 2 秒，避免每秒 50 次读 SharedPreferences */
    private float shakeThreshold() {
        long now = SystemClock.elapsedRealtime();
        if (now - shakeThresholdAt > 2000) {
            shakeThresholdAt = now;
            try {
                shakeThresholdCache = Prefs.shakeThreshold(this);
            } catch (Exception ignored) {
            }
        }
        return shakeThresholdCache;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /* ================= 跳转识别 ================= */

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        try {
            handleEvent(event);
        } catch (Throwable t) {
            // 任何异常都不能让无障碍服务挂掉，否则整个应用会被系统杀掉
            android.util.Log.e(TAG, "handleEvent failed", t);
            Prefs.addLog(this, "", "", "内部错误 " + t.getClass().getSimpleName(), "已忽略");
        }
    }

    private void handleEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        int type = event.getEventType();

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            lastClickAt = now;
            if (!clickSeen) {
                clickSeen = true;
                android.util.Log.i(TAG, "click events available");
            }
            CharSequence cp = event.getPackageName();
            if (cp != null && isLauncher(cp.toString())) {
                launcherReportsClicks = true;
            }
            return;
        }
        if (type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            lastTouchAt = now;
            if (!touchSeen) {
                touchSeen = true;
                android.util.Log.i(TAG, "touch events available");
            }
            return;
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        // 息屏/锁屏时不做任何判定，避免在系统看不到的状态下乱发返回
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                return;
            }
        } catch (Exception ignored) {
        }

        CharSequence cs = event.getPackageName();
        if (cs == null) {
            return;
        }
        String pkg = cs.toString();
        if (pkg.isEmpty() || pkg.equals(getPackageName())) {
            return;
        }
        if (pkg.equals(fgPkg)) {
            return;
        }

        String prev = fgPkg;
        long prevSince = fgSince;

        // 系统弹窗（如 ColorOS 的「应用跳转确认」、权限框）不参与前后台判定，
        // 否则会把真正的源应用冲掉，导致回退时连源应用一起关掉
        if (!isLauncher(pkg) && isSystemApp(pkg)) {
            Diag.w("skip system window " + pkg);
            return;
        }

        fgPkg = pkg;
        fgSince = now;

        // 目标已经退场，取消后续回退，避免把源应用也关掉
        if (backTarget != null && !backTarget.equals(pkg)) {
            if (pendingBack1 != null) {
                main.removeCallbacks(pendingBack1);
            }
            if (pendingBack2 != null) {
                main.removeCallbacks(pendingBack2);
            }
            backTarget = null;
        }

        // 10 秒内来过这个应用，说明是「返回上一级」，不是跳转
        Long seen = recent.get(pkg);
        boolean cameBack = seen != null && now - seen < 10000;

        Diag.w("win " + prev + " -> " + pkg
                + " prevDur=" + (prevSince == 0 ? -1 : now - prevSince)
                + " cameBack=" + cameBack
                + " enabled=" + Prefs.enabled(this)
                + " shell=" + (isShell(pkg) || isShell(prev))
                + " launcher=" + (isLauncher(pkg) || isLauncher(prev))
                + " sysTarget=" + isSystemApp(pkg)
                + " click=" + clickSeen + "/" + launcherReportsClicks
                + " touch=" + touchSeen);

        if (prev == null || !Prefs.enabled(this)) {
            visit(pkg, now);
            return;
        }
        // 我们自己刚放行的目标
        if (pkg.equals(bypassPkg) && now < bypassUntil) {
            bypassPkg = null;
            visit(pkg, now);
            return;
        }
        // 桌面、系统界面、系统应用一律放行
        if (isShell(pkg) || isShell(prev) || isLauncher(pkg) || isSystemApp(pkg)) {
            visit(pkg, now);
            return;
        }
        // 永久放行
        if (Prefs.isAllowedPair(this, prev, pkg)) {
            visit(pkg, now);
            return;
        }
        // 返回上一级
        if (cameBack) {
            visit(pkg, now);
            return;
        }

        int mode = Prefs.mode(this);
        long lastInput = Math.max(lastClickAt, lastTouchAt);
        boolean inputSeen = clickSeen || touchSeen;
        boolean inputJustNow = lastInput > 0
                && now - lastInput < (mode == Prefs.MODE_STRICT ? 500 : 1500);
        boolean shaken = lastShakeAt > 0 && now - lastShakeAt < 2500;
        long prevDur = prevSince == 0 ? Long.MAX_VALUE : now - prevSince;

        String reason = null;

        if (shaken) {
            reason = "摇一摇触发";
        } else if (isLauncher(prev)) {
            // 从桌面启动应用：一律放行。
            // 桌面点图标这个动作，ColorOS 等系统不会上报给无障碍服务，无法区分「用户点的」
            // 和「应用自己弹的」，一旦按这个判就会把正常打开的应用全退回去（看着像闪退）。
            // 这类场景收益也低：Android 10+ 本来就限制后台自启，ColorOS 还有自己的跳转确认兜底。
            Diag.w("allow launcher launch " + pkg + " launcherClicks=" + launcherReportsClicks);
            visit(pkg, now);
            return;
        } else if (prevDur < 3000) {
            // 开屏广告窗口期：不管有没有触摸，一律拦
            reason = "应用刚启动即跳转";
        } else if (inputJustNow && mode != Prefs.MODE_STRICT) {
            // 用户刚操作过，视为正常跳转
            visit(pkg, now);
            return;
        } else if (inputJustNow) {
            reason = "疑似点击广告跳转";
        } else if (mode != Prefs.MODE_LOOSE) {
            reason = "无操作自动跳转";
        }

        if (reason == null) {
            visit(pkg, now);
            return;
        }
        recent.remove(pkg);
        block(prev, pkg, reason);
    }

    /** 记录一次有效的前台访问 */
    private void visit(String pkg, long now) {
        recent.put(pkg, now);
        while (recent.size() > 8) {
            java.util.Iterator<String> it = recent.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
    }

    /* ================= 拦截 ================= */

    private void block(final String src, final String dst, final String reason) {
        long now = SystemClock.elapsedRealtime();
        Diag.w("BLOCK " + src + " -> " + dst + " reason=" + reason
                + " overlay=" + Settings.canDrawOverlays(this));

        Prefs.bumpToday(this);
        Prefs.bumpTotal(this);
        Prefs.addLog(this, src, dst, reason, "已拦截");
        backTarget = dst;

        main.postDelayed(pendingBack1 = new Runnable() {
            @Override
            public void run() {
                if (dst.equals(fgPkg)) {
                    boolean ok = performGlobalAction(GLOBAL_ACTION_BACK);
                    Diag.w("back1=" + ok + " fg=" + fgPkg);
                }
            }
        }, 200);
        main.postDelayed(pendingBack2 = new Runnable() {
            @Override
            public void run() {
                if (dst.equals(fgPkg)) {
                    boolean ok = performGlobalAction(GLOBAL_ACTION_BACK);
                    Diag.w("back2=" + ok + " fg=" + fgPkg);
                }
            }
        }, 900);

        // 同一组跳转 15 秒内反复出现，只拦不弹卡片
        if (now - lastHitAt > 15000) {
            hits.clear();
        }
        lastHitAt = now;
        String key = src + ">" + dst;
        Integer n = hits.get(key);
        int count = n == null ? 1 : n + 1;
        hits.put(key, count);
        if (count > 3) {
            return;
        }
        // 等回退动画走完再弹卡片，别在目标应用启动过程中抢焦点
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                showPrompt(src, dst, reason);
            }
        }, 320);
    }

    /** 用户点了「允许本次」：一次性授权，立刻打开目标应用 */
    private void grantOnce(String src, String dst) {
        Prefs.addLog(this, src, dst, "用户单独授权", "已放行");
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                launch(dst);
            }
        }, 200);
    }

    private void launch(String pkg) {
        if (pendingBack1 != null) {
            main.removeCallbacks(pendingBack1);
        }
        if (pendingBack2 != null) {
            main.removeCallbacks(pendingBack2);
        }
        bypassPkg = pkg;
        bypassUntil = SystemClock.elapsedRealtime() + 3000;
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) {
                toast("无法启动 " + label(pkg));
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            try {
                startActivity(i);
            } catch (Exception e) {
                PendingIntent pi = PendingIntent.getActivity(this, 100, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                pi.send();
            }
        } catch (Exception e) {
            toast("启动失败：" + e.getClass().getSimpleName());
        }
    }

    /* ================= 拦截提示卡片 ================= */

    private void showPrompt(final String src, final String dst, String reason) {
        if (!Settings.canDrawOverlays(this) || wm == null) {
            notifyFallback(src, dst, reason);
            return;
        }
        removeOverlay();

        int pad = dp(14);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF21B1F26);
        bg.setCornerRadius(dp(18));
        box.setBackground(bg);
        box.setPadding(pad, pad, pad, pad);
        box.setElevation(dp(10));

        TextView title = new TextView(this);
        title.setText("已拦截一次应用跳转");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        TextView desc = new TextView(this);
        desc.setText(label(src) + "  →  " + label(dst) + "\n原因：" + reason + " · 目标尚未打开");
        desc.setTextColor(0xFFB7BFCC);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(6);
        box.addView(desc, dlp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        box.addView(row, rlp);

        TextView allow = makeBtn("允许本次", 0xFF2F6BFF, 0xFFFFFFFF);
        allow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                removeOverlay();
                grantOnce(src, dst);
            }
        });
        row.addView(allow, weight(1f, 0));

        TextView forever = makeBtn("永久允许", 0x26FFFFFF, 0xFFFFFFFF);
        forever.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                removeOverlay();
                Prefs.addPair(GuardService.this, src, dst);
                Prefs.addLog(GuardService.this, src, dst, "用户永久允许", "已放行");
                launch(dst);
            }
        });
        row.addView(forever, weight(1f, dp(8)));

        TextView deny = makeBtn("保持禁止", 0x26FFFFFF, 0xFFB7BFCC);
        deny.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                removeOverlay();
            }
        });
        row.addView(deny, weight(1f, dp(8)));

        FrameLayout wrap = new FrameLayout(this);
        int top = statusBarHeight() + dp(10);
        wrap.setPadding(dp(12), top, dp(12), 0);
        wrap.addView(box, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.windowAnimations = android.R.style.Animation_Toast;

        try {
            wm.addView(wrap, lp);
            overlay = wrap;
            main.postDelayed(hideOverlayTask, 9000);
        } catch (Exception e) {
            toast("拦截卡片显示失败");
        }
    }

    private void removeOverlay() {
        main.removeCallbacks(hideOverlayTask);
        if (overlay != null && wm != null) {
            try {
                wm.removeView(overlay);
            } catch (Exception ignored) {
            }
        }
        overlay = null;
    }

    private TextView makeBtn(String text, int bgColor, int textColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(6), dp(9), dp(6), dp(9));
        GradientDrawable g = new GradientDrawable();
        g.setColor(bgColor);
        g.setCornerRadius(dp(10));
        tv.setBackground(g);
        return tv;
    }

    private LinearLayout.LayoutParams weight(float w, int marginStart) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, w);
        p.setMarginStart(marginStart);
        return p;
    }

    /* ================= 通知兜底 ================= */

    private void createChannel() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            if (nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL,
                        "跳转拦截提示", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("应用尝试自动跳转时提醒");
                ch.enableLights(false);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Exception ignored) {
        }
    }

    private void notifyFallback(String src, String dst, String reason) {
        try {
            createChannel();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            Intent open = getPackageManager().getLaunchIntentForPackage(dst);
            PendingIntent pi = null;
            if (open != null) {
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                pi = PendingIntent.getActivity(this, 101, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
            Notification.Builder b = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("已拦截：" + label(src) + " → " + label(dst))
                    .setContentText("原因：" + reason + "，点此单独授权本次跳转")
                    .setAutoCancel(true);
            if (pi != null) {
                b.setContentIntent(pi);
            }
            nm.notify(NOTIF_ID, b.build());
        } catch (Exception ignored) {
        }
    }

    /* ================= 工具 ================= */

    private static final String[] SHELL = {
            "com.android.systemui",
            "android",
            "com.android.intentresolver",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.android.settings",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.internal.app",
            "com.android.server.telecom"
    };

    private boolean isShell(String pkg) {
        if (pkg == null) {
            return true;
        }
        for (String s : SHELL) {
            if (s.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private boolean isLauncher(String pkg) {
        if (pkg == null) {
            return false;
        }
        if (launcherPkgs == null) {
            launcherPkgs = new HashSet<>();
            try {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                for (ResolveInfo ri : getPackageManager().queryIntentActivities(home, 0)) {
                    if (ri.activityInfo != null) {
                        launcherPkgs.add(ri.activityInfo.packageName);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return launcherPkgs.contains(pkg);
    }

    private boolean isSystemApp(String pkg) {
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            return (ai.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    String label(String pkg) {
        if (pkg == null) {
            return "未知";
        }
        String cached = labelCache.get(pkg);
        if (cached != null) {
            return cached;
        }
        String out = pkg;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence c = pm.getApplicationLabel(ai);
            if (c != null && c.length() > 0) {
                out = c.toString();
            }
        } catch (Exception ignored) {
        }
        labelCache.put(pkg, out);
        return out;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return getResources().getDimensionPixelSize(id);
        }
        return dp(28);
    }

    private void toast(String s) {
        try {
            android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }
}
