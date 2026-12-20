package com.lb.edition;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.List;

/**
 * Receives the background scan results of {@link TpmsBackground} and its hourly re-arm alarm.
 * Not exported: only the Bluetooth stack (through our PendingIntent) and our alarm reach it.
 */
public class TpmsScanReceiver extends BroadcastReceiver {
    private static final String TAG = "TpmsScanReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        try {
            if (TpmsBackground.ACTION_REARM.equals(intent.getAction())) {
                TpmsBackground.sync(context);
                return;
            }
            if (!TpmsBackground.ACTION_SCAN.equals(intent.getAction())) return;

            int err = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0);
            if (err != 0) {
                Log.w(TAG, "Scan error " + err);
                return;
            }
            @SuppressWarnings("deprecation")
            List<ScanResult> results = intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
            if (results == null || results.isEmpty()) return;
            TpmsScanner.init(context);
            for (ScanResult r : results) TpmsScanner.parseResult(r);
            // The process may end right after onReceive: write the readings now.
            TpmsScanner.flush();
        } catch (Throwable t) {
            Log.e(TAG, "onReceive", t);
        }
    }
}
