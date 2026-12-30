package kr.kjh.lafhr;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Phase-locked model of the periodic light interference and pulse evidence (v6).
 *
 * 100*ln(h0) = gain*template(phase) + slow drift + pulse + noise. The phase clock has one step per
 * 64 ms slot and one step per 8-slot sensor cycle. The template is a stored shape, a smooth free
 * curve if no stored shape fits, or absent. Every heart rate is scored by its Bayes factor with
 * template, clock and drift marginalized, so energy that the interference can explain is not
 * evidence. A line that remains above the pulse band marks the window as unresolved.
 *
 * Numerical counterpart: tools/phase_lock.py. It reads the stored templates below and can refit them.
 */
final class PhaseLock {
    static final int HISTORY_MS = 30000;
    static final double SHOW_CONFIDENCE = 0.80;

    private static final double WINDOW_S = 12.5;
    private static final double PIECE_S = 6.25;
    private static final int BPM_MIN = SignalProcessor.BPM_MIN;
    private static final int RATES = SignalProcessor.BPM_CLASSES;
    private static final double[] AMPLITUDES = {0.3, 0.6, 1.2, 2.4}; // prior sd of the pulse fundamental, percent
    private static final double GAIN_SD = 0.3;  // spread of the interference strength around the stored template
    private static final int FREE_BINS = 80;
    private static final double[] FREE_SMOOTHNESS = {0.01, 0.1, 0.7};
    private static final double STORED_MARGIN = 10; // nats by which a stored template must beat a free one
    static final double LOCK_S = 8;                 // shortest history on which a fitted template is trusted
    private static final double FREE_RIPPLE = 0.15; // largest share of sample-to-sample energy it may leave
    private static final double LEFTOVER = 6;       // log Bayes factor of an unexplained line that blocks the rate
    private static final int OUTSIDE_MIN = 216, OUTSIDE_STEP = 3, OUTSIDE_COUNT = 85; // 3.6 to 7.8 Hz, in bpm
    // Search range of the per-cycle phase. SM-S928N recordings span 0.803 to 0.835.
    private static final double CYCLE_MIN = 0.78, CYCLE_MAX = 0.86;
    // 8*slot phase - cycle phase, set by the stretched eighth slot.
    private static final double SLOT_LAG = 2.9115;
    private static final int HARMONICS = 24;
    private static final double[] LOG_PRIOR = new double[RATES];

    static {
        for (int i = 0; i < RATES; i++) {
            double d = Math.log((BPM_MIN + i) / 80.0) / 0.35;
            LOG_PRIOR[i] = -0.5 * d * d;
        }
        double norm = logSum(LOG_PRIOR);
        for (int i = 0; i < RATES; i++) LOG_PRIOR[i] -= norm;
    }

    /** Stored template letter, "free", or "none" when no periodic interference is supported. */
    final String name;
    final double[] evidence;    // log Bayes factor of each rate against "no pulse"
    final double[] removed;     // periodic part in percent, null for "none"
    final double rateHz;        // repetition rate seen in the samples, zero for "none"
    final double unresolvedHz;  // frequency of a line that no model explains, or zero
    final boolean warmingUp;    // the short-history guard is the only reason for withholding a locked fit
    final double gridRmsMs;     // timestamp residual of the best lattice candidate over the fitted history
    final int[] kept;           // input index of each sample used
    final double evidenceStartS; // camera timestamp (s) of first retained evidence sample
    final double evidenceEndS;   // camera timestamp (s) of last retained evidence sample

    private PhaseLock(Model model, double rateHz, double unresolvedHz, boolean warmingUp, double gridRmsMs, int[] kept,
                      double evidenceStartS, double evidenceEndS) {
        name = model.name;
        evidence = model.lb();
        removed = model.removed;
        this.rateHz = rateHz;
        this.unresolvedHz = unresolvedHz;
        this.warmingUp = warmingUp;
        this.gridRmsMs = gridRmsMs;
        this.kept = kept;
        this.evidenceStartS = evidenceStartS;
        this.evidenceEndS = evidenceEndS;
    }

    boolean locked() {
        return removed != null;
    }

    /** Best rate of this window alone. The tracker decides what is displayed. */
    double likeliestBpm() {
        return likeliest(evidence);
    }

