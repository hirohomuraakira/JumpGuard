package com.hyb.jumpguard;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 常驻前台服务：把进程优先级顶到前台服务级别，
 * 避免被 ColorOS / MIUI 这类系统的后台清理（o-stop）杀掉导致无障碍服务掉线。
 *
 * 2.5 起多做了三件事：
 * 1. 每分钟自检一次，无障碍被系统关掉就尝试自己写回（需要 WRITE_SECURE_SETTINGS），
 *    写不回去就用一条通知把用户叫回来；
 * 2. 被「一键清理 / 划掉任务」时挂一个 1 分钟后的闹钟把自己拉起来；
 * 3. 开机、升级后由 BootReceiver 拉起。
 */
public class KeepAliveService extends Service {

    static final String CHANNEL = "running";
    static final int NOTIF_ID = 1001;
    /** 无障碍被关掉之后最多再守 30 分钟，之后自动退场，不白占内存 */
    private static final long GRACE_MS = 30 * 60_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private long a11yOffSince;
    private long lastAskAt;

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, KeepAliveService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    /** 被系统清掉后 1 分钟自拉起 */
    static void scheduleRevive(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            Intent i = new Intent(c, BootReceiver.class).setAction(BootReceiver.ACTION_REVIVE);
            PendingIntent pi = PendingIntent.getBroadcast(c, 31, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + 60_000L;
            if (Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 兜底心跳：每 30 分钟看一眼自己还在不在。
     * 系统真有本事把前台服务也清掉时，靠它把进程拉回来。
     */
    static void scheduleHeartbeat(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            Intent i = new Intent(c, BootReceiver.class).setAction(BootReceiver.ACTION_REVIVE);
            PendingIntent pi = PendingIntent.getBroadcast(c, 32, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + 30 * 60_000L,
                    30 * 60_000L, pi);
        } catch (Throwable ignored) {
        }
    }

    static void cancelHeartbeat(Context c) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return;
            }
            Intent i = new Intent(c, BootReceiver.class).setAction(BootReceiver.ACTION_REVIVE);
            PendingIntent pi = PendingIntent.getBroadcast(c, 32, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.cancel(pi);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            createChannel();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, buildNotification(false),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, buildNotification(false));
            }
        } catch (Throwable t) {
            android.util.Log.w("JumpGuard", "keepalive start failed", t);
            stopSelf();
            return START_NOT_STICKY;
        }
        main.removeCallbacks(tick);
        main.postDelayed(tick, 8000);
        scheduleHeartbeat(this);
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户划掉最近任务 / 系统清理：挂个闹钟，1 分钟后再回来
        if (Prefs.enabled(this)) {
            scheduleRevive(this);
            Diag.w("task removed, revive scheduled");
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(tick);
        if (!Prefs.enabled(this)) {
            // 用户主动关掉监控：连兜底心跳一起停，别偷偷唤醒
            cancelHeartbeat(this);
        } else if (BootReceiver.Accessibility.isEnabled(this)) {
            // 不是用户主动关的，就安排复活
            scheduleRevive(this);
        }
        super.onDestroy();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            boolean keep = true;
            try {
                keep = check();
            } catch (Throwable ignored) {
            }
            if (keep) {
                main.postDelayed(this, 60_000);
            } else {
                cancelHeartbeat(KeepAliveService.this);
                stopSelf();
            }
        }
    };

    /** @return 是否继续常驻 */
    private boolean check() {
        if (!Prefs.enabled(this)) {
            return false;
        }
        boolean on = BootReceiver.Accessibility.isEnabled(this);
        long now = SystemClock.elapsedRealtime();
        if (on) {
            if (a11yOffSince != 0) {
                Diag.w("accessibility back");
                a11yOffSince = 0;
                Notifier.showIdle(this);
            }
            return true;
        }

        // 无障碍被系统关掉了：先试着写回设置
        if (BootReceiver.Accessibility.restoreIfPossible(this)) {
            a11yOffSince = 0;
            Diag.w("accessibility restored by watchdog");
            return true;
        }
        if (a11yOffSince == 0) {
            a11yOffSince = now;
            Diag.w("accessibility lost, watch 30min");
            updateNotification(true);
        }
        // 每 10 分钟提醒一次，别刷屏
        if (now - lastAskAt > 10 * 60_000L) {
            lastAskAt = now;
            BootReceiver.notifyNeedAccessibility(this);
        }
        // 守了 30 分钟还没恢复，说明用户不需要了，退场
        return now - a11yOffSince < GRACE_MS;
    }

    private void updateNotification(boolean waiting) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(waiting));
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(boolean waiting) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title = waiting ? "跳转卫士在等无障碍服务" : "跳转卫士正在运行";
        String text = waiting
                ? "系统的无障碍服务被关掉了，点一下重新开启"
                : "静默识别广告跳转，正常情况下不会打扰你";
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setGroup("jumpguard_fg")
                .setContentIntent(pi)
                .build();
    }

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "运行状态",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
    }

    static boolean isGuardEnabled(Context c) {
        return BootReceiver.Accessibility.isEnabled(c);
    }
}
