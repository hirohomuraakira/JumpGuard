package com.hyb.jumpguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 通知上的两个按钮：信任源应用 / 放行目标应用。
 */
public class ActionReceiver extends BroadcastReceiver {

    static final String ACTION_TRUST = "com.hyb.jumpguard.TRUST";
    static final String ACTION_ALLOW = "com.hyb.jumpguard.ALLOW";

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null) {
                return;
            }
            String pkg = intent.getStringExtra("pkg");
            if (pkg == null || pkg.isEmpty()) {
                return;
            }
            String action = intent.getAction();
            if (ACTION_TRUST.equals(action)) {
                Prefs.trustSource(context, pkg);
                Prefs.addLog(context, pkg, "", "用户信任该应用", "后续全部放行");
            } else if (ACTION_ALLOW.equals(action)) {
                Prefs.allowTarget(context, pkg);
                Prefs.addLog(context, "", pkg, "用户放行该目标", "后续全部放行");
            }
            Notifier.showIdle(context);
        } catch (Throwable ignored) {
        }
    }
}
