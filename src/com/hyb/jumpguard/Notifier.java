package com.hyb.jumpguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

import java.util.HashMap;
import java.util.Map;

/**
 * 拦截提示：复用常驻的那一条通知，不新建第二条、不弹窗、不抢焦点、不响铃。
 * 只有一个通知，就不会被系统折叠，按钮始终可见。
 */
final class Notifier {

    private static final Map<String, Integer> COUNTS = new HashMap<>();
    private static final Map<String, Long> LAST_AT = new HashMap<>();

    private Notifier() {
    }

    static void ensureChannel(Context c) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null || nm.getNotificationChannel(KeepAliveService.CHANNEL) != null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    KeepAliveService.CHANNEL, "运行状态", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("显示运行状态与最近一次拦截，不会有提示音");
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    static void notifyBlocked(Context c, String src, String dst,
                              String reason, String srcLabel, String dstLabel) {
        if (!Prefs.notifyEnabled(c)) {
            return;
        }
        try {
            ensureChannel(c);
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }

            long now = System.currentTimeMillis();
            Long last = LAST_AT.get(src);
            int n = 1;
            if (last != null && now - last < 5 * 60 * 1000L) {
                Integer old = COUNTS.get(src);
                n = (old == null ? 1 : old) + 1;
            }
            COUNTS.put(src, n);
            LAST_AT.put(src, now);

            int req = 4100;
            Intent trust = new Intent(c, ActionReceiver.class);
            trust.setAction(ActionReceiver.ACTION_TRUST);
            trust.putExtra("pkg", src);
            PendingIntent piTrust = PendingIntent.getBroadcast(c, req + 1, trust,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent allow = new Intent(c, ActionReceiver.class);
            allow.setAction(ActionReceiver.ACTION_ALLOW);
            allow.putExtra("pkg", dst);
            PendingIntent piAllow = PendingIntent.getBroadcast(c, req + 2, allow,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent open = new Intent(c, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent piOpen = PendingIntent.getActivity(c, req + 3, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Icon icon = Icon.createWithResource(c, R.drawable.ic_shield);

            Notification.Builder b = new Notification.Builder(c, KeepAliveService.CHANNEL)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle(n > 1 ? "已拦下 " + n + " 次自动跳转" : "刚拦下一次自动跳转")
                    .setContentText(srcLabel + " → " + dstLabel)
                    .setSubText(reason)
                    .setContentIntent(piOpen)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .setOnlyAlertOnce(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .addAction(new Notification.Action.Builder(icon, "信任 " + srcLabel, piTrust).build())
                    .addAction(new Notification.Action.Builder(icon, "放行 " + dstLabel, piAllow).build());

            nm.notify(KeepAliveService.NOTIF_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    /** 处理完通知上的动作后，恢复成安静的运行状态 */
    static void showIdle(Context c) {
        try {
            ensureChannel(c);
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null) {
                return;
            }
            Intent open = new Intent(c, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent piOpen = PendingIntent.getActivity(c, 4100, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = new Notification.Builder(c, KeepAliveService.CHANNEL)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle("跳转卫士正在运行")
                    .setContentText("静默识别广告跳转，正常情况下不会打扰你")
                    .setContentIntent(piOpen)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .setOnlyAlertOnce(true);
            nm.notify(KeepAliveService.NOTIF_ID, b.build());
        } catch (Throwable ignored) {
        }
    }
}
