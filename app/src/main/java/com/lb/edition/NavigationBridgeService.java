package com.lb.edition;

import android.app.Notification;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.Calendar;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the turn-by-turn notification of a navigation app and forwards it to the scooter display
 * (Opcode 0xF0, see {@link CommandBuilder#setNavigation}).
 *
 * Direction codes are those of the manufacturer app's ScooterNavigationCommandMapper:
 * 0x00 none, 0x02/0x03 left/right, 0x04/0x05 sharp left/right, 0x06/0x07 slight left/right
 * (0x07 is also what it sends for straight on), 0x08+n roundabout counter-clockwise exit n,
 * 0x10+n roundabout clockwise exit n (n = 1..7, plain 0x08/0x10 without an exit number),
 * 0x18 U-turn, 0x19 destination.
 */
public class NavigationBridgeService extends NotificationListenerService {
    private static final String TAG = "NavBridge";

    private static final Set<String> NAV_PACKAGES = Set.of(
            "net.osmand.plus",             // OsmAnd~ (F-Droid)
            "net.osmand",                  // OsmAnd
            "app.organicmaps",             // Organic Maps (F-Droid)
            "com.google.android.apps.maps" // Google Maps (optional)
    );

    static final int DIR_NONE = 0x00;
    static final int DIR_LEFT = 0x02;
    static final int DIR_RIGHT = 0x03;
    static final int DIR_SHARP_LEFT = 0x04;
    static final int DIR_SHARP_RIGHT = 0x05;
    static final int DIR_SLIGHT_LEFT = 0x06;
    static final int DIR_SLIGHT_RIGHT = 0x07;
    static final int DIR_STRAIGHT = 0x07;                // manufacturer app: depart/straight -> 7
    static final int DIR_ROUNDABOUT_CCW = 0x08;          // right-hand traffic (DE): counter-clockwise
    static final int DIR_U_TURN = 0x18;
    static final int DIR_DESTINATION = 0x19;

    /** Never send faster than this; a newer state within the window is sent when it ends. */
    private static final long MIN_INTERVAL_MS = 1000L;
    /** Re-send an unchanged state at most this often (keeps the display fed, no spam). */
    private static final long REPEAT_INTERVAL_MS = 10_000L;

    private static final Pattern DIST = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUR_H_MIN = Pattern.compile("(\\d+)\\s*(?:h|std\\.?)\\s*(\\d+)\\s*min", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUR_H = Pattern.compile("(\\d+)\\s*(?:h|std\\.?)(?![a-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUR_MIN = Pattern.compile("(\\d+)\\s*min\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ARRIVAL = Pattern.compile("\\b(?:ankunft|eta|arrival|arrive|an)\\b\\s*:?\\s*(\\d{1,2}):(\\d{2})", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXIT_NUM = Pattern.compile("(\\d)\\s*\\.?\\s*(?:ausfahrt|exit)|(?:ausfahrt|exit)\\s*(\\d)\\b|(\\d)(?:st|nd|rd|th)\\s+exit", Pattern.CASE_INSENSITIVE);
    private static final String[][] EXIT_WORDS = {
            {"erste", "first"}, {"zweite", "second"}, {"dritte", "third"}, {"vierte", "fourth"},
            {"fünfte", "fifth"}, {"sechste", "sixth"}, {"siebte", "seventh"}};

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean navigating = false;
    private String lastKey = null;
    private long lastSentAt = 0L;
    private Runnable pending = null;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !NAV_PACKAGES.contains(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;

        Bundle extras = n.extras;
        String title = str(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = str(extras.getCharSequence(Notification.EXTRA_TEXT));
        String sub = str(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        if (title.isEmpty() && text.isEmpty()) return;

        // Distance to the next maneuver: the title first, so a total distance in the sub-text
        // (remaining route) is not mistaken for it.
        long dist = parseDistanceMeters(title);
        if (dist < 0) dist = parseDistanceMeters(text);
        if (dist < 0) dist = 0;

        int direction = detectDirection(title + " " + text);
        String road = !text.isEmpty() ? text : title;
        int minutes = parseRemainingMinutes(sub);
        if (minutes < 0) minutes = parseRemainingMinutes(text);
        if (minutes < 0) minutes = 0;

        navigating = true;
        submit(direction, dist, road, minutes);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !NAV_PACKAGES.contains(sbn.getPackageName())) return;
        if (!navigating) return;
        navigating = false;
        cancelPending();
        lastKey = null;
        BleManager ble = BleManager.activeInstance;
        if (ble != null) ble.clearNavigation();
    }

    @Override
    public void onListenerDisconnected() {
        cancelPending();
        super.onListenerDisconnected();
    }

    // ── Send throttling ──

    private void submit(int direction, long dist, String road, int minutes) {
        String key = direction + "|" + dist + "|" + road + "|" + minutes;
        long now = SystemClock.elapsedRealtime();
        if (key.equals(lastKey) && now - lastSentAt < REPEAT_INTERVAL_MS) return;

        cancelPending();
        long wait = MIN_INTERVAL_MS - (now - lastSentAt);
        Runnable send = () -> {
            pending = null;
            BleManager ble = BleManager.activeInstance;
            if (ble == null || !navigating) return;
            lastKey = key;
            lastSentAt = SystemClock.elapsedRealtime();
            Log.d(TAG, String.format(Locale.US, "nav dir=0x%02X dist=%d m min=%d road=%s",
                    direction, dist, minutes, road));
            ble.setNavigation(direction, dist, road, minutes);
        };
        if (wait <= 0) send.run();
        else { pending = send; main.postDelayed(send, wait); }
    }

    private void cancelPending() {
        if (pending != null) { main.removeCallbacks(pending); pending = null; }
    }

    // ── Parsing ──

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    /** Metres from the first "123 m" / "1,2 km" in s, or -1. */
    static long parseDistanceMeters(String s) {
        if (s == null) return -1;
        Matcher m = DIST.matcher(s);
        if (!m.find()) return -1;
        double val = Double.parseDouble(m.group(1).replace(',', '.'));
        return "km".equalsIgnoreCase(m.group(2)) ? Math.round(val * 1000.0) : Math.round(val);
    }

    /** Minutes to the destination from "1 h 5 min", "2 h", "12 min" or "Ankunft 14:32"; -1 if none. */
    static int parseRemainingMinutes(String s) {
        if (s == null || s.isEmpty()) return -1;
        Matcher m = DUR_H_MIN.matcher(s);
        if (m.find()) return clampMin(Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2)));
        m = DUR_MIN.matcher(s);
        if (m.find()) return clampMin(Integer.parseInt(m.group(1)));
        m = DUR_H.matcher(s);
        if (m.find()) return clampMin(Integer.parseInt(m.group(1)) * 60);
        m = ARRIVAL.matcher(s);
        if (m.find()) {
            int h = Integer.parseInt(m.group(1)), mi = Integer.parseInt(m.group(2));
            if (h > 23 || mi > 59) return -1;
            Calendar c = Calendar.getInstance();
            int nowMin = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
            int diff = h * 60 + mi - nowMin;
            if (diff < 0) diff += 24 * 60;   // arrival after midnight
            return clampMin(diff);
        }
        return -1;
    }

    private static int clampMin(int v) { return Math.max(0, Math.min(255, v)); }

    /** Direction code for an instruction text (German and English), most specific match first. */
    static int detectDirection(String s) {
        String low = s.toLowerCase(Locale.ROOT);
        boolean left = has(low, "links") || has(low, "left");
        boolean right = has(low, "rechts") || has(low, "right");

        if (low.contains("ziel") || low.contains("destination") || low.contains("angekommen")
                || has(low, "arrive") || has(low, "arrived")) return DIR_DESTINATION;
        if (has(low, "wenden") || has(low, "wende") || low.contains("u-turn") || has(low, "kehrt"))
            return DIR_U_TURN;
        if (low.contains("kreisverkehr") || low.contains("kreisel") || low.contains("roundabout")) {
            int exit = exitNumber(low);
            return exit > 0 ? DIR_ROUNDABOUT_CCW + exit : DIR_ROUNDABOUT_CCW;
        }
        boolean sharp = has(low, "scharf") || has(low, "sharp");
        boolean slight = has(low, "leicht") || has(low, "halb") || has(low, "slight")
                || has(low, "halten") || has(low, "keep") || has(low, "gabelung") || has(low, "fork")
                || has(low, "einfädeln") || has(low, "merge");
        if (left && !right) return sharp ? DIR_SHARP_LEFT : slight ? DIR_SLIGHT_LEFT : DIR_LEFT;
        if (right && !left) return sharp ? DIR_SHARP_RIGHT : slight ? DIR_SLIGHT_RIGHT : DIR_RIGHT;
        if (has(low, "geradeaus") || has(low, "straight") || has(low, "weiter")
                || has(low, "continue") || has(low, "folgen") || has(low, "follow")) return DIR_STRAIGHT;
        return DIR_NONE;
    }

    /** Roundabout exit 1..7 from "2. Ausfahrt", "Ausfahrt 2", "2nd exit", "zweite Ausfahrt"; 0 if none. */
    static int exitNumber(String low) {
        Matcher m = EXIT_NUM.matcher(low);
        if (m.find()) {
            String g = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            int n = Integer.parseInt(g);
            return n >= 1 && n <= 7 ? n : 0;
        }
        for (int i = 0; i < EXIT_WORDS.length; i++) {
            for (String w : EXIT_WORDS[i]) if (low.contains(w)) return i + 1;
        }
        return 0;
    }

    /** Whole-word match, so "Linkstraße" or "Rechtsanwalt" do not count as a direction. */
    private static boolean has(String low, String word) {
        int i = low.indexOf(word);
        while (i >= 0) {
            boolean startOk = i == 0 || !Character.isLetter(low.charAt(i - 1));
            int e = i + word.length();
            boolean endOk = e >= low.length() || !Character.isLetter(low.charAt(e));
            if (startOk && endOk) return true;
            i = low.indexOf(word, i + 1);
        }
        return false;
    }
}
