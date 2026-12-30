package kr.kjh.lafwatch;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Foreground-only heart rate reference. One CSV row per event, never per poll. */
public final class WatchActivity extends Activity implements SensorEventListener {
    private SensorManager sensors;
    private TextView reading, status;
    private Button control;
    private FileOutputStream file;
    private long startedNs, startedMs, lastNs;
    private int accepted;
    private boolean pending;
    private final Runnable timeout = () -> finishRun(0);
    private final Runnable stale = () -> {
        reading.setText("—");
        status.setText(R.string.waiting);
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        sensors = getSystemService(SensorManager.class);
        LinearLayout panel = new LinearLayout(this);
        panel.setBackgroundColor(0xff061333);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        TextView title = label(panel, 12, 0xff54e3f1);
        title.setText("Laser AF-HR");
        reading = label(panel, 30, 0xffffffff);
        reading.setTypeface(Typeface.DEFAULT_BOLD);
        reading.setText("—");
        status = label(panel, 12, 0xffc0d4fa);
        status.setText(R.string.ready);
        control = new Button(this);
        control.setText(R.string.start);
        control.setOnClickListener(v -> {
            if (file != null) {
                finishRun(0);
            } else if (checkSelfPermission(Manifest.permission.BODY_SENSORS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.BODY_SENSORS}, 1);
            } else {
                begin();
            }
        });
        panel.addView(control);
        setContentView(panel);
    }

    private TextView label(LinearLayout parent, int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        parent.addView(t);
        return t;
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        pending = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (!pending) status.setText(R.string.permission);
        else if (hasWindowFocus()) begin();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && pending) begin();
    }

    private void begin() {
        pending = false;
        if (file != null) return;
        Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
        try {
            if (hr == null || !sensors.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL)) {
                status.setText(R.string.unavailable);
                return;
            }
            startedNs = SystemClock.elapsedRealtimeNanos();
            startedMs = System.currentTimeMillis();
            lastNs = startedNs;
            accepted = 0;
            File dir = getExternalFilesDir(null);
            if (dir == null) throw new IOException("Missing app directory");
            File out = new File(dir, "watch_" + startedMs + ".csv");
            if (!out.createNewFile()) throw new IOException("Name collision");
            file = new FileOutputStream(out);
            write("epoch_ms,bpm,accuracy\n");
            stale.run();
            control.setText(R.string.stop);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            control.postDelayed(timeout, 180_000);
        } catch (SecurityException e) {
            finishRun(R.string.permission);
        } catch (IOException e) {
            finishRun(R.string.failed);
        }
    }

    private void write(String line) throws IOException {
        file.write(line.getBytes(StandardCharsets.UTF_8));
    }

    @Override public void onSensorChanged(SensorEvent event) {
        if (file == null || event.timestamp <= lastNs || event.values.length == 0) return;
        lastNs = event.timestamp;
        long epoch = startedMs + (event.timestamp - startedNs) / 1_000_000;
        float bpm = event.values[0];
        if (!Float.isFinite(bpm)) return;
        try {
            write(epoch + "," + bpm + "," + event.accuracy + "\n");
        } catch (IOException e) {
            finishRun(R.string.failed);
            return;
        }
        control.removeCallbacks(stale);
        if (bpm > 0 && event.accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE) {
            accepted++;
            reading.setText(String.format(Locale.US, "%.0f", bpm));
            status.setText("bpm  ·  " + accepted);
            control.postDelayed(stale, 6000);
        } else {
            stale.run();
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void finishRun(int error) {
        sensors.unregisterListener(this);
        control.removeCallbacks(stale);
        control.removeCallbacks(timeout);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (file != null) {
            try { file.close(); } catch (IOException e) { error = R.string.failed; }
            file = null;
        }
        control.setText(R.string.start);
        reading.setText("—");
        status.setText(error == 0 ? getString(R.string.saved, accepted) : getString(error));
    }

    @Override protected void onPause() {
        if (file != null) finishRun(0);
        super.onPause();
    }
}
