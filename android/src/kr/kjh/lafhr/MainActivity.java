package kr.kjh.lafhr;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Laser AF-HR v4. Flash stays off. Only the separate opt-in camera experiment reads pixels. */
public class MainActivity extends Activity {
    static final String TAG = "LAFHR";
    static final String UPLOAD_URL = "http://127.0.0.1:8000/upload";
    static final int STAGE_SEC = 15;

    static final String[] MODES = {"LIVE", "REC_30s", "REC_60s", "SWEEP_FPS", "SWEEP_AF", "CAMERA_LUMA_30s"};
    static final String[] AF_NAMES = {"CONT_VID", "CONT_PIC", "AF_AUTO", "AF_OFF"};
    static final int[] AF_CODES = {
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CameraMetadata.CONTROL_AF_MODE_AUTO,
            CameraMetadata.CONTROL_AF_MODE_OFF
    };

    final List<String> camIds = new ArrayList<>();
    final List<Integer> afChoices = new ArrayList<>();
    private final List<CameraProfile> profiles = new ArrayList<>();
    private final Map<String, String> excludedCameras = new LinkedHashMap<>();
    private static final String PROFILE_VERSION = "camera-v3";
    private static final int ASK_ON_LAUNCH = 1, ASK_FROM_BUTTON = 2;
    private static final int OPEN_TIMEOUT_MS = 8000;
    // Logged LIVE results span 60 s. Their inputs reach back another 30 s plus the processing delay.
    private static final int LIVE_KEEP_MS = 95_000;
    private CameraProbe probe;
    private int bestIndex, bestRank, restoredFps;
    private boolean checked, recordAfterProbe;
    volatile boolean probing;
    boolean lowPower;
    private LafDecoder.Reader decoder;
    private List<CameraPlan.Stats> captureStats = new ArrayList<>(); // one per stage of the last run
    private boolean lumaStats, loadingHistory;
    private String failure; // stays visible beside the save and upload status of the same run
    private int dspErrors;
    int camIdx = 0;
    final List<Range<Integer>> fpsRanges = new ArrayList<>();
    int fpsIdx = 0;  // defaults to 60fps
    int afIdx = 0;   // defaults to CONT_VID
    int modeIdx = 1; // defaults to REC_30s (or switch to LIVE / REC_60s)

    MonitorView monitor;
    static final String PROCESSING = "v6-phase-lock-4";
    final LumaSession luma = new LumaSession();
    final Runnable expireLuma = () -> {
        if (this.running && isLumaMode()) monitor.collecting();
    };
    private final ExecutorService storage = Executors.newSingleThreadExecutor();
    private final ExecutorService uploads = Executors.newSingleThreadExecutor();
    boolean autoUpload, completionHaptic;

    boolean isLumaMode() { return "CAMERA_LUMA_30s".equals(MODES[modeIdx]); }

    void preferences(boolean power, boolean upload, boolean haptic) {
        if (running) return;
        autoUpload = upload;
        completionHaptic = haptic;
        getSharedPreferences("display", MODE_PRIVATE).edit().putBoolean("lowPower", power)
                .putBoolean("autoUpload", upload).putBoolean("haptic", haptic).apply();
        if (lowPower != power) setLowPower(power);
    }
    int runId;
    final ContactWindow contact = new ContactWindow();
    long startEpochMs, startMonoMs;
    final ArrayDeque<JSONObject> estimates = new ArrayDeque<>();

    CameraManager cm;
    HandlerThread camThread;
    Handler camHandler;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService dspExec = Executors.newSingleThreadExecutor();

    CameraDevice device;
    CameraCaptureSession session;
    ImageReader dummyReader;
    CaptureRequest.Builder builder;
    Size dummySize;

    volatile boolean running = false;
    volatile int currentStageIdx = 0;
    List<StageSpec> stages = new ArrayList<>();
    long runT0Ns = -1;

    final Object dataLock = new Object();
    final ArrayList<SampleRow> recorded = new ArrayList<>();
    float[] lastRecordedHrm = null;

    final ArrayDeque<Long> liveHrmTsNs = new ArrayDeque<>();
    final ArrayDeque<Long> liveCamTsNs = new ArrayDeque<>();
    float[] lastLiveHrm = null;
    volatile double liveHrmHz = 0, liveCamHz = 0;
    private volatile long lastFrameMs;
    volatile int liveMedDistMm = -1;
    volatile float[] liveHrm = null;
    volatile long stageStartMs = 0;
    final PhaseLock.Tracker hrTracker = new PhaseLock.Tracker();
    final Runnable expireDisplay = new Runnable() {
        @Override
        public void run() {
            if (!running || stageStartMs == 0) return;
            liveController.onExpiryTimer(SystemClock.elapsedRealtime(), currentStageIdx);
        }
    };
    final ContactWindow.LiveController liveController = new ContactWindow.LiveController(
            contact, hrTracker, new ContactWindow.LiveSink() {
        @Override
        public void onNoSignal() {
            monitor.noSignal();
        }

        @Override
        public void onContactTick(boolean contactOn, boolean fresh, double nowMs) {
            float[] h = liveHrm;
            float h0 = h != null && h.length > 0 && fresh ? h[0] : 0;
            monitor.tick(contactOn, fresh, h0, framesArriving() ? liveMedDistMm : -1);
        }

        @Override
        public void onClearReading() {
            monitor.collecting();
        }

        @Override
        public double onResult(SignalProcessor.LafPpgResult result, SignalProcessor.BeliefState belief,
                               double displayBpm) {
            return monitor.result(result, belief, displayBpm);
        }

        @Override
        public void onRecord(ContactWindow.LiveRecord record) {
            recordEstimate(record);
        }

        @Override
        public void onScheduleExpiry(long deadlineMs) {
            long remaining = deadlineMs - SystemClock.elapsedRealtime();
            if (remaining <= 0) expireDisplay.run();
            else ui.postDelayed(expireDisplay, remaining);
        }

        @Override
        public void onCancelExpiry() {
            ui.removeCallbacks(expireDisplay);
        }
    });

