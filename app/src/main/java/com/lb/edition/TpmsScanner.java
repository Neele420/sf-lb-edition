package com.lb.edition;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * Passive BLE scanner for the SoFlow GT2 tyre-pressure sensors.
 *
 * Both tyre sensors are ANPC sensors (Service UUID 0x27A5) with their own BLE address; the
 * advertisement carries no wheel position. Which address is front and which is rear is therefore
 * learned once by the user (learn mode: unscrew + screw the sensor back on, which makes it send a
 * burst with state 0x02) and persisted.
 *
 * The 0x07D6 manufacturer-data beacon seen next to the scooter is NOT a tyre sensor (its payload
 * stays constant while the sensors are unscrewed); it is only logged for diagnostics.
 *
 * Scanning: an instance scans while the dashboard is visible ({@link #setVisible}), filtered on the
 * ANPC service, balanced, and at low latency only while learning. With the app in the background
 * {@link TpmsBackground} keeps a low-power hardware-filtered scan; both feed {@link #parseResult}.
 */
public class TpmsScanner {
    private static final String TAG = "TpmsScanner";
    private static final String PREFS_NAME = "lb_tpms";
    private static final double PSI_TO_BAR = 14.5037738;
    /** Absolute pressure the ANPC sensor reports at ambient (no tyre): 14.6 PSI. */
    private static final double ANPC_AMBIENT_PSI = 14.6;
    /** ANPC state byte while the sensor sends its fast wake burst after a pressure change. */
    private static final int ANPC_STATE_BURST = 0x02;
    /** Schema 3: wheel assignment by learned address; caches from schema < 3 mixed sensors up. */
    private static final int SCHEMA = 3;
    private static final long PERSIST_INTERVAL_MS = 5000L;
    private static final long LEARN_TIMEOUT_MS = 120_000L;

    public static class TpmsData {
        public final float bar;
        public final float tempC;
        public final long timestampMs;

        public TpmsData(float bar, float tempC, long timestampMs) {
            this.bar = bar;
            this.tempC = tempC;
            this.timestampMs = timestampMs;
        }

        /**
         * Time of the reading: "13:51:20" today, "gestern 13:51" / "yesterday 13:51" yesterday,
         * otherwise the locale's short date plus time ("18.12. 13:51", other year "18.12.2025 13:51").
         * Recomputed on every push, so a reading turns into "gestern" after midnight.
         */
        public String formattedTime() {
            if (timestampMs <= 0L) return "--:--";
            Locale loc = Locale.getDefault();
            Date when = new Date(timestampMs);
            Calendar then = Calendar.getInstance();
            then.setTime(when);
            Calendar today = Calendar.getInstance();

            if (sameDay(then, today)) return new SimpleDateFormat("HH:mm:ss", loc).format(when);

            String hm = new SimpleDateFormat("HH:mm", loc).format(when);
            Calendar yesterday = (Calendar) today.clone();
            yesterday.add(Calendar.DAY_OF_YEAR, -1);
            if (sameDay(then, yesterday)) {
                return ("de".equals(loc.getLanguage()) ? "gestern " : "yesterday ") + hm;
            }

            boolean sameYear = then.get(Calendar.YEAR) == today.get(Calendar.YEAR);
            String pattern = android.text.format.DateFormat.getBestDateTimePattern(loc, sameYear ? "dMM" : "dMMyyyy");
            return new SimpleDateFormat(pattern, loc).format(when) + " " + hm;
        }

        private static boolean sameDay(Calendar a, Calendar b) {
            return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                    && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
        }
    }

    public static volatile TpmsData front = null;
    public static volatile TpmsData rear = null;

    /** Learned sensor addresses (upper-case "AA:BB:..."), null = not learned yet. */
    public static volatile String frontMac = null;
    public static volatile String rearMac = null;

    /** Learn mode: "front", "rear" or null; ends on success or after {@link #LEARN_TIMEOUT_MS}. */
    private static volatile String learnSlot = null;
    private static volatile long learnUntil = 0L;
    /** Result of the last learn run: "ok", "timeout" or null. Cleared when a new run starts. */
    public static volatile String learnResult = null;

    private static SharedPreferences sPrefs;
    private static Context sAppCtx;
    private static boolean sLoaded = false;
    private static long lastPersistFront = 0L;
    private static long lastPersistRear = 0L;

    private static final long TICK_MS = 2000L;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private boolean visible = false;
    /** Scan mode of the running scan, to restart only when learning starts or ends. */
    private int runningMode = -1;

    public TpmsScanner(Context context) {
        this.context = context.getApplicationContext();
        init(this.context);
    }

    /** Load the learned sensors and last readings once per process (also from the receivers). */
    public static synchronized void init(Context ctx) {
        if (ctx == null) return;
        if (sPrefs == null) {
            sAppCtx = ctx.getApplicationContext();
            sPrefs = sAppCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        }
        if (!sLoaded) {
            sanitizeAndLoad();
            sLoaded = true;
        }
    }

    /** Drops caches from older schemas (front came from the 0x07D6 beacon), then loads. */
    public static synchronized void sanitizeAndLoad() {
        if (sPrefs == null) return;

        if (sPrefs.getInt("schema", 0) < SCHEMA) {
            Log.w(TAG, "lb_tpms.xml: old schema, resetting the TPMS cache");
            sPrefs.edit().clear().putInt("schema", SCHEMA).apply();
        }

        frontMac = sPrefs.getString("f_mac", null);
        rearMac = sPrefs.getString("r_mac", null);
        front = loadReading("f_");
        rear = loadReading("r_");
    }

    private static TpmsData loadReading(String p) {
        if (!sPrefs.contains(p + "bar")) return null;
        return new TpmsData(sPrefs.getFloat(p + "bar", 0f), sPrefs.getFloat(p + "temp", 0f),
                sPrefs.getLong(p + "time", 0L));
    }

    // ── Learn mode ──

    /** Start learning the sensor for "front" or "rear"; any other value cancels learning. */
    public static synchronized void startLearn(String slot) {
        if (!"front".equals(slot) && !"rear".equals(slot)) {
            learnSlot = null;
            return;
        }
        learnSlot = slot;
        learnUntil = System.currentTimeMillis() + LEARN_TIMEOUT_MS;
        learnResult = null;
        Log.i(TAG, "Learn mode started: " + slot);
    }

    /** Forget both learned sensors and their readings. */
    public static synchronized void resetLearned() {
        learnSlot = null;
        learnResult = null;
        frontMac = null;
        rearMac = null;
        front = null;
        rear = null;
        if (sPrefs != null) sPrefs.edit().clear().putInt("schema", SCHEMA).apply();
        Log.i(TAG, "Learned TPMS sensors cleared");
        if (sAppCtx != null) {
            TpmsAlerts.onReset(sAppCtx);
            TpmsBackground.sync(sAppCtx);
        }
    }

    /** @return "front"/"rear" while learning, else null (expires the run on timeout). */
    public static synchronized String learnState() {
        if (learnSlot != null && System.currentTimeMillis() > learnUntil) {
            Log.w(TAG, "Learn mode timed out: " + learnSlot);
            learnSlot = null;
            learnResult = "timeout";
        }
        return learnSlot;
    }

    // ── Scanning (foreground) ──

    /** Dashboard visible: scan; hidden: stop and leave it to the background scan. */
    public void setVisible(boolean on) {
        visible = on;
        main.removeCallbacks(tick);
        if (on) {
            update();
            main.postDelayed(tick, TICK_MS);
        } else {
            stop();
        }
    }

    /** Re-evaluate the scan mode now, e.g. right after learning was started. */
    public void refresh() {
        if (visible) update();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!visible) return;
            update();
            main.postDelayed(this, TICK_MS);
        }
    };

    private void update() {
        int mode = learnState() != null ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED;
        if (scanning && mode == runningMode) return;
        stop();
        start(mode);
    }

    private boolean hasScanPermission() {
        String perm = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                ? android.Manifest.permission.BLUETOOTH_SCAN : android.Manifest.permission.ACCESS_FINE_LOCATION;
        return context.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    // Checked by hasScanPermission() first; lint does not follow the helper.
    @android.annotation.SuppressLint("MissingPermission")
    private void start(int mode) {
        if (!hasScanPermission()) return;
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) return;

        ScanSettings settings = new ScanSettings.Builder().setScanMode(mode).build();
        try {
            scanner.startScan(TpmsBackground.filters(), settings, scanCallback);
            scanning = true;
            runningMode = mode;
            Log.i(TAG, "TPMS scan started (" + (mode == ScanSettings.SCAN_MODE_LOW_LATENCY ? "learn mode" : "balanced") + ")");
        } catch (SecurityException e) {
            Log.e(TAG, "Missing BLE scan permission: " + e.getMessage());
        }
    }

    // Checked by hasScanPermission() first; lint does not follow the helper.
    @android.annotation.SuppressLint("MissingPermission")
    public void stop() {
        if (!scanning || scanner == null || !hasScanPermission()) {
            scanning = false;
            runningMode = -1;
            return;
        }
        try {
            scanner.stopScan(scanCallback);
        } catch (Exception ignored) {
        }
        scanning = false;
        runningMode = -1;
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            parseResult(result);
        }
    };

    public static void parseResult(ScanResult result) {
        if (result == null || result.getScanRecord() == null || result.getDevice() == null) return;
        byte[] raw = result.getScanRecord().getBytes();
        if (raw == null || raw.length < 15) return;
        String addr = result.getDevice().getAddress();
        if (addr == null) return;
        parseRawAdvertising(addr.toUpperCase(Locale.US), raw);
    }

    private static void parseRawAdvertising(String addr, byte[] raw) {
        // ANPC, Service UUID 0x27A5: 03 03 A5 27 05 09 'ANPC' 08 FF [state] 20 [tempC] [pHi] [pLo]
        for (int i = 0; i <= raw.length - 17; i++) {
            if ((raw[i] & 0xFF) == 0x03 && (raw[i + 1] & 0xFF) == 0x03 &&
                    (raw[i + 2] & 0xFF) == 0xA5 && (raw[i + 3] & 0xFF) == 0x27 &&
                    (raw[i + 11] & 0xFF) == 0xFF) {

                int state = raw[i + 12] & 0xFF;
                int tempC = raw[i + 14] & 0xFF;
                int pressRaw = ((raw[i + 15] & 0xFF) << 8) | (raw[i + 16] & 0xFF);
                // Absolute pressure in 0.1 PSI; ambient (14.6 PSI) = 0 bar gauge. The pressure is
                // valid in the wake burst (state 0x02) too: HCI log shows 0 -> 2.45 bar there.
                float bar = (float) (Math.max(0.0, (pressRaw / 10.0) - ANPC_AMBIENT_PSI) / PSI_TO_BAR);

                handleAnpc(addr, state, bar, tempC);
                return;
            }
        }

        // 0x07D6 beacon: not a tyre sensor (constant payload), diagnostics only.
        for (int i = 0; i <= raw.length - 3; i++) {
            if ((raw[i] & 0xFF) == 0xFF && (raw[i + 1] & 0xFF) == 0xD6 && (raw[i + 2] & 0xFF) == 0x07) {
                Log.v(TAG, "Beacon(07D6) addr=" + addr + " (ignored)");
                return;
            }
        }
    }

    private static synchronized void handleAnpc(String addr, int state, float bar, int tempC) {
        String slot = learnState();
        if (slot != null && state == ANPC_STATE_BURST) {
            boolean isFront = "front".equals(slot);
            String other = isFront ? rearMac : frontMac;
            if (!addr.equals(other)) {
                assign(isFront, addr);
            } else {
                Log.d(TAG, "Learn mode: " + addr + " is already learned as the other wheel");
            }
        }

        boolean isFront;
        if (addr.equals(frontMac)) isFront = true;
        else if (addr.equals(rearMac)) isFront = false;
        else {
            Log.d(TAG, String.format(Locale.US,
                    "TPMS(ANPC) %s not learned | state=0x%02X bar=%.2f temp=%d", addr, state, bar, tempC));
            return;
        }

        Log.d(TAG, String.format(Locale.US, "TPMS(ANPC) %s -> %s | state=0x%02X bar=%.2f temp=%d",
                addr, isFront ? "FRONT" : "REAR", state, bar, tempC));
        saveReading(isFront, bar, (float) tempC);
    }

    private static void assign(boolean isFront, String addr) {
        if (isFront) {
            frontMac = addr;
            front = null;
            lastPersistFront = 0L;
        } else {
            rearMac = addr;
            rear = null;
            lastPersistRear = 0L;
        }
        learnSlot = null;
        learnResult = "ok";
        if (sAppCtx != null) TpmsAlerts.onLearned(sAppCtx, isFront);
        String p = isFront ? "f_" : "r_";
        if (sPrefs != null) {
            sPrefs.edit()
                    .remove(p + "bar").remove(p + "temp").remove(p + "time")
                    .putString(p + "mac", addr)
                    .putInt("schema", SCHEMA)
                    .apply();
        }
        Log.i(TAG, "Sensor learned: " + (isFront ? "front" : "rear") + " = " + addr);
        if (sAppCtx != null) TpmsBackground.sync(sAppCtx);
    }

    private static void saveReading(boolean isFront, float bar, float tempC) {
        long now = System.currentTimeMillis();
        TpmsData data = new TpmsData(bar, tempC, now);

        if (isFront) front = data; else rear = data;
        if (sAppCtx != null) TpmsAlerts.onReading(sAppCtx, isFront, data);

        if (sPrefs == null) return;
        long last = isFront ? lastPersistFront : lastPersistRear;
        if (now - last < PERSIST_INTERVAL_MS) return;

        if (isFront) lastPersistFront = now; else lastPersistRear = now;
        String p = isFront ? "f_" : "r_";
        sPrefs.edit()
                .putFloat(p + "bar", bar)
                .putFloat(p + "temp", tempC)
                .putLong(p + "time", now)
                .putInt("schema", SCHEMA)
                .apply();
    }

    /** Write both current readings now (the background receiver's process may end right after). */
    public static synchronized void flush() {
        if (sPrefs == null) return;
        SharedPreferences.Editor e = sPrefs.edit();
        putReading(e, "f_", front);
        putReading(e, "r_", rear);
        e.putInt("schema", SCHEMA).commit();
        lastPersistFront = lastPersistRear = System.currentTimeMillis();
    }

    private static void putReading(SharedPreferences.Editor e, String p, TpmsData d) {
        if (d == null) return;
        e.putFloat(p + "bar", d.bar).putFloat(p + "temp", d.tempC).putLong(p + "time", d.timestampMs);
    }

    /** The tyre fields of the dashboard JSON (live frame and the push while disconnected). */
    public static void putJson(JSONObject o) throws JSONException {
        putWheel(o, "tpmsFront", front, true);
        putWheel(o, "tpmsRear", rear, false);
        String learn = learnState();
        o.put("tpmsLearn", learn != null ? learn : "");
        if (learnResult != null) o.put("tpmsLearnResult", learnResult);
        if (frontMac != null) o.put("tpmsFrontMac", frontMac);
        if (rearMac != null) o.put("tpmsRearMac", rearMac);
    }

    private static void putWheel(JSONObject o, String k, TpmsData d, boolean isFront) throws JSONException {
        if (d == null) return;
        o.put(k + "Bar", Math.round(d.bar * 100.0) / 100.0);
        o.put(k + "Temp", Math.round(d.tempC * 10.0) / 10.0);
        o.put(k + "Time", d.formattedTime());
        o.put(k + "Ts", d.timestampMs);
        o.put(k + "State", TpmsAlerts.status(sAppCtx, isFront, d));
    }

    /** Only the tyre fields, without "ts": the dashboard must not take it for a live connection. */
    public static String toJson() {
        JSONObject o = new JSONObject();
        try {
            putJson(o);
        } catch (JSONException ignored) {
        }
        return o.toString();
    }
}
