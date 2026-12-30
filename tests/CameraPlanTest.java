package kr.kjh.lafhr;

import java.util.Arrays;
import java.util.Map;

/** Dependency-free regression checks for advertised settings and real-result classification. */
public final class CameraPlanTest {
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static void settings() {
        int[] focus = {3, 4, 1, 0};
        check(CameraPlan.focusChoices(focus, new int[]{0, 4}).equals(Arrays.asList(1, 3)), "AF mapping");
        check(CameraPlan.focusChoices(focus, null).isEmpty(), "missing AF");
        check(CameraPlan.focusChoices(focus, new int[]{0}).equals(Arrays.asList(3)), "fixed focus");
        long[] durations = {0, 33_333_334, 16_666_667};
        check(CameraPlan.stream(durations, 60) == 2, "60 fps output");
        check(CameraPlan.stream(durations, 30) == 1, "smaller 30 fps output");
        check(CameraPlan.stream(durations, 120) == 0, "unknown duration fallback");
        check(CameraPlan.stream(new long[]{33_333_333}, 60) == -1, "30 fps cannot serve 60");
        check(CameraPlan.stream(new long[0], 30) == -1, "no YUV output");
        int[] rates = {120, 60, 30, 24, 15};
        check(CameraPlan.rateIndex(rates, 0, false) == 1, "normal");
        check(CameraPlan.rateIndex(rates, 0, true) == 2, "low power");
        check(CameraPlan.rateIndex(rates, 24, false) == 3, "explicit rate");
        check(CameraPlan.rateIndex(new int[]{60, 24, 15}, 30, true) == 1, "missing 30");
        check(CameraPlan.rateIndex(new int[]{60}, 0, true) == 0, "only 60");
        check(CameraPlan.rateIndex(new int[0], 0, true) == -1, "no FPS");
        check(CameraPlan.fpsLabel(30, 30).equals("30") && CameraPlan.fpsLabel(24, 30).equals("24-30"), "label");
        check(CameraPlan.savedIndex(0, 5, 1) == 0 && CameraPlan.savedIndex(4, 5, 1) == 4, "saved mode");
        check(CameraPlan.savedIndex(5, 5, 1) == 1 && CameraPlan.savedIndex(-1, 5, 1) == 1, "saved mode out of range");
    }

    private static void history() {
        check(CameraPlan.listed("REC_30s", 19, false) && CameraPlan.listed("", 19, false), "LAF recording");
        check(CameraPlan.listed("DIAGNOSTIC", 0, true), "standalone camera check");
        check(!CameraPlan.listed("OTHER", 0, false), "other capture with diagnostics and estimates");
        check(!CameraPlan.listed("OTHER", 0, true), "diagnostics outside a camera check");
        check(!CameraPlan.listed("OTHER", 4, false), "other row format");
        check(!CameraPlan.listed("DIAGNOSTIC", 0, false), "camera check with other contents");
    }

    private static void fallback() {
        String[] ascending = {"no_frames", "no_hrm", "hrm_invalid", "hrm_stale", "hrm_slow", "hrm_only", "hrm_depth"};
        for (int i = 1; i < ascending.length; i++) {
            check(CameraPlan.rank(ascending[i]) > CameraPlan.rank(ascending[i - 1]), ascending[i]);
        }
        for (String status : ascending) {
            int rank = CameraPlan.rank(status);
            boolean usable = status.equals("hrm_only") || status.equals("hrm_depth");
            check(rank >= CameraPlan.USABLE == usable, status + " usable");
            check(CameraPlan.tryThirty(60, 30, rank) != usable, status + " fallback");
        }
        check(CameraPlan.rank("hrm_stale") >= CameraPlan.HAS_HRM, "stale HRM is still HRM");
        check(CameraPlan.rank("hrm_length") < CameraPlan.HAS_HRM, "short array is not HRM");
        check(!CameraPlan.tryThirty(30, 30, 0), "one attempt at 30 fps");
        check(!CameraPlan.tryThirty(60, 24, 0), "30 fps not advertised");
    }

