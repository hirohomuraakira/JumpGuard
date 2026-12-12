package com.hyb.jumpguard;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * v2 判定模型：默认放行，只在高置信度「自动跳转」时才拦。
 *
 * 加分（可疑）：摇一摇 +4 / 应用刚启动就跳 +3 / 全程无操作 +4 / 该应用多次被拦 +2
 * 减分（可信）：刚点过屏幕 -6 / 目标是常用或放行应用 -5
 * 硬放行：桌面、系统界面、系统应用、被信任的源应用、支付类目标、返回上一级
 */
public class GuardService extends AccessibilityService implements SensorEventListener {

    public static volatile GuardService INSTANCE;
    private static final String TAG = "JumpGuard";

    private final Handler main = new Handler(Looper.getMainLooper());

    private SensorManager sensors;

    /** 当前前台包名与进入时间（elapsedRealtime） */
    private String fgPkg;
    private long fgSince;
    /** 再上一个前台应用，用于识别「按返回键回到上一级」 */
    private String prevPkg;
    /** 最近一次停留在系统界面（通知栏 / 最近任务 / 锁屏）的时刻 */
    private long lastSysUiAt;

    private long lastClickAt;
    private long lastShakeAt;
    /** 摇一摇：波峰计数、上一个波峰时刻、判定有效期 */
    private int peakCount;
    private long lastPeakAt;
    private long shakeUntil;
    private float shakeThresholdCache = 8.0f;
    private long shakeThresholdAt;
    private long lastTouchAt;
    private boolean touchSeen;
    private boolean clickSeen;

    private String bypassPkg;
    private long bypassUntil;

    /** 最近来过的应用（用于识别「返回上一级」，返回不算跳转） */
    private final java.util.LinkedHashMap<String, Long> recent = new java.util.LinkedHashMap<>();

    private Set<String> launcherPkgs;
    private Map<String, String> labelCache = new HashMap<>();

    private Runnable pendingBack1;
    private Runnable pendingBack2;
    private String backTarget;
    /** 最近一次拦截的目标与时刻，用于防止「拦下→被顶回→又被拉起」的循环被当成返回 */
    private String lastBlockedPkg;
    private long lastBlockedAt;