    /** Fit one trailing history. Times in seconds, h0 in counts. */
    static PhaseLock fit(double[] tSec, double[] h0) {
        int m = tSec.length;
        double[] tRel = new double[m];
        for (int i = 0; i < m; i++) tRel[i] = tSec[i] - tSec[0];
        int[] slots = new int[m];
        SignalProcessor.Lattice lattice = SignalProcessor.fitLattice(tRel, slots);
        double slotS = lattice.spacingS;
        int n = 0;
        int[] kept = new int[m];
        for (int i = 0, last = -1; i < m; i++) {
            if (slots[i] <= last) continue;
            last = slots[i];
            kept[n++] = i;
        }
        kept = Arrays.copyOf(kept, n);
        double[] y = new double[n];
        for (int i = 0; i < n; i++) y[i] = 100 * Math.log(Math.max(1e-6, h0[kept[i]]));
        double med = SignalProcessor.medianDouble(y);
        int[] k = new int[n], missing = new int[8];
        for (int i = 0, slot = 0; i < n; i++, slot++) {
            y[i] -= med;
            k[i] = slots[kept[i]];
            for (; slot < k[i]; slot++) missing[slot % 8]++;
        }
        int gap = 0;
        for (int i = 1; i < 8; i++) if (missing[i] > missing[gap]) gap = i;

        History data = new History(k, slotS, gap);
        Clocks clocks = new Clocks(data, y);
        Model unfiltered = none(data, y), best = unfiltered;
        double[][] starts = new double[TEMPLATES.length][];
        int stored = -1;
        for (int i = 0; i < TEMPLATES.length; i++) {
            starts[i] = clocks.match(ROTATIONS[i]);
            Model model = periodic(NAMES[i], data, y, starts[i], TEMPLATES[i], 0);
            if (model.total() <= best.total()) continue;
            best = model;
            stored = i;
        }

        // A free template can also imitate a pulse. Choose on a copy without the detectable pulse.
        double[] rest = best.pulse(), freeStart = {0, clocks.strongest()};
        for (int i = 0; i < n; i++) rest[i] = y[i] - rest[i];
        double top = none(data, rest).ml, ripple = ripple(rest, null, k), share = 0;
        int free = FREE_SMOOTHNESS.length, choice = -1;
        for (int i = 0; i < (stored < 0 ? free : free + 1); i++) {
            Model model = i < free
                    ? periodic("free", data, rest, freeStart, null, FREE_SMOOTHNESS[i])
                    : periodic(NAMES[stored], data, rest, starts[stored], TEMPLATES[stored], 0);
            double score = model.ml - (i < free ? 0 : STORED_MARGIN);
            double left = ripple <= 1e-12 ? 1.0 : ripple(rest, model.removed, k) / ripple;
            if (score > top && left < 0.5) {
                top = score;
                choice = i;
                share = left;
            }
        }
        if (choice < 0 && stored >= 0) best = unfiltered;
        if (choice >= 0 && choice < free) best = periodic("free", data, y, freeStart, null, FREE_SMOOTHNESS[choice]);

        double rateHz = best.slotPhase / slotS, unresolvedHz = best.leftoverHz();
        // On a short history a slightly wrong template or clock leaves a periodic residual that aliases into
        // the pulse band. Lock only on LOCK_S or more.
        boolean warmingUp = false;
        boolean excessRipple = best.name.equals("free") && share > FREE_RIPPLE;
        if (unresolvedHz == 0 && best.removed != null && (data.t[n - 1] < LOCK_S || excessRipple)) {
            warmingUp = !excessRipple;
            unresolvedHz = rateHz;
        }
        if (unresolvedHz == 0 && best.name.equals("none")) unresolvedHz = clocks.doubleHz(slotS);
        double evidenceStartS = tSec[kept[data.from]];
        double evidenceEndS = tSec[kept[n - 1]];
        return new PhaseLock(best, rateHz, unresolvedHz, warmingUp, lattice.rmsMs, kept, evidenceStartS, evidenceEndS);
    }

    /** Sample times on the sensor lattice and everything that depends on them alone. */
    private static final class History {
        final double[] t, cycle, pos;
        final double[] precision;       // prior precision of the drift basis
        final double[][] drift;         // cosines below 0.45 Hz
        final double[][][] waves;       // [rate][cos, sin][sample]
        final int from;                 // first sample of the evidence window

