package kr.kjh.lafhr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Camera-independent selection and metadata checks, also exercised on the PC. */
final class CameraPlan {
    static final int USABLE = 5; // lowest rank with fresh HRM updates at a sufficient rate
    static final int HAS_HRM = 3; // lowest rank with any valid HRM values

    private CameraPlan() {}

    static boolean contains(int[] values, int wanted) {
        if (values != null) for (int value : values) if (value == wanted) return true;
        return false;
    }

    static List<Integer> focusChoices(int[] preferred, int[] available) {
        List<Integer> choices = new ArrayList<>();
        for (int i = 0; i < preferred.length; i++) {
            if (contains(available, preferred[i])) choices.add(i);
        }
        return choices;
    }

    // Sizes are in ascending area order. Zero denotes unknown timing, not unlimited speed.
    static int stream(long[] minDurationsNs, int fps) {
        if (fps <= 0) return -1;
        int unknown = -1;
        long maxNs = (1_000_000_000L + fps - 1) / fps;
        for (int i = 0; i < minDurationsNs.length; i++) {
            long duration = minDurationsNs[i];
            if (duration > 0 && duration <= maxNs) return i;
            if (duration == 0 && unknown < 0) unknown = i;
        }
        return unknown;
    }

    // Descending rates. Explicit choices win, otherwise prefer 60 fps or 30 in low power.
    static int rateIndex(int[] rates, int requested, boolean lowPower) {
        int target = lowPower ? 30 : 60;
        int best = -1;
        for (int i = 0; i < rates.length; i++) {
            if (requested == rates[i]) return i;
            if (best < 0 && rates[i] <= target) best = i;
        }
        return best < 0 ? rates.length - 1 : best;
    }

    /** An index saved by another app version can lie outside the current choices. */
    static int savedIndex(int saved, int count, int fallback) {
        return saved >= 0 && saved < count ? saved : fallback;
    }

    /** History lists LAF recordings (19 fields per row) and standalone camera checks. Other files stay unlisted. */
    static boolean listed(String mode, int lafColumns, boolean diagnosticsOnly) {
        return lafColumns == 19 || diagnosticsOnly && "DIAGNOSTIC".equals(mode);
    }

    static boolean tryThirty(int rate, int fallback, int rank) {
        return rate > 30 && fallback == 30 && rank < USABLE;
    }

    static boolean grid(int[] info, int[] data) {
        return info != null && info.length >= 2 && info[0] == 13 && info[1] == 9
                && data != null && data.length == 468;
    }

    static boolean same(float[] a, float[] b) {
        return a != null && b != null && a.length >= 7 && b.length >= 7
                && a[0] == b[0] && a[5] == b[5] && a[6] == b[6];
    }

    static String fpsLabel(int min, int max) {
        return min == max ? Integer.toString(max) : min + "-" + max;
    }

    /** Orders cameras by the metadata they deliver. Says nothing about contact or a pulse. */
    static int rank(String status) {
        switch (status) {
            case "hrm_depth": return 6;
            case "hrm_only": return USABLE;
            case "hrm_slow": return 4;
            case "hrm_stale": return HAS_HRM;
            case "hrm_invalid": case "hrm_length": return 2;
            case "no_frames": return 0;
            default: return 1;
        }
    }

    /** One check or recording stage. Only counts, formats and reported settings leave this class. */
    static final class Stats {
        private final int fpsMin, fpsMax, afMode; // requested, zero fps when unknown
        private int frames, hrmFrames, validFrames, distinct, gridFrames, depthFrames, failed;
        private int hrmLength = -1, infoLength = -1, dataLength = -1;
        private int seenFpsMin, seenFpsMax, seenAf = -1, seenFlash = -1, seenStabilization = -1;
        private int settingsFrames, otherSettings;
        private long firstNs, lastNs, maxGapNs, firstChangeNs, lastChangeNs;
        private long lastChangeMs = -1, lastDepthMs = -1, endMs = Long.MAX_VALUE;
        private float[] previous;
        private boolean wrongHrmType, wrongDepthType;

        Stats() {
            this(0, 0, -1);
        }

        Stats(int fpsMin, int fpsMax, int afMode) {
            this.fpsMin = fpsMin;
            this.fpsMax = fpsMax;
            this.afMode = afMode;
        }

        /** Settings echoed by a capture result. Negative or zero marks a value the camera omitted. */
        synchronized void settings(int fpsMin, int fpsMax, int afMode, int flash, int stabilization) {
            settingsFrames++;
            seenFpsMin = fpsMin;
            seenFpsMax = fpsMax;
            seenAf = afMode;
            seenFlash = flash;
            seenStabilization = stabilization;
            if (fpsMax > 0 && (fpsMin != this.fpsMin || fpsMax != this.fpsMax)
                    || afMode >= 0 && afMode != this.afMode) otherSettings++;
        }

