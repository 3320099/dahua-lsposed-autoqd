package com.example.dahuacheckin;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XposedBridge;

/**
 * 后台自动签到调度器，运行在目标 APP 进程内（因此可直接访问其私有数据与网络权限）。
 *
 * 工作机制：
 *   1. 用户首次打开积分商城页时，注入脚本把页面里的 token / identifycode 回传给本类缓存。
 *   2. Application 启动时按「日期种子 + 多时段池」注册当天随机 Alarm（精确到秒），
 *      请求之间再插入随机停顿，避免每天同一时刻、同一毫秒节奏的固定特征。
 *   3. 到点由 PendingIntent 拉起目标 APP 的 Launcher Activity，Hook 在 onCreate 前静默 finish，
 *      同时用缓存凭证在后台线程「查状态 → 未签才签」，错过时段则在进程启动时随机延迟补签。
 */
public final class BackgroundScheduler {

    static final String TARGET_PKG = "com.bocai.dahuatech";
    static final String EXTRA_ALARM = "dh_auto_checkin_alarm";
    static final String EXTRA_BOOT = "dh_auto_checkin_boot";

    private static final String TAG = "[DahuaAutoCheckin] ";
    private static final String BASE = "https://mall.dahuatech.com";
    private static final String PREFS = "dh_auto_checkin_cache";
    private static final int REQUEST_CODE = 1001;
    // 贴近真实使用习惯的四个自然时段（起止分钟，含边界）：08:00-10:30 / 11:30-14:00 / 17:30-20:30 / 21:00-22:30
    private static final int[][] TIME_WINDOWS = {
            {8 * 60, 10 * 60 + 30},
            {11 * 60 + 30, 14 * 60},
            {17 * 60 + 30, 20 * 60 + 30},
            {21 * 60, 22 * 60 + 30}
    };
    private static final AtomicBoolean CATCHUP_SCHEDULED = new AtomicBoolean(false);
    private static final TimeZone TZ = TimeZone.getTimeZone("Asia/Shanghai");
    private static final Pattern DATE_PATTERN = Pattern.compile("20[0-9]{2}-[0-9]{2}-[0-9]{2}");
    private static final Pattern EXP_PATTERN = Pattern.compile("\"exp\"[ ]*:[ ]*([0-9]+)");

    private BackgroundScheduler() {
    }

