package com.hyb.jumpguard;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 本地配置与记录存储。
 */
public final class Prefs {

    private static final String FILE = "jumpguard";

    public static final int MODE_STRICT = 0;
    public static final int MODE_NORMAL = 1;
    public static final int MODE_LOOSE = 2;

    private Prefs() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static boolean enabled(Context c) {
        return sp(c).getBoolean("enabled", true);
    }

    public static void setEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("enabled", v).apply();
    }

    public static int mode(Context c) {
        return sp(c).getInt("mode", MODE_NORMAL);
    }

    public static void setMode(Context c, int m) {
        sp(c).edit().putInt("mode", m).apply();
    }

    public static float shakeThreshold(Context c) {
        SharedPreferences p = sp(c);
        float v = p.getFloat("shake", 8.0f);
        // 2.2 换了新标尺（旧版 4.5/3.2/2.2 太灵敏，走路都会触发），升级时迁移一次
        if (!p.getBoolean("shake_v2", false)) {
            if (v < 5.5f) {
                v = 8.0f;
            }
            p.edit().putFloat("shake", v).putBoolean("shake_v2", true).apply();
        }
        return v;
    }

    public static void setShakeThreshold(Context c, float v) {
        sp(c).edit().putFloat("shake", v).apply();
    }

    /* ---------------- 永久放行 ---------------- */

    public static Set<String> allowPairs(Context c) {
        return new HashSet<>(sp(c).getStringSet("pairs", new HashSet<String>()));
    }

    public static void addPair(Context c, String src, String dst) {
        Set<String> s = allowPairs(c);
        s.add(src + "|" + dst);
        sp(c).edit().putStringSet("pairs", s).apply();
    }

    public static void addWildcardPair(Context c, String dst) {
        addPair(c, "*", dst);
    }

    public static void removePair(Context c, String key) {
        Set<String> s = allowPairs(c);
        s.remove(key);
        sp(c).edit().putStringSet("pairs", s).apply();
    }

    public static boolean isAllowedPair(Context c, String src, String dst) {
        Set<String> s = sp(c).getStringSet("pairs", new HashSet<String>());
        return s.contains(src + "|" + dst) || s.contains("*|" + dst);
    }

    /* ---------------- 计数 ---------------- */

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date());
    }

    public static int todayCount(Context c) {
        SharedPreferences p = sp(c);
        if (!today().equals(p.getString("countDay", ""))) {
            return 0;
        }
        return p.getInt("count", 0);
    }

    public static void bumpToday(Context c) {
        SharedPreferences p = sp(c);
        int n = today().equals(p.getString("countDay", "")) ? p.getInt("count", 0) : 0;
        p.edit().putString("countDay", today()).putInt("count", n + 1).apply();
    }

    public static int totalCount(Context c) {
        return sp(c).getInt("total", 0);
    }

    public static void bumpTotal(Context c) {
        sp(c).edit().putInt("total", sp(c).getInt("total", 0) + 1).apply();
    }

    /* ---------------- 记录 ---------------- */

    public static void addLog(Context c, String src, String dst, String reason, String action) {
        try {
            JSONArray old = logs(c);
            JSONArray arr = new JSONArray();
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("s", src == null ? "" : src);
            o.put("d", dst == null ? "" : dst);
            o.put("r", reason == null ? "" : reason);
            o.put("a", action == null ? "" : action);
            arr.put(o);
            for (int i = 0; i < old.length() && i < 199; i++) {
                arr.put(old.get(i));
            }
            sp(c).edit().putString("logs", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public static JSONArray logs(Context c) {
        try {
            return new JSONArray(sp(c).getString("logs", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static void clearLogs(Context c) {
        sp(c).edit().remove("logs").apply();
    }

    /* ---------------- 信任模型（v2） ---------------- */

    private static final String[] DEFAULT_TARGETS = {
            "com.eg.android.AlipayGphone",   // 支付宝
            "com.tencent.mm",                 // 微信 / 微信支付
            "com.unionpay",                   // 云闪付
            "com.android.chrome",
            "com.tencent.mtt",
            "com.uc.browser",
            "com.heytap.browser",
            "com.android.browser",
    };

    /** 被信任的源应用：它发起的任何跳转都不拦 */
    public static Set<String> trustedSources(Context c) {
        return new HashSet<>(sp(c).getStringSet("trusted", new HashSet<String>()));
    }

    public static void trustSource(Context c, String pkg) {
        Set<String> s = trustedSources(c);
        s.add(pkg);
        sp(c).edit().putStringSet("trusted", s).apply();
    }

    public static void untrustSource(Context c, String pkg) {
        Set<String> s = trustedSources(c);
        s.remove(pkg);
        sp(c).edit().putStringSet("trusted", s).apply();
    }

    public static boolean isTrustedSource(Context c, String pkg) {
        return trustedSources(c).contains(pkg);
    }

    /** 始终放行的目标应用 */
    public static Set<String> allowedTargets(Context c) {
        Set<String> s = new HashSet<>(sp(c).getStringSet("targets", new HashSet<String>()));
        if (s.isEmpty()) {
            for (String p : DEFAULT_TARGETS) {
                s.add(p);
            }
        }
        return s;
    }

    public static void allowTarget(Context c, String pkg) {
        Set<String> s = allowedTargets(c);
        s.add(pkg);
        sp(c).edit().putStringSet("targets", s).apply();
    }

    public static void unallowTarget(Context c, String pkg) {
        Set<String> s = allowedTargets(c);
        s.remove(pkg);
        sp(c).edit().putStringSet("targets", s).apply();
    }

    public static boolean isAllowedTarget(Context c, String pkg) {
        return allowedTargets(c).contains(pkg);
    }

    /** 支付类目标：无论什么情况都不拦 */
    public static boolean isPaymentTarget(String pkg) {
        return "com.eg.android.AlipayGphone".equals(pkg) || "com.tencent.mm".equals(pkg);
    }

    /** 累计拦截次数，用于判断某个源应用是不是「惯犯」 */
    public static void bumpBlocked(Context c, String src, long nowMs) {
        StringBuilder sb = new StringBuilder();
        String old = sp(c).getString("bcv", "");
        long cutoff = nowMs - 6 * 3600_000L;
        if (!old.isEmpty()) {
            for (String seg : old.split(";")) {
                int i = seg.lastIndexOf('|');
                if (i <= 0) {
                    continue;
                }
                try {
                    long ts = Long.parseLong(seg.substring(i + 1));
                    if (ts >= cutoff) {
                        sb.append(seg).append(';');
                    }
                } catch (Exception ignored) {
                }
            }
        }
        sb.append(src).append('|').append(nowMs).append(';');
        sp(c).edit().putString("bcv", sb.toString()).apply();
    }

    public static int blockedCount(Context c, String src) {
        return blockedCount(c, src, 2 * 3600_000L, System.currentTimeMillis());
    }

    /** 只统计最近 windowMs 内的拦截：老账不再算分，避免一次误判永久背上污点 */
    public static int blockedCount(Context c, String src, long windowMs, long nowMs) {
        String old = sp(c).getString("bcv", "");
        if (old.isEmpty()) {
            return 0;
        }
        int n = 0;
        long cutoff = nowMs - windowMs;
        for (String seg : old.split(";")) {
            int i = seg.lastIndexOf('|');
            if (i <= 0) {
                continue;
            }
            if (!seg.substring(0, i).equals(src)) {
                continue;
            }
            try {
                if (Long.parseLong(seg.substring(i + 1)) >= cutoff) {
                    n++;
                }
            } catch (Exception ignored) {
            }
        }
        return n;
    }

    public static boolean isSuspect(Context c, String src) {
        return blockedCount(c, src) >= 2;
    }

    /* ---------------- 路径习惯 ---------------- */

    /**
     * 用户自己走通的路径（没被拦的那些）。同一对走够 4 次，就当成熟路，
     * 24 小时内直接放行——插件自己学会哪些跳转是日常，不用用户一条条加白名单。
     */
    public static void noteHabit(Context c, String src, String dst) {
        if (src == null || dst == null) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            org.json.JSONObject all = new org.json.JSONObject(sp(c).getString("habits", "{}"));
            String key = src + ">" + dst;
            org.json.JSONObject o = all.optJSONObject(key);
            long last = o == null ? 0 : o.optLong("t", 0);
            int n = (o == null || now - last > 24 * 3600_000L) ? 0 : o.optInt("n", 0);
            all.put(key, new org.json.JSONObject().put("n", n + 1).put("t", now));
            // 只留最近 60 条，别把配置撑大
            if (all.length() > 60) {
                java.util.Iterator<String> it = all.keys();
                if (it.hasNext()) {
                    all.remove(it.next());
                }
            }
            sp(c).edit().putString("habits", all.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public static boolean isHabitPath(Context c, String src, String dst) {
        try {
            org.json.JSONObject all = new org.json.JSONObject(sp(c).getString("habits", "{}"));
            org.json.JSONObject o = all.optJSONObject(src + ">" + dst);
            if (o == null) {
                return false;
            }
            return o.optInt("n", 0) >= 4
                    && System.currentTimeMillis() - o.optLong("t", 0) < 24 * 3600_000L;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean notifyEnabled(Context c) {
        return sp(c).getBoolean("notify", true);
    }

    public static void setNotifyEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("notify", v).apply();
    }

    /* ---------------- 崩溃兜底 ---------------- */

    /** 用 commit 同步落盘，保证进程被杀之前写得进去 */
    public static void addCrash(Context c, String stack) {
        try {
            JSONArray old = logs(c);
            JSONArray arr = new JSONArray();
            JSONObject o = new JSONObject();
            o.put("t", System.currentTimeMillis());
            o.put("s", "崩溃报告");
            o.put("d", "");
            o.put("r", stack == null ? "" : stack);
            o.put("a", "需要修复");
            arr.put(o);
            for (int i = 0; i < old.length() && i < 30; i++) {
                arr.put(old.get(i));
            }
            sp(c).edit().putString("logs", arr.toString()).commit();
        } catch (Throwable ignored) {
        }
    }

    public static void installCrashHandler(final Context c) {
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    try {
                        java.io.StringWriter sw = new java.io.StringWriter();
                        e.printStackTrace(new java.io.PrintWriter(sw));
                        String s = sw.toString();
                        if (s.length() > 1500) {
                            s = s.substring(0, 1500);
                        }
                        addCrash(c.getApplicationContext(), s);
                    } catch (Throwable ignored) {
                    }
                    if (prev != null) {
                        prev.uncaughtException(t, e);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
}

