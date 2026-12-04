package com.hyb.jumpguard;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

    private TextView tvService, tvOverlay, tvNotif, tvModeDesc, tvToday, tvTotal;
    private TextView chipStrict, chipNormal, chipLoose, chipSensLow, chipSensMid, chipSensHigh;
    private Switch swEnable;
    private TextView tvSwitchDesc;
    private LinearLayout boxPairs, boxLogs;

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
        tvOverlay = findViewById(R.id.tv_overlay_state);
        tvNotif = findViewById(R.id.tv_notif_state);
        tvModeDesc = findViewById(R.id.tv_mode_desc);
        tvToday = findViewById(R.id.tv_today);
        tvTotal = findViewById(R.id.tv_total);
        tvSwitchDesc = findViewById(R.id.tv_switch_desc);
        swEnable = findViewById(R.id.sw_enable);
        boxPairs = findViewById(R.id.box_pairs);
        boxLogs = findViewById(R.id.box_logs);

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

        findViewById(R.id.btn_overlay).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Settings.canDrawOverlays(MainActivity.this)) {
                    toast("悬浮窗权限已开启");
                    return;
                }
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    toast("打不开悬浮窗设置");
                }
            }
        });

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
                Prefs.setShakeThreshold(MainActivity.this, 4.5f);
                refreshSens();
            }
        });
        chipSensMid.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShakeThreshold(MainActivity.this, 3.2f);
                refreshSens();
            }
        });
        chipSensHigh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShakeThreshold(MainActivity.this, 2.2f);
                refreshSens();
            }
        });

        findViewById(R.id.btn_add_pair).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddPairDialog();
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

        boolean ov = Settings.canDrawOverlays(this);
        tvOverlay.setText(ov ? "已开启 · 拦截卡片可弹出" : "未开启 · 只能走通知栏提示");
        tvOverlay.setTextColor(getColor(ov ? R.color.ok : R.color.amber));

        boolean nf = Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        tvNotif.setText(nf ? "已开启" : "未开启 · 通知栏提醒不可用");
        tvNotif.setTextColor(getColor(nf ? R.color.ok : R.color.amber));

        tvToday.setText(String.valueOf(Prefs.todayCount(this)));
        tvTotal.setText(String.valueOf(Prefs.totalCount(this)));

        refreshMode();
        refreshSens();
        renderPairs();
        renderLogs();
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
        applyChip(chipSensLow, t >= 4.0f);
        applyChip(chipSensMid, t >= 2.8f && t < 4.0f);
        applyChip(chipSensHigh, t < 2.8f);
    }

    private void applyChip(TextView v, boolean on) {
        v.setBackgroundResource(on ? R.drawable.bg_chip_on : R.drawable.bg_chip);
        v.setTextColor(on ? 0xFFFFFFFF : getColor(R.color.text_sub));
    }

    /* ---------------- 列表渲染 ---------------- */

    private void renderPairs() {
        boxPairs.removeAllViews();
        Set<String> set = Prefs.allowPairs(this);
        List<String> list = new ArrayList<>(set);
        Collections.sort(list);
        if (list.isEmpty()) {
            boxPairs.addView(hint("还没有放行任何应用。被拦截时点「永久允许」会自动加到这里。"));
            return;
        }
        for (final String key : list) {
            String[] parts = key.split("\\|", 2);
            String src = parts.length > 0 ? parts[0] : "*";
            String dst = parts.length > 1 ? parts[1] : key;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(9), 0, dp(9));

            TextView tv = new TextView(this);
            tv.setText(("*".equals(src) ? "任何应用 → " : labelOf(src) + " → ") + labelOf(dst));
            tv.setTextSize(13f);
            tv.setTextColor(getColor(R.color.text));
            row.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView del = new TextView(this);
            del.setText("移除");
            del.setTextSize(12f);
            del.setTextColor(getColor(R.color.bad));
            del.setPadding(dp(10), dp(4), dp(4), dp(4));
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.removePair(MainActivity.this, key);
                    renderPairs();
                }
            });
            row.addView(del);
            boxPairs.addView(row);

            View line = new View(this);
            line.setBackgroundColor(getColor(R.color.line));
            boxPairs.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
        }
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

    private void showAddPairDialog() {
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

        final boolean[] checked = new boolean[sortedPkg.size()];
        new AlertDialog.Builder(this)
                .setTitle("选择永久放行的目标应用")
                .setMultiChoiceItems(sortedLabel.toArray(new String[0]), checked,
                        new android.content.DialogInterface.OnMultiChoiceClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which, boolean isChecked) {
                                checked[which] = isChecked;
                            }
                        })
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        for (int i = 0; i < checked.length; i++) {
                            if (checked[i]) {
                                Prefs.addWildcardPair(MainActivity.this, sortedPkg.get(i));
                            }
                        }
                        renderPairs();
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
