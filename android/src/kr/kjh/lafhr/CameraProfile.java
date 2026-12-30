package kr.kjh.lafhr;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Advertised camera controls and YUV streams. HRM support is determined by capture results. */
final class CameraProfile {
    final String id;
    final List<Integer> focus;
    final List<Range<Integer>> rates = new ArrayList<>();
    private final List<CaptureRequest.Key<?>> keys;
    private final Size[] sizes;
    private final long[] durations;
    private final boolean stabilizationOff;
    private final boolean sessionFps;
    Map<String, Object> probe;
    final List<Map<String, Object>> attempts = new ArrayList<>();
    int probeRank = -1, probeFps, probeFocus;

    CameraProfile(String id, CameraCharacteristics c) {
        this.id = id;
        keys = c.getAvailableCaptureRequestKeys();
        List<CaptureRequest.Key<?>> sessionKeys = c.getAvailableSessionKeys();
        sessionFps = sessionKeys != null && sessionKeys.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE);
        if (!keys.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
                || !keys.contains(CaptureRequest.CONTROL_AE_MODE)
                || !CameraPlan.contains(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES),
                        CameraMetadata.CONTROL_AE_MODE_ON)) throw new IllegalArgumentException("AE");
        focus = CameraPlan.focusChoices(MainActivity.AF_CODES, c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
        if (!keys.contains(CaptureRequest.CONTROL_AF_MODE) || focus.isEmpty()) {
            throw new IllegalArgumentException("AF");
        }
        stabilizationOff = keys.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)
                && CameraPlan.contains(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) throw new IllegalArgumentException("YUV");
        Arrays.sort(sizes, Comparator.comparingLong(s -> (long) s.getWidth() * s.getHeight()));
        durations = new long[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            durations[i] = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, sizes[i]);
        }
        Range<Integer>[] advertised = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (advertised != null) {
            for (Range<Integer> range : advertised) {
                if (range.getLower() > 0 && stream(range.getUpper()) != null) rates.add(range);
            }
        }
        if (rates.isEmpty()) throw new IllegalArgumentException("FPS/YUV");
        if (rates.stream().anyMatch(r -> r.getLower().equals(r.getUpper()))) {
            rates.removeIf(r -> !r.getLower().equals(r.getUpper()));
        }
        rates.sort((a, b) -> {
            int byMax = Integer.compare(b.getUpper(), a.getUpper());
            return byMax != 0 ? byMax : Integer.compare(b.getLower(), a.getLower());
        });
    }

    Size stream(int fps) {
        int index = CameraPlan.stream(durations, fps);
        return index < 0 ? null : sizes[index];
    }

    int rate(int requested, boolean lowPower) {
        int[] maxima = new int[rates.size()];
        for (int i = 0; i < maxima.length; i++) maxima[i] = rates.get(i).getUpper();
        return CameraPlan.rateIndex(maxima, requested, lowPower);
    }

    void openSession(CameraDevice device, Surface target, Range<Integer> fps, Handler handler,
                     CameraCaptureSession.StateCallback callback) throws CameraAccessException {
        SessionConfiguration session = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                Collections.singletonList(new OutputConfiguration(target)), handler::post, callback);
        if (sessionFps) {
            CaptureRequest.Builder parameters = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            parameters.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            session.setSessionParameters(parameters.build());
        }
        device.createCaptureSession(session);
    }

    CaptureRequest.Builder request(CameraDevice device, Surface target, Range<Integer> fps, int afCode)
            throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(target);
        if (keys.contains(CaptureRequest.CONTROL_MODE)) {
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
        if (keys.contains(CaptureRequest.FLASH_MODE)) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, afCode);
        if (afCode == CameraMetadata.CONTROL_AF_MODE_OFF && keys.contains(CaptureRequest.LENS_FOCUS_DISTANCE)) {
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f);
        }
        if (stabilizationOff) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        return b;
    }

    /** Keep what the camera reports for a frame beside the request. Devices can omit any value. */
    static void reported(CameraPlan.Stats stats, CaptureResult result) {
        Range<Integer> fps = result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE);
        stats.settings(fps == null ? 0 : fps.getLower(), fps == null ? 0 : fps.getUpper(),
                code(result.get(CaptureResult.CONTROL_AF_MODE)), code(result.get(CaptureResult.FLASH_MODE)),
                code(result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)));
    }

    private static int code(Integer value) {
        return value == null ? -1 : value;
    }

    Map<String, Object> summary() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("cameraId", id);
        values.put("fpsSessionKey", sessionFps);
        List<String> modes = new ArrayList<>();
        for (int i : focus) modes.add(MainActivity.AF_NAMES[i]);
        values.put("af", modes);
        List<String> streams = new ArrayList<>();
        for (Range<Integer> rate : rates) {
            streams.add(MainActivity.fpsLabel(rate) + "@" + stream(rate.getUpper()));
        }
        values.put("fpsYuv", streams);
        if (probe != null) values.put("probe", probe);
        if (attempts.size() > 1) values.put("attempts", attempts);
        return values;
    }
}
