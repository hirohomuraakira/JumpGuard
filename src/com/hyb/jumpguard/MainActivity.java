package com.hyb.jumpguard;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityManager;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {

    private static final String BOOT_PATH =
            "设置 → 应用 → 自启动 → 滑到「禁止 N 个应用自启动」区 → 打开「跳转卫士」";

    private TextView tvService, tvNotif, tvModeDesc, tvToday, tvTotal;
    private TextView chipStrict, chipNormal, chipLoose, chipSensLow, chipSensMid, chipSensHigh;
    private Switch swEnable;
    private TextView tvSwitchDesc;
    private LinearLayout boxPairs, boxLogs;
    private TextView tvBattery, tvBoot, tvRestore;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Prefs.installCrashHandler(this);
        setContentView(R.layout.activity_main);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        applyInsets();

        tvService = findViewById(R.id.tv_service_state);
        tvNotif = findViewById(R.id.tv_notif_state);
        tvModeDesc = findViewById(R.id.tv_mode_desc);
        tvToday = findViewById(R.id.tv_today);
        tvTotal = findViewById(R.id.tv_total);
        tvSwitchDesc = findViewById(R.id.tv_switch_desc);
        swEnable = findViewById(R.id.sw_enable);
        boxPairs = findViewById(R.id.box_pairs);
        boxLogs = findViewById(R.id.box_logs);

        tvBattery = findViewById(R.id.tv_battery_state);
        tvBoot = findViewById(R.id.tv_boot_state);
        tvRestore = findViewById(R.id.tv_restore_state);

        findViewById(R.id.btn_battery).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askBatteryWhitelist();
            }
        });
        findViewById(R.id.btn_boot).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAutoStartSettings();
            }
        });
        findViewById(R.id.btn_boot_copy).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyBootPath();
            }
        });
        findViewById(R.id.btn_appdetail).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAppDetail();
            }
        });
        findViewById(R.id.btn_restore).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (BootReceiver.Accessibility.canRestore(MainActivity.this)) {
                    toast("已授权，重启或升级后会自动恢复无障碍");
                } else {
                    copyRestoreCommand();
                }
            }
        });

        chipStrict = findViewById(R.id.chip_strict);
        chipNormal = findViewById(R.id.chip_normal);
        chipLoose = findViewById(R.id.chip_loose);
        chipSensLow = findViewById(R.id.chip_sens_low);
        chipSensMid = findViewById(R.id.chip_sens_mid);
        chipSensHigh = findViewById(R.id.chip_sens_high);

        swEnable.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                Prefs.setEnabled(MainActivity.this, isChecked);
                tvSwitchDesc.setText(isChecked ? "正在监控应用跳转" : "已暂停，不再拦截");
                if (isChecked && !isServiceEnabled()) {
                    toast("还需要开启无障碍服务才会生效");
                }
            }
        });

        View.OnClickListener openAcc = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    toast("在列表中找到「跳转卫士」并开启");
                } catch (Exception e) {
                    toast("打不开无障碍设置");
                }
            }
        };
        findViewById(R.id.btn_service).setOnClickListener(openAcc);

        findViewById(R.id.btn_notif).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
                    return;
                }
                toast("通知权限已开启");
            }
        });

        chipStrict.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setMode(MainActivity.this, Prefs.MODE_STRICT);
                refreshMode();
            }
        });
        chipNormal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setMode(MainActivity.this, Prefs.MODE_NORMAL);
                refreshMode();
            }
        });
        chipLoose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setMode(MainActivity.this, Prefs.MODE_LOOSE);
                refreshMode();
            }
        });

        chipSensLow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShakeThreshold(MainActivity.this, 11.0f);
                refreshSens();
            }
        });
        chipSensMid.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShakeThreshold(MainActivity.this, 8.0f);
                refreshSens();
            }
        });
        chipSensHigh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShakeThreshold(MainActivity.this, 5.5f);
                refreshSens();
            }
        });

        findViewById(R.id.btn_add_pair).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("添加")
                        .setItems(new String[]{
                                "信任一个应用（它跳去哪都不拦）",
                                "始终放行一个目标应用"
                        }, new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which) {
                                showAppPicker(which == 0);
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        findViewById(R.id.btn_clear_logs).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.clearLogs(MainActivity.this);
                renderLogs();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshAll();
    }

    private void applyInsets() {
        final View root = findViewById(R.id.root);
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                android.graphics.Insets i = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(v.getPaddingLeft(), i.top, v.getPaddingRight(), i.bottom);
                return insets;
            }
        });
    }

    private void refreshAll() {
        boolean on = Prefs.enabled(this);
        swEnable.setChecked(on);
        tvSwitchDesc.setText(on ? "正在监控应用跳转" : "已暂停，不再拦截");

        boolean svc = isServiceEnabled();
        tvService.setText(svc ? "已开启 · 正在运行" : "未开启 · 核心权限");
        tvService.setTextColor(getColor(svc ? R.color.ok : R.color.bad));

        boolean nf = Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        tvNotif.setText(nf ? "已开启" : "未开启 · 通知栏提醒不可用");
        tvNotif.setTextColor(getColor(nf ? R.color.ok : R.color.amber));

        tvToday.setText(String.valueOf(Prefs.todayCount(this)));
        tvTotal.setText(String.valueOf(Prefs.totalCount(this)));

        refreshMode();
        refreshSens();
        refreshAlive();
        renderLists();
        renderLogs();
    }

    /* ---------------- 后台存活 ---------------- */

    private void refreshAlive() {
        boolean ignoring = false;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
        }
        tvBattery.setText(ignoring ? "已加入白名单 · 息屏不会被清理" : "未加入 · 息屏可能被清理");
        tvBattery.setTextColor(getColor(ignoring ? R.color.ok : R.color.amber));

        boolean can = BootReceiver.Accessibility.canRestore(this);
        tvRestore.setText(can ? "已授权 · 重启或升级后自动恢复" : "未授权 · 被系统关掉后要手动开");
        tvRestore.setTextColor(getColor(can ? R.color.ok : R.color.amber));

        tvBoot.setText("设置 → 应用 → 自启动 → 打开「跳转卫士」");
        tvBoot.setTextColor(getColor(R.color.amber));
    }

    private void askBatteryWhitelist() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("已经在电池优化白名单里了");
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                toast("在列表里把「跳转卫士」设为不优化");
            } catch (Exception e2) {
                toast("打不开电池设置");
            }
        }
    }

    private void openAutoStartSettings() {
        // ColorOS 17 的自启动页在 com.oplus.battery 里，被 oplus.permission.OPLUS_COMPONENT_SAFE
        // 这种签名级权限锁着，第三方应用调 startActivity 会被 SecurityException 顶回来。
        // 所以先按真实存在的组件试，全被挡就退回设置首页 + 把路径复制到剪贴板。
        String[][] targets = {
                {"com.oplus.battery", "com.oplus.startupapp.view.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
                {"com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"},
        };
        for (String[] t : targets) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(t[0], t[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                toast("在列表里找到「跳转卫士」并打开");
                return;
            } catch (Throwable ignored) {
            }
        }
        copyToClipboard("jumpguard-boot-path", BOOT_PATH);
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
            toast("系统不让应用直达自启动页，路径已复制：应用 → 自启动");
        } catch (Throwable ignored) {
            openAppDetail();
        }
    }

    private void copyBootPath() {
        copyToClipboard("jumpguard-boot-path", BOOT_PATH);
        toast("已复制：设置 → 应用 → 自启动");
    }

    private void copyToClipboard(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Throwable ignored) {
        }
    }

    private void openAppDetail() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("在「耗电管理」里选：允许后台活动");
        } catch (Throwable ignored) {
            toast("打不开应用详情");
        }
    }

    private void copyRestoreCommand() {
        final String cmd = BootReceiver.Accessibility.adbCommand(this);
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("jumpguard-adb", cmd));
            }
        } catch (Throwable ignored) {
        }
        new AlertDialog.Builder(this)
                .setTitle("让它重启后自己恢复")
                .setMessage("手机开着 USB 调试，在电脑上执行一次：\n\n" + cmd
                        + "\n\n命令已复制。授权之后，系统把无障碍关掉时它会自己写回去。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void refreshMode() {
        int m = Prefs.mode(this);
        applyChip(chipStrict, m == Prefs.MODE_STRICT);
        applyChip(chipNormal, m == Prefs.MODE_NORMAL);
        applyChip(chipLoose, m == Prefs.MODE_LOOSE);
        if (m == Prefs.MODE_STRICT) {
            tvModeDesc.setText(R.string.mode_strict_desc);
        } else if (m == Prefs.MODE_LOOSE) {
            tvModeDesc.setText(R.string.mode_loose_desc);
        } else {
            tvModeDesc.setText(R.string.mode_normal_desc);
        }
    }

    private void refreshSens() {
        float t = Prefs.shakeThreshold(this);
        applyChip(chipSensLow, t >= 9.5f);
        applyChip(chipSensMid, t >= 7.0f && t < 9.5f);
        applyChip(chipSensHigh, t < 7.0f);
    }

    private void applyChip(TextView v, boolean on) {
        v.setBackgroundResource(on ? R.drawable.bg_chip_on : R.drawable.bg_chip);
        v.setTextColor(on ? 0xFFFFFFFF : getColor(R.color.text_sub));
    }

    /* ---------------- 列表渲染 ---------------- */

    private void renderLists() {
        boxPairs.removeAllViews();

        List<String> tList = new ArrayList<>(Prefs.trustedSources(this));
        Collections.sort(tList);
        boxPairs.addView(sectionTitle("信任的应用 · 它发起的跳转一律不拦"));
        if (tList.isEmpty()) {
            boxPairs.addView(hint("还没有。被拦截时点通知上的「信任」就会加到这里。"));
        } else {
            for (String pkg : tList) {
                addRow(labelOf(pkg), pkg, true);
            }
        }

        List<String> dList = new ArrayList<>(Prefs.allowedTargets(this));
        Collections.sort(dList);
        boxPairs.addView(sectionTitle("始终放行的目标 · 跳到这些应用不拦"));
        int shown = 0;
        for (String pkg : dList) {
            if (!Prefs.isPaymentTarget(pkg) && !installed(pkg)) {
                continue;
            }
            addRow(labelOf(pkg), pkg, false);
            shown++;
        }
        if (shown == 0) {
            boxPairs.addView(hint("还没有。"));
        }
    }

    private void addRow(String text, final String pkg, final boolean isTrust) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13f);
        tv.setTextColor(getColor(R.color.text));
        row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        boolean fixed = !isTrust && Prefs.isPaymentTarget(pkg);
        TextView del = new TextView(this);
        if (fixed) {
            del.setText("支付类");
            del.setTextColor(getColor(R.color.text_sub));
        } else {
            del.setText("移除");
            del.setTextColor(getColor(R.color.bad));
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (isTrust) {
                        Prefs.untrustSource(MainActivity.this, pkg);
                    } else {
                        Prefs.unallowTarget(MainActivity.this, pkg);
                    }
                    renderLists();
                }
            });
        }
        del.setTextSize(12f);
        del.setPadding(dp(10), dp(4), dp(4), dp(4));
        row.addView(del);
        boxPairs.addView(row);

        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.line));
        boxPairs.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
    }

    private TextView sectionTitle(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(12.5f);
        tv.setTextColor(getColor(R.color.text_sub));
        tv.setPadding(0, dp(12), 0, dp(2));
        return tv;
    }

    private void renderLogs() {
        boxLogs.removeAllViews();
        JSONArray arr = Prefs.logs(this);
        if (arr.length() == 0) {
            boxLogs.addView(hint("暂无记录。"));
            return;
        }
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
        int n = Math.min(arr.length(), 40);
        for (int i = 0; i < n; i++) {
            try {
                JSONObject o = arr.getJSONObject(i);
                String time = f.format(new Date(o.optLong("t")));
                String s = o.optString("s");
                String d = o.optString("d");
                String r = o.optString("r");
                if (r.length() > 160) {
                    r = r.substring(0, 160) + "…";
                }
                String a = o.optString("a");

                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.VERTICAL);
                item.setPadding(0, dp(8), 0, dp(8));

                TextView t1 = new TextView(this);
                t1.setText(labelOf(s) + " → " + labelOf(d));
                t1.setTextSize(13f);
                t1.setTextColor(getColor(R.color.text));

                TextView t2 = new TextView(this);
                t2.setText(time + " · " + r + " · " + a);
                t2.setTextSize(11f);
                t2.setTextColor(getColor(R.color.text_sub));
                t2.setPadding(0, dp(2), 0, 0);

                item.addView(t1);
                item.addView(t2);
                boxLogs.addView(item);
            } catch (Exception ignored) {
            }
        }
    }

    private TextView hint(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(12f);
        tv.setTextColor(getColor(R.color.text_sub));
        tv.setPadding(0, dp(10), 0, dp(6));
        return tv;
    }

    /* ---------------- 添加永久放行 ---------------- */

    private void showAppPicker(final boolean trust) {
        final List<String> pkgs = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> seen = new HashSet<>();
        try {
            for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
                if (ri.activityInfo == null) {
                    continue;
                }
                String p = ri.activityInfo.packageName;
                if (p.equals(getPackageName()) || !seen.add(p)) {
                    continue;
                }
                pkgs.add(p);
                labels.add(labelOf(p));
            }
        } catch (Exception ignored) {
        }
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < pkgs.size(); i++) {
            idx.add(i);
        }
        Collections.sort(idx, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return labels.get(a).compareTo(labels.get(b));
            }
        });
        List<String> sortedPkg = new ArrayList<>();
        List<String> sortedLabel = new ArrayList<>();
        for (int i : idx) {
            sortedPkg.add(pkgs.get(i));
            sortedLabel.add(labels.get(i));
        }

        new AlertDialog.Builder(this)
                .setTitle(trust ? "信任一个应用（它跳去哪都不拦）" : "始终放行一个目标应用")
                .setItems(sortedLabel.toArray(new String[0]),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which) {
                                if (trust) {
                                    Prefs.trustSource(MainActivity.this, sortedPkg.get(which));
                                } else {
                                    Prefs.allowTarget(MainActivity.this, sortedPkg.get(which));
                                }
                                renderLists();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /* ---------------- 工具 ---------------- */

    private boolean isServiceEnabled() {
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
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
                if (cn.getPackageName().equals(getPackageName())
                        && cn.getClassName().endsWith("GuardService")) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean installed(String pkg) {
        try {
            getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String labelOf(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return "未知";
        }
        if ("*".equals(pkg)) {
            return "任何应用";
        }
        try {
            PackageManager pm = getPackageManager();
            CharSequence c = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            if (c != null && c.length() > 0) {
                return c.toString();
            }
        } catch (Exception ignored) {
        }
        return pkg;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}

