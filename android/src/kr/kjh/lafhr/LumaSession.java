package kr.kjh.lafhr;

import android.media.Image;

import java.util.ArrayList;
import java.util.List;

/** Owns the short, bounded experimental recording. No Image or pixel buffer survives offer(). */
final class LumaSession {
    private final ArrayList<LumaEstimator.Sample> rows = new ArrayList<>();
    private int from, generation;
    private double lastEnd;
    boolean busy;

    synchronized void reset() {
        rows.clear();
        from = 0;
        generation++;
        busy = false;
        lastEnd = Double.NaN;
    }

    private static double mean(Image.Plane p, int width, int height) {
        return LumaEstimator.centerMean(p.getBuffer(), p.getRowStride(), p.getPixelStride(), width, height);
    }

    synchronized void offer(Image img, long arrivalNs) {
        Image.Plane[] planes = img.getPlanes();
        if (planes.length < 3) return;
        int w = img.getWidth(), h = img.getHeight();
        double y = mean(planes[0], w, h), cr = mean(planes[2], w / 2, h / 2);
        if (!Double.isFinite(y) || !Double.isFinite(cr)) return;
        LumaEstimator.Sample s = new LumaEstimator.Sample(img.getTimestamp() / 1e6, arrivalNs / 1e6, y, cr);
        int n = rows.size();
        if (!s.usable() || n > 0 && !s.follows(rows.get(n - 1))) {
            generation++;
            from = s.usable() ? n : n + 1;
        }
        rows.add(s);
        while (from < n && s.sensorMs - rows.get(from).sensorMs > LumaEstimator.HISTORY_MS) from++;
    }

    synchronized List<LumaEstimator.Sample> copy() {
        return new ArrayList<>(rows);
    }

    synchronized LumaEstimator.Sample latest() {
        return rows.isEmpty() ? null : rows.get(rows.size() - 1);
    }

    synchronized int generation() { return generation; }

    synchronized LumaEstimator.Sample[] window(double nowMs) {
        LumaEstimator.Sample last = latest();
        if (last == null || from == rows.size() || nowMs - last.arrivalMs >= LumaEstimator.MAX_GAP_MS) {
            return new LumaEstimator.Sample[0];
        }
        return rows.subList(from, rows.size()).toArray(new LumaEstimator.Sample[0]);
    }

    boolean begin(double end) {
        if (busy || lastEnd == end) return false;
        lastEnd = end;
        busy = true;
        return true;
    }
}
