package com.lb.edition;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Tyre-pressure warnings: thresholds per wheel, the on/off switch for background monitoring, and
 * the system notification when a learned sensor reports a pressure outside its range.
 *
 * <p>Kept in its own preferences file: {@link TpmsScanner#resetLearned()} clears "lb_tpms", and
 * forgetting the sensors must not reset the rider's thresholds.
 *
 * <p>A wheel notifies once when it leaves its range (per direction, persisted, so a process restart
 * does not repeat it) and the notification is withdrawn when the pressure is back inside the range
 * by {@link #HYSTERESIS_BAR}. Readings are ignored while learning and for {@link #LEARN_GRACE_MS}
 * after a wheel was learned: the rider has just unscrewed that sensor, so 0 bar is expected.
 */
public final class TpmsAlerts {
    private static final String TAG = "TpmsAlerts";
    private static final String PREFS = "lb_tpms_alert";
    private static final String CHANNEL_ID = "tpms_alert";
    private static final int NOTIF_FRONT = 7101;
    private static final int NOTIF_REAR = 7102;

    public static final float DEFAULT_MIN_BAR = 2.2f;
    public static final float DEFAULT_MAX_BAR = 3.5f;
    private static final float HYSTERESIS_BAR = 0.05f;
    private static final long LEARN_GRACE_MS = 3 * 60_000L;

    public static final String OK = "ok";
    public static final String LOW = "low";
    public static final String HIGH = "high";

    private TpmsAlerts() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ── Configuration ──

    public static boolean isEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean("enabled", true);
    }

    public static float min(Context ctx, boolean front) {
        return prefs(ctx).getFloat(front ? "f_min" : "r_min", DEFAULT_MIN_BAR);
    }

    public static float max(Context ctx, boolean front) {
        return prefs(ctx).getFloat(front ? "f_max" : "r_max", DEFAULT_MAX_BAR);
    }

    /** Current settings for the dashboard. */
    public static String configJson(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", isEnabled(ctx));
            o.put("frontMin", min(ctx, true));
            o.put("frontMax", max(ctx, true));
            o.put("rearMin", min(ctx, false));
            o.put("rearMax", max(ctx, false));
            o.put("defaultMin", DEFAULT_MIN_BAR);
            o.put("defaultMax", DEFAULT_MAX_BAR);
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    /** Store settings from the dashboard; invalid numbers keep the previous value. */
    public static void setConfig(Context ctx, String json) {
        try {
            JSONObject o = new JSONObject(json);
            SharedPreferences.Editor e = prefs(ctx).edit();
            if (o.has("enabled")) e.putBoolean("enabled", o.getBoolean("enabled"));
            putBar(e, o, "frontMin", "f_min");
            putBar(e, o, "frontMax", "f_max");
            putBar(e, o, "rearMin", "r_min");
            putBar(e, o, "rearMax", "r_max");
            e.apply();
        } catch (Exception ex) {
            Log.w(TAG, "setConfig: " + ex);
        }
        if (!isEnabled(ctx)) cancelAll(ctx);
        // Thresholds changed: judge the latest readings again (a fixed value withdraws its warning).
        recheck(ctx);
    }

    private static void putBar(SharedPreferences.Editor e, JSONObject o, String key, String pref) {
        double v = o.optDouble(key, Double.NaN);
        if (!Double.isNaN(v) && v >= 0 && v <= 10) e.putFloat(pref, (float) v);
    }

    /** Language of the app UI ("de"/"en"), mirrored from the dashboard for notification texts. */
    public static void setLang(Context ctx, String lang) {
        if ("de".equals(lang) || "en".equals(lang)) prefs(ctx).edit().putString("lang", lang).apply();
    }

    private static boolean german(Context ctx) {
        String l = prefs(ctx).getString("lang", null);
        if (l == null) l = Locale.getDefault().getLanguage();
        return "de".equals(l);
    }

    // ── Evaluation ──

    /** "low"/"high"/"ok" against the wheel's thresholds, or "" without a reading. */
    public static String status(Context ctx, boolean front, TpmsScanner.TpmsData d) {
        if (ctx == null || d == null) return "";
        if (d.bar < min(ctx, front)) return LOW;
        if (d.bar > max(ctx, front)) return HIGH;
        return OK;
    }

    /** A wheel was (re)learned: forget its warning and give the rider time to screw the sensor on. */
    static void onLearned(Context ctx, boolean front) {
        if (ctx == null) return;
        String p = front ? "f_" : "r_";
        prefs(ctx).edit()
                .remove(p + "state")
                .putLong(p + "grace_until", System.currentTimeMillis() + LEARN_GRACE_MS)
                .apply();
        cancel(ctx, front);
    }

    /** Both sensors forgotten. */
    static void onReset(Context ctx) {
        if (ctx == null) return;
        prefs(ctx).edit().remove("f_state").remove("r_state")
                .remove("f_grace_until").remove("r_grace_until").apply();
        cancelAll(ctx);
    }

    /**
     * Re-judge both stored readings, e.g. after the thresholds changed. Lock order is always
     * TpmsScanner, then TpmsAlerts (the scan path holds TpmsScanner when it calls onReading).
     */
    static void recheck(Context ctx) {
        synchronized (TpmsScanner.class) {
            if (TpmsScanner.frontMac != null && TpmsScanner.front != null) onReading(ctx, true, TpmsScanner.front);
            if (TpmsScanner.rearMac != null && TpmsScanner.rear != null) onReading(ctx, false, TpmsScanner.rear);
        }
    }

    /** Called for every reading of a learned sensor. */
    static synchronized void onReading(Context ctx, boolean front, TpmsScanner.TpmsData d) {
        if (ctx == null || d == null || !isEnabled(ctx)) return;
        if (TpmsScanner.learnState() != null) return;
        SharedPreferences sp = prefs(ctx);
        String p = front ? "f_" : "r_";
        if (System.currentTimeMillis() < sp.getLong(p + "grace_until", 0L)) return;

        float lo = min(ctx, front), hi = max(ctx, front);
        String last = sp.getString(p + "state", OK);
        String now;
        if (d.bar < lo) now = LOW;
        else if (d.bar > hi) now = HIGH;
        else if (!OK.equals(last) && (d.bar < lo + HYSTERESIS_BAR || d.bar > hi - HYSTERESIS_BAR)) now = last;
        else now = OK;

        if (now.equals(last)) return;
        sp.edit().putString(p + "state", now).commit();
        if (OK.equals(now)) {
            Log.i(TAG, (front ? "front" : "rear") + " back in range: " + d.bar);
            cancel(ctx, front);
        } else {
            Log.w(TAG, (front ? "front" : "rear") + " " + now + ": " + d.bar + " bar");
            notify(ctx, front, LOW.equals(now), d, LOW.equals(now) ? lo : hi);
        }
    }

    // ── Notification ──

    private static void notify(Context ctx, boolean front, boolean low, TpmsScanner.TpmsData d, float limit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "No notification permission, warning shown in the dashboard only");
            return;
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        boolean de = german(ctx);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                de ? "Reifendruck-Warnungen" : "Tyre pressure warnings", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(de ? "Druck eines angelernten Reifens außerhalb des eingestellten Bereichs"
                : "Pressure of a learned tyre outside the set range");
        nm.createNotificationChannel(ch);

        Locale loc = de ? Locale.GERMANY : Locale.UK;
        String wheel = de ? (front ? "vorne" : "hinten") : (front ? "Front" : "Rear");
        String title = de
                ? "Reifendruck " + wheel + (low ? " zu niedrig" : " zu hoch")
                : wheel + " tyre pressure too " + (low ? "low" : "high");
        String time = new SimpleDateFormat("HH:mm", loc).format(new Date(d.timestampMs));
        String text = de
                ? String.format(loc, "%.2f bar (%s %.2f bar), gemessen %s", d.bar, low ? "Minimum" : "Maximum", limit, time)
                : String.format(loc, "%.2f bar (%s %.2f bar), measured %s", d.bar, low ? "minimum" : "maximum", limit, time);

        Intent open = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, front ? 11 : 12, open, PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_STATUS)
                .setWhen(d.timestampMs)
                .setShowWhen(true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(front ? NOTIF_FRONT : NOTIF_REAR, n);
        } catch (SecurityException e) {
            Log.w(TAG, "notify: " + e.getMessage());
        }
    }

    private static void cancel(Context ctx, boolean front) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(front ? NOTIF_FRONT : NOTIF_REAR);
    }

    private static void cancelAll(Context ctx) {
        cancel(ctx, true);
        cancel(ctx, false);
    }
}
