// Laufbursche Edition - an app for SoFlow e-scooters.
// Copyright (c) 2026 Laufbursche (https://github.com/Laufbursche42)
// Source-available under the PolyForm Noncommercial License 1.0.0 with Additional Terms. See license.md.

package com.lb.edition;

import com.lb.edition.Models.Family;
import com.lb.edition.Models.Proto;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Decodes incoming SoFlow BLE notifications (scooter -> phone). Accepts both 0xD7 and 0xD5 start
 * bytes (KingMeter units reply with 0xD5), verifies the additive checksum, dispatches by family and
 * decodes the telemetry per spec 6. SO6 frames are AES-decrypted first. onNotify returns the ack
 * key(s) the frame echoes so the transport layer can resolve a pending command (spec 7.2).
 *
 * Thread-safety: onNotify() runs on the GATT callback thread; toJson() may run on the UI thread.
 * The decoded model is guarded by this instance's monitor.
 */
final class FrameParser {

    private static final String[] EMPTY = new String[0];
    private static final String[] MODE_NAMES = {"Eco", "Normal", "Sport"};

    private final SettingsState settings;

    // Active protocol (set by the transport layer on connect); decoding depends on family/variant.
    volatile Proto proto;

    // Phone-side RSSI and advertised name (set by the transport layer; not part of the frames).
    volatile int rssi = 0;
    volatile String btName = "";

    // ── decoded live model (NaN / -1 / "" mean "not seen yet") ──
    private double speed = Double.NaN, voltage = Double.NaN, current = Double.NaN, power = Double.NaN;
    private double energy = Double.NaN;
    private double tripKm = Double.NaN, totalKm = Double.NaN, remaining = Double.NaN;
    private int durationSec = -1;   // SO5-family ride time (0x1D b23-25), seconds
    private int battery = -1, mode = -1, error = -1;
    private int locked = -1, headlight = -1, imperial = -1, darkMode = -1;   // tri-state: -1 unknown
    private String errorHex = "", errorNames = "";
    private String fw = "", fwDisplay = "", fwCpu = "";
    // Battery details (V61 replies 0xD9 / 0xB1-0xB4 and the 0x1E BMS push); empty until answered.
    private JSONObject bms = new JSONObject();

    FrameParser(SettingsState settings) {
        this.settings = settings;
    }

    /** Set the active protocol so decoding knows the family/variant. */
    void setProto(Proto p) { this.proto = p; }

    /** Clear the decoded model (fresh connect). */
    synchronized void reset() {
        speed = voltage = current = power = energy = tripKm = totalKm = remaining = Double.NaN;
        battery = mode = error = durationSec = -1;
        locked = headlight = imperial = darkMode = -1;
        errorHex = errorNames = fw = fwDisplay = fwCpu = "";
        bms = new JSONObject();
    }

    /**
     * Decode one notification frame. Returns the candidate ack keys the frame echoes (usually one;
     * a SO6 {05,0E} lock status carries two), for the transport layer to resolve a pending command.
     */
    synchronized String[] onNotify(byte[] value) {
        if (value == null || value.length < 2) return EMPTY;
        Proto p = proto;
        Family fam = (p != null) ? p.family : null;
        try {
            if (fam == Family.SO6) return handleSO6(value, p);
            int[] b = toInts(value);
            if (b[0] != 0xD7 && b[0] != 0xD5) return EMPTY;   // ignore foreign frames
            if (b.length < 3) return EMPTY;
            int op = b[2] & 0xFF;
            if (fam == Family.SO3) {
                if (op == 0x1D) { updateSo3Secret(b); decodeSo3Realtime(b); }
                else if (op == 0x2D) decodeSo3Status2(b);
                return new String[]{"op:" + op};
            }
            // D7 family
            if (p != null && "so4".equals(p.variant)) {
                if (b.length > 12) {
                    int major = b[12] >> 4, minor = b[12] & 0x0F;
                    if (major > 0 && major < 15) applyVersion(major, minor);
                }
                if (b.length >= 20 && op == 0x1D) decodeRealtimeSo4(b);
            } else {
                if (op == 0x1D) decodeRealtimeSo5(b);
                else if (CommandBuilder.supportsBms(p)) decodeBms(b, op);
            }
            return new String[]{"op:" + op};
        } catch (Throwable ignored) {
            return EMPTY;   // never let a malformed frame break the pipeline
        }
    }

