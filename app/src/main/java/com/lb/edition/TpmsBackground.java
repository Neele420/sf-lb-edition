package com.lb.edition;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import java.util.Collections;
import java.util.List;

/**
 * Background tyre monitoring without a foreground service.
 *
 * <p>A PendingIntent scan is held by the Bluetooth stack, not by our process: the controller
 * filters on the ANPC service UUID in hardware and the system starts {@link TpmsScanReceiver} only
 * when a tyre sensor advertises, also while the app is closed or the screen is off. The sensors
 * sleep while the scooter stands still, so a parked scooter costs nothing.
 *
 * <p>The scan is lost on a reboot, an app update and when Bluetooth is switched off and on. It is
 * registered again on app start, from {@link TpmsBootReceiver}, and by an inexact hourly alarm.
 */
public final class TpmsBackground {
    private static final String TAG = "TpmsBackground";
    static final String ACTION_SCAN = "com.lb.edition.TPMS_SCAN";
    static final String ACTION_REARM = "com.lb.edition.TPMS_REARM";
    /** ANPC tyre sensors advertise the 16-bit service UUID 0x27A5. */
    static final ParcelUuid ANPC_SERVICE = ParcelUuid.fromString("000027A5-0000-1000-8000-00805F9B34FB");
    /** Batch background results (if the controller can) so a ride wakes the app ~every 15 s, not per packet. */
    private static final long REPORT_DELAY_MS = 15_000L;

    private TpmsBackground() {}

    static List<ScanFilter> filters() {
        return Collections.singletonList(new ScanFilter.Builder().setServiceUuid(ANPC_SERVICE).build());
    }

    /**
     * Start or stop the background scan to match the settings, learned sensors and permissions.
     * TpmsScanner is touched before taking this class's lock: the learn path calls sync() while it
     * holds the TpmsScanner lock, so the order must always be TpmsScanner, then TpmsBackground.
     */
    public static void sync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        TpmsScanner.init(app);
        boolean want = TpmsAlerts.isEnabled(app)
                && (TpmsScanner.frontMac != null || TpmsScanner.rearMac != null);
        synchronized (TpmsBackground.class) {
            if (want) start(app); else stop(app);
        }
    }

    private static boolean hasScanPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        // Android 10/11: a scan without a visible activity needs background location.
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private static BluetoothLeScanner scanner(Context ctx) {
        BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
        BluetoothAdapter a = bm != null ? bm.getAdapter() : null;
        if (a == null || !a.isEnabled()) return null;
        return a.getBluetoothLeScanner();
    }

    private static void start(Context ctx) {
        scheduleRearm(ctx, true);
        if (!hasScanPermission(ctx)) {
            Log.w(TAG, "No scan permission for the background scan");
            return;
        }
        BluetoothLeScanner sc = scanner(ctx);
        if (sc == null) {
            Log.i(TAG, "Bluetooth off, background scan waits for the next attempt");
            return;
        }
        BluetoothAdapter a = ctx.getSystemService(BluetoothManager.class).getAdapter();
        ScanSettings.Builder sb = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES);
        if (a.isOffloadedScanBatchingSupported()) sb.setReportDelay(REPORT_DELAY_MS);
        PendingIntent pi = scanIntent(ctx);
        try {
            // Re-registering the same PendingIntent: stop first so the stack never holds two scans.
            sc.stopScan(pi);
            int rc = sc.startScan(filters(), sb.build(), pi);
            Log.i(TAG, "Background scan " + (rc == 0 ? "active" : "error " + rc));
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "startScan: " + e.getMessage());
        }
    }

    public static synchronized void stop(Context ctx) {
        Context app = ctx.getApplicationContext();
        scheduleRearm(app, false);
        BluetoothLeScanner sc = scanner(app);
        if (sc == null) return;
        try {
            sc.stopScan(scanIntent(app));
            Log.i(TAG, "Background scan off");
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "stopScan: " + e.getMessage());
        }
    }

    private static PendingIntent scanIntent(Context ctx) {
        Intent i = new Intent(ctx, TpmsScanReceiver.class).setAction(ACTION_SCAN);
        // Mutable: the Bluetooth stack adds the scan results as extras.
        return PendingIntent.getBroadcast(ctx, 1, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
    }

    private static void scheduleRearm(Context ctx, boolean on) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        if (am == null) return;
        Intent i = new Intent(ctx, TpmsScanReceiver.class).setAction(ACTION_REARM);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 2, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);
        if (on) {
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_HOUR, AlarmManager.INTERVAL_HOUR, pi);
        }
    }
}
