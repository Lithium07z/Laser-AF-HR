package kr.kjh.lafhr;

import java.nio.ByteBuffer;

/** Opt-in ambient camera experiment. Never applies the Samsung metadata model to pixels. */
final class LumaEstimator {
    static final int HISTORY_MS = 12000;
    static final int MIN_MS = 10000;
    static final int MAX_GAP_MS = 200;
    static final int FRESH_MS = 550;
    private static final double GRID_HZ = 30;

    static final class Sample {
        final double sensorMs, arrivalMs, y, cr;

        Sample(double sensorMs, double arrivalMs, double y, double cr) {
            this.sensorMs = sensorMs;
            this.arrivalMs = arrivalMs;
            this.y = y;
            this.cr = cr;
        }

        // A provisional color and exposure check. A red object can also pass.
        boolean usable() {
            return y > 22 && y < 225 && cr > 140 && cr < 245;
        }

        boolean follows(Sample prev) {
            double dt = sensorMs - prev.sensorMs;
            return dt > 0 && dt <= MAX_GAP_MS && arrivalMs >= prev.arrivalMs
                    && arrivalMs - prev.arrivalMs <= MAX_GAP_MS;
        }
    }

    static final class Result {
        final float[] wave;
        final double bpm, score;
        Result(double[] x, double rate, double quality) {
            wave = new float[x.length];
            for (int i = 0; i < x.length; i++) wave[i] = (float) x[i];
            bpm = rate;
            score = quality;
        }
    }

    // Sparse center samples. Absolute indexing preserves the plane's position.
    static double centerMean(ByteBuffer pixels, int rowStride, int pixelStride, int width, int height) {
        int start = pixels.position(), count = 0;
        long sum = 0;
        for (int y = height * 3 / 8; y < height * 5 / 8; y += Math.max(1, height / 64)) {
            int row = start + y * rowStride;
            for (int x = width * 3 / 8; x < width * 5 / 8; x += Math.max(1, width / 64)) {
                int i = row + x * pixelStride;
                if (i < start || i >= pixels.limit()) return Double.NaN;
                sum += pixels.get(i) & 255;
                count++;
            }
        }
        return count == 0 ? Double.NaN : sum / (double) count;
    }

    static Result estimate(Sample[] samples) {
        int n = samples.length;
        if (n < 2) return null;
        double span = samples[n - 1].sensorMs - samples[0].sensorMs;
        if (!(span >= MIN_MS && span <= HISTORY_MS) || (n - 1) * 1000 < span * 12) return null;
        double[] t = new double[n], y = new double[n];
        for (int i = 0; i < n; i++) {
            if (!samples[i].usable() || (i > 0 && !samples[i].follows(samples[i - 1]))) return null;
            t[i] = samples[i].sensorMs;
            y[i] = samples[i].y;
        }
        double[] x = SignalProcessor.bandpass(SignalProcessor.resample(y, t, GRID_HZ), GRID_HZ, .7, 3.3);
        double amplitude = SignalProcessor.stddev(x) / SignalProcessor.mean(y);
        if (amplitude < .001 || amplitude > .10) return new Result(x, Double.NaN, 0);
        double[] ac = SignalProcessor.acfBpm(x, GRID_HZ);
        double[] full = peak(x, 0, x.length);
        int mid = x.length / 2;
        double[] a = peak(x, 0, mid), b = peak(x, mid, x.length);
        double score = Math.min(ac[1], full[1]);
        boolean agree = score >= .55 && Math.abs(full[0] - ac[0]) <= 4
                && Math.abs(a[0] - b[0]) <= 5 && Math.abs(a[0] - full[0]) <= 5
                && Math.abs(b[0] - full[0]) <= 5 && Math.min(a[1], b[1]) >= .45;
        return new Result(x, agree ? full[0] : Double.NaN, score);
    }

    private static double[] peak(double[] x, int from, int end) {
        double best = 0, energy = 0;
        int rate = 0;
        for (int i = from; i < end; i++) energy += x[i] * x[i];
        for (int bpm = 42; bpm <= 198; bpm++) {
            double step = 2 * Math.PI * bpm / (60 * GRID_HZ);
            double c = Math.cos(step), s = Math.sin(step), a = 1, b = 0, re = 0, im = 0;
            for (int i = from; i < end; i++) {
                re += a * x[i];
                im += b * x[i];
                double next = a * c - b * s;
                b = a * s + b * c;
                a = next;
            }
            double power = re * re + im * im;
            if (power > best) { best = power; rate = bpm; }
        }
        return new double[]{rate, Math.min(1, 2 * best / Math.max(1e-12, energy * (end - from)))};
    }
}