    private static void reportedSettings() {
        CameraPlan.Stats stats = new CameraPlan.Stats(60, 60, 3);
        for (int ms : new int[]{0, 20, 40, 100}) {
            stats.observe(ms * 1_000_000L, ms, null, false, null, null, false, 0);
            stats.settings(ms == 0 ? 60 : 30, ms == 0 ? 60 : 30, 3, 0, 0);
        }
        stats.failed();
        Map<String, Object> values = stats.summary(100);
        check(values.get("requestedFps").equals("60") && values.get("reportedFps").equals("30"), "both rates");
        check(values.get("settingsFrames").equals(4) && values.get("otherSettingsFrames").equals(3), "changed rate");
        check(values.get("cameraHz").equals(30.0), "measured rate");
        check(values.get("maxFrameGapMs").equals(60.0), "frame gap");
        check(values.get("failedFrames").equals(1), "failed frame");
        stats = new CameraPlan.Stats(24, 30, 4);
        stats.settings(0, 0, -1, -1, -1);
        check(stats.summary(0).get("otherSettingsFrames").equals(0), "omitted settings are not a mismatch");
        check(stats.summary(0).get("reportedFps").equals(""), "omitted rate");
        stats.settings(24, 30, 1, 0, 0);
        check(stats.summary(0).get("otherSettingsFrames").equals(1), "changed focus");
    }

    private static void finishedStage() {
        int[] info = {13, 9}, data = new int[468];
        CameraPlan.Stats stats = new CameraPlan.Stats(30, 30, 3);
        for (int i = 0; i < 10; i++) {
            stats.observe(i * 75_000_000L, i * 75, hrm(1000 + i), false, info, data, false, 20);
        }
        check(stats.status(60_000).equals("hrm_stale"), "running stage ages");
        stats.end(700);
        stats.end(60_000);
        check(stats.status(60_000).equals("hrm_depth"), "finished stage keeps its status");
        check(stats.summary(60_000).get("lastChangeAgeMs").equals(25L), "age at the end of the stage");
        CameraPlan.Stats unopened = new CameraPlan.Stats(30, 30, 3);
        unopened.end(0);
        check(unopened.rank(60_000) == 0 && unopened.summary(60_000).get("cameraHz").equals(0.0), "no frames");
    }

    private static float[] hrm(float value) {
        return new float[]{value, 0, 0, 0, 0, 50, 51};
    }

    private static void samples() {
        CameraPlan.Stats stats = new CameraPlan.Stats();
        check(stats.status(0).equals("no_frames"), "no frames");
        stats.observe(0, 0, null, false, null, null, false, 0);
        check(stats.status(0).equals("no_hrm"), "no HRM");
        stats.observe(1, 1, null, true, null, null, true, 0);
        check(stats.status(1).equals("hrm_type"), "wrong type");
        stats.observe(2, 2, new float[6], false, null, null, false, 0);
        check(stats.status(2).equals("hrm_length"), "short array");
        stats.observe(3, 3, hrm(Float.NaN), false, null, null, false, 0);
        check(stats.status(3).equals("hrm_invalid"), "non-finite HRM");
        int[] info = {13, 9}, data = new int[468];
        check(!CameraPlan.grid(info, new int[467]), "wrong grid length");
        check(!CameraPlan.grid(new int[]{9, 13}, data), "wrong grid dimensions");
        stats = new CameraPlan.Stats();
        for (int i = 0; i < 9; i++) {
            stats.observe(i * 20_000_000L, i * 20, hrm(1000 + i / 4), false, info, null, false, 0);
        }
        check(stats.status(160).equals("hrm_only"), "usable HRM without depth");
        Map<String, Object> values = stats.summary(160);
        check(values.get("cameraHz").equals(50.0), "frame rate");
        check(values.get("distinctHrmHz").equals(12.5), "distinct rate");
        check(values.get("distinctHrm").equals(3), "duplicate count");
        stats.observe(180_000_000L, 180, hrm(1002), false, info, data, false, 20);
        check(stats.rank(180) == 6, "depth preferred");
        stats.observe(710_000_000L, 710, hrm(1002), false, info, data, false, 20);
        check(stats.status(710).equals("hrm_stale"), "duplicates cannot extend HRM freshness");
        stats = new CameraPlan.Stats();
        for (int i = 0; i < 4; i++) {
            stats.observe(i * 500_000_000L, i * 500, hrm(1000 + i), false, info, data, false, 20);
        }
        check(stats.status(1500).equals("hrm_slow"), "slow metadata");
        check(stats.rank(1500) < 5, "slow metadata cannot authorize automatic start");
    }

    public static void main(String[] args) {
        settings();
        history();
        fallback();
        samples();
        reportedSettings();
        finishedStage();
        System.out.println("CameraPlanTest passed");
    }
}