        History(int[] k, double slotS, int gap) {
            int n = k.length, first = 0;
            t = new double[n];
            cycle = new double[n];
            pos = new double[n];
            for (int i = 0; i < n; i++) {
                t[i] = k[i] * slotS;
                cycle[i] = Math.floorDiv(k[i] - gap - 1, 8);
                pos[i] = Math.floorMod(k[i] - gap - 1, 8);
            }
            double length = Math.max(1.0, 1.3 * t[n - 1]);
            precision = new double[(int) (0.9 * length) + 1];
            for (int j = 0; j < precision.length; j++) {
                double f = j / (0.24 * length);
                precision[j] = (1 + f * f) * Math.max(1, 0.24 * length) / 9;
            }
            precision[0] = 1 / 900.0;
            drift = new double[n][precision.length];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < precision.length; j++) drift[i][j] = Math.cos(Math.PI / length * j * t[i]);
            }
            waves = waves(BPM_MIN, 1, RATES);
            while (t[first] <= t[n - 1] - WINDOW_S) first++;
            from = first;
        }

        /** Cosine and sine of equally spaced rates, by rotation. */
        double[][][] waves(int bpm, int step, int count) {
            double[][][] w = new double[count][2][t.length];
            for (int i = 0; i < t.length; i++) {
                double unit = 2 * Math.PI / 60 * t[i];
                double c = Math.cos(unit * bpm), s = Math.sin(unit * bpm);
                double dc = Math.cos(unit * step), ds = Math.sin(unit * step);
                for (int r = 0; r < count; r++) {
                    w[r][0][i] = c;
                    w[r][1][i] = s;
                    double next = c * dc - s * ds;
                    s = s * dc + c * ds;
                    c = next;
                }
            }
            return w;
        }
    }

    // ---- model parts

    /** Energy of the second difference of neighboring slots. A pulse has little, the interference most. */
    private static double ripple(double[] y, double[] removed, int[] k) {
        double sum = 0;
        for (int i = 2; i < y.length; i++) {
            if (k[i] - k[i - 2] != 2) continue;
            double d = y[i] - 2 * y[i - 1] + y[i - 2];
            if (removed != null) d -= removed[i] - 2 * removed[i - 1] + removed[i - 2];
            sum += d * d;
        }
        return sum;
    }

    private static double curve(double[] values, double phase) {
        double p = (phase - Math.floor(phase)) * values.length;
        int a = (int) p % values.length;
        double f = p - Math.floor(p);
        return values[a] * (1 - f) + values[(a + 1) % values.length] * f;
    }

    private static double[] slopeOf(double[] values) {
        int n = values.length;
        double[] s = new double[n];
        for (int i = 0; i < n; i++) s[i] = (values[(i + 1) % n] - values[(i + n - 1) % n]) * n / 2;
        return s;
    }

    /** Exact median in reusable scratch space. Preserve q's sample order for the subsequent scale fit. */
    static double selectMedian(double[] q, double[] scratch) {
        int n = q.length;
        if (n == 0) return 0;
        System.arraycopy(q, 0, scratch, 0, n);
        int target = n / 2, lo = 0, hi = n - 1;
        while (lo < hi) {
            double pivot = scratch[(lo + hi) >>> 1];
            int i = lo, j = hi;
            do {
                while (Double.compare(scratch[i], pivot) < 0) i++;
                while (Double.compare(scratch[j], pivot) > 0) j--;
                if (i <= j) {
                    double x = scratch[i];
                    scratch[i++] = scratch[j];
                    scratch[j--] = x;
                }
            } while (i <= j);
            if (target <= j) hi = j;
            else if (target >= i) lo = i;
            else break;
        }
        if ((n & 1) != 0) return scratch[target];
        // The lower partition is unsorted. Its largest member is the other middle value.
        double prev = scratch[0];
        for (int i = 1; i < target; i++) if (Double.compare(scratch[i], prev) > 0) prev = scratch[i];
        return (scratch[target] + prev) * 0.5;
    }

    /** Variance per sample: white part, clock jitter on steep edges, extra scatter in dips. */
    private static double[] noise(double[] r2, double[] slope, double[] depth, double[] scratch) {
        int n = r2.length;
        double[] best = null, w = new double[n], q = new double[n];
        double bestCost = 0;
        for (double a : new double[]{0, 0.0015, 0.003, 0.006, 0.012}) {
            for (double b : new double[]{0, 0.04, 0.08, 0.16}) {
                for (int i = 0; i < n; i++) {
                    double e = a * slope[i], d = b * depth[i];
                    w[i] = 1 + e * e + d * d;
                    q[i] = r2[i] / w[i];
                }
                // Robust Huber-capped scale before scoring so isolated outliers cannot inflate flat samples.
                double s0 = Math.max(0.04, selectMedian(q, scratch) / 0.4549364);
                for (int it = 0; it < 3; it++) {
                    double sum = 0, limit = 12.25 * s0;
                    for (int i = 0; i < n; i++) sum += Math.min(q[i], limit);
                    s0 = Math.max(0.04, sum / n);
                }
                double cost = 0;
                for (int i = 0; i < n; i++) {
                    double vEff = Math.max(s0 * w[i], r2[i] / 12.25);
                    cost += Math.log(vEff) + r2[i] / vEff;
                }
                if (best == null || cost < bestCost) {
                    bestCost = cost;
                    best = best == null ? new double[n] : best;
                    for (int i = 0; i < n; i++) best[i] = Math.max(s0 * w[i], r2[i] / 12.25);
                }
            }
        }
        return best;
    }

    /** Gaussian linear model y = A*c + noise with prior precision P. */
    private static final class Fit {
        final double[][] a, g;
        final int[][] used;     // nonzero columns of each row, a free template has few
        final double[] v, c, r;
        final double logDet;

        Fit(double[] y, double[][] a, double[][] prior, double[] v, double[] mean) {
            int n = y.length, m = prior.length;
            this.a = a;
            this.v = v;
            used = new int[n][];
            double[][] normal = new double[m][m];
            double[] rhs = new double[m];
            int[] columns = new int[m];
            for (int i = 0; i < n; i++) {
                int count = 0;
                for (int j = 0; j < m; j++) {
                    if (a[i][j] == 0) continue;
                    columns[count++] = j;
                    double x = a[i][j] / v[i];
                    rhs[j] += x * y[i];
                    double[] row = normal[j];
                    for (int l = 0; l < count; l++) row[columns[l]] += x * a[i][columns[l]];
                }
                used[i] = Arrays.copyOf(columns, count);
            }
            for (int j = 0; j < m; j++) {
                for (int l = 0; l < m; l++) {
                    if (l <= j) normal[j][l] += prior[j][l];
                    rhs[j] += prior[j][l] * mean[l];
                }
            }
            logDet = cholesky(normal);
            g = invert(normal);
            c = multiply(g, rhs);
            r = new double[n];
            for (int i = 0; i < n; i++) r[i] = y[i] - rowDot(i, c);
        }

        double rowDot(int i, double[] x) {
            double s = 0;
            for (int j : used[i]) s += a[i][j] * x[j];
            return s;
        }

        /** Squared residuals corrected for leverage. */
        double[] r2() {
            double[] out = new double[r.length];
            for (int i = 0; i < r.length; i++) {
                double lev = 0;
                for (int j : used[i]) lev += a[i][j] * rowDot(i, g[j]);
                out[i] = r[i] * r[i] / (1 - Math.min(0.8, Math.max(0, lev / v[i])));
            }
            return out;
        }
    }

    /** One fitted interference model. Pulse terms are scored on what it leaves unexplained. */
    private static final class Model {
        final String name;
        final History data;
        final Fit fit;
        final double[] ry, removed;     // weighted residual, periodic part in percent
        final double s0, ml, slotPhase; // ml is the log marginal likelihood without a pulse
        private double[] lb;

        Model(String name, History data, Fit fit, double[] y, double logPrior, double[] removed, double slotPhase) {
            this.name = name;
            this.data = data;
            this.fit = fit;
            this.removed = removed;
            this.slotPhase = slotPhase;
            int n = y.length;
            double[] wy = new double[fit.c.length];
            for (int i = 0; i < n; i++) for (int j : fit.used[i]) wy[j] += fit.a[i][j] * y[i] / fit.v[i];
            double[] c = multiply(fit.g, wy);
            ry = new double[n];
            double sum = 0, logV = 0;
            for (int i = 0; i < n; i++) {
                ry[i] = (y[i] - fit.rowDot(i, c)) / fit.v[i];
                sum += y[i] * ry[i];
                logV += Math.log(fit.v[i]);
            }
            s0 = Math.max(1e-12, sum);
            ml = logPrior - 0.5 * (n * Math.log(s0 / n) + n + logV + fit.logDet);     // at the best noise scale
        }

        /** Log Bayes factor of each rate inside the last WINDOW_S. */
        double[] lb() {
            if (lb == null) lb = evidence(data.waves, BPM_MIN, 1, data.from, ry.length, true);
            return lb;
        }

        double total() {
            return ml + logSum(joint(lb()));
        }

        /** Log Bayes factor of one or two pulse harmonics at each rate inside samples [from, to). */
        double[] evidence(double[][][] waves, int firstBpm, int stepBpm, int from, int to, boolean floorScale) {
            int n = ry.length, m = fit.c.length;
            double[] out = new double[waves.length], h = new double[4], lb = new double[AMPLITUDES.length];
            for (int rate = 0; rate < out.length; rate++) {
                int cols = firstBpm + rate * stepBpm <= 101 ? 4 : 2;    // second harmonic only inside the pulse band
                double[][] wh = new double[cols][m], q = new double[cols][cols];
                double[] u = new double[cols];
                for (int i = from; i < to; i++) {
                    h[0] = waves[rate][0][i];
                    h[1] = waves[rate][1][i];
                    h[2] = 2 * h[0] * h[0] - 1;
                    h[3] = 2 * h[0] * h[1];
                    addTerms(h, cols, i, wh, q, u);
                }
                marginalize(wh, q);
                // Do not let a weakly penalized free template scale pulse noise below the calibrated fit.v.
                double scale = floorScale ? Math.max(s0, n) : s0;
                for (int k = 0; k < lb.length; k++) {
                    double[][] mat = new double[cols][];
                    double logP = 0;
                    for (int a = 0; a < cols; a++) {
                        double p = Math.pow(a < 2 ? AMPLITUDES[k] : AMPLITUDES[k] / 2, -2);
                        logP += Math.log(p);
                        mat[a] = q[a].clone();
                        mat[a][a] += p;
                    }
                    double logDet = cholesky(mat), gain = 0;
                    for (double z : forward(mat, u)) gain += z * z;
                    lb[k] = -0.5 * n * Math.log(Math.max(1e-6, 1 - gain / scale)) + 0.5 * logP - 0.5 * logDet;
                }
                out[rate] = logSum(lb) - Math.log(lb.length);
            }
            return out;
        }

        private void addTerms(double[] h, int cols, int i, double[][] wh, double[][] q, double[] u) {
            double[] row = fit.a[i];
            for (int a = 0; a < cols; a++) {
                u[a] += h[a] * ry[i];
                double w = h[a] / fit.v[i];
                for (int b = 0; b <= a; b++) q[a][b] += w * h[b];
                for (int j : fit.used[i]) wh[a][j] += w * row[j];
            }
        }

        /** Take out what template, clock and drift could explain. */
        private void marginalize(double[][] wh, double[][] q) {
            for (int a = 0; a < q.length; a++) {
                double[] gw = multiply(fit.g, wh[a]);
                for (int b = 0; b <= a; b++) q[a][b] -= dot(gw, wh[b]);
            }
        }

        /** Pulse waveform where it is detectable, fitted in short pieces to follow the rate. */
        double[] pulse() {
            double[] t = data.t, out = new double[t.length];
            for (int to = t.length, piece = 1; to > 0; piece++) {
                int from = to;
                while (from > 0 && t[from - 1] > t[t.length - 1] - piece * PIECE_S) from--;
                if (from == to) continue;
                double[] found = evidence(data.waves, BPM_MIN, 1, from, to, true);
                double bpm = likeliest(found);
                if (found[(int) bpm - BPM_MIN] > 3) {
                    int cols = 12;
                    double[][] h = new double[to - from][cols], wh = new double[cols][fit.c.length], q = new double[cols][cols];
                    double[] u = new double[cols];
                    for (int i = from; i < to; i++) {
                        for (int j = 0; j < 6; j++) {
                            double ph = 2 * Math.PI / 60 * bpm * (j + 1) * t[i];
                            h[i - from][j] = Math.cos(ph);
                            h[i - from][j + 6] = Math.sin(ph);
                        }
                        addTerms(h[i - from], cols, i, wh, q, u);
                    }
                    marginalize(wh, q);
                    // Harmonic j has prior sd 2.4/j.
                    for (int a = 0; a < cols; a++) q[a][a] += Math.pow((a % 6 + 1) / AMPLITUDES[AMPLITUDES.length - 1], 2);
                    cholesky(q);
                    double[] c = backward(q, forward(q, u));
                    for (int i = from; i < to; i++) out[i] = dot(h[i - from], c);
                }
                to = from;
            }
            return out;
        }

        /** Strongest significant line above the pulse band that is no harmonic of the best rate, or zero. */
        double leftoverHz() {
            double[] line = evidence(data.waves(OUTSIDE_MIN, OUTSIDE_STEP, OUTSIDE_COUNT),
                    OUTSIDE_MIN, OUTSIDE_STEP, data.from, ry.length, false);
            double rate = likeliest(lb()), top = LEFTOVER, hz = 0;
            for (int i = 0; i < line.length; i++) {
                double bpm = OUTSIDE_MIN + i * OUTSIDE_STEP;
                // A line more than one frequency bin of the window from every harmonic is separable from them.
                if (line[i] <= top || Math.abs(bpm - rate * Math.rint(bpm / rate)) < 60 / WINDOW_S) continue;
                top = line[i];
                hz = bpm / 60;
            }
            return hz;
        }
    }

    private static double[] joint(double[] evidence) {
        double[] out = new double[RATES];
        for (int i = 0; i < RATES; i++) out[i] = LOG_PRIOR[i] + evidence[i];
        return out;
    }

    private static double likeliest(double[] evidence) {
        double[] p = joint(evidence);
        int top = 0;
        for (int i = 1; i < RATES; i++) if (p[i] > p[top]) top = i;
        return BPM_MIN + top;
    }

    private static Model none(History data, double[] y) {
        int n = y.length;
        double[] v = new double[n], mean = new double[data.precision.length];
        double[][] prior = diagonal(data.precision);
        Arrays.fill(v, 4);
        double logPrior = 0;
        for (double p : data.precision) logPrior += 0.5 * Math.log(p);
        for (int pass = 0; pass < 4; pass++) {
            double s = 0;
            for (double x : new Fit(y, data.drift, prior, v, mean).r2()) s += x;
            v = new double[n];
            Arrays.fill(v, Math.max(0.04, s / n));
        }
        Model first = new Model("none", data, new Fit(y, data.drift, prior, v, mean), y, logPrior, null, 0);
        // The drift fit counts a strong pulse as noise. Repeat with the noise left beside the best rate.
        double top = 0;
        for (double x : first.lb()) top = Math.max(top, x);
        Arrays.fill(v, Math.max(0.04, v[0] * Math.exp(-2 * top / n)));
        return new Model("none", data, new Fit(y, data.drift, prior, v, mean), y, logPrior, null, 0);
    }

    /** Fourier sums and phase-folded energy of the detrended signal for every candidate clock. */
    private static final class Clocks {
        private static final int FOLDS = 40;
        final History data;
        final double[] r, cyclePhase, energy;
        final double[][] re, im;    // [candidate][harmonic - 1]

        Clocks(History data, double[] y) {
            int n = y.length;
            double[] ones = new double[n], cycle = data.cycle, pos = data.pos;
            Arrays.fill(ones, 1);
            this.data = data;
            r = new Fit(y, data.drift, diagonal(data.precision), ones, new double[data.precision.length]).r;
            double step = 0.04 / Math.max(4, cycle[n - 1] - cycle[0]);
            int size = (int) Math.ceil((CYCLE_MAX - CYCLE_MIN) / step);
            cyclePhase = new double[size];
            energy = new double[size];
            re = new double[size][HARMONICS];
            im = new double[size][HARMONICS];
            for (int q = 0; q < size; q++) {
                cyclePhase[q] = CYCLE_MIN + q * step;
                double[] sum = new double[FOLDS];
                int[] count = new int[FOLDS];
                for (int i = 0; i < n; i++) {
                    double p = cyclePhase[q] * cycle[i] + (cyclePhase[q] + SLOT_LAG) / 8 * pos[i], ph = 2 * Math.PI * p;
                    int fold = (int) ((p - Math.floor(p)) * FOLDS);
                    sum[fold] += r[i];
                    count[fold]++;
                    double c = Math.cos(ph), s = Math.sin(ph), a = c, b = s;
                    for (int h = 0; h < HARMONICS; h++) {
                        re[q][h] += a * r[i];
                        im[q][h] += b * r[i];
                        double next = a * c - b * s;
                        b = a * s + b * c;
                        a = next;
                    }
                }
                for (int j = 0; j < FOLDS; j++) energy[q] += sum[j] * sum[j] / Math.max(1, count[j]);
            }
        }

        /** Fixed Fourier coefficients for every offset of a stored template, shared across windows. */
        static double[][][] rotations(double[] template) {
            int size = template.length;
            double[][][] table = new double[128][2][HARMONICS];
            double[] kr = new double[HARMONICS], ki = new double[HARMONICS];
            for (int h = 0; h < HARMONICS; h++) {
                for (int j = 0; j < size; j++) {
                    double ph = -2 * Math.PI * (h + 1) * j / size;
                    kr[h] += template[j] * Math.cos(ph) / size;
                    ki[h] += template[j] * Math.sin(ph) / size;
                }
            }
            for (int o = 0; o < table.length; o++) {
                double[] cr = table[o][0], ci = table[o][1];
                for (int h = 0; h < HARMONICS; h++) {
                    double c = Math.cos(2 * Math.PI * o * (h + 1) / 128), s = Math.sin(2 * Math.PI * o * (h + 1) / 128);
                    cr[h] = kr[h] * c - ki[h] * s;
                    ci[h] = kr[h] * s + ki[h] * c;
                }
            }
            return table;
        }

        /** Offset and cycle phase with the best correlation to a stored template. */
        double[] match(double[][][] table) {
            double[] best = null;
            double top = 0;
            for (int o = 0; o < table.length; o++) {
                double[] cr = table[o][0], ci = table[o][1];
                for (int q = 0; q < cyclePhase.length; q++) {
                    double sum = dot(cr, re[q]) - dot(ci, im[q]);
                    if (best == null || sum > top) {
                        top = sum;
                        best = new double[]{o / 128.0, cyclePhase[q]};
                    }
                }
            }
            return best;
        }

        /** Cycle phase that explains the most energy with a waveform of any shape. */
        double strongest() {
            int best = 0;
            for (int q = 1; q < energy.length; q++) if (energy[q] > energy[best]) best = q;
            return cyclePhase[best];
        }

        /**
         * The second harmonic of the clock aliases to 39 to 46 bpm. Only its phase jump per cycle tells it from
         * a pulse. Return its frequency if it explains more than every pulse rate, or zero.
         */
        double doubleHz(double slotS) {
            double top = 0, hz = 0;
            for (int q = 0; q < re.length; q++) {
                double size = Math.hypot(re[q][1], im[q][1]);
                if (size <= top) continue;
                top = size;
                hz = 2 * (cyclePhase[q] + SLOT_LAG) / 8 / slotS;
            }
            for (double[][] wave : data.waves) if (Math.hypot(dot(wave[0], r), dot(wave[1], r)) >= top) return 0;
            return hz;
        }
    }

    /** Gauss-Newton fit of clock, gain or free template, and drift. start = offset, cycle phase. */
    private static Model periodic(String name, History data, double[] y, double[] start, double[] template, double smooth) {
        double[] cycle = data.cycle, pos = data.pos, precision = data.precision;
        int n = y.length;
        boolean known = template != null;
        double half = Math.max(1, (cycle[n - 1] - cycle[0]) / 2), mid = SignalProcessor.mean(cycle);
        double slotPhase = (start[1] + SLOT_LAG) / 8;
        double[] sd = known ? new double[]{0.3, 0.004, 0.0012 * half, 0.05} : new double[]{0.004, 0.0012 * half, 0.05};
        int terms = sd.length, head = known ? 1 : FREE_BINS, m = head + terms + precision.length;
        double[][] clock = new double[n][terms];
        double[] phase0 = new double[n];
        for (int i = 0; i < n; i++) {
            double z = (cycle[i] - mid) / half;
            clock[i][0] = 1;
            clock[i][terms - 3] = pos[i] - 3;
            clock[i][terms - 2] = z;
            clock[i][terms - 1] = z * z - 1 / 3.0;
            phase0[i] = start[0] + start[1] * cycle[i] + slotPhase * pos[i];
        }

        double[][] prior = new double[m][m];
        double[] shape = known ? template : new double[FREE_BINS], mean = new double[m];
        for (int j = head; j < m; j++) {
            prior[j][j] = j < head + terms ? Math.pow(sd[j - head], -2) : precision[j - head - terms];
        }
        if (known) {
            prior[0][0] = 1 / (GAIN_SD * GAIN_SD);
            mean[0] = 1;
        } else {
            double[] bend = {6, -4, 1};         // rows of the squared circular second difference
            for (int i = 0; i < head; i++) {
                for (int d = -2; d <= 2; d++) prior[i][(i + d + head) % head] = smooth * bend[Math.abs(d)];
                prior[i][i] += 1e-3;
            }
        }
        double[][] factor = new double[m][];
        for (int j = 0; j < m; j++) factor[j] = prior[j].clone();
        double logPrior = 0.5 * cholesky(factor);

        double[] u = new double[terms], v = new double[n], phase = new double[n];
        Arrays.fill(v, 2.25);
        double gain = 1;
        // Each intermediate Fit is consumed before the next iteration. Only the final one
        // escapes, so the design matrix and median scratch can stay local to this model.
        double[][] a = new double[n][m];
        double[] scratch = new double[n];
        for (int i = 0; i < n; i++) System.arraycopy(data.drift[i], 0, a[i], head + terms, precision.length);
        double[] edge = slopeOf(shape);
        for (int step = 0; ; step++) {
            for (int i = 0; i < n; i++) {
                phase[i] = phase0[i] + dot(clock[i], u);
                if (known) {
                    a[i][0] = curve(shape, phase[i]);
                } else {
                    if (step > 0) Arrays.fill(a[i], 0, head, 0.0);
                    double p = (phase[i] - Math.floor(phase[i])) * head, f = p - Math.floor(p);
                    a[i][(int) p % head] = 1 - f;
                    a[i][((int) p + 1) % head] += f;
                }
                double slope = gain * curve(edge, phase[i]);
                for (int j = 0; j < terms; j++) a[i][head + j] = slope * clock[i][j];
            }
            for (int j = 0; j < terms; j++) mean[head + j] = -u[j];
            Fit fit = new Fit(y, a, prior, v, mean);
            if (step == 8) {
                // A known template enters the evidence through its prior mean, a free one through its covariance.
                double[] removed = new double[n], rest = y.clone();
                for (int i = 0; i < n; i++) {
                    for (int j = 0; j < head; j++) removed[i] += a[i][j] * fit.c[j];
                    if (known) rest[i] -= a[i][0];
                }
                double level = SignalProcessor.mean(removed);
                for (int i = 0; i < n; i++) removed[i] -= level;
                for (int j = 0; j < terms; j++) logPrior -= 0.5 * u[j] * u[j] / (sd[j] * sd[j]);
                double perSlot = slotPhase + u[terms - 3];
                return new Model(name, data, fit, rest, logPrior, removed, perSlot - Math.floor(perSlot));
            }
            if (known) gain = fit.c[0];
            else shape = Arrays.copyOf(fit.c, head);
            if (known || step > 0) {
                for (int j = 0; j < terms; j++) u[j] += Math.max(-0.02, Math.min(0.02, fit.c[head + j]));
            }
            if (!known) edge = slopeOf(shape);
            double top = Double.NEGATIVE_INFINITY;
            for (double x : shape) top = Math.max(top, x);
            double[] slope = new double[n], depth = new double[n];
            for (int i = 0; i < n; i++) {
                slope[i] = curve(edge, phase[i]);
                depth[i] = top - curve(shape, phase[i]);
            }
            v = noise(fit.r2(), slope, depth, scratch);
        }
    }

    // ---- small linear algebra

    /** Replace the lower triangle of a symmetric matrix by its Cholesky factor. Return the log determinant. */
    private static double cholesky(double[][] a) {
        double logDet = 0;
        for (int i = 0; i < a.length; i++) {
            for (int j = 0; j <= i; j++) {
                double s = a[i][j];
                for (int k = 0; k < j; k++) s -= a[i][k] * a[j][k];
                a[i][j] = i == j ? Math.sqrt(Math.max(1e-18, s)) : s / a[j][j];
            }
            logDet += 2 * Math.log(a[i][i]);
        }
        return logDet;
    }

    /** Inverse from a Cholesky factor. */
    private static double[][] invert(double[][] l) {
        int m = l.length;
        double[][] low = new double[m][m], out = new double[m][m];
        for (int j = 0; j < m; j++) {
            low[j][j] = 1 / l[j][j];
            for (int i = j + 1; i < m; i++) {
                double s = 0;
                for (int k = j; k < i; k++) s -= l[i][k] * low[k][j];
                low[i][j] = s / l[i][i];
            }
        }
        for (int k = 0; k < m; k++) {
            for (int i = 0; i <= k; i++) {
                double x = low[k][i];
                for (int j = 0; j <= i; j++) out[i][j] += x * low[k][j];
            }
        }
        for (int i = 0; i < m; i++) for (int j = 0; j < i; j++) out[j][i] = out[i][j];
        return out;
    }

    /** Solve L*z = u for a Cholesky factor L. */
    private static double[] forward(double[][] l, double[] u) {
        double[] z = u.clone();
        for (int i = 0; i < z.length; i++) {
            for (int j = 0; j < i; j++) z[i] -= l[i][j] * z[j];
            z[i] /= l[i][i];
        }
        return z;
    }

    /** Solve L'*x = z for a Cholesky factor L. */
    private static double[] backward(double[][] l, double[] z) {
        double[] x = z.clone();
        for (int i = x.length - 1; i >= 0; i--) {
            for (int j = i + 1; j < x.length; j++) x[i] -= l[j][i] * x[j];
            x[i] /= l[i][i];
        }
        return x;
    }

    private static double[] multiply(double[][] a, double[] x) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) out[i] = dot(a[i], x);
        return out;
    }

    private static double dot(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    private static double[][] diagonal(double[] d) {
        double[][] out = new double[d.length][d.length];
        for (int i = 0; i < d.length; i++) out[i][i] = d[i];
        return out;
    }

    private static double logSum(double[] x) {
        double top = Double.NEGATIVE_INFINITY, sum = 0;
        for (double v : x) top = Math.max(top, v);
        for (double v : x) sum += Math.exp(v - top);
        return top + Math.log(sum);
    }

    /**
     * Forward HMM over the rates and one "no detectable pulse" state. The prior for a window is the
     * latest posterior ending strictly before the current window's first retained evidence sample,
     * so overlapping windows never count a sample twice. Laplace steps in log rate follow the
     * BeliefPPG transition prior.
     */
    static final class Tracker {
        private static final double ABSENT = 0.3;
        private static final double PRUNE_MARGIN_S = 2.0;
        private static final int MAX_HISTORY = 320;
        // Keep the original ordered ratio before log so rounding matches the uncached model.
        private static final double[][] LOG_DISTANCE = new double[RATES][RATES];

        static {
            for (int j = 0; j < RATES; j++) {
                for (int i = 0; i < RATES; i++) {
                    LOG_DISTANCE[j][i] = Math.abs(Math.log((BPM_MIN + i) / (double) (BPM_MIN + j)));
                }
            }
        }

        private static final class Past {
            final double startS, endS;
            final double[] p;

            Past(double startS, double endS, double[] p) {
                this.startS = startS;
                this.endS = endS;
                this.p = p;
            }
        }

        private final ArrayDeque<Past> past = new ArrayDeque<>();

        void reset() {
            past.clear();
        }

        int historySize() {
            return past.size();
        }

        SignalProcessor.BeliefState update(double startS, double endS, double[] evidence) {
            boolean validSpan = Double.isFinite(startS) && Double.isFinite(endS) && endS >= startS;
            if (!validSpan) {
                past.clear();
            } else if (!past.isEmpty()) {
                Past last = past.peekLast();
                if (endS < last.endS || startS < last.startS - PRUNE_MARGIN_S
                        || startS - last.endS > HISTORY_MS / 1000.0) {
                    past.clear();
                }
            }

            Past used = null;
            if (validSpan) {
                for (Past entry : past) {
                    if (entry.endS < startS) used = entry;
                    else break;
                }
            }

            double[] prior = new double[RATES + 1];
            if (used == null) {
                for (int i = 0; i < RATES; i++) prior[i] = Math.exp(LOG_PRIOR[i]) * (1 - ABSENT);
                prior[RATES] = ABSENT;
            } else {
                double dt = endS - used.endS, scale = 0.012 * Math.sqrt(dt), absent = used.p[RATES];
                double lose = Math.min(0.5, 0.01 * dt), gain = Math.min(0.5, 0.02 * dt);
                double[] move = new double[RATES];
                for (int j = 0; j < RATES; j++) {
                    double sum = 0;
                    for (int i = 0; i < RATES; i++) {
                        move[i] = Math.exp(-LOG_DISTANCE[j][i] / scale) + 1e-5;
                        sum += move[i];
                    }
                    for (int i = 0; i < RATES; i++) prior[i] += (1 - lose) * move[i] / sum * used.p[j];
                }
                for (int i = 0; i < RATES; i++) prior[i] += gain * absent * Math.exp(LOG_PRIOR[i]);
                prior[RATES] = lose * (1 - absent) + (1 - gain) * absent;
            }
            double[] p = new double[RATES + 1];
            for (int i = 0; i <= RATES; i++) p[i] = Math.log(prior[i]) + (i < RATES ? evidence[i] : 0);
            double norm = logSum(p);
            int top = 0;
            for (int i = 0; i <= RATES; i++) {
                p[i] = Math.exp(p[i] - norm);
                if (i < RATES && p[i] > p[top]) top = i;
            }
            if (validSpan) {
                if (!past.isEmpty() && past.peekLast().endS == endS) past.removeLast();
                past.addLast(new Past(startS, endS, p));
                double keepFrom = startS - PRUNE_MARGIN_S;
                while (past.size() >= 2) {
                    Past first = past.removeFirst();
                    if (past.peekFirst().endS < keepFrom) continue;
                    past.addFirst(first);
                    break;
                }
                while (past.size() > MAX_HISTORY) past.removeFirst();
            }

            double mass = 0, rate = 0, spread = 0;
            for (int i = Math.max(0, top - 5); i <= Math.min(RATES - 1, top + 5); i++) {
                mass += p[i];
                rate += p[i] * (BPM_MIN + i);
            }
            rate /= mass;
            for (int i = Math.max(0, top - 5); i <= Math.min(RATES - 1, top + 5); i++) {
                spread += p[i] * (BPM_MIN + i - rate) * (BPM_MIN + i - rate);
            }
            return new SignalProcessor.BeliefState(rate, BPM_MIN + top, Math.sqrt(spread / mass), Double.NaN, mass);
        }
    }

    // ---- stored templates, 0.01 percent per bin, one period. Refit with tools/phase_lock.py.

    static final short[] TEMPLATE_A = {
            87, 137, 207, 170, 186, 211, 106, 14, -23, 13, -98, -43, -87, -188, -77, -93, -185, -220, -275,
            -254, -154, -133, -117, -146, -219, -247, -306, -421, -346, -493, -447, -495, -421, -385, -403,
            -511, -552, -519, -453, -459, -449, -426, -396, -408, -403, -521, -610, -576, -530, -453, -513,
            -553, -487, -491, -447, -444, -417, -410, -281, -243, -112, 13, 156, 171, 248, 11, -140, -246,
            -363, -503, -409, -381, -391, -432, -316, -412, -256, -331, -356, -284, -183, -185, 8, 57, 32,
            -52, 59, -60, -159, -104, 2, -90, -61, -14, 22, 49, -15, 73, -6, -3, 233, 224, 228, 268, 266,
            350, 138, 172, 291, 200, 197, 256, 211, 354, 271, 297, 337, 334, 473, 483, 597, 575, 612, 629,
            655, 549, 439, 379, 403, 407, 321, 316, 310, 325, 328, 317, 217, 239, 258, 372, 469, 666, 807,
            832, 724, 778, 562, 404, 271, 335, 204, 280, 252, 193, 160, 168, 150, 233, 183, 156
    };
    static final short[] TEMPLATE_B = {
            -1979, -2313, -2279, -1838, -1393, -871, -396, -7, 211, 180, 243, 165, 156, 180, 249, 165, 205,
            188, 245, 223, 164, 210, 217, 165, 175, 201, 62, -344, -783, -1302, -1816, -2192, -2133, -1609,
            -998, -416, 86, 398, 448, 461, 463, 427, 486, 458, 367, 513, 434, 437, 256, -71, -630, -1164,
            -1693, -2016, -1898, -1365, -852, -476, -89, 452, 746, 749, 632, 257, -156, -561, -1149, -1562,
            -1530, -1031, -432, 139, 551, 825, 1008, 1010, 910, 621, 201, -284, -801, -1020, -825, -449,
            -15, 618, 1025, 1163, 1281, 1304, 1227, 1285, 1249, 1309, 1308, 1268, 1361, 1225, 1250, 1267,
            1261, 1228, 1318, 1276, 1278, 1283, 1081, 643, 181, -345, -804, -1161, -1182, -778, -238, 192,
            611, 992, 947, 998, 1035, 975, 1072, 1008, 1014, 1006, 1005, 976, 1000, 596, 104, -287, -744,
            -1257, -1368, -969, -425, 27, 477, 693, 799, 860, 625, 216, -276, -825, -1429, -1748, -1762,
            -1344, -983, -535, 50, 371, 470, 383, 270, -199, -688, -1310
    };

    private static final String[] NAMES = {"A", "B"};
    private static final double[][] TEMPLATES = {percent(TEMPLATE_A), percent(TEMPLATE_B)};
    private static final double[][][][] ROTATIONS = {Clocks.rotations(TEMPLATES[0]), Clocks.rotations(TEMPLATES[1])};

    private static double[] percent(short[] values) {
        double[] out = new double[values.length];
        for (int i = 0; i < out.length; i++) out[i] = values[i] / 100.0;
        return out;
    }
}
