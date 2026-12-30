package kr.kjh.lafhr;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/** Desktop tests of plane sampling and periodicity gates. Synthetic values carry no contact labels. */
public final class LumaTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void planes() {
        for (int stride : new int[]{1, 2}) {
            int start = 5, row = 8 * stride + 3;
            ByteBuffer pixels = ByteBuffer.allocateDirect(start + 8 * row);
            pixels.position(start);
            // Only the four center pixels of the padded 8 x 8 plane are nonzero.
            pixels.put(start + 3 * row + 3 * stride, (byte) 100);
            pixels.put(start + 3 * row + 4 * stride, (byte) 150);
            pixels.put(start + 4 * row + 3 * stride, (byte) 200);
            pixels.put(start + 4 * row + 4 * stride, (byte) 250);
            ByteBuffer view = pixels.asReadOnlyBuffer();
            check(LumaEstimator.centerMean(view, row, stride, 8, 8) == 175, "stride " + stride);
            check(view.position() == start, "changed plane position");
            view.limit(start + 4 * row + 4 * stride);
            check(Double.isNaN(LumaEstimator.centerMean(view, row, stride, 8, 8)), "short plane");
        }
    }

    private static LumaEstimator.Sample[] tone(int fps, int seconds, int first, int second,
                                                double amplitude, boolean jitter) {
        int n = fps * seconds;
        LumaEstimator.Sample[] rows = new LumaEstimator.Sample[n + 1];
        for (int i = 0; i <= n; i++) {
            double t = i * 1000.0 / fps;
            if (jitter && i > 0 && i < n) t += 4 * Math.sin(i * .75);
            double bpm = i < n / 2 ? first : second;
            double y = 120 + amplitude * Math.sin(2 * Math.PI * bpm * t / 60000);
            rows[i] = new LumaEstimator.Sample(500000 + t, 900000 + t, y, 170);
        }
        return rows;
    }

    private static void signals() {
        for (int bpm : new int[]{60, 72, 90, 120, 144}) {
            for (int fps : new int[]{15, 30, 60}) {
                LumaEstimator.Result r = LumaEstimator.estimate(tone(fps, 12, bpm, bpm, 3, true));
                check(r != null && Math.abs(r.bpm - bpm) <= 1 && r.score >= .55 && r.score <= 1,
                        "stable " + bpm + " at " + fps + " fps");
            }
        }
        LumaEstimator.Sample[] rows = tone(30, 10, 72, 72, 3, false);
        check(LumaEstimator.estimate(rows).wave.length == 301, "10 s resampling");
        check(LumaEstimator.estimate(Arrays.copyOf(rows, rows.length - 1)) == null, "short duration");
        check(LumaEstimator.estimate(tone(30, 13, 72, 72, 3, false)) == null, "long duration");
        check(LumaEstimator.estimate(tone(10, 12, 72, 72, 3, false)) == null, "slow updates");
        LumaEstimator.Sample s = rows[100];
        check(new LumaEstimator.Sample(s.sensorMs + 200, s.arrivalMs + 200, s.y, s.cr).follows(s),
                "gap at the accepted limit");
        check(!new LumaEstimator.Sample(s.sensorMs + 201, s.arrivalMs + 40, s.y, s.cr).follows(s),
                "camera gap above limit");
        check(!new LumaEstimator.Sample(s.sensorMs + 40, s.arrivalMs + 201, s.y, s.cr).follows(s),
                "arrival gap above limit");
        for (double[] bad : new double[][]{
                {22, 170}, {225, 170}, {120, 140}, {120, 245}, {Double.NaN, 170}, {120, Double.NaN}}) {
            rows[100] = new LumaEstimator.Sample(s.sensorMs, s.arrivalMs, bad[0], bad[1]);
            check(LumaEstimator.estimate(rows) == null, "invalid center values " + Arrays.toString(bad));
        }
        for (double offset : new double[]{-50, 250}) {
            rows[100] = new LumaEstimator.Sample(s.sensorMs + offset, s.arrivalMs, s.y, s.cr);
            check(LumaEstimator.estimate(rows) == null, "camera discontinuity");
            rows[100] = new LumaEstimator.Sample(s.sensorMs, s.arrivalMs + offset, s.y, s.cr);
            check(LumaEstimator.estimate(rows) == null, "arrival discontinuity");
        }
        for (double amplitude : new double[]{0, .01, 30}) {
            withheld(tone(30, 12, 72, 72, amplitude, false), "amplitude " + amplitude);
        }
        withheld(tone(30, 12, 60, 120, 3, false), "disagreeing halves");
        Random rng = new Random(73);
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new LumaEstimator.Sample(40 * i, 40 * i + 15, 120 + 3 * rng.nextGaussian(), 170);
        }
        withheld(rows, "noise");
    }

    private static void withheld(LumaEstimator.Sample[] rows, String name) {
        LumaEstimator.Result r = LumaEstimator.estimate(rows);
        check(r != null && Double.isNaN(r.bpm) && Double.isFinite(r.score), name);
    }

    public static void main(String[] args) {
        planes();
        signals();
        System.out.println("LumaTest passed");
    }
}