    static final class StageSpec {
        final String label;
        final Range<Integer> fps;
        final int afCode;
        final String afName;
        final int durationSec; // 0 = continuous LIVE

        StageSpec(String label, Range<Integer> fps, int afCode, String afName, int durationSec) {
            this.label = label;
            this.fps = fps;
            this.afCode = afCode;
            this.afName = afName;
            this.durationSec = durationSec;
        }
    }

    static final class SampleRow {
        final int stageIdx;
        final double trelMs;
        final double sensorTsMs;
        final double monoTsMs;
        final int hrmDup;
        final float[] hrm;
        final int validZones;
        final int medDistMm;
        final int afState;
        final long expUs;
        final int iso;

        SampleRow(int stageIdx, double trelMs, double sensorTsMs, double monoTsMs, int hrmDup,
                  float[] hrm, int validZones, int medDistMm, int afState, long expUs, int iso) {
            this.stageIdx = stageIdx;
            this.trelMs = trelMs;
            this.sensorTsMs = sensorTsMs;
            this.monoTsMs = monoTsMs;
            this.hrmDup = hrmDup;
            this.hrm = hrm;
            this.validZones = validZones;
            this.medDistMm = medDistMm;
            this.afState = afState;
            this.expUs = expUs;
            this.iso = iso;
        }
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.localizedContext(base));
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("mode", modeIdx);
        out.putInt("focus", afIdx);
        out.putBoolean("lowPower", lowPower);
        if (!fpsRanges.isEmpty()) out.putInt("fps", fpsRanges.get(fpsIdx).getUpper());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cm = getSystemService(CameraManager.class);
        android.content.SharedPreferences prefs = getSharedPreferences("display", MODE_PRIVATE);
        autoUpload = prefs.getBoolean("autoUpload", true);
        completionHaptic = prefs.getBoolean("haptic", true);
        lowPower = prefs.getBoolean("lowPower", false);
        if (b != null) {
            lowPower = b.getBoolean("lowPower", lowPower);
            modeIdx = b.getInt("mode", modeIdx);
            afIdx = b.getInt("focus", afIdx);
        }
        monitor = new MonitorView(this);
        setContentView(monitor);
        restoredFps = b == null ? 0 : b.getInt("fps");
        if (cameraAllowed()) discoverCameras();
        else if (b == null) requestPermissions(new String[]{Manifest.permission.CAMERA}, ASK_ON_LAUNCH);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Access can be granted in Settings while the app is paused. That sends no permission result.
        if (!running && profiles.isEmpty() && excludedCameras.isEmpty() && cameraAllowed()) discoverCameras();
    }

    boolean cameraAllowed() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean requireCamera() {
        if (cameraAllowed()) return true;
        requestPermissions(new String[]{Manifest.permission.CAMERA}, ASK_FROM_BUTTON);
        return false;
    }

    private SharedPreferences cameraPrefs() {
        return getSharedPreferences("camera", MODE_PRIVATE);
    }

    private void discoverCameras() {
        profiles.clear();
        excludedCameras.clear();
        camIds.clear();
        afChoices.clear();
        fpsRanges.clear();
        try {
            for (String id : cm.getCameraIdList()) {
                try {
                    CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                    Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                    if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                    profiles.add(new CameraProfile(id, ch));
                    camIds.add(id);
                } catch (Exception e) {
                    excludedCameras.put(id, e instanceof IllegalArgumentException
                            ? e.getMessage() : e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            log(getString(R.string.log_camera_error, e.toString()));
        }
        // Reuse a successful check on the same firmware and check revision only.
        SharedPreferences prefs = cameraPrefs();
        int saved = camIds.indexOf(prefs.getString("id", null));
        int savedFps = prefs.getInt("fps", 0), savedFocus = prefs.getInt("af", -1);
        checked = saved >= 0 && Build.FINGERPRINT.equals(prefs.getString("build", null))
                && PROFILE_VERSION.equals(prefs.getString("revision", null))
                && profiles.get(saved).focus.contains(savedFocus)
                && profiles.get(saved).rates.get(profiles.get(saved).rate(savedFps, lowPower)).getUpper() == savedFps;
        camIdx = checked ? saved : 0;
        if (checked && restoredFps == 0) {
            // A fresh launch. Later manual choices outrank the checked settings.
            int userFocus = prefs.getInt("userAf", savedFocus);
            afIdx = profiles.get(saved).focus.contains(userFocus) ? userFocus : savedFocus;
            restoredFps = prefs.getInt("userFps",
                    lowPower == prefs.getBoolean("probeLowPower", false) ? savedFps : 0);
        }
        if (!camIds.isEmpty()) refreshCamera(restoredFps);
        else monitor.settings();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != ASK_ON_LAUNCH && code != ASK_FROM_BUTTON) return;
        if (cameraAllowed()) {
            discoverCameras();
            return;
        }
        monitor.settings();
        // After a final denial Android skips its dialog. Only the app settings can restore access.
        if (code == ASK_FROM_BUTTON && results.length > 0
                && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            new AlertDialog.Builder(this).setMessage(R.string.allow_camera)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.open_settings, (d, i) -> startActivity(new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", getPackageName(), null)))).show();
        }
    }

    /** Manual choices are stored beside the checked camera. The next check replaces both. */
    void choose(int field, int position) {
        if (field == 0) {
            modeIdx = position;
            return;
        }
        if (field == 1) fpsIdx = position;
        else afIdx = afChoices.get(position);
        cameraPrefs().edit().putInt("userFps", fpsRanges.get(fpsIdx).getUpper()).putInt("userAf", afIdx).apply();
    }

    void refreshCamera(int requestedFps) {
        CameraProfile p = profiles.get(camIdx);
        afChoices.clear();
        afChoices.addAll(p.focus);
        if (!afChoices.contains(afIdx)) afIdx = afChoices.get(0);
        fpsRanges.clear();
        fpsRanges.addAll(p.rates);
        fpsIdx = p.rate(requestedFps, lowPower);
        log(getString(R.string.log_camera_ready, p.id, fpsRanges.toString()));
        monitor.settings();
    }

    void setLowPower(boolean enabled) {
        if (running) return;
        lowPower = enabled;
        cameraPrefs().edit().remove("userFps").apply();
        if (!camIds.isEmpty()) refreshCamera(0);
    }

    static int focusIndex(int afCode) {
        for (int i = 0; i < AF_CODES.length; i++) if (AF_CODES[i] == afCode) return i;
        return 0;
    }

    static String fpsLabel(Range<Integer> rate) {
        return CameraPlan.fpsLabel(rate.getLower(), rate.getUpper());
    }

    /** Unknown and missing codes stay visible as numbers or a question mark. */
    private static String focusName(Object code) {
        for (int i = 0; i < AF_CODES.length; i++) if (code.equals(AF_CODES[i])) return AF_NAMES[i];
        return code.equals(-1) ? "?" : "AF " + code;
    }

    private static int statusText(String status) {
        switch (status) {
            case "hrm_depth": return R.string.hrm_ready;
            case "hrm_only": return R.string.hrm_no_depth;
            case "hrm_slow": case "hrm_stale": return R.string.hrm_slow;
            case "no_frames": return R.string.no_frames;
            default: return R.string.hrm_missing;
        }
    }

    /** A message about missing or slow metadata in the current stage, or zero. */
    int captureProblem() {
        if (lumaStats || currentStageIdx >= captureStats.size()) return 0;
        String status = captureStats.get(currentStageIdx).status(SystemClock.elapsedRealtime());
        return CameraPlan.rank(status) < CameraPlan.USABLE ? statusText(status) : 0;
    }

    private boolean framesArriving() {
        return SystemClock.elapsedRealtime() - lastFrameMs < 1000;
    }

    double cameraHz() {
        return framesArriving() ? liveCamHz : 0;
    }

    void startDiagnostic() {
        beginProbe(false);
    }

    private void beginProbe(boolean thenRecord) {
        if (running || !requireCamera()) return;
        if (profiles.isEmpty()) discoverCameras();
        runId++; // an earlier upload must not replace the result of this check
        failure = null;
        if (profiles.isEmpty()) {
            saveDiagnostic();
            monitor.status(getString(R.string.no_camera));
            return;
        }
        for (CameraProfile profile : profiles) {
            profile.probe = null;
            profile.probeRank = -1;
            profile.attempts.clear();
        }
        captureStats = new ArrayList<>();
        recordAfterProbe = thenRecord;
        bestRank = -1;
        bestIndex = camIdx;
        probing = running = true;
        monitor.started();
        probeCamera(0, false);
    }

    /** At most two bounded attempts per camera, the selected rate and then 30 fps. */
    private void probeCamera(int index, boolean retry) {
        if (!probing) return;
        if (index == profiles.size()) {
            finishProbe();
            return;
        }
        int requestedFps = retry ? 30 : fpsRanges.get(fpsIdx).getUpper();
        CameraProfile p = profiles.get(index);
        int rate = p.rates.get(p.rate(requestedFps, lowPower)).getUpper();
        monitor.status(getString(R.string.diagnosing) + " " + (index + 1) + "/" + profiles.size()
                + " · " + rate + " fps");
        probe = new CameraProbe(ui, p, requestedFps, afIdx, lowPower, rank -> {
            if (rank > bestRank) {
                bestRank = rank;
                bestIndex = index;
            }
            log(getString(R.string.camera) + " " + p.id + " · " + statLine(p.attempts.get(p.attempts.size() - 1)));
            if (CameraPlan.tryThirty(rate, p.rates.get(p.rate(30, true)).getUpper(), rank)) {
                probeCamera(index, true);
                return;
            }
            // A manual check enumerates every camera. Avoid delaying a first recording
            // when this camera already supplies both fresh HRM and valid depth.
            probeCamera(recordAfterProbe && rank == 6 ? profiles.size() : index + 1, false);
        });
        probe.start(cm);
    }

    private void finishProbe() {
        probing = running = false;
        probe = null;
        camIdx = bestIndex;
        CameraProfile selected = profiles.get(camIdx);
        afIdx = selected.probeFocus;
        refreshCamera(selected.probeFps);
        boolean suitable = bestRank >= CameraPlan.USABLE;
        SharedPreferences.Editor edit = cameraPrefs().edit().remove("userFps").remove("userAf").remove("id");
        if (suitable) {
            edit.putString("build", Build.FINGERPRINT).putString("revision", PROFILE_VERSION)
                    .putString("id", selected.id).putInt("fps", selected.probeFps)
                    .putInt("af", selected.probeFocus).putBoolean("probeLowPower", lowPower);
        }
        edit.apply();
        // The next Start may record raw rows after an inconclusive check. Nothing is stored for later launches.
        checked = true;
        saveDiagnostic();
        boolean error = selected.probe.containsKey("error");
        String message = getString(error ? R.string.camera_error : statusText((String) selected.probe.get("status")));
        log(getString(R.string.diagnostic) + " · " + selected.id + " · " + message);
        monitor.status(suitable || error ? message : message + "\n" + getString(R.string.raw_next));
        if (suitable && recordAfterProbe) startRun();
    }

    private void stopDiagnostic() {
        probing = running = false;
        if (probe != null) probe.close();
        probe = null;
        log(getString(R.string.diagnostic) + " · " + getString(R.string.cancel));
        monitor.settings();
    }

    JSONObject cameraDiagnostics() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("revision", PROFILE_VERSION);
        values.put("model", Build.MODEL);
        values.put("sdk", Build.VERSION.SDK_INT);
        values.put("lowPower", lowPower);
        if (!camIds.isEmpty()) values.put("selectedId", camIds.get(camIdx));
        List<Map<String, Object>> cameras = new ArrayList<>();
        for (CameraProfile p : profiles) cameras.add(p.summary());
        values.put("cameras", cameras);
        values.put("excluded", excludedCameras);
        if (!captureStats.isEmpty()) values.put("captureStages", captureSummaries());
        return new JSONObject(values);
    }

    /** One entry per started stage. Camera experiment entries omit the HRM fields. */
    private List<Map<String, Object>> captureSummaries() {
        List<Map<String, Object>> summaries = new ArrayList<>();
        for (int i = 0; i < captureStats.size() && i <= currentStageIdx; i++) {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("stageIdx", i);
            values.putAll(lumaStats ? captureStats.get(i).camera()
                    : captureStats.get(i).summary(SystemClock.elapsedRealtime()));
            summaries.add(values);
        }
        return summaries;
    }

    /** A run without a single valid HRM value means the stored profile needs a new check. */
    private void reviewProfile(long nowMs) {
        if (lumaStats || nowMs - startMonoMs < 4000) return;
        for (CameraPlan.Stats stats : captureStats) if (stats.rank(nowMs) >= CameraPlan.HAS_HRM) return;
        clearProfile();
    }

    private void clearProfile() {
        checked = false;
        cameraPrefs().edit().remove("id").apply();
    }

    String cameraReport() {
        StringBuilder report = new StringBuilder(Build.MODEL + " · API " + Build.VERSION.SDK_INT
                + " · " + PROFILE_VERSION);
        for (CameraProfile p : profiles) {
            Map<String, Object> settings = p.summary();
            report.append("\n").append(p.id.equals(camIds.get(camIdx)) ? "● " : "○ ")
                    .append(p.id).append(" · ").append(settings.get("af")).append("\n")
                    .append(settings.get("fpsYuv"));
            for (Map<String, Object> result : p.attempts) report.append("\n").append(statLine(result));
        }
        if (!excludedCameras.isEmpty()) report.append("\n").append(excludedCameras);
        for (Map<String, Object> stage : captureSummaries()) {
            report.append("\nREC ").append((int) stage.get("stageIdx") + 1).append(" · ").append(statLine(stage));
        }
        return report.toString();
    }

    /** Requested settings, then the reported focus and the measured rate. Status codes match the file. */
    private static String statLine(Map<String, Object> v) {
        String line = String.format(Locale.US, "%s fps %s → %.1f fps %s", v.get("requestedFps"),
                focusName(v.get("requestedAfMode")), v.get("cameraHz"), focusName(v.get("reportedAfMode")));
        if (!v.containsKey("status")) return line;
        return line + String.format(Locale.US, " · %s · HRM[%d] %.2f Hz · depth %d/%d",
                v.getOrDefault("error", v.get("status")), v.get("hrmLength"),
                v.get("distinctHrmHz"), v.get("validDepthFrames"), v.get("frames"));
    }

    List<StageSpec> buildStagePlan() {
        List<StageSpec> plan = new ArrayList<>();
        Range<Integer> curFps = fpsRanges.get(fpsIdx);
        String m = MODES[modeIdx];
        if ("LIVE".equals(m)) {
            plan.add(new StageSpec("LIVE_" + fpsLabel(curFps) + "fps", curFps, AF_CODES[afIdx], AF_NAMES[afIdx], 0));
        } else if ("REC_30s".equals(m) || isLumaMode()) {
            plan.add(new StageSpec(fpsLabel(curFps) + "fps_" + AF_NAMES[afIdx], curFps, AF_CODES[afIdx], AF_NAMES[afIdx], 30));
        } else if ("REC_60s".equals(m)) {
            plan.add(new StageSpec(fpsLabel(curFps) + "fps_" + AF_NAMES[afIdx], curFps, AF_CODES[afIdx], AF_NAMES[afIdx], 60));
        } else if ("SWEEP_FPS".equals(m)) {
            for (int f : new int[]{60, 30, 24, 15}) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getLower() == f && r.getUpper() == f) {
                        plan.add(new StageSpec(f + "fps", r, AF_CODES[afIdx], AF_NAMES[afIdx], STAGE_SEC));
                        break;
                    }
                }
            }
        } else { // SWEEP_AF
            for (int i : afChoices) {
                plan.add(new StageSpec(AF_NAMES[i], curFps, AF_CODES[i], AF_NAMES[i], STAGE_SEC));
            }
        }
        return plan;
    }

    // ---------------------------------------------------------------- camera session

    void startRun() {
        if (running || !requireCamera()) return;
        if (camIds.isEmpty()) discoverCameras();
        if (camIds.isEmpty() || fpsRanges.isEmpty()) {
            monitor.status(getString(R.string.no_camera));
            return;
        }
        if (!isLumaMode() && !checked) {
            beginProbe(true);
            return;
        }
        stages = buildStagePlan();
        if (stages.isEmpty()) {
            monitor.status(getString(R.string.no_fixed_fps));
            return;
        }
        currentStageIdx = 0;
        synchronized (dataLock) {
            recorded.clear();
            lastRecordedHrm = null;
        }
        liveHrmTsNs.clear();
        liveCamTsNs.clear();
        lastLiveHrm = null;
        liveHrmHz = 0;
        liveCamHz = 0;
        liveMedDistMm = -1;
        liveHrm = null;
        runT0Ns = -1;
        stageStartMs = 0;
        runId++;
        startMonoMs = SystemClock.elapsedRealtime();
        startEpochMs = System.currentTimeMillis();
        estimates.clear();
        contact.reset();
        liveController.start(runId);
        lumaStats = isLumaMode();
        if (lumaStats) luma.reset();
        decoder = new LafDecoder.Reader();
        captureStats = new ArrayList<>();
        for (StageSpec st : stages) {
            captureStats.add(new CameraPlan.Stats(st.fps.getLower(), st.fps.getUpper(), st.afCode));
        }
        lastFrameMs = 0;
        failure = null;
        dspErrors = 0;
        running = true;
        monitor.started();

        camThread = new HandlerThread("lafcam");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());

        try {
            String id = camIds.get(camIdx);
            int maxFps = 0;
            for (StageSpec st : stages) maxFps = Math.max(maxFps, st.fps.getUpper());
            dummySize = profiles.get(camIdx).stream(maxFps);
            log(getString(R.string.log_start, getResources().getStringArray(R.array.capture_modes)[modeIdx],
                    fpsRanges.get(fpsIdx).getUpper(), getResources().getStringArray(R.array.focus_modes)[afIdx],
                    dummySize.toString()));
            dummyReader = ImageReader.newInstance(dummySize.getWidth(), dummySize.getHeight(), ImageFormat.YUV_420_888, 4);
            dummyReader.setOnImageAvailableListener(r -> {
                Image img = r.acquireNextImage();
                if (img == null) return;
                try {
                    if (running && r == dummyReader && isLumaMode()) {
                        luma.offer(img, SystemClock.elapsedRealtimeNanos());
                    }
                } finally {
                    img.close();
                }
            }, camHandler);

            Handler owner = camHandler;
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (!running || probing || owner != camHandler) { d.close(); return; }
                    device = d;
                    createSession();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    cameraFailure(owner, getString(R.string.error_disconnected));
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    cameraFailure(owner, getString(R.string.error_code, error));
                    d.close();
                }
            }, ui);
        } catch (Exception e) {
            cameraFailure(camHandler, getString(R.string.error_open, e));
            return;
        }
        ui.post(tick);
    }

    private void cameraFailure(Handler owner, String error) {
        ui.post(() -> {
            if (!running || probing || owner != camHandler) return;
            log(getString(R.string.log_camera_error, error));
            if (!isLumaMode()) clearProfile();
            failure = getString(R.string.camera_error);
            stopRun(true);
            monitor.status(failure);
        });
    }

    void createSession() {
        Handler owner = camHandler;
        try {
            profiles.get(camIdx).openSession(device, dummyReader.getSurface(), stages.get(0).fps, owner,
                    new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (!running || probing || owner != camHandler) { s.close(); return; }
                    session = s;
                    applyStage(0);
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    cameraFailure(owner, getString(R.string.error_configuration));
                }
            });
        } catch (Exception e) {
            cameraFailure(owner, getString(R.string.error_session, e));
        }
    }

    void applyStage(int idx) {
        if (!running || probing || session == null || device == null) return;
        if (idx > 0) captureStats.get(idx - 1).end(SystemClock.elapsedRealtime());
        if (idx >= stages.size()) {
            Handler owner = camHandler;
            ui.post(() -> {
                if (running && !probing && owner == camHandler) {
                    monitor.completed();
                    stopRun(true);
                }
            });
            return;
        }
        contact.reset();
        liveHrm = null;
        lastLiveHrm = lastRecordedHrm = null;
        liveHrmHz = liveCamHz = 0;
        liveMedDistMm = -1;
        currentStageIdx = idx;
        StageSpec st = stages.get(idx);
        stageStartMs = SystemClock.elapsedRealtime();
        liveCamTsNs.clear();
        liveHrmTsNs.clear();
        try {
            builder = profiles.get(camIdx).request(device, dummyReader.getSurface(), st.fps, st.afCode);
            builder.setTag(st);
            session.setRepeatingRequest(builder.build(), captureCb, camHandler);
            int focusIndex = focusIndex(st.afCode);
            String settings = fpsLabel(st.fps) + " fps · "
                    + getResources().getStringArray(R.array.focus_modes)[focusIndex];
            logAsync(getString(R.string.log_stage, idx + 1, stages.size(), settings,
                    st.durationSec > 0 ? getString(R.string.seconds, st.durationSec) : getString(R.string.continuous)));
            if (st.durationSec > 0) {
                Handler owner = camHandler;
                owner.postDelayed(() -> {
                    if (owner == camHandler) applyStage(idx + 1);
                }, st.durationSec * 1000L);
            }
        } catch (Exception e) {
            cameraFailure(camHandler, getString(R.string.error_stage, e));
        }
    }

    final CameraCaptureSession.CaptureCallback captureCb = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
            // Results still in flight from the previous stage carry its tag and are dropped.
            if (!running || probing || s != session || r.getTag() != stages.get(currentStageIdx)) return;
            long monoNs = SystemClock.elapsedRealtimeNanos();
            Long tsObj = res.get(CaptureResult.SENSOR_TIMESTAMP);
            long sensorNs = tsObj != null ? tsObj : monoNs;
            if (runT0Ns < 0) runT0Ns = sensorNs;
            lastFrameMs = monoNs / 1_000_000L;
            CameraPlan.Stats stats = captureStats.get(currentStageIdx);
            CameraProfile.reported(stats, res);

            liveCamTsNs.addLast(sensorNs);
            while (liveCamTsNs.size() > 2 && sensorNs - liveCamTsNs.peekFirst() > 2_000_000_000L) {
                liveCamTsNs.removeFirst();
            }
            if (liveCamTsNs.size() >= 2) {
                double sp = (liveCamTsNs.peekLast() - liveCamTsNs.peekFirst()) / 1e9;
                if (sp > 0.15) liveCamHz = (liveCamTsNs.size() - 1) / sp;
            }

            if (isLumaMode()) {
                stats.frame(sensorNs);
                return;
            }
            LafDecoder.ExtractedFrame ex = decoder.read(res);
            liveMedDistMm = ex.medianDistMm;
            stats.observe(sensorNs, monoNs / 1_000_000L, ex.hrmValues, ex.wrongHrmType,
                    ex.dofInfo, ex.dofData, ex.wrongDepthType, ex.validZones);
            if (ex.hrmValues != null) {
                Long expObj = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                Integer isoObj = res.get(CaptureResult.SENSOR_SENSITIVITY);
                Integer afObj = res.get(CaptureResult.CONTROL_AF_STATE);
                long expUs = expObj != null ? expObj / 1000L : 0;
                int iso = isoObj != null ? isoObj : 0;
                int afState = afObj != null ? afObj : -1;
                liveHrm = ex.hrmValues;
                boolean sameSignal = isSameHrmOptical(ex.hrmValues, lastLiveHrm);
                if (!sameSignal) {
                    lastLiveHrm = ex.hrmValues;
                    contact.update(sensorNs / 1e6, monoNs / 1e6, ex.hrmValues, ex.validZones, ex.medianDistMm);
                    liveHrmTsNs.addLast(sensorNs);
                    while (liveHrmTsNs.size() > 2 && sensorNs - liveHrmTsNs.peekFirst() > 3_000_000_000L) {
                        liveHrmTsNs.removeFirst();
                    }
                    if (liveHrmTsNs.size() >= 2) {
                        double sp = (liveHrmTsNs.peekLast() - liveHrmTsNs.peekFirst()) / 1e9;
                        if (sp > 0.2) liveHrmHz = (liveHrmTsNs.size() - 1) / sp;
                    }
                }
                int dup = isSameHrmOptical(ex.hrmValues, lastRecordedHrm) ? 1 : 0;
                if (dup == 0) lastRecordedHrm = ex.hrmValues;
                double trelMs = (sensorNs - runT0Ns) / 1e6;
                synchronized (dataLock) {
                    if (!running || s != session) return;
                    // Trim LIVE by time so the retained span is independent of the frame rate.
                    double arrivalMs = monoNs / 1e6;
                    if (stages.get(0).durationSec == 0 && !recorded.isEmpty()
                            && arrivalMs - recorded.get(0).monoTsMs > LIVE_KEEP_MS + 1000) {
                        int drop = 0;
                        while (drop < recorded.size()
                                && arrivalMs - recorded.get(drop).monoTsMs > LIVE_KEEP_MS) drop++;
                        recorded.subList(0, drop).clear();
                    }
                    recorded.add(new SampleRow(
                            currentStageIdx, trelMs, sensorNs / 1e6, monoNs / 1e6, dup,
                            ex.hrmValues, ex.validZones, ex.medianDistMm, afState, expUs, iso));
                }
            }
        }

        @Override
        public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure lost) {
            if (running && !probing && s == session && r.getTag() == stages.get(currentStageIdx)) {
                captureStats.get(currentStageIdx).failed();
            }
        }
    };

    static boolean isSameHrmOptical(float[] a, float[] b) {
        return CameraPlan.same(a, b);
    }

    void stopRun(boolean save) {
        if (!running) return;
        if (probing) { stopDiagnostic(); return; }
        running = false;
        long stopMs = SystemClock.elapsedRealtime();
        for (CameraPlan.Stats stats : captureStats) stats.end(stopMs);
        ui.removeCallbacks(tick);
        ui.removeCallbacks(expireLuma);
        liveController.stop();
        if (camHandler != null) camHandler.removeCallbacksAndMessages(null);
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        }
        try {
            if (device != null) device.close();
        } catch (Exception ignored) {
        }
        session = null;
        device = null;
        final ImageReader rd = dummyReader;
        final HandlerThread th = camThread;
        dummyReader = null;
        if (camHandler != null) {
            camHandler.post(() -> {
                if (rd != null) rd.close();
                if (th != null) th.quitSafely();
            });
        }
        final ArrayList<SampleRow> copy;
        final List<StageSpec> planCopy = new ArrayList<>(stages);
        synchronized (dataLock) {
            copy = new ArrayList<>(recorded);
        }
        List<LumaEstimator.Sample> pixels = isLumaMode() ? luma.copy() : null;
        int rowCount = pixels == null ? copy.size() : pixels.size();
        log(getString(R.string.log_stop, rowCount));
        int windows = 0, shown = 0, blocked = 0, filtered = 0;
        for (JSONObject point : estimates) {
            if (!point.has("startEpochMs")) continue;
            windows++;
            if (point.optBoolean("late", false)) continue;
            if ("interference".equals(point.optString("reason"))) blocked++;
            if (!point.isNull("bpm")) {
                shown++;
                if (point.optDouble("recoveredHz", 0) > 0) filtered++;
            }
        }
        if (windows > 0) log(getString(R.string.log_windows, windows, shown, blocked, filtered));
        for (Map<String, Object> stage : captureSummaries()) {
            log(getString(R.string.stage) + " " + ((int) stage.get("stageIdx") + 1) + " · " + statLine(stage));
        }
        reviewProfile(stopMs);
        monitor.stopped(rowCount, save);
        int problem = captureProblem();
        if (problem != 0 && stopMs - startMonoMs >= 4000) {
            if (failure == null) failure = getString(problem);
            monitor.status(failure);
        }
        if (!save) return;
        if (rowCount <= 60) {
            saveDiagnostic();
            return;
        }
        List<JSONObject> live = new ArrayList<>(estimates);
        monitor.summary(new Recording(null, MODES[modeIdx], startEpochMs, rowCount, live));
        saveCapture(planCopy, live, pixels == null ? copy : null, pixels, rowCount);
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopRun(true);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        dspExec.shutdownNow();
        storage.execute(uploads::shutdown);
        storage.shutdown();
    }

    // ---------------------------------------------------------------- live UI & rolling DSP

    final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            updateUi();
            ui.postDelayed(this, 300);
        }
    };

    void updateUi() {
        if (probing) return;
        if (stageStartMs == 0) {
            // Camera2 gives no deadline for opening a camera or configuring its session.
            if (SystemClock.elapsedRealtime() - startMonoMs >= OPEN_TIMEOUT_MS) {
                cameraFailure(camHandler, getString(R.string.error_timeout));
            }
            return;
        }
        if (isLumaMode()) { updateLuma(); return; }
        int stage = currentStageIdx;
        long now = SystemClock.elapsedRealtime();
        ContactWindow.Attempt attempt = liveController.tick(now, stage);
        if (attempt == null) return;
        dspExec.execute(() -> {
            SignalProcessor.LafPpgResult res = null;
            long dspStart = SystemClock.elapsedRealtime();
            RuntimeException error = null;
            try {
                res = ContactWindow.estimate(attempt.history);
            } catch (RuntimeException e) {
                // Withhold this result only. An uncaught error would end the app and lose the raw rows.
                Log.e(TAG, "estimate", e);
                error = e;
            }
            final long dspEnd = SystemClock.elapsedRealtime();
            final SignalProcessor.LafPpgResult computed = res;
            final RuntimeException thrown = error;
            ui.post(() -> {
                if (thrown != null) dspError(attempt.runId, thrown);
                liveController.complete(attempt, computed,
                        SystemClock.elapsedRealtime(), currentStageIdx, dspStart, dspEnd);
            });
        });
    }

    private void dspError(int id, RuntimeException e) {
        if (id == runId && dspErrors++ == 0) log("DSP · " + e);
    }

    // Window times use elapsedRealtime at callback arrival. SENSOR_TIMESTAMP
    // can have a different clock origin. The watch comparison uses wall time.
    private void recordEstimate(ContactWindow.LiveRecord rec) {
        try {
            JSONObject point = new JSONObject();
            long offset = startEpochMs - startMonoMs;
            point.put("epochMs", offset + Math.round(rec.monoMs));
            point.put("stageIdx", rec.stageIdx);
            point.put("contact", rec.contact);
            point.put("reason", rec.reason);
            if (Double.isFinite(rec.confidence)) point.put("confidence", rec.confidence);
            if (Double.isFinite(rec.gridRmsMs)) point.put("gridRmsMs", rec.gridRmsMs);
            if (rec.hasWindow) {
                point.put("dispatchEpochMs", offset + Math.round(rec.dispatchMs));
                if (Double.isFinite(rec.dspStartMs)) point.put("dspStartEpochMs", offset + Math.round(rec.dspStartMs));
                if (Double.isFinite(rec.dspEndMs)) point.put("dspEndEpochMs", offset + Math.round(rec.dspEndMs));
                point.put("startEpochMs", offset + Math.round(rec.startArrivalMs));
                point.put("endEpochMs", offset + Math.round(rec.endArrivalMs));
                point.put("updates", rec.updates);
            }
            point.put("bpm", !rec.late && Double.isFinite(rec.shownBpm)
                    ? Math.round(rec.shownBpm * 10) / 10.0 : JSONObject.NULL);
            point.put("sqi", !rec.late && Double.isFinite(rec.sqi) ? rec.sqi : JSONObject.NULL);
            if (rec.late) {
                point.put("late", true);
            } else if (rec.hasResult) {
                point.put("interferenceHz", rec.interferenceHz);
                point.put("recoveredHz", rec.recoveredHz);
            }
            estimates.addLast(point);
            if (stages.get(0).durationSec == 0) {
                while (estimates.size() > 1 && estimates.peekFirst().optLong("epochMs")
                        < point.optLong("epochMs") - 60000) estimates.removeFirst();
            }
        } catch (org.json.JSONException e) {
            Log.w(TAG, "liveEstimates", e);
        }
    }

    private void updateLuma() {
        int id = runId;
        long now = SystemClock.elapsedRealtime();
        int gen = luma.generation();
        LumaEstimator.Sample[] w = luma.window(now);
        int n = w.length;
        double span = n == 0 ? 0 : w[n - 1].sensorMs - w[0].sensorMs;
        monitor.lumaTick(w, span, luma.latest());
        if (span < LumaEstimator.MIN_MS) {
            ui.removeCallbacks(expireLuma);
            recordLuma(w, now, 0, 0, null, n == 0 ? "no_contact" : "collecting");
            return;
        }
        if (!luma.begin(w[n - 1].sensorMs)) return;
        dspExec.execute(() -> {
            long begin = SystemClock.elapsedRealtime();
            LumaEstimator.Result result = LumaEstimator.estimate(w);
            long end = SystemClock.elapsedRealtime();
            ui.post(() -> {
                if (!running || id != runId || !isLumaMode() || probing) return;
                luma.busy = false;
                if (gen != luma.generation()) return;
                long remaining = (long) Math.ceil(w[n - 1].arrivalMs + LumaEstimator.FRESH_MS)
                        - SystemClock.elapsedRealtime();
                ui.removeCallbacks(expireLuma);
                boolean late = remaining <= 0;
                if (late) monitor.collecting();
                else {
                    monitor.lumaResult(result);
                    ui.postDelayed(expireLuma, remaining);
                }
                recordLuma(w, now, begin, end, late ? null : result,
                        late ? "late" : result != null && Double.isFinite(result.bpm) ? "shown" : "low_confidence");
            });
        });
    }

    private void recordLuma(LumaEstimator.Sample[] w, long dispatch, long begin, long end,
                            LumaEstimator.Result result, String reason) {
        try {
            long offset = startEpochMs - startMonoMs;
            JSONObject pt = new JSONObject();
            pt.put("epochMs", offset + SystemClock.elapsedRealtime());
            pt.put("stageIdx", 0);
            pt.put("contact", w.length > 0);
            pt.put("reason", reason);
            if (begin != 0) {
                pt.put("startEpochMs", offset + Math.round(w[0].arrivalMs));
                pt.put("endEpochMs", offset + Math.round(w[w.length - 1].arrivalMs));
                pt.put("dispatchEpochMs", offset + dispatch);
                pt.put("dspStartEpochMs", offset + begin);
                pt.put("dspEndEpochMs", offset + end);
                pt.put("updates", w.length);
            }
            if ("late".equals(reason)) pt.put("late", true);
            pt.put("bpm", result != null && Double.isFinite(result.bpm) ? result.bpm : JSONObject.NULL);
            pt.put("sqi", JSONObject.NULL);
            if (result != null && Double.isFinite(result.score)) pt.put("periodicity", result.score);
            estimates.addLast(pt);
        } catch (org.json.JSONException e) {
            Log.w(TAG, "luma", e);
        }
    }

    // Snapshot mutable settings on the UI thread. Serialization and all I/O are asynchronous.
    void saveDiagnostic() {
        saveCapture(null, null, null, null, 0);
    }

    private void saveCapture(List<StageSpec> plan, List<JSONObject> live, List<SampleRow> rows,
                             List<LumaEstimator.Sample> pixels, int count) {
        boolean diagnostic = plan == null;
        int id = runId;
        long epoch = diagnostic ? System.currentTimeMillis() : startEpochMs;
        // As in earlier v4 files the name holds the stop time. meta.startEpochMs holds the start.
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String mode = diagnostic ? "DIAGNOSTIC" : MODES[modeIdx];
        boolean send = autoUpload && !diagnostic && pixels == null;
        JSONObject meta = new JSONObject();
        JSONObject report = cameraDiagnostics();
        try {
            meta.put("app", pixels != null ? "laf-camera-luma-experimental-v1" : "laf-hr-only-v4");
            meta.put("model", Build.MODEL);
            meta.put("sdk", Build.VERSION.SDK_INT);
            meta.put("buildId", Build.ID);
            meta.put("processing", pixels == null ? PROCESSING : "luma-periodicity-1");
            meta.put("runId", UUID.randomUUID().toString());
            meta.put("startEpochMs", epoch);
            meta.put("mode", mode);
            meta.put("scenario", mode);
            meta.put("afMode", diagnostic ? "PROBE" : AF_NAMES[afIdx]);
            meta.put("torchRequested", false);
            meta.put("torch", false);
            meta.put("lowPower", lowPower);
            if (!diagnostic) {
                long elapsed = SystemClock.elapsedRealtime() - startMonoMs;
                meta.put("durationMs", elapsed);
                meta.put("startMonoMs", startMonoMs);
                meta.put("clockDriftMs", System.currentTimeMillis() - epoch - elapsed);
                meta.put("cameraId", camIds.get(camIdx));
                meta.put("dummySize", dummySize != null ? dummySize.toString() : "");
                if (pixels == null) {
                    meta.put("busyTicks", liveController.busyTicks());
                    meta.put("expiryCount", liveController.expiryCount());
                    meta.put("dspErrors", dspErrors);
                    meta.put("columns", "stageIdx,trelMs,sensorTsMs,monoTsMs,hrmDup,h0,h1,h2,h3,h4,h5,h6,h7,h8,validZones,medDistMm,afState,expUs,iso");
                } else {
                    meta.put("columns", "sensorTsMs,monoTsMs,centerY,centerCr");
                }
                JSONArray stagesArr = new JSONArray();
                for (int i = 0; i < plan.size(); i++) {
                    StageSpec st = plan.get(i);
                    JSONObject o = new JSONObject();
                    o.put("idx", i);
                    o.put("label", st.label);
                    o.put("fpsMin", st.fps.getLower());
                    o.put("fpsMax", st.fps.getUpper());
                    o.put("afName", st.afName);
                    o.put("afCode", st.afCode);
                    o.put("durationSec", st.durationSec);
                    stagesArr.put(o);
                }
                meta.put("stages", stagesArr);
            }
        } catch (org.json.JSONException e) {
            log(getString(R.string.log_save_error, e.toString()));
            return;
        }
        storage.execute(() -> {
            byte[] body;
            try {
                body = Recording.encode(meta, report, live, rows, pixels);
            } catch (org.json.JSONException e) {
                logAsync(getString(R.string.log_save_error, e.toString()));
                if (!diagnostic) savedStatus(id, getString(R.string.save_failed));
                return;
            }
            String stem = (pixels == null ? "lafhr_v4_" : "lafhr_luma_") + stamp + "_" + mode;
            boolean saved = false;
            for (File dir : new File[]{getExternalFilesDir(null), getFilesDir()}) {
                if (dir == null) continue;
                try {
                    File f = CaptureTransfer.save(dir, stem, body);
                    saved = true;
                    logAsync(getString(R.string.log_saved, f.getName(), body.length / 1024));
                    break;
                } catch (IOException | SecurityException e) {
                    logAsync(getString(R.string.log_save_error, e.toString()));
                }
            }
            // Report the local copy first. A receiver that is unreachable can take several seconds to fail.
            if (!diagnostic || !saved) {
                savedStatus(id, getString(saved ? R.string.local_saved : R.string.save_failed));
            }
            if (send) upload(id, body, count, saved);
        });
    }

    private void upload(int id, byte[] body, int count, boolean saved) {
        uploads.execute(() -> {
            try {
                String name = CaptureTransfer.upload(UPLOAD_URL, body, count);
                logAsync(getString(R.string.log_upload, 200, body.length / 1024) + " · " + name);
                savedStatus(id, getString(saved ? R.string.uploaded : R.string.upload_only));
            } catch (IOException | SecurityException e) {
                logAsync(getString(R.string.log_save_error, e.toString()));
                savedStatus(id, getString(saved ? R.string.saved_upload_failed : R.string.save_upload_failed));
            }
        });
    }

    /** Send the exact bytes on disk again. The receiver recognizes a copy it already holds. */
    void retry(Recording entry) {
        if (running) return;
        int id = runId;
        failure = null;
        monitor.status(getString(R.string.retrying));
        storage.execute(() -> {
            try {
                upload(id, Files.readAllBytes(entry.file.toPath()), entry.rows, true);
            } catch (IOException | SecurityException e) {
                logAsync(getString(R.string.log_save_error, e.toString()));
                savedStatus(id, getString(R.string.skipped, 1));
            }
        });
    }

    void history() {
        if (loadingHistory) return;
        loadingHistory = true;
        storage.execute(() -> {
            Recording.History saved = Recording.recent(getExternalFilesDir(null), getFilesDir());
            ui.post(() -> {
                loadingHistory = false;
                if (!isFinishing() && !isDestroyed() && !running) monitor.showHistory(saved);
            });
        });
    }

    private void savedStatus(int id, String message) {
        ui.post(() -> {
            if (id != runId || running || isDestroyed()) return;
            monitor.status(failure == null ? message : failure + "\n" + message);
        });
    }

    float[] rawSignal() {
        synchronized (dataLock) {
            int first = recorded.size(), count = 0;
            while (first > 0 && count < 170) {
                SampleRow row = recorded.get(--first);
                if (row.stageIdx != currentStageIdx) { first++; break; }
                if (row.hrmDup == 0 && row.hrm.length > 0 && Float.isFinite(row.hrm[0])) count++;
            }
            float[] signal = new float[count];
            int i = 0;
            for (int j = first; j < recorded.size(); j++) {
                SampleRow row = recorded.get(j);
                if (row.hrmDup == 0 && row.hrm.length > 0 && Float.isFinite(row.hrm[0])) signal[i++] = row.hrm[0];
            }
            return signal;
        }
    }

    void log(String s) {
        Log.i(TAG, s);
        monitor.log(s);
    }

    void logAsync(String s) {
        Log.i(TAG, s);
        ui.post(() -> monitor.log(s));
    }
}