        synchronized void failed() {
            failed++;
        }

        /** Ages are measured at the end of the stage. An earlier end is kept. */
        synchronized void end(long nowMs) {
            endMs = Math.min(endMs, nowMs);
        }

        synchronized void observe(long sensorNs, long arrivalMs, float[] hrm, boolean badHrmType,
                                  int[] info, int[] data, boolean badDepthType, int validZones) {
            if (frames++ == 0) firstNs = sensorNs;
            else maxGapNs = Math.max(maxGapNs, sensorNs - lastNs);
            lastNs = sensorNs;
            wrongHrmType |= badHrmType;
            wrongDepthType |= badDepthType;
            if (info != null) infoLength = info.length;
            if (data != null) dataLength = data.length;
            if (grid(info, data)) {
                gridFrames++;
                if (validZones > 0) {
                    depthFrames++;
                    lastDepthMs = arrivalMs;
                }
            }
            if (hrm == null) return;
            hrmFrames++;
            hrmLength = hrm.length;
            if (hrm.length < 7 || !Float.isFinite(hrm[0]) || !Float.isFinite(hrm[5])
                    || !Float.isFinite(hrm[6]) || hrm[5] <= 0 || hrm[6] <= 0) return;
            validFrames++;
            if (same(hrm, previous)) return;
            previous = hrm;
            if (distinct++ == 0) firstChangeNs = sensorNs;
            lastChangeNs = sensorNs;
            lastChangeMs = arrivalMs;
        }

        private static double hz(int count, long spanNs) {
            return count >= 2 && spanNs > 0 ? (count - 1) * 1e9 / spanNs : 0;
        }

        private boolean fresh(long nowMs, long thenMs) {
            return thenMs >= 0 && Math.min(nowMs, endMs) - thenMs < 550;
        }

        synchronized String status(long nowMs) {
            if (frames == 0) return "no_frames";
            if (hrmFrames == 0) return wrongHrmType ? "hrm_type" : "no_hrm";
            if (validFrames == 0) return hrmLength < 7 ? "hrm_length" : "hrm_invalid";
            if (distinct < 3 || !fresh(nowMs, lastChangeMs)) return "hrm_stale";
            if (hz(distinct, lastChangeNs - firstChangeNs) < 55.0 / 12.5) return "hrm_slow";
            return fresh(nowMs, lastDepthMs) ? "hrm_depth" : "hrm_only";
        }

        int rank(long nowMs) {
            return CameraPlan.rank(status(nowMs));
        }

        /** Requested settings beside the reported ones, the rate on the camera clock and the metadata counts. */
        synchronized Map<String, Object> summary(long nowMs) {
            long at = Math.min(nowMs, endMs);
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("status", status(nowMs));
            if (fpsMax > 0) {
                values.put("requestedFps", fpsLabel(fpsMin, fpsMax));
                values.put("requestedAfMode", afMode);
            }
            values.put("frames", frames);
            values.put("cameraHz", hz(frames, lastNs - firstNs));
            values.put("maxFrameGapMs", maxGapNs / 1e6);
            values.put("failedFrames", failed);
            values.put("reportedFps", seenFpsMax > 0 ? fpsLabel(seenFpsMin, seenFpsMax) : "");
            values.put("reportedAfMode", seenAf);
            values.put("reportedFlashMode", seenFlash);
            values.put("reportedStabilization", seenStabilization);
            values.put("settingsFrames", settingsFrames);
            values.put("otherSettingsFrames", otherSettings);
            values.put("hrmLength", hrmLength);
            values.put("hrmWrongType", wrongHrmType);
            values.put("hrmFrames", hrmFrames);
            values.put("validHrmFrames", validFrames);
            values.put("distinctHrm", distinct);
            values.put("distinctHrmHz", hz(distinct, lastChangeNs - firstChangeNs));
            values.put("lastChangeAgeMs", lastChangeMs < 0 ? -1 : at - lastChangeMs);
            values.put("depthInfoLength", infoLength);
            values.put("depthDataLength", dataLength);
            values.put("depthWrongType", wrongDepthType);
            values.put("gridFrames", gridFrames);
            values.put("validDepthFrames", depthFrames);
            values.put("lastDepthAgeMs", lastDepthMs < 0 ? -1 : at - lastDepthMs);
            return values;
        }
    }
}
