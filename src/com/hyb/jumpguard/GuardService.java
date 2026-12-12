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
import java.util.Locale;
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
    /** 任何「人在操作」的痕迹：点击、长按、滚动、输入 */
    private long lastInteractAt;
    private boolean touchSeen;
    private boolean clickSeen;
    /** 最近一次离开桌面的时刻（桌面启动时系统会插入一个几毫秒的过渡帧） */
    private long lastLauncherAt;
    /** 当前窗口的类名，用于识别开屏广告页 */
    private String fgClass;
    /** 同一路径短期内反复被拦时，进入静默，避免一直顶回去打扰用户 */
    private final Map<String, int[]> pairBlocks = new HashMap<>();
    private final Map<String, Long> pairBlockStart = new HashMap<>();
    private final Map<String, Long> pairSilentUntil = new HashMap<>();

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

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED
                || type == AccessibilityEvent.TYPE_VIEW_SCROLLED
                || type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            lastInteractAt = now;
            if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                lastClickAt = now;
                if (!clickSeen) {
                    clickSeen = true;
                    android.util.Log.i(TAG, "click events available");
                }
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
        String prevClass = fgClass;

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

        CharSequence cls = event.getClassName();
        String clsName = cls == null ? "" : cls.toString();

        fgPkg = pkg;
        fgSince = now;
        fgClass = clsName;

        if (isLauncher(pkg) || isLauncher(prev)) {
            lastLauncherAt = now;
        }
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
        // 过渡帧：ColorOS 从桌面启动应用时，会先把上一个前台应用报出来几毫秒
        // （真机日志里见过 4ms / 66ms），它不是用户真的在用这个应用，不能当源应用。
        if (prevSince > 0 && now - prevSince < 400 && !isLauncher(prev)) {
            Diag.w("ghost frame " + prev + " " + (now - prevSince) + "ms");
            // 把「上一个应用」还原成过渡帧之前那个，别让它污染后面的返回识别
            prevPkg = back;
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
        // 你已经走过很多次的路径：插件自己记住，不再拦
        if (Prefs.isHabitPath(this, prev, pkg)) {
            Diag.w("habit path " + prev + " -> " + pkg);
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
        if (lastSysUiAt > 0 && now - lastSysUiAt < 6000) {
            Diag.w("from system ui " + pkg);
            visit(pkg, now);
            return;
        }

        // 返回上一级（按返回键回到上一个应用）：永远放行，哪怕手机同时在晃
        if (cameBack) {
            visit(pkg, now);
            return;
        }

        judge(prev, pkg, prevClass, now, prevSince);
    }

    /** 判定用：目标应用的主入口 Activity（广告几乎都拉这个） */
    private final Map<String, String> entryClassCache = new HashMap<>();

    private boolean isEntryActivity(String pkg, String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        String entry = entryClassCache.get(pkg);
        if (entry == null) {
            try {
                Intent it = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                it.setPackage(pkg);
                ResolveInfo ri = getPackageManager().resolveActivity(it, 0);
                entry = ri != null && ri.activityInfo != null ? ri.activityInfo.name : "";
            } catch (Exception e) {
                entry = "";
            }
            entryClassCache.put(pkg, entry);
        }
        return !entry.isEmpty() && entry.equals(cls);
    }

    /** 类名像开屏/广告页：SplashActivity、WelcomeActivity、LoadingActivity、AdActivity… */
    private static boolean looksLikeSplash(String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        String s = cls.toLowerCase(Locale.US);
        String simple = s.substring(s.lastIndexOf('.') + 1);
        // 注意：「LauncherUI」「MainActivity」这类是主界面，不能当成开屏页
        if (simple.contains("launcher") || simple.contains("mainactivity")) {
            return false;
        }
        return simple.contains("splash") || simple.contains("welcome")
                || simple.contains("loading") || simple.contains("advert")
                || simple.contains("openscreen")
                || simple.equals("adactivity") || simple.startsWith("ad_");
    }

    /** 评分判定 */
    private void judge(String prev, String pkg, String prevClass, long now, long prevSince) {
        int mode = Prefs.mode(this);
        int threshold = mode == Prefs.MODE_STRICT ? 6 : (mode == Prefs.MODE_LOOSE ? 9 : 7);

        // 同一条路径短期内已被拦过两次：静默一会儿，别一直顶回去
        String pairKey = prev + ">" + pkg;
        Long silent = pairSilentUntil.get(pairKey);
        if (silent != null && now < silent) {
            Diag.w("silent pair " + pairKey);
            visit(pkg, now);
            return;
        }

        long lastInput = Math.max(Math.max(lastClickAt, lastTouchAt), lastInteractAt);
        boolean inputJustNow = lastInput > 0 && now - lastInput < 3000;
        long prevDur = prevSince == 0 ? Long.MAX_VALUE : now - prevSince;

        // 摇一摇碰上正在操作（游戏、滑动）大概率是手在动，不算
        boolean shaken = now < shakeUntil && !(lastInteractAt > 0 && now - lastInteractAt < 1500);
        boolean quickJump = prevDur > 0 && prevDur < 2500;
        boolean splash = looksLikeSplash(prevClass);
        boolean entry = isEntryActivity(pkg, fgClass);
        // 进入源应用后一直没有过任何操作痕迹
        boolean quietSinceEntry = lastInput == 0 || lastInput < prevSince;

        int score = 0;
        List<String> why = new ArrayList<>();

        if (shaken) {
            score += 5;
            why.add("摇一摇");
        }
        if (splash) {
            score += 4;
            why.add("广告启动页");
        }
        if (quickJump) {
            score += 5;
            why.add("刚打开就跳");
        }
        if (entry) {
            score += 1;
            why.add("跳到目标主界面");
        }
        if (quietSinceEntry) {
            score += 2;
            why.add("全程没有操作");
        }
        if (Prefs.isSuspect(this, prev)) {
            score += 2;
            why.add("多次被拦");
        }
        if (inputJustNow) {
            score -= 8;
            why.add("刚点过屏幕");
        }
        if (Prefs.isAllowedTarget(this, pkg)) {
            score -= 5;
        }

        // 广告形态：摇一摇 / 广告启动页 / 开屏就跳，至少要有一样
        boolean adShape = shaken || splash || quickJump;

        String detail = join(why) + " · " + score + "分/" + threshold + "分";
        if (score >= threshold && adShape) {
            recent.remove(pkg);
            block(pairKey, prev, pkg, detail, now);
        } else {
            Diag.w("pass " + prev + " -> " + pkg + " " + detail);
            // 用户自己走通的路径记一笔，走得多就当成习惯放行
            Prefs.noteHabit(this, prev, pkg);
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

    private void block(String pairKey, final String src, final String dst, final String reason, long now) {
        Diag.w("BLOCK " + src + " -> " + dst + " reason=" + reason);

        Prefs.bumpToday(this);
        Prefs.bumpTotal(this);
        Prefs.bumpBlocked(this, src, System.currentTimeMillis());
        Prefs.addLog(this, src, dst, reason, "已拦截");
        backTarget = dst;
        lastBlockedPkg = dst;
        lastBlockedAt = now;

        // 同一条路径 10 分钟内拦到第二次，就静默 15 分钟：
        // 再拦下去只会变成「顶回去 → 又被拉起」的拉锯，反而更打扰
        Long start = pairBlockStart.get(pairKey);
        if (start == null || now - start > 600000) {
            pairBlockStart.put(pairKey, now);
            pairBlocks.put(pairKey, new int[]{1});
        } else {
            int[] n = pairBlocks.get(pairKey);
            int v = (n == null ? 0 : n[0]) + 1;
            pairBlocks.put(pairKey, new int[]{v});
            if (v >= 2) {
                pairSilentUntil.put(pairKey, now + 900000);
                Diag.w("silent 15min " + pairKey);
            }
        }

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

