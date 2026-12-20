package com.lb.edition;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Registers the background tyre scan again after a reboot or an app update (both drop it). */
public class TpmsBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        // Both are protected broadcasts only the system can send; anything else is ignored.
        if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
            TpmsBackground.sync(context);
        }
    }
}
