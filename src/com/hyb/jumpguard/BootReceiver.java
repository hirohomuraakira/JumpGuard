package com.hyb.jumpguard;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.util.List;

/**
 * 开机 / 升级 / 被系统清掉之后把自己拉起来。
 *
 * ColorOS 17 升级（OTA）会把无障碍服务悄悄关掉，普通方式没法自己打开，
 * 只有拿到 WRITE_SECURE_SETTINGS（一条 adb 命令）才能自动恢复；
 * 没授权时退化成一条通知，点一下直接进无障碍设置。
 */
public class BootReceiver extends BroadcastReceiver {

    static final String ACTION_REVIVE = "com.hyb.jumpguard.REVIVE";
    static final String ALERT_CHANNEL = "alert";
    static final int ALERT_ID = 1002;

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null) {
                return;
            }
            String action = intent.getAction();
            if (action == null) {
                return;
            }
            if (!Prefs.enabled(context)) {
                return;
            }
            // 不管是开机、升级还是被清理后复活，都先试着把无障碍自己打开（需要授权）
            Accessibility.restoreIfPossible(context);
            KeepAliveService.start(context);
            if (!Accessibility.isEnabled(context)) {
                notifyNeedAccessibility(context);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 无障碍被关掉时，用一条通知把用户叫回来（不弹窗、不响铃） */
    static void notifyNeedAccessibility(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (nm.getNotificationChannel(ALERT_CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(ALERT_CHANNEL, "需要处理",
                        NotificationManager.IMPORTANCE_DEFAULT);
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
            Intent i = accessibilityIntent(c);
            PendingIntent pi = PendingIntent.getActivity(c, 21, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(c, ALERT_CHANNEL)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle("跳转卫士被系统关掉了")
                    .setContentText("点这里重新开启无障碍服务")
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .build();
            nm.notify(ALERT_ID, n);
        } catch (Throwable ignored) {
        }
    }

    /** 尽量一跳到「跳转卫士」那个开关，少让用户自己找 */
    static Intent accessibilityIntent(Context c) {
        Intent i = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS");
        i.putExtra("android.intent.extra.COMPONENT_NAME",
                new ComponentName(c, GuardService.class).flattenToString());
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /** 无障碍状态与「自动恢复」能力 */
    static final class Accessibility {

        static boolean isEnabled(Context c) {
            try {
                AccessibilityManager am =
                        (AccessibilityManager) c.getSystemService(Context.ACCESSIBILITY_SERVICE);
                if (am == null) {
                    return false;
                }
                List<AccessibilityServiceInfo> list =
                        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                for (AccessibilityServiceInfo info : list) {
                    if (info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) {
                        continue;
                    }
                    ComponentName cn = new ComponentName(
                            info.getResolveInfo().serviceInfo.packageName,
                            info.getResolveInfo().serviceInfo.name);
                    if (cn.getPackageName().equals(c.getPackageName())
                            && cn.getClassName().endsWith("GuardService")) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }

        /** 是否已经用 adb 授过 WRITE_SECURE_SETTINGS */
        static boolean canRestore(Context c) {
            try {
                return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
            } catch (Throwable t) {
                return false;
            }
        }

        /**
         * 把本应用的无障碍服务重新写回系统设置。
         * 需要 WRITE_SECURE_SETTINGS：adb shell pm grant com.hyb.jumpguard android.permission.WRITE_SECURE_SETTINGS
         */
        static boolean restoreIfPossible(Context c) {
            if (!canRestore(c) || isEnabled(c)) {
                return false;
            }
            try {
                String me = c.getPackageName() + "/" + GuardService.class.getName();
                String cur = Settings.Secure.getString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                if (cur == null || !cur.contains(me)) {
                    String nv = (cur == null || cur.trim().isEmpty()) ? me : cur + ":" + me;
                    Settings.Secure.putString(c.getContentResolver(),
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, nv);
                }
                Settings.Secure.putInt(c.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                Diag.w("restore accessibility ok");
                return true;
            } catch (Throwable t) {
                Diag.w("restore accessibility failed " + t);
                return false;
            }
        }

        static String adbCommand(Context c) {
            return "adb shell pm grant " + c.getPackageName()
                    + " android.permission.WRITE_SECURE_SETTINGS";
        }
    }
}