    /** 由注入脚本的 evaluateJavascript 回调触发，保存页面凭证。 */
    public static void saveCredentials(Context context, String jsResult) {
        if (context == null || jsResult == null || jsResult.length() < 10) {
            return;
        }
        try {
            String raw = jsResult.trim();
            if (raw.startsWith("\"") && raw.endsWith("\"")) {
                raw = new JSONObject("{\"v\":" + raw + "}").getString("v");
            }
            JSONObject obj = new JSONObject(raw);
            String token = obj.optString("token", "");
            String identify = obj.optString("identify", "");
            if (token.isEmpty()) {
                return;
            }
            context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString("token", token)
                    .putString("identify", identify)
                    .apply();
            XposedBridge.log(TAG + "credential cached, identify=" + identify);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "save credentials skipped: " + t);
        }
    }

    /** 每次目标 APP 进程启动时重新注册当天/次日定时。 */
    public static void schedule(Context context) {
        if (context == null) {
            return;
        }
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = buildAlarmIntent(context);
            if (am == null || pi == null) {
                return;
            }
            long trigger = nextTriggerMillis();
            am.cancel(pi);
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi);
            } catch (Throwable exactErr) {
                // Android 14+ 可能限制精确闹钟，退到允许打盹的普通闹钟
                try {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi);
                } catch (Throwable idleErr) {
                    am.set(AlarmManager.RTC_WAKEUP, trigger, pi);
                }
            }
            Calendar c = Calendar.getInstance(TZ);
            c.setTimeInMillis(trigger);
            XposedBridge.log(TAG + "alarm scheduled at " + dateKey(c) + " "
                    + String.format("%02d:%02d:%02d", c.get(Calendar.HOUR_OF_DAY),
                    c.get(Calendar.MINUTE), c.get(Calendar.SECOND)));
            scheduleCatchup(context);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "schedule failed: " + t);
        }
    }

    /** 今日随机时段已过且尚未签到时，在进程启动后随机延迟 20~90 秒补签。 */
    private static void scheduleCatchup(Context context) {
        Calendar now = Calendar.getInstance(TZ);
        String today = dateKey(now);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (plannedMillisFor(now) > now.getTimeInMillis()
                || today.equals(prefs.getString("last_date", ""))
                || !CATCHUP_SCHEDULED.compareAndSet(false, true)) {
            return;
        }
        long delay = 20_000L + new Random().nextInt(70_000);
        XposedBridge.log(TAG + "today window missed, catchup in " + (delay / 1000) + "s");
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            CATCHUP_SCHEDULED.set(false);
            runBackgroundCheckin(context.getApplicationContext());
        }, delay);
    }

    private static PendingIntent buildAlarmIntent(Context context) {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(TARGET_PKG);
        if (launch == null) {
            return null;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        launch.putExtra(EXTRA_ALARM, true);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(context, REQUEST_CODE, launch, flags);
    }

    private static long nextTriggerMillis() {
        Calendar now = Calendar.getInstance(TZ);
        long todayPlan = plannedMillisFor(now);
        if (todayPlan > now.getTimeInMillis()) {
            return todayPlan;
        }
        Calendar tomorrow = (Calendar) now.clone();
        tomorrow.add(Calendar.DATE, 1);
        return plannedMillisFor(tomorrow);
    }

    /** 用 SHA-256 把日期派生为种子：同一天结果稳定，连续日期之间互不相关。 */
    private static long daySeed(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            long seed = 0;
            for (int i = 0; i < 8; i++) {
                seed = (seed << 8) | (digest[i] & 0xFFL);
            }
            return seed;
        } catch (Throwable t) {
            return key.hashCode();
        }
    }

    private static long plannedMillisFor(Calendar day) {
        Random r = new Random(daySeed(dateKey(day)));
        int[] w = TIME_WINDOWS[r.nextInt(TIME_WINDOWS.length)];
        Calendar c = (Calendar) day.clone();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.MINUTE, w[0] + r.nextInt(w[1] - w[0]));
        c.add(Calendar.SECOND, r.nextInt(60));
        return c.getTimeInMillis();
    }

    private static void randomPause() {
        try {
            Thread.sleep(600L + new Random().nextInt(2000)); // 0.6~2.6 秒
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 定时触发后在后台线程执行签到，持 PARTIAL_WAKE_LOCK 防止执行中被休眠。 */
    public static void runBackgroundCheckin(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock lock = pm == null ? null
                    : pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DahuaAutoCheckin:bg");
            if (lock != null) {
                try {
                    lock.acquire(60_000L);
                } catch (Throwable ignored) {
                }
            }
            try {
                perform(app);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "background checkin error: " + t);
            } finally {
                if (lock != null && lock.isHeld()) {
                    try {
                        lock.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "dh-auto-checkin").start();
    }

    private static void perform(Context context) throws java.io.IOException {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String token = prefs.getString("token", "");
        String identify = prefs.getString("identify", "");
        if (token.isEmpty()) {
            XposedBridge.log(TAG + "no cached credential, wait for H5 injection once");
            return;
        }
        Long exp = parseExp(token);
        if (exp != null && exp * 1000L < System.currentTimeMillis()) {
            XposedBridge.log(TAG + "cached token expired, please login in app");
            return;
        }

        Map<String, String> h = commonHeaders(token, identify);
        String dateResp = post("/other/api/specialCata/getDate", "", h);
        Matcher m = DATE_PATTERN.matcher(dateResp == null ? "" : dateResp);
        String today = m.find() ? m.group() : dateKey(Calendar.getInstance(TZ));
        String[] parts = today.split("-");
        String year = parts[0], month = parts[1];
        randomPause();

        // 1) 检测当天签到情况
        String queryBody = "{\"onlyToday\":false,\"year\":" + year + ",\"month\":" + month + "}";
        String queryResp = post("/other/api/check/queryCheck", queryBody, h);
        if (queryResp != null && queryResp.contains(today)) {
            XposedBridge.log(TAG + "today already checked: " + today + ", skip");
            prefs.edit().putString("last_date", today).apply();
            return;
        }
        if (today.equals(prefs.getString("last_date", ""))) {
            XposedBridge.log(TAG + "already checked " + today + " (local), skip");
            return;
        }

        // 2) 未签到才执行签到
        randomPause();
        String checkBody = "{\"date\":\"" + today + "\",\"year\":\"" + year
                + "\",\"month\":\"" + month + "\",\"type\":0}";
        String checkResp = post("/other/api/check/check", checkBody, h);
        XposedBridge.log(TAG + "check response: " + safe(checkResp));
        prefs.edit().putString("last_date", today).apply();
    }

    private static Map<String, String> commonHeaders(String token, String identify) {
        Map<String, String> h = new HashMap<>();
        h.put("accesstoken", token);
        h.put("identifycode", identify);
        h.put("channel", "APP");
        h.put("version", "1.0");
        h.put("x-requested-with", "com.bocai.dahuatech");
        h.put("origin", BASE);
        h.put("referer", BASE + "/appNew/");
        h.put("accept", "application/json, text/plain, */*");
        h.put("phonemodel", "OnePlusPJF110");
        h.put("user-agent", "Mozilla/5.0 (Linux; Android 15; PJF110 Build/UKQ1.231108.001; wv) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/144.0.7559.59 Mobile Safari/537.36");
        return h;
    }

    private static String post(String path, String body, Map<String, String> headers) throws java.io.IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(BASE + path).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(15_000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = readAll(is);
        if (code == 401 || code == 403) {
            throw new IllegalStateException("HTTP " + code + ", token/cookie expired");
        }
        return resp;
    }

    private static String readAll(InputStream is) throws java.io.IOException {
        if (is == null) {
            return "";
        }
        try (InputStream in = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static Long parseExp(String token) {
        try {
            String[] seg = token.split("\\.");
            if (seg.length < 2) {
                return null;
            }
            String p = seg[1].replace('-', '+').replace('_', '/');
            while (p.length() % 4 != 0) {
                p += "=";
            }
            String json = new String(android.util.Base64.decode(p, android.util.Base64.DEFAULT),
                    StandardCharsets.UTF_8);
            Matcher m = EXP_PATTERN.matcher(json);
            return m.find() ? Long.parseLong(m.group(1)) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String dateKey(Calendar c) {
        return String.format("%04d-%02d-%02d", c.get(Calendar.YEAR),
                c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    private static String safe(String s) {
        return s == null ? "<null>" : (s.length() > 400 ? s.substring(0, 400) : s);
    }
}