    // ── SO6 ──

    private String[] handleSO6(byte[] value, Proto p) {
        byte[] data = value;
        if (p.crypto.decryptIncoming) {
            if (!Crypto.OK) return EMPTY;
            byte[] key = p.crypto.key();
            byte[] dec = (key != null) ? Crypto.decrypt(value, key) : null;
            if (dec == null) return EMPTY;
            data = dec;
        }
        int[] d = toInts(data);
        if (d.length < 3) return EMPTY;
        int g = d[0] & 0xFF, sub = d[1] & 0xFF;
        if (g == 0x05 && sub == 0x46) decodeRealtimeSo6(d);
        if (g == 0x05 && sub == 0x48) decodeCyclingSo6(d);   // trip + total
        if (g == 0x05 && sub == 0x0E) {
            // So6BaseDataDelegate: byte3 0 -> locked, 1 -> unlocked, any other value -> keep prior state.
            if (d.length > 3) {
                if (d[3] == 0) locked = 1;
                else if (d[3] == 1) locked = 0;
            }
            return new String[]{"so6:5:14", "so6:5:12", "so6:5:1"};
        }
        return new String[]{"so6:" + g + ":" + sub};
    }

    // ── battery details (V61), 1:1 with the official app's V61ProtocolStrategy ──

    private static final String[] BMS_PROTECTIONS = {
            "OverVoltage", "UnderVoltage", "VoltageDifference", "ZeroVoltageChargeProhibited",
            "ChargingOverCurrent", "DischargingOverCurrent", "ShortCircuit", "ChargingCellTemperature",
            "DischargingCellTemperature", "MosOverTemperature", "DischargingMosFailure",
            "ChargingMosFailure", "AfeFailure", "McuSelfTestFailure"};

    /** One whole, checksum-valid reply; partial (still reassembling) frames are skipped. */
    private void decodeBms(int[] b, int op) throws JSONException {
        if (op != 0xD9 && op != 0x1E && (op < 0xB1 || op > 0xB4)) return;
        if (b.length < 4) return;
        int len = b[1];
        if (op == 0xD9 && len == 0x3E) len = 0x3F;   // the official parser's length fix for this reply
        if (len < 4 || b.length < len) return;
        int sum = 0;
        for (int i = 1; i < len - 1; i++) sum = (sum + b[i]) & 0xFF;
        if (sum != b[len - 1]) return;
        int[] f = (b.length == len) ? b : java.util.Arrays.copyOf(b, len);
        if (op == 0xD9) decodeBatteryInfo(f);
        else if (op == 0x1E) decodeBmsRealtime(f);
        else if (f[3] == 0) decodeBmsReply(f, op);   // byte3 = status, 0 = OK
        bms.put("ts", System.currentTimeMillis());
    }

