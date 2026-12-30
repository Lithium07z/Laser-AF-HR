package kr.kjh.lafhr;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;

import java.util.function.IntConsumer;
import java.util.Map;

/** A bounded metadata-only check of a single configuration. All callbacks use the UI handler. */
final class CameraProbe extends CameraDevice.StateCallback {
    private static final int OPEN_MS = 5000, SAMPLE_MS = 2000;
    private final Handler handler;
    private final CameraProfile profile;
    private final Range<Integer> rate;
    private final int focus;
    private final IntConsumer complete;
    private final LafDecoder.Reader decoder = new LafDecoder.Reader();
    private final CameraPlan.Stats stats;
    private ImageReader reader;
    private CameraDevice device;
    private boolean closed;
    private final Runnable timeout = () -> finish("timeout");
    private final Runnable sampled = () -> finish(null);

    CameraProbe(Handler handler, CameraProfile profile, int requestedFps, int afIdx, boolean lowPower,
                IntConsumer complete) {
        this.handler = handler;
        this.profile = profile;
        this.rate = profile.rates.get(profile.rate(requestedFps, lowPower));
        this.focus = profile.focus.contains(afIdx) ? afIdx : profile.focus.get(0);
        this.complete = complete;
        stats = new CameraPlan.Stats(rate.getLower(), rate.getUpper(), MainActivity.AF_CODES[focus]);
    }

    void start(CameraManager manager) {
        Size size = profile.stream(rate.getUpper());
        try {
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(r -> {
                if (closed) return;
                Image image = r.acquireLatestImage();
                if (image != null) image.close();
            }, handler);
            handler.postDelayed(timeout, OPEN_MS);
            manager.openCamera(profile.id, this, handler);
        } catch (Exception e) {
            finish(e.getClass().getSimpleName());
        }
    }

    @Override
    public void onOpened(CameraDevice d) {
        if (closed) { d.close(); return; }
        device = d;
        try {
            profile.openSession(d, reader.getSurface(), rate, handler,
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    if (closed) { session.close(); return; }
                    try {
                        CaptureRequest request = profile.request(d, reader.getSurface(), rate,
                                MainActivity.AF_CODES[focus]).build();
                        session.setRepeatingRequest(request, capture, handler);
                        handler.removeCallbacks(timeout);
                        handler.postDelayed(sampled, SAMPLE_MS);
                    } catch (Exception e) {
                        finish(e.getClass().getSimpleName());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    finish("configuration");
                }
            });
        } catch (Exception e) {
            finish(e.getClass().getSimpleName());
        }
    }

    private final CameraCaptureSession.CaptureCallback capture = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                 TotalCaptureResult result) {
            if (closed) return;
            long now = SystemClock.elapsedRealtimeNanos();
            Long ts = result.get(CaptureResult.SENSOR_TIMESTAMP);
            LafDecoder.ExtractedFrame ex = decoder.read(result);
            stats.observe(ts == null ? now : ts, now / 1_000_000L, ex.hrmValues, ex.wrongHrmType,
                    ex.dofInfo, ex.dofData, ex.wrongDepthType, ex.validZones);
            CameraProfile.reported(stats, result);
        }

        @Override public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request,
                                              CaptureFailure failure) {
            if (!closed) stats.failed();
        }
    };

    @Override public void onDisconnected(CameraDevice d) {
        d.close();
        finish("disconnected");
    }

    @Override public void onError(CameraDevice d, int code) {
        d.close();
        finish("camera_error_" + code);
    }

    private void finish(String error) {
        if (closed) return;
        long now = SystemClock.elapsedRealtime();
        stats.end(now);
        Map<String, Object> summary = stats.summary(now);
        summary.put("size", profile.stream(rate.getUpper()).toString());
        if (error != null) summary.put("error", error);
        profile.attempts.add(summary);
        int rank = error == null ? stats.rank(now) : 0;
        if (rank > profile.probeRank) {
            profile.probeRank = rank;
            profile.probe = summary;
            profile.probeFps = rate.getUpper();
            profile.probeFocus = focus;
        }
        close();
        complete.accept(rank);
    }

    /** Idempotent. A callback that arrives later closes its own camera and reports nothing. */
    void close() {
        closed = true;
        handler.removeCallbacks(timeout);
        handler.removeCallbacks(sampled);
        if (device != null) device.close();
        if (reader != null) reader.close();
        device = null;
        reader = null;
    }
}
