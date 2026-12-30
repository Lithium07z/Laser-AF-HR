package kr.kjh.lafhr;

import android.hardware.camera2.CaptureResult;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public final class LafDecoder {
    public static final String KEY_DOF_INFO = "samsung.android.control.dofMultiInfo";
    public static final String KEY_DOF_DATA = "samsung.android.control.dofMultiData";
    public static final String KEY_HRM_VALUES = "samsung.android.listener.hrm.hrmValues";
    public static final String KEY_APP4_DEBUG = "samsung.android.jpeg.imageDebugInfoApp4";
    public static final String KEY_AF_CTRL = "org.quic.camera2.statsconfigs.AFFrameControl";

    private static final Pattern INTERESTING = Pattern.compile(
            "(?i)(dof|tof|laser|depth|distance|range|lidar|spad|hrm)");

    private LafDecoder() {}

    public static final class ExtractedFrame {
        public int[] dofInfo;
        public int[] dofData;
        public float[] hrmValues;
        public byte[] app4Debug;
        public byte[] afFrameControl;
        public String dataKeyName;
        public String infoKeyName;
        public boolean isS25Format;
        boolean wrongHrmType, wrongDepthType;
        public int validZones;
        public int medianDistMm = -1;
        public final Map<String, Object> extraRaw = new LinkedHashMap<>();
    }

    /** One reader per camera session. Vendor keys can first appear after preview starts. */
    static final class Reader {
        private CaptureResult.Key<?> hrm, info, data;
        private int frames;

        ExtractedFrame read(CaptureResult res) {
            if ((hrm == null || info == null || data == null) && frames++ % 15 == 0) {
                for (CaptureResult.Key<?> key : res.getKeys()) {
                    String name = key.getName();
                    if (KEY_HRM_VALUES.equals(name)) hrm = key;
                    else if (KEY_DOF_INFO.equals(name)) info = key;
                    else if (KEY_DOF_DATA.equals(name)) data = key;
                }
            }
            ExtractedFrame out = new ExtractedFrame();
            Object h = hrm == null ? null : safeGet(res, hrm);
            Object i = info == null ? null : safeGet(res, info);
            Object d = data == null ? null : safeGet(res, data);
            if (h instanceof float[]) out.hrmValues = ((float[]) h).clone();
            else out.wrongHrmType = h != null;
            if (i instanceof int[]) out.dofInfo = (int[]) i;
            else out.wrongDepthType = i != null;
            if (d instanceof int[]) out.dofData = (int[]) d;
            else out.wrongDepthType |= d != null;
            if (CameraPlan.grid(out.dofInfo, out.dofData)) {
                out.isS25Format = true;
                decodeS25Grid(out);
            }
            return out;
        }
    }

    public static boolean isInterestingKey(String name) {
        return name != null && INTERESTING.matcher(name).find();
    }

    public static boolean isVendorKey(String name) {
        return name != null && !name.startsWith("android.");
    }

    /** Extract dofMultiInfo, dofMultiData, hrmValues, APP4 debug blob, AFFrameControl, + matching vendor keys. */
    public static ExtractedFrame extract(CaptureResult res, boolean captureBlobs) {
        ExtractedFrame out = new ExtractedFrame();
        List<CaptureResult.Key<?>> keys = res.getKeys();

        for (CaptureResult.Key<?> key : keys) {
            String name = key.getName();
            if (name == null) continue;
            if (KEY_DOF_INFO.equals(name)) {
                Object val = safeGet(res, key);
                if (val instanceof int[]) {
                    out.dofInfo = ((int[]) val).clone();
                    out.infoKeyName = name;
                } else if (val != null) {
                    out.extraRaw.put(name, val);
                }
            } else if (KEY_DOF_DATA.equals(name)) {
                Object val = safeGet(res, key);
                if (val instanceof int[]) {
                    out.dofData = ((int[]) val).clone();
                    out.dataKeyName = name;
                } else if (val != null) {
                    out.extraRaw.put(name, val);
                }
            } else if (KEY_HRM_VALUES.equals(name)) {
                Object val = safeGet(res, key);
                if (val instanceof float[]) {
                    out.hrmValues = ((float[]) val).clone();
                } else if (val != null) {
                    out.extraRaw.put(name, cloneIfArray(val));
                }
            } else if (captureBlobs && KEY_APP4_DEBUG.equals(name)) {
                Object val = safeGet(res, key);
                if (val instanceof byte[]) {
                    out.app4Debug = ((byte[]) val).clone();
                }
            } else if (captureBlobs && KEY_AF_CTRL.equals(name)) {
                Object val = safeGet(res, key);
                if (val instanceof byte[]) {
                    out.afFrameControl = ((byte[]) val).clone();
                }
            } else if (isInterestingKey(name)) {
                Object val = safeGet(res, key);
                if (val != null) {
                    out.extraRaw.put(name, cloneIfArray(val));
                }
            }
        }

        if (CameraPlan.grid(out.dofInfo, out.dofData)) {
            out.isS25Format = true;
            decodeS25Grid(out);
        }
        return out;
    }

    private static void decodeS25Grid(ExtractedFrame out) {
        int[] dists = new int[64];
        int valid = 0;
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int raw = out.dofData[(y * 13 + x) * 4 + 1] & 0xffff;
                int mm = raw & 0x1fff;
                if (mm > 0 && mm < 8191) {
                    dists[valid++] = mm;
                }
            }
        }
        out.validZones = valid;
        out.medianDistMm = SignalProcessor.median(dists, valid);
    }

    public static boolean sameDofValues(ExtractedFrame a, ExtractedFrame b) {
        if (a == null || b == null) return false;
        if (!Arrays.equals(a.dofInfo, b.dofInfo)) return false;
        if (!Arrays.equals(a.dofData, b.dofData)) return false;
        if (a.extraRaw.size() != b.extraRaw.size()) return false;
        for (Map.Entry<String, Object> e : a.extraRaw.entrySet()) {
            Object ov = b.extraRaw.get(e.getKey());
            if (!deepEquals(e.getValue(), ov)) return false;
        }
        return true;
    }

    public static boolean sameHrmValues(float[] a, float[] b) {
        return Arrays.equals(a, b);
    }

    /** Full key inventory + raw values for all interesting keys (and types/lengths for all vendor keys). */
    public static JSONObject dumpResultKeys(CaptureResult res, int frameIdx) {
        JSONObject root = new JSONObject();
        try {
            root.put("frameIdx", frameIdx);
            JSONArray allNames = new JSONArray();
            JSONObject vendorSummary = new JSONObject();
            JSONObject interestingDump = new JSONObject();
            for (CaptureResult.Key<?> key : res.getKeys()) {
                String name = key.getName();
                if (name == null) continue;
                allNames.put(name);
                boolean interesting = isInterestingKey(name);
                boolean vendor = isVendorKey(name);
                if (interesting || vendor) {
                    Object val = safeGet(res, key);
                    JSONObject info = describeValue(val, interesting);
                    if (vendor) vendorSummary.put(name, info);
                    if (interesting) interestingDump.put(name, info);
                }
            }
            root.put("allKeyCount", allNames.length());
            root.put("allKeys", allNames);
            root.put("vendorKeys", vendorSummary);
            root.put("interestingKeys", interestingDump);
        } catch (Exception ignored) {
        }
        return root;
    }

    public static JSONObject describeValue(Object val, boolean includeFullArray) {
        JSONObject o = new JSONObject();
        try {
            if (val == null) {
                o.put("type", "null");
                return o;
            }
            Class<?> cls = val.getClass();
            o.put("type", cls.getSimpleName());
            if (cls.isArray()) {
                int len = Array.getLength(val);
                o.put("length", len);
                if (includeFullArray || len <= 32) {
                    o.put("value", arrayToJson(val, len));
                } else {
                    o.put("preview", arrayToJson(val, Math.min(len, 16)));
                }
            } else if (val instanceof Number || val instanceof Boolean || val instanceof String) {
                o.put("value", val);
            } else {
                o.put("value", val.toString());
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    public static JSONArray arrayToJson(Object arr, int limit) {
        JSONArray ja = new JSONArray();
        if (arr == null) return ja;
        int len = Math.min(Array.getLength(arr), limit);
        try {
            if (arr instanceof int[]) {
                int[] a = (int[]) arr;
                for (int i = 0; i < len; i++) ja.put(a[i]);
            } else if (arr instanceof byte[]) {
                byte[] a = (byte[]) arr;
                for (int i = 0; i < len; i++) ja.put(a[i] & 0xff);
            } else if (arr instanceof float[]) {
                float[] a = (float[]) arr;
                for (int i = 0; i < len; i++) ja.put(Float.isFinite(a[i]) ? a[i] : 0.0);
            } else if (arr instanceof long[]) {
                long[] a = (long[]) arr;
                for (int i = 0; i < len; i++) ja.put(a[i]);
            } else if (arr instanceof double[]) {
                double[] a = (double[]) arr;
                for (int i = 0; i < len; i++) ja.put(Double.isFinite(a[i]) ? a[i] : 0.0);
            } else {
                for (int i = 0; i < len; i++) {
                    Object el = Array.get(arr, i);
                    ja.put(el == null ? JSONObject.NULL : el.toString());
                }
            }
        } catch (Exception ignored) {
        }
        return ja;
    }

    public static JSONObject extraMapToJson(Map<String, Object> extra) {
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<String, Object> e : extra.entrySet()) {
                Object v = e.getValue();
                if (v == null) continue;
                if (v.getClass().isArray()) {
                    o.put(e.getKey(), arrayToJson(v, Array.getLength(v)));
                } else if (v instanceof Number || v instanceof Boolean || v instanceof String) {
                    o.put(e.getKey(), v);
                } else {
                    o.put(e.getKey(), v.toString());
                }
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    public static String describeField(int idx, boolean isS25Format) {
        if (!isS25Format) return "#" + idx;
        int cell = idx / 4;
        int slot = idx % 4;
        int x = cell % 13;
        int y = cell / 13;
        return String.format(Locale.US, "#%d(%d,%d)[+%d]", idx, x, y, slot);
    }

    private static Object safeGet(CaptureResult res, CaptureResult.Key<?> key) {
        try {
            return res.get(key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object cloneIfArray(Object val) {
        if (val instanceof int[]) return ((int[]) val).clone();
        if (val instanceof byte[]) return ((byte[]) val).clone();
        if (val instanceof float[]) return ((float[]) val).clone();
        if (val instanceof long[]) return ((long[]) val).clone();
        if (val instanceof short[]) return ((short[]) val).clone();
        return val;
    }

    private static boolean deepEquals(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof int[] && b instanceof int[]) return Arrays.equals((int[]) a, (int[]) b);
        if (a instanceof byte[] && b instanceof byte[]) return Arrays.equals((byte[]) a, (byte[]) b);
        if (a instanceof float[] && b instanceof float[]) return Arrays.equals((float[]) a, (float[]) b);
        if (a instanceof long[] && b instanceof long[]) return Arrays.equals((long[]) a, (long[]) b);
        return a.equals(b);
    }
}