    /** 0xD9 (>= 22 bytes, big-endian): capacity, temperatures, versions, then ASCII fields. */
    private void decodeBatteryInfo(int[] f) throws JSONException {
        if (f.length < 22) return;
        bms.put("capacityMah", u16(f, 3));
        bms.put("batteryTempC", round1(u16(f, 5) / 10.0));
        bms.put("motorTempC", round1(u16(f, 7) / 10.0));
        bms.put("limitSpeedKph", f[9]);
        putS(bms, "vehicleDate", date(f[10], f[11], u16(f, 12)));
        putS(bms, "controllerVersion", ver16(u16(f, 14)));
        putS(bms, "bleVersion", ver16(u16(f, 16)));
        putS(bms, "displayVersion", ver16(u16(f, 18)));
        putS(bms, "bmsVersion", ver16(u16(f, 20)));
        // Length-prefixed ASCII: region, motor, vehicle type, serial number (the serial is not kept).
        int idx = 22;
        String[] keys = {"region", "motor", "vehicleType", null};
        for (String k : keys) {
            int last = f.length - 1;
            if (idx >= last) break;
            int n = f[idx], start = idx + 1, end = start + n;
            if (n <= 0 || end > last) continue;           // like the official reader: index unchanged
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) sb.append((char) (f[i] & 0x7F));
            String v = sb.toString().trim();
            if (k != null && !v.isEmpty()) bms.put(k, v);
            idx = end;
        }
        if (idx + 1 < f.length - 1) bms.put("cycles", u16(f, idx));
    }

    /** 0x1E BMS push (exactly 18 bytes, little-endian). */
    private void decodeBmsRealtime(int[] f) throws JSONException {
        if (f.length != 18) return;
        bms.put("voltage", round2(le16(f, 3) / 100.0));
        bms.put("current", round2(((short) le16(f, 5)) / 100.0));
        bms.put("fullMah", le16(f, 7));
        bms.put("remainMah", le16(f, 9));
        bms.put("cycles", le16(f, 11));
        bms.put("soc", f[13]);
        bms.put("soh", f[14]);
        int prot = le16(f, 15);
        JSONArray a = new JSONArray();
        for (int i = 0; i < BMS_PROTECTIONS.length; i++) if ((prot & (1 << i)) != 0) a.put(BMS_PROTECTIONS[i]);
        bms.put("protections", a);
    }

    /** 0xB1 version, 0xB2 design, 0xB3 cells, 0xB4 lifecycle (little-endian values). */
    private void decodeBmsReply(int[] f, int op) throws JSONException {
        if (f.length < 7) return;
        if (op == 0xB1) {
            bms.put("bmsHw", ver8(f[4]));
            bms.put("bmsSw", ver8(f[5]));
            bms.put("bmsProto", ver8(f[6]));
        } else if (op == 0xB2) {
            // Measured on an SO4 Pro GT2: rated voltage and capacity sit one byte earlier than the
            // official decoder reads them (48.1 V / 18000 mAh for a 13S pack). Date and model byte
            // are left out until their real position is known.
            if (f.length < 13) return;
            bms.put("designVoltage", round1(le16(f, 8) / 10.0));
            bms.put("designCapacity", le16(f, 10));
        } else if (op == 0xB3) {
            // Measured on an SO4 Pro GT2: the count is 16-bit (b4-b5) and the cells start at b6, one
            // byte later than the official decoder; their sum then equals the pack voltage exactly.
            int n = le16(f, 4);
            if (n <= 0 || n > 32 || f.length < n * 2 + 7) return;
            JSONArray cells = new JSONArray();
            for (int i = 0; i < n; i++) cells.put(le16(f, 6 + 2 * i) / 1000.0);
            bms.put("cells", cells);
        } else {
            // The official decoder wants 18 bytes and 7 values; an SO4 Pro GT2 answers with 17, so
            // only the first five values are taken (the tail's split is unclear).
            if (f.length < 17) return;
            bms.put("deepDischarges", le16(f, 4));
            bms.put("capacityThroughput", le16(f, 6));
            bms.put("energyThroughput", le16(f, 8));
            bms.put("extremeTempUse", le16(f, 10));
            bms.put("extremeTempCharge", le16(f, 12));
        }
    }

    private static int le16(int[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8); }

    /** Official versionString(Int): high nibble "." low nibble. */
    private static String ver8(int v) { return (v >> 4) + "." + (v & 0x0F); }

    /** Official versionString(Byte, Byte): V major.minor[.patch], null for 0. */
    private static String ver16(int v) {
        if (v == 0) return null;
        String s = "V" + ((v >> 8) & 0x0F) + "." + ((v >> 4) & 0x0F);
        return (v & 0x0F) != 0 ? s + "." + (v & 0x0F) : s;
    }

    /** Official manufactureDate(day, month, year16) as yyyy-MM-dd, null when any part is 0. */
    private static String date(int day, int month, int year) {
        if (day == 0 || month == 0 || year == 0) return null;
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day);
    }

    private static void putS(JSONObject o, String k, String v) throws JSONException {
        if (v != null) o.put(k, v);
    }

    // ── telemetry decoders (spec 6) ──

    /** SO4 realtime 0x1D (spec 6.1). len >= 20 ensured by caller. */
    private synchronized void decodeRealtimeSo4(int[] b) {
        int st = b[4];
        mode = (st >> 1) & 0x07;
        imperial = (st & 0x10) != 0 ? 1 : 0;
        locked = (st & 0x80) != 0 ? 1 : 0;
        headlight = (st & 0x01) != 0 ? 1 : 0;
        speed = u16(b, 5) / 10.0;
        voltage = u16(b, 7) / 10.0;
        current = u16(b, 9) / 10.0;
        errorHex = String.format("%02X", b[11] & 0xFF);
        setErrorFromMask(b[11] & 0xFF);   // SO4: single error byte, bits 0-5 (spec 6.1 / ErrorParser.fromByte)
        fwDisplay = (b[13] >> 4) + "." + (b[13] & 0x0F);
        fwCpu = (b[14] >> 4) + "." + (b[14] & 0x0F);
        tripKm = u16(b, 15) / 10.0;
        totalKm = u16(b, 17);
        battery = b[19] & 0xFF;
    }

    /** So5ProBase realtime 0x1D with length guards (spec 6.2). */
    private synchronized void decodeRealtimeSo5(int[] b) {
        if (b.length < 11) return;
        int st = b[4];
        mode = (st >> 1) & 0x07;
        imperial = (st & 0x10) != 0 ? 1 : 0;
        locked = (st & 0x80) != 0 ? 1 : 0;
        headlight = (st & 0x01) != 0 ? 1 : 0;
        speed = u16(b, 5) / 10.0;
        voltage = u16(b, 7) / 10.0;
        current = u16(b, 9) / 10.0;
        if (b.length >= 15) {
            // errors is a 32-bit little-endian field (b11 = low byte). ErrorParser.fromBytes only maps
            // bits 0-5 to real faults; higher bits are not errors (spec 6.2 / ErrorParser.fromBytes).
            int val = (b[11] & 0xFF) | ((b[12] & 0xFF) << 8) | ((b[13] & 0xFF) << 16) | ((b[14] & 0xFF) << 24);
            errorHex = String.format("%02X%02X%02X%02X", b[11] & 0xFF, b[12] & 0xFF, b[13] & 0xFF, b[14] & 0xFF);
            setErrorFromMask(val);
        }
        if (b.length >= 18) {
            fw = (b[15] >> 4) + "." + (b[15] & 0x0F);
            fwDisplay = (b[16] >> 4) + "." + (b[16] & 0x0F);
            fwCpu = (b[17] >> 4) + "." + (b[17] & 0x0F);
        }
        if (b.length >= 22) { tripKm = u16(b, 18) / 10.0; totalKm = u16(b, 20); }
        if (b.length >= 23) battery = b[22] & 0xFF;
        if (b.length >= 26) durationSec = b[23] * 3600 + b[24] * 60 + b[25];   // ride time (SO5-family)
        if (b.length >= 27) darkMode = (b[26] == 0) ? 1 : 0;   // darkMode active when the byte is 0
    }

    /** SO3 realtime 0x1D (spec 6.3). Mode mapping uncertain. */
    private synchronized void decodeSo3Realtime(int[] b) {
        if (b.length < 11) return;
        int st = b[4];
        mode = (st >> 1) & 0x07;
        imperial = (st & 0x10) != 0 ? 1 : 0;
        speed = u16(b, 5) / 10.0;
        voltage = u16(b, 7) / 10.0;
        current = u16(b, 9) / 10.0;
        if (b.length >= 15) { power = u16(b, 11) / 10.0; energy = u16(b, 13) / 10.0; }   // SO3 only
    }

    /** SO3 status2 0x2D (spec 6.3): firmware plus trip/total. */
    private synchronized void decodeSo3Status2(int[] b) {
        if (b.length < 10) return;
        fw = (b[4] >> 4) + "." + (b[4] & 0x0F);
        tripKm = u16(b, 6) / 10.0;
        totalKm = u16(b, 8);
    }

    /** SO6/SO4 UL realtime {05,46} (spec 6.4). Byte layout proven from So6BaseDataDelegate.processData
     *  disassembly: 3-4 speed/10, 5-6 current/100, 7-8 voltage/100, 9-10 remainingKm/10, 11 battery,
     *  13 locked (byte==0). current/voltage scale /100 here, unlike the /10 of the D7 families; power
     *  and energy are not carried in this frame. */
    private synchronized void decodeRealtimeSo6(int[] d) {
        if (d.length < 5) return;
        speed = u16(d, 3) / 10.0;
        if (d.length >= 7) current = u16(d, 5) / 100.0;
        if (d.length >= 9) voltage = u16(d, 7) / 100.0;
        if (d.length >= 11) remaining = u16(d, 9) / 10.0;   // remaining range (km)
        if (d.length >= 12) battery = d[11] & 0xFF;
        if (d.length >= 14) locked = (d[13] == 0) ? 1 : 0;   // matches the original app (0 -> locked)
    }

    /** SO6/SO4 UL {05,48} cycling (spec 6.4): trip u16 b5-6 /10, total u32 b7-10 /10 (32-bit, unlike D7). */
    private synchronized void decodeCyclingSo6(int[] d) {
        if (d.length >= 7) tripKm = u16(d, 5) / 10.0;
        if (d.length >= 11) {
            long t = ((long) (d[7] & 0xFF) << 24) | ((d[8] & 0xFF) << 16) | ((d[9] & 0xFF) << 8) | (d[10] & 0xFF);
            totalKm = t / 10.0;
        }
    }

    /** SO4 firmware from byte 12 (spec 6.1); drives the plaintext/AES choice via SettingsState. */
    private void applyVersion(int major, int minor) {
        settings.fwMajor = major;
        settings.fwMinor = minor;
        fw = major + "." + minor;
    }

    /** SO3 rolling secret from b3/b15/b16 of a 0x1D frame (spec 4.2). */
    private void updateSo3Secret(int[] b) {
        if (b.length < 17) return;
        int sec = CommandBuilder.so3CalcSecret(b[3], b[15], b[16]);
        if (sec != settings.so3Secret) settings.so3Secret = sec;
    }

    // ── helpers ──

    /** Fault categories the controller reports, bit 0..5 (ErrorParser: brake/controller/motor/... ). */
    private static final String[] ERROR_NAMES = {"brake", "controller", "motor", "communication", "alarm", "transfer"};

    /**
     * Decode the raw error field. Only bits 0-5 are real faults (per ErrorParser); any higher bit is
     * not an error. error = the 6-bit fault code (0 = no fault); errorNames = CSV of active categories.
     */
    private void setErrorFromMask(int mask) {
        int faults = mask & 0x3F;
        error = faults;
        if (faults == 0) { errorNames = ""; return; }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ERROR_NAMES.length; i++) {
            if ((faults & (1 << i)) != 0) { if (sb.length() > 0) sb.append(','); sb.append(ERROR_NAMES[i]); }
        }
        errorNames = sb.toString();
    }

    private static int[] toInts(byte[] v) {
        int[] b = new int[v.length];
        for (int i = 0; i < v.length; i++) b[i] = v[i] & 0xFF;
        return b;
    }

    private static int u16(int[] b, int i) { return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF); }

    // ── JSON serialisation ──

    synchronized String toJson() {
        JSONObject o = new JSONObject();
        try {
            putD(o, "speed", speed);
            putD(o, "voltage", voltage);
            putD(o, "current", current);
            if (!Double.isNaN(power)) o.put("power", round2(power));
            if (!Double.isNaN(energy)) o.put("energy", round1(energy));
            putI(o, "battery", battery);
            if (mode >= 0) { o.put("mode", mode); o.put("modeText", mode < MODE_NAMES.length ? MODE_NAMES[mode] : ("Mode " + mode)); }
            putTri(o, "locked", locked);
            putTri(o, "headlight", headlight);
            putTri(o, "imperial", imperial);
            putTri(o, "darkMode", darkMode);
            putI(o, "error", error);
            if (!errorHex.isEmpty()) o.put("errorHex", errorHex);
            if (!errorNames.isEmpty()) o.put("errorNames", errorNames);
            if (!fw.isEmpty()) o.put("fw", fw);
            if (settings.fwMajor != null) o.put("fwMajor", settings.fwMajor);
            if (settings.fwMinor != null) o.put("fwMinor", settings.fwMinor);
            if (!fwDisplay.isEmpty()) o.put("fwDisplay", fwDisplay);
            if (!fwCpu.isEmpty()) o.put("fwCpu", fwCpu);
            putD(o, "tripKm", tripKm);
            putD(o, "totalKm", totalKm);
            putD(o, "range", remaining);
            if (durationSec >= 0) o.put("duration", durationSec);

            Proto p = proto;
            if (p != null) {
                o.put("model", p.name);
                o.put("family", p.family.name());
                o.put("variant", p.variant == null ? "" : p.variant);
            }
            o.put("btName", btName);
            o.put("rssi", rssi);
            if (bms.length() > 0) o.put("bms", new JSONObject(bms.toString()));
            o.put("ts", System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        return o.toString();
    }

    private static void putD(JSONObject o, String k, double v) throws JSONException {
        if (!Double.isNaN(v)) o.put(k, round1(v));
    }

    private static void putI(JSONObject o, String k, int v) throws JSONException {
        if (v >= 0) o.put(k, v);
    }

    private static void putTri(JSONObject o, String k, int v) throws JSONException {
        if (v >= 0) o.put(k, v != 0);
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