    /* ================= 生命周期 ================= */

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        Prefs.installCrashHandler(this);
        KeepAliveService.start(this);
        Diag.init(this);
        android.util.Log.i(TAG, "service connected");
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
        Notifier.ensureChannel(this);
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
            if (net <= shakeThreshold()) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            // 同一次抖动会连续几十个采样点超阈值，这里按「波峰」计：至少隔 120ms
            if (lastPeakAt > 0 && now - lastPeakAt < 120) {
                return;
            }
            if (lastPeakAt > 0 && now - lastPeakAt < 900) {
                peakCount++;
            } else {
                peakCount = 1;
            }
            lastPeakAt = now;
            // 真正的「摇一摇」是来回甩：至少两个波峰。
            // 走路、拿起手机、放桌上震动都只有零散单峰，不再算数。
            if (peakCount >= 2) {
                shakeUntil = now + 1800;
                peakCount = 0;
                lastPeakAt = 0;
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
        // 息屏/锁屏时不做任何判定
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

        // 系统弹窗（ColorOS 的「应用跳转确认」、权限框）不参与前后台判定
        if (!isLauncher(pkg) && isSystemApp(pkg)) {
            Diag.w("skip system window " + pkg);
            // 只有通知栏/锁屏这类系统界面才算「用户刚从系统界面过来」；
            // 权限框、安装器不算，避免在系统里待久了出来被误放行
            if ("com.android.systemui".equals(pkg) || "android".equals(pkg)) {
                lastSysUiAt = now;
            }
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

        // 两步返回：当前目标是「上一个前台」，且那个应用只是短暂路过（<10 秒），
        // 才算用户按了返回键。待久了再回来属于正常切换，交给评分判断。
        String back = prevPkg;
        prevPkg = prev;
        boolean cameBack = back != null && pkg.equals(back)
                && (prevSince == 0 || now - prevSince < 10000)
                // 刚被我们拦下的目标，3 秒内又被拉起，不能当成返回放行
                && !(pkg.equals(lastBlockedPkg) && now - lastBlockedAt < 4000);

        Diag.w("win " + prev + " -> " + pkg
                + " prevDur=" + (prevSince == 0 ? -1 : now - prevSince)
                + " cameBack=" + cameBack
                + " enabled=" + Prefs.enabled(this)
                + " shell=" + (isShell(pkg) || isShell(prev))
                + " launcher=" + (isLauncher(pkg) || isLauncher(prev))
                + " sysTarget=" + isSystemApp(pkg)
                + " click=" + clickSeen
                + " touch=" + touchSeen);

        if (prev == null || !Prefs.enabled(this)) {
            visit(pkg, now);
            return;
        }
        if (pkg.equals(bypassPkg) && now < bypassUntil) {
            bypassPkg = null;
            visit(pkg, now);
            return;
        }
        // 桌面、系统界面、系统应用一律放行（从桌面启动应用是最常见的正常路径）
        if (isShell(pkg) || isShell(prev) || isLauncher(pkg) || isLauncher(prev) || isSystemApp(pkg)) {
            visit(pkg, now);
            return;
        }
        // 被信任的源应用：它的任何跳转都放行
        if (Prefs.isTrustedSource(this, prev)) {
            Diag.w("trusted source " + prev + " -> " + pkg);
            visit(pkg, now);
            return;
        }
        // 支付类目标：直接放行
        if (Prefs.isPaymentTarget(pkg)) {
            Diag.w("payment target " + pkg);
            visit(pkg, now);
            return;
        }
        // 刚离开通知栏/锁屏（点消息进入应用）：一定是用户自己点的
        if (lastSysUiAt > 0 && now - lastSysUiAt < 4000) {
            Diag.w("from system ui " + pkg);
            visit(pkg, now);
            return;
        }

        // 返回上一级（按返回键回到上一个应用）：永远放行，哪怕手机同时在晃
        if (cameBack) {
            visit(pkg, now);
            return;
        }

        judge(prev, pkg, now, prevSince);
    }

    /** 评分判定 */
    private void judge(String prev, String pkg, long now, long prevSince) {
        int mode = Prefs.mode(this);
        int threshold = mode == Prefs.MODE_STRICT ? 4 : (mode == Prefs.MODE_LOOSE ? 8 : 6);

        long lastInput = Math.max(lastClickAt, lastTouchAt);
        // 2.5 秒：点通知到应用真正起来有动画和冷启动延迟，窗口放宽一点
        boolean inputJustNow = lastInput > 0 && now - lastInput < 2500;
        boolean shaken = now < shakeUntil;
        long prevDur = prevSince == 0 ? Long.MAX_VALUE : now - prevSince;

        int score = 0;
        List<String> why = new ArrayList<>();

        if (shaken) {
            score += 6;
            why.add("摇一摇");
        }
        if (prevDur < 2500) {
            score += 3;
            why.add("刚打开就跳");
        }
        if (!inputJustNow) {
            score += 4;
            why.add("没人碰屏幕");
        }
        if (Prefs.isSuspect(this, prev)) {
            score += 2;
            why.add("多次被拦");
        }
        if (inputJustNow) {
            score -= 6;
        }
        if (Prefs.isAllowedTarget(this, pkg)) {
            score -= 5;
        }

        // 必须有「广告形态」证据：摇一摇，或者刚打开就跳。
        // 只有「没人碰屏幕」绝不能单独触发——ColorOS 上大量点击不上报，
        // 拿它单独判定就是会误伤从通知栏点消息这类正常操作。
        boolean adShape = shaken || prevDur < 2500;

        String detail = join(why) + " · " + score + "分/" + threshold + "分";
        if (score >= threshold && adShape) {
            recent.remove(pkg);
            block(prev, pkg, detail);
        } else {
            Diag.w("pass " + prev + " -> " + pkg + " " + detail);
            visit(pkg, now);
        }
    }

    private String join(List<String> list) {
        if (list.isEmpty()) {
            return "无信号";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append("+");
            }
            sb.append(list.get(i));
        }
        return sb.toString();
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
        Diag.w("BLOCK " + src + " -> " + dst + " reason=" + reason);

        Prefs.bumpToday(this);
        Prefs.bumpTotal(this);
        Prefs.bumpBlocked(this, src);
        Prefs.addLog(this, src, dst, reason, "已拦截");
        backTarget = dst;
        lastBlockedPkg = dst;
        lastBlockedAt = SystemClock.elapsedRealtime();

        main.postDelayed(pendingBack1 = new Runnable() {
            @Override
            public void run() {
                if (dst.equals(fgPkg)) {
                    boolean ok = performGlobalAction(GLOBAL_ACTION_BACK);
                    Diag.w("back1=" + ok + " fg=" + fgPkg);
                }
            }
        }, 180);
        main.postDelayed(pendingBack2 = new Runnable() {
            @Override
            public void run() {
                if (dst.equals(fgPkg)) {
                    boolean ok = performGlobalAction(GLOBAL_ACTION_BACK);
                    Diag.w("back2=" + ok + " fg=" + fgPkg);
                }
            }
        }, 820);

        // 只发一条低优先级通知，不弹窗、不抢焦点
        Notifier.notifyBlocked(this, src, dst, reason, label(src), label(dst));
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
}

