package com.lb.edition;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class NavigationBridgeService extends NotificationListenerService {

    private static final Set<String> NAV_PACKAGES = Set.of(
            "net.osmand.plus",             // OsmAnd~ (F-Droid)
            "net.osmand",                  // OsmAnd
            "app.organicmaps",             // Organic Maps (F-Droid)
            "com.google.android.apps.maps" // Google Maps (optional)
    );

    private static final Pattern DIST_PATTERN = Pattern.compile("(\\d+(?:[.,]\\d+)?)\\s*(km|m)\\b", Pattern.CASE_INSENSITIVE);
    private boolean wasNavigating = false;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !NAV_PACKAGES.contains(sbn.getPackageName())) return;
        BleManager ble = BleManager.activeInstance;
        if (ble == null) return;

        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;

        Bundle extras = n.extras;
        CharSequence titleCs = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence subCs = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);

        String title = titleCs != null ? titleCs.toString().trim() : "";
        String text = textCs != null ? textCs.toString().trim() : "";
        String sub = subCs != null ? subCs.toString().trim() : "";
        String combined = (title + " " + text + " " + sub).trim();
        if (combined.isEmpty()) return;

        int distanceMeters = parseDistanceMeters(combined);
        int iconId = detectIconId(combined);
        String street = !text.isEmpty() ? text : title;
        int status = !wasNavigating ? 0x05 : (iconId == 0x19 ? 0x01 : 0x06);

        wasNavigating = true;
        ble.setNavigation(iconId, distanceMeters, street, status);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !NAV_PACKAGES.contains(sbn.getPackageName())) return;
        BleManager ble = BleManager.activeInstance;
        if (ble != null && wasNavigating) {
            wasNavigating = false;
            ble.clearNavigation();
        }
    }

    private static int parseDistanceMeters(String s) {
        Matcher m = DIST_PATTERN.matcher(s);
        if (!m.find()) return 0;
        double val = Double.parseDouble(m.group(1).replace(',', '.'));
        String unit = m.group(2).toLowerCase();
        return "km".equals(unit) ? (int) Math.round(val * 1000.0) : (int) Math.round(val);
    }

    private static int detectIconId(String s) {
        String low = s.toLowerCase();
        if (low.contains("ziel") || low.contains("destination") || low.contains("angekommen")) return 0x19;
        if (low.contains("kreisverkehr") || low.contains("roundabout")
                || low.contains("richtung") || low.contains("toward") || low.contains("folgen")) return 0x18;
        if (low.contains("links") || low.contains("rechts") || low.contains("turn") || low.contains("abbiegen")) return 0x07;
        return 0x02;
    }
}
