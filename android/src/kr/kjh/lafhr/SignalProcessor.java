package kr.kjh.lafhr;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class SignalProcessor {
    private static final double SQRT2 = Math.sqrt(2.0);
    public static final int BPM_MIN = 42;
    public static final int BPM_MAX = 198;
    public static final int BPM_CLASSES = BPM_MAX - BPM_MIN + 1; // 157 discrete 1-bpm states

    private SignalProcessor() {}

    public static final class Candidate {
        public final int fieldIndex;
        public final double corr;
        public final int lagSamples;
        public final double mean;
        public final double acDcPct;

        public Candidate(int fieldIndex, double corr, int lagSamples, double mean, double acDcPct) {
            this.fieldIndex = fieldIndex;
            this.corr = corr;
            this.lagSamples = lagSamples;
            this.mean = mean;
            this.acDcPct = acDcPct;
        }
    }

    /** Online BeliefPPG forward sum-product posterior state. */
    public static final class BeliefState {
        public final double hrMeanBpm;
        public final double hrMapBpm;
        public final double sigmaBpm;
        public final double entropyNorm;
        public final double confidence;  // Posterior mass within 5 bpm, NaN from HrBeliefTracker

        public BeliefState(double hrMeanBpm, double hrMapBpm, double sigmaBpm, double entropyNorm) {
            this(hrMeanBpm, hrMapBpm, sigmaBpm, entropyNorm, Double.NaN);
        }

        BeliefState(double hrMeanBpm, double hrMapBpm, double sigmaBpm, double entropyNorm, double confidence) {
            this.confidence = confidence;
            this.hrMeanBpm = hrMeanBpm;
            this.hrMapBpm = hrMapBpm;
            this.sigmaBpm = sigmaBpm;
            this.entropyNorm = entropyNorm;
        }
    }

    /**
     * Discrete HMM online heart-rate tracker using BeliefPPG forward sum-product belief propagation
     * (Bieri et al., UAI 2023) with discretized log-HR Gaussian transitions and fractional-Bayes
     * tempering for overlapping real-time windows.
     */
    public static final class HrBeliefTracker {
        private static final double SIGMA_1S = 0.042;
        private static final double TELEPORT = 0.004;
        private static final double[] LOG_BPM = new double[BPM_CLASSES];

        static {
            for (int i = 0; i < BPM_CLASSES; i++) {
                LOG_BPM[i] = Math.log(BPM_MIN + i);
            }
        }

        private double[] belief = null;
        private long lastUpdateMs = -1L;

        public synchronized void reset() {
            belief = null;
            lastUpdateMs = -1L;
        }

        public synchronized BeliefState update(double[] obsProb, long nowMs) {
            double dtSec = lastUpdateMs < 0 ? 1.0 : (nowMs - lastUpdateMs) / 1000.0;
            lastUpdateMs = nowMs;
            return updateWithDt(obsProb, dtSec);
        }

        public synchronized BeliefState updateWithDt(double[] obsProb, double dtSec) {
            if (obsProb == null || obsProb.length != BPM_CLASSES) {
                return new BeliefState(Double.NaN, Double.NaN, Double.NaN, 1.0);
            }
            if (belief == null) {
                belief = obsProb.clone();
                normalizeInPlace(belief);
            } else {
                double dt = clamp(dtSec, 0.15, 5.0);
                double sigma = clamp(SIGMA_1S * Math.sqrt(dt), 0.018, 0.12);
                double inv2Sig2 = 0.5 / (sigma * sigma);

                // Forward transition prediction: pred[i] = sum_j T[i, j] * belief[j]
                double[] pred = new double[BPM_CLASSES];
                double[] col = new double[BPM_CLASSES];
                for (int j = 0; j < BPM_CLASSES; j++) {
                    double bj = belief[j];
                    if (bj <= 1e-18) continue;
                    double lj = LOG_BPM[j];
                    double colSum = 0.0;
                    for (int i = 0; i < BPM_CLASSES; i++) {
                        double d = LOG_BPM[i] - lj;
                        double v = Math.exp(-d * d * inv2Sig2);
                        col[i] = v;
                        colSum += v;
                    }
                    double scale = bj / (colSum + 1e-18);
                    for (int i = 0; i < BPM_CLASSES; i++) {
                        pred[i] += col[i] * scale;
                    }
                }

                // Teleport floor guarantees prompt recovery on abrupt true HR changes
                double uni = TELEPORT / BPM_CLASSES;
                double keep = 1.0 - TELEPORT;
                double alpha = clamp(dt / 1.5, 0.25, 1.0);
                for (int i = 0; i < BPM_CLASSES; i++) {
                    double p = keep * pred[i] + uni;
                    double o = Math.pow(Math.max(obsProb[i], 1e-18), alpha);
                    belief[i] = p * o;
                }
                normalizeInPlace(belief);
            }
            return summarizeDistribution(belief);
        }
    }

    /** Complete output of the v5 Laser AF-HR DSP pipeline. */
    public static final class LafPpgResult {
        public final double hrBpm;        // Harmonic+ACF single-window HR estimate
        public final double interferenceHz; // Nonzero if unresolved interference blocks the estimate
        public final double recoveredHz;    // Removed spacing or repetition rate, never the pulse frequency
        public final boolean warmingUp;     // Locked model waiting for history, with no other interference block
        public final double gridRmsMs;      // Timing fit residual over PhaseLock history, NaN for v5
        public final double[] evidence;     // PhaseLock log Bayes factor per rate, null if it did not run
        public final double evidenceStartS; // First retained camera timestamp (s) in PhaseLock evidence, NaN if absent
        public final double evidenceEndS;   // Last retained camera timestamp (s) in PhaseLock evidence, NaN if absent
        public final double hrRawBpm;     // Raw PSD argmax HR (for diagnostics)
        public final double hrIbiBpm;     // MSPTDfast v2 + upslope midpoint + DAG + HeartPy IBI HR
        public final double snr;          // Peak / median PSD ratio in [0.7, 3.3] Hz
        public final double acfQuality;   // Biased ACF at hrBpm
        public final double sqi;          // Composite multi-feature SQI in [0, 1]
        public final double tsqi;         // Fixed-width beat-centered template correlation
        public final double rsqi;         // Relative cardiac + 2nd-harmonic spectral power
        public final double sigmaBpm;     // Single-window discrete likelihood std (bpm)
        public final double rmssdMs;
        public final double sdnnMs;
        public final double meanIbiMs;
        public final double fsLattice;
        public final double fcHz;
        public final double acDcPct;
        public final int beatCount;
        public final double[] hrProb;     // Length BPM_CLASSES (42..198 bpm) emission PMF for BeliefPPG
        public final float[] wave;        // Inverted PPG waveform (blood volume up = peak up)
        public final int[] beatIndices;   // Indices into wave[] for visual beat markers

        public LafPpgResult(double hrBpm, double hrRawBpm, double hrIbiBpm,
                            double snr, double acfQuality, double sqi, double tsqi, double rsqi,
                            double sigmaBpm, double rmssdMs, double sdnnMs, double meanIbiMs,
                            double fsLattice, double fcHz, double acDcPct, int beatCount,
                            double[] hrProb, float[] wave, int[] beatIndices, double interferenceHz,
                            double recoveredHz, double[] evidence) {
            this(hrBpm, hrRawBpm, hrIbiBpm, snr, acfQuality, sqi, tsqi, rsqi,
                    sigmaBpm, rmssdMs, sdnnMs, meanIbiMs, fsLattice, fcHz, acDcPct, beatCount,
                    hrProb, wave, beatIndices, interferenceHz, recoveredHz, evidence, Double.NaN, Double.NaN);
        }

        public LafPpgResult(double hrBpm, double hrRawBpm, double hrIbiBpm,
                            double snr, double acfQuality, double sqi, double tsqi, double rsqi,
                            double sigmaBpm, double rmssdMs, double sdnnMs, double meanIbiMs,
                            double fsLattice, double fcHz, double acDcPct, int beatCount,
                            double[] hrProb, float[] wave, int[] beatIndices, double interferenceHz,
                            double recoveredHz, double[] evidence, double evidenceStartS, double evidenceEndS) {
            this(hrBpm, hrRawBpm, hrIbiBpm, snr, acfQuality, sqi, tsqi, rsqi,
                    sigmaBpm, rmssdMs, sdnnMs, meanIbiMs, fsLattice, fcHz, acDcPct, beatCount,
                    hrProb, wave, beatIndices, interferenceHz, recoveredHz, evidence, evidenceStartS, evidenceEndS, null);
        }

        private LafPpgResult(double hrBpm, double hrRawBpm, double hrIbiBpm,
                             double snr, double acfQuality, double sqi, double tsqi, double rsqi,
                             double sigmaBpm, double rmssdMs, double sdnnMs, double meanIbiMs,
                             double fsLattice, double fcHz, double acDcPct, int beatCount,
                             double[] hrProb, float[] wave, int[] beatIndices, double interferenceHz,
                             double recoveredHz, double[] evidence, double evidenceStartS, double evidenceEndS,
                             PhaseLock lock) {
            this.warmingUp = lock != null && lock.warmingUp;
            this.gridRmsMs = lock == null ? Double.NaN : lock.gridRmsMs;
            this.evidence = evidence;
            this.evidenceStartS = evidenceStartS;
            this.evidenceEndS = evidenceEndS;
            this.interferenceHz = interferenceHz;
            this.recoveredHz = recoveredHz;
            this.hrBpm = hrBpm;
            this.hrRawBpm = hrRawBpm;
            this.hrIbiBpm = hrIbiBpm;
            this.snr = snr;
            this.acfQuality = acfQuality;
            this.sqi = sqi;
            this.tsqi = tsqi;
            this.rsqi = rsqi;
            this.sigmaBpm = sigmaBpm;
            this.rmssdMs = rmssdMs;
            this.sdnnMs = sdnnMs;
            this.meanIbiMs = meanIbiMs;
            this.fsLattice = fsLattice;
            this.fcHz = fcHz;
            this.acDcPct = acDcPct;
            this.beatCount = beatCount;
            this.hrProb = hrProb;
            this.wave = wave;
            this.beatIndices = beatIndices;
        }
    }

    /**
     * Full Laser AF-HR v5 DSP pipeline (exact numerical parity with tools/analyze_laf.py):
     * 1) Fuse normalized STK6D2X channels (h0, h5, h6) into % of DC
     * 2) Fit exact ~64.0 ms (15.625 Hz) hardware lattice (preserving missing 8th cal slot)
     * 3) Sliding-window out-of-band OMP carrier cancellation ([3.55, 0.495*fs] Hz) strictly on observed points
     * 4) Harmonic-gated mod-8 settling removal (protects genuine 117.2 bpm = fs/8 heartbeats)
     * 5) Natural cubic spline interpolation onto uniform 64 ms lattice
     * 6) Zero-phase 2nd-order Butterworth HPF + LPF bandpass [0.7, 3.3] Hz
     * 7) Harmonic-aware PSD + Biased-ACF discrete likelihood over 42..198 bpm (BeliefPPG emission)
     * 8) MSPTDfast v2 beat detector on 25 Hz cubic spline -> 120 Hz cubic refinement -> upslope midpoints
     *    -> Huang (2024) DAG beat selection -> HeartPy +/-28% IBI/HRV -> Multi-feature SQI
     */
    public static LafPpgResult processLafPpg(double[] tSec, double[] h0, double[] h5, double[] h6) {
        return processLafPpg(tSec, h0, h5, h6, null);
    }

    /** The phase lock decides the rate. If it is locked, its template is already divided out of the channels. */
    static LafPpgResult processLafPpg(double[] tSec, double[] h0, double[] h5, double[] h6, PhaseLock lock) {
        int m = tSec.length;
        if (m < 45) return null;
        double span = tSec[m - 1] - tSec[0];
        if (span < 3.5) return null;

        // 1. Fuse normalized optical channels (h0, h5, h6) in % of DC
        double[] yAll = fuseNormalizedPct(h0, h5, h6);

        // 2. Fit exact ~64.0 ms hardware lattice
        double t0 = tSec[0];
        double[] tRel = new double[m];
        for (int i = 0; i < m; i++) tRel[i] = tSec[i] - t0;

        int[] rawK = new int[m];
        double fsG = 1.0 / fitSlots(tRel, rawK);

        // Deduplicate lattice indices (keep first occurrence)
        int[] tmpUk = new int[m];
        double[] tmpY = new double[m];
        int nObs = 0;
        int prevK = -1;
        for (int i = 0; i < m; i++) {
            int ki = rawK[i];
            if (ki <= prevK) continue;
            tmpUk[nObs] = ki;
            tmpY[nObs] = yAll[i];
            prevK = ki;
            nObs++;
        }
        if (nObs < 40) return null;
        int[] uk = Arrays.copyOf(tmpUk, nObs);
        double[] y = Arrays.copyOf(tmpY, nObs);
        int nGrid = uk[nObs - 1] + 1;
        if (nGrid < 50 || nGrid > 20000) return null;

        // 3. Sliding-window out-of-band OMP carrier cancellation strictly on observed lattice points.
        //    A locked template is already divided out, so it skips steps 3 and 4.
        boolean locked = lock != null && lock.locked();
        int wK = (int) Math.round(12.0 * fsG);
        int stK = Math.max(1, (int) Math.round(4.0 * fsG));
        List<Integer> starts = new ArrayList<>();
        if (nGrid <= wK + 20) {
            starts.add(0);
            wK = nGrid;
        } else {
            for (int ka = 0; ka <= nGrid - wK; ka += stK) starts.add(ka);
            if (starts.get(starts.size() - 1) + wK < nGrid) starts.add(nGrid - wK);
        }
        if (locked) starts.clear();

        double[] yCleanAcc = new double[nObs];
        double[] wSum = new double[nObs];
        double fcSum = 0.0;
        int fcCount = 0;
        double interferenceHz = 0;
        double recoveredHz = 0, minCandidate = Double.POSITIVE_INFINITY, maxCandidate = 0;
        for (int ka : starts) {
            int kb = Math.min(nGrid, ka + wK);
            int cnt = 0;
            for (int i = 0; i < nObs; i++) {
                if (uk[i] >= ka && uk[i] < kb) cnt++;
            }
            if (cnt < 40) continue;
            int[] km = new int[cnt];
            double[] yw = new double[cnt];
            int[] idxMap = new int[cnt];
            int p = 0;
            for (int i = 0; i < nObs; i++) {
                if (uk[i] >= ka && uk[i] < kb) {
                    km[p] = uk[i] - ka;
                    yw[p] = y[i];
                    idxMap[p] = i;
                    p++;
                }
            }
            OobCleanResult oob = oobOmpCleanWindow(km, yw, fsG, kb - ka);
            if (oob.candidateBpm > 0) {
                recoveredHz = oob.spacingHz;
                minCandidate = Math.min(minCandidate, oob.candidateBpm);
                maxCandidate = Math.max(maxCandidate, oob.candidateBpm);
            } else if (oob.spacingHz > 0) {
                interferenceHz = oob.spacingHz;
            }
            if (oob.primaryFc > 0.0) {
                fcSum += oob.primaryFc;
                fcCount++;
            }
            double denom = (kb - ka) + 1.0;
            for (int j = 0; j < cnt; j++) {
                double ww = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * (km[j] + 0.5) / denom) + 1e-3;
                yCleanAcc[idxMap[j]] += oob.cleaned[j] * ww;
                wSum[idxMap[j]] += ww;
            }
        }
        double[] yClean = new double[nObs];
        for (int i = 0; i < nObs; i++) {
            yClean[i] = wSum[i] > 0.0 ? (yCleanAcc[i] / wSum[i]) : y[i];
        }
        double primaryFc = fcCount > 0 ? (fcSum / fcCount) : 7.475;

        // 4. Safe harmonic-gated mod-8 settling removal (protects genuine 117.2 bpm = fs/8 heartbeats)
        double[] yClean2 = locked ? yClean : safeMod8Clean(uk, yClean, fsG);

        // 5. Natural cubic spline interpolation onto uniform 64 ms lattice
        double[] gUniform = cubicSplineGrid(uk, yClean2, nGrid);

        // 6. Zero-phase bandpass [0.7, 3.3] Hz
        double[] bp = bandpass(gUniform, fsG, 0.7, 3.3);
        double acDcPct = stddev(bp);
        double[] waveUp = new double[nGrid];
        for (int i = 0; i < nGrid; i++) waveUp[i] = -bp[i];

        // 7. Harmonic-aware PSD + Biased-ACF discrete likelihood (42..198 bpm)
        SpectralLikelihood spec = spectralAcfLikelihood(bp, fsG);
        double hrEst = lock == null ? spec.hrEst : lock.likeliestBpm();
        if (recoveredHz > 0 && (!Double.isFinite(hrEst)
                || hrEst - minCandidate > 4 || maxCandidate - hrEst > 4)) {
            if (interferenceHz == 0) interferenceHz = recoveredHz;
        }
        if (locked) recoveredHz = primaryFc = lock.rateHz;
        if (lock != null && lock.unresolvedHz > 0) interferenceHz = lock.unresolvedHz;
        double snr = spec.snrRaw;

        // 8. MSPTDfast v2 on 25 Hz cubic spline -> 120 Hz cubic refinement -> upslope midpoints -> Huang DAG
        NaturalSpline waveSpline = fitUniformNaturalSpline(waveUp);
        double durSec = (nGrid - 1) / fsG;
        double fsDet = 25.0;
        int nDet = Math.max(20, (int) Math.floor(durSec * fsDet) + 1);
        double[] wDet = new double[nDet];
        for (int i = 0; i < nDet; i++) {
            wDet[i] = waveSpline.eval((i / fsDet) * fsG);
        }
        BeatDetections det = msptdfastV2(wDet, fsDet, 6.0, 1.2);
        RefinedBeats beats = refineAndDagBeats(waveSpline, nGrid, fsG, det.peaks, det.onsets, fsDet, hrEst);

        // 9. HeartPy-style +/-28% median IBI filtering on systolic upslope midpoints
        double hrIbi = Double.NaN, rmssd = Double.NaN, sdnn = Double.NaN, meanIbi = Double.NaN;
        double medIbi = Double.NaN;
        double validIbiFrac = 0.0;
        if (beats.tMids.length >= 3) {
            int nIbi = beats.tMids.length - 1;
            List<Double> phys = new ArrayList<>();
            for (int i = 0; i < nIbi; i++) {
                double dt = beats.tMids[i + 1] - beats.tMids[i];
                if (dt >= 0.30 && dt <= 1.50) phys.add(dt);
            }
            if (phys.size() >= 2) {
                double[] physArr = toDoubleArray(phys);
                medIbi = medianDouble(physArr);
                double tol = Math.max(0.28 * medIbi, 0.16);
                List<Double> good = new ArrayList<>();
                for (double v : physArr) {
                    if (Math.abs(v - medIbi) <= tol) good.add(v);
                }
                validIbiFrac = (double) good.size() / Math.max(1, nIbi);
                if (good.size() >= 2) {
                    double sIbi = 0.0;
                    for (double v : good) sIbi += v;
                    double meanS = sIbi / good.size();
                    meanIbi = meanS * 1000.0;
                    hrIbi = 60.0 / meanS;
                    double var = 0.0;
                    for (double v : good) {
                        double d = (v - meanS) * 1000.0;
                        var += d * d;
                    }
                    sdnn = Math.sqrt(var / good.size());
                    if (good.size() >= 3) {
                        double ssDiff = 0.0;
                        for (int i = 0; i < good.size() - 1; i++) {
                            double d = (good.get(i + 1) - good.get(i)) * 1000.0;
                            ssDiff += d * d;
                        }
                        rmssd = Math.sqrt(ssDiff / (good.size() - 1));
                    }
                }
            }
        }

        // 10. Multi-feature SQI (SNR + RSQI + ACF + fixed-width TSQI + BeliefPPG sigma + IBI agreement)
        double ibiForTmpl = Double.isFinite(medIbi) ? medIbi : (60.0 / Math.max(hrEst, 42.0));
        double tsqi = fixedWidthTsqi(waveUp, fsG, beats.tPeaks, ibiForTmpl);
        double pTot = 1e-12;
        double pCard = 0.0;
        for (int i = 0; i < BPM_CLASSES; i++) {
            double b = BPM_MIN + i;
            double v = spec.snrGrid[i];
            pTot += v;
            if (Math.abs(b - hrEst) <= 6.0 || Math.abs(b - 2.0 * hrEst) <= 10.0) {
                pCard += v;
            }
        }
        double rsqi = pCard / pTot;
        int hrBin = Math.max(0, Math.min(BPM_CLASSES - 1, (int) Math.round(hrEst) - BPM_MIN));
        double acfAtHr = spec.acfGrid[hrBin];
        BeliefState singleSummary = summarizeDistribution(spec.prob);
        double agree = (Double.isFinite(hrIbi) && hrEst > 0.0)
                ? clamp(1.0 - Math.abs(hrEst - hrIbi) / Math.max(hrEst, 1.0) / 0.25, 0.0, 1.0)
                : 0.0;

        double cSnr = clamp((snr - 4.0) / 16.0, 0.0, 1.0);
        double cRsqi = clamp((rsqi - 0.22) / 0.45, 0.0, 1.0);
        double cAcf = clamp(acfAtHr / 0.55, 0.0, 1.0);
        double cTsqi = clamp((tsqi - 0.50) / 0.45, 0.0, 1.0);
        double cUnc = clamp(1.0 - (singleSummary.sigmaBpm - 2.0) / 22.0, 0.0, 1.0);
        double sqi = clamp(
                0.18 * cSnr + 0.24 * cRsqi + 0.24 * cAcf + 0.14 * cTsqi + 0.12 * cUnc
                        + 0.08 * (validIbiFrac * agree),
                0.0, 1.0);

        // Convert to display waveform & map systolic peaks onto grid indices
        float[] waveOut = new float[nGrid];
        for (int i = 0; i < nGrid; i++) waveOut[i] = (float) waveUp[i];
        int[] beatIdx = new int[beats.tPeaks.length];
        for (int i = 0; i < beats.tPeaks.length; i++) {
            int gi = (int) Math.round(beats.tPeaks[i] * fsG);
            beatIdx[i] = Math.max(0, Math.min(nGrid - 1, gi));
        }

        return new LafPpgResult(
                hrEst, spec.hrRaw, hrIbi,
                snr, acfAtHr, sqi, tsqi, rsqi, singleSummary.sigmaBpm,
                rmssd, sdnn, meanIbi, fsG, primaryFc, acDcPct, beats.tMids.length,
                spec.prob, waveOut, beatIdx, interferenceHz, interferenceHz == 0 ? recoveredHz : 0,
                lock != null ? lock.evidence : null,
                lock != null ? lock.evidenceStartS : Double.NaN,
                lock != null ? lock.evidenceEndS : Double.NaN, lock);
    }

    // ---------------------------------------------------------------- out-of-band OMP carrier clean

    private static final class OobCleanResult {
        final double[] cleaned;
        final double primaryFc;
        final double spacingHz, candidateBpm;

        OobCleanResult(double[] cleaned, double primaryFc) {
            this(cleaned, primaryFc, 0, 0);
        }

        OobCleanResult(double[] cleaned, double primaryFc, double spacingHz, double candidateBpm) {
            this.cleaned = cleaned;
            this.primaryFc = primaryFc;
            this.spacingHz = spacingHz;
            this.candidateBpm = candidateBpm;
        }
    }

    private static OobCleanResult oobOmpCleanWindow(int[] km, double[] yw, double fsG, int winLen) {
        int n = km.length;
        double yMean = mean(yw);
        double[] ym = new double[n];
        for (int i = 0; i < n; i++) ym[i] = yw[i] - yMean;

        int halfWin = Math.max(5, (int) Math.round(fsG * 0.8));
        double[] slow = movingAvg(ym, halfWin);
        double[] yHp = new double[n];
        for (int i = 0; i < n; i++) yHp[i] = ym[i] - slow[i];

        double totVar = variance(yHp) + 1e-12;
        double[] res = yHp.clone();
        double fMin = 3.55;
        double fMax = fsG * 0.495;
        if (fMax <= fMin + 0.1) return new OobCleanResult(yw.clone(), 0.0);

        int maxTones = 3;
        int nGridF = 210;
        double df = (fMax - fMin) / (nGridF - 1);
        double[] tones = new double[maxTones];
        int nTones = 0;
        double invLen = 1.0 / Math.max(1, winLen);

        double[] fit = null;
        for (int t = 0; t < maxTones; t++) {
            if (variance(res) < 1e-12) break;
            double bestF = 0.0;
            double bestRed = 0.0;
            for (int k = 0; k < nGridF; k++) {
                double fc = fMin + k * df;
                if (tooClose(fc, tones, nTones, 0.14)) continue;
                double red = sinCosVarReduction(km, res, fsG, fc);
                if (red > bestRed) {
                    bestRed = red;
                    bestF = fc;
                }
            }
            if (bestRed / totVar < 0.03) break;

            // Fine search +/- 0.02 Hz (31 steps)
            double fLo = Math.max(fMin, bestF - 0.02);
            double fHi = Math.min(fMax, bestF + 0.02);
            for (int k = 0; k <= 30; k++) {
                double fc = fLo + k * (fHi - fLo) / 30.0;
                double red = sinCosVarReduction(km, res, fsG, fc);
                if (red > bestRed) {
                    bestRed = red;
                    bestF = fc;
                }
            }
            tones[nTones++] = bestF;
            fit = fitMultiCarrier4(km, yHp, fsG, tones, nTones, invLen);
            for (int i = 0; i < n; i++) res[i] = yHp[i] - fit[i];
        }

        if (fit == null) return new OobCleanResult(yw.clone(), 0.0);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = yw[i] - fit[i];
        double spacing = interferenceSpacing(km, yHp, fsG, totVar, tones, nTones);
        if (spacing > 0 && n >= 130 && km[n - 1] - km[0] >= 10 * fsG) {
            double high = tones[0];
            for (int i = 1; i < nTones; i++) high = Math.max(high, tones[i]);
            double other = high == tones[0] ? tones[1] : tones[0];
            double[] family = new double[11];
            int count = 0;
            for (int j = 1; j <= 5; j++) family[count++] = j * spacing;
            family[count++] = high;
            for (int j = -2; j <= 2; j++) {
                double f = other + j * spacing;
                if (f > 3.55 && f < fsG * .495 && Math.abs(f - high) > .12) family[count++] = f;
            }
            fit = fitMultiCarrier4(km, yHp, fsG, family, count, invLen);
            for (int i = 0; i < n; i++) res[i] = yHp[i] - fit[i];
            int candidate = independentLine(km, res, fsG, spacing);
            if (candidate > 0) return new OobCleanResult(res, tones[0], spacing, candidate);
        }
        return new OobCleanResult(out, tones[0], spacing, 0);
    }

    // A high SQI alone can come from a sampling artifact. Require the residual
    // line on observed slots in BOTH halves, away from the comb and fs/8 aliases.
    private static int independentLine(int[] k, double[] residual, double fs, double spacing) {
        int candidate = 0;
        double best = 0;
        for (int bpm = BPM_MIN; bpm <= BPM_MAX; bpm++) {
            double p = sinCosVarReduction(k, residual, fs, bpm / 60.0);
            if (p > best) {
                best = p;
                candidate = bpm;
            }
        }
        double f = candidate / 60.0;
        for (int j = -4; j <= 4; j++) {
            if (Math.abs(f - Math.abs(j * spacing)) <= .09
                    || Math.abs(f - Math.abs(fs / 8 + j * spacing)) <= .09) return 0;
        }
        int mid = k.length / 2;
        if (best < .35 * meanSquare(residual)
                || !supportsLine(k, residual, fs, f, 0, mid)
                || !supportsLine(k, residual, fs, f, mid, k.length)) return 0;
        return candidate;
    }

    private static double meanSquare(double[] r) {
        double energy = 0;
        for (double v : r) energy += v * v;
        return energy / r.length + 1e-12;
    }

    private static boolean supportsLine(int[] k, double[] r, double fs, double f, int from, int to) {
        double[] part = Arrays.copyOfRange(r, from, to);
        return sinCosVarReduction(Arrays.copyOfRange(k, from, to), part, fs, f) >= .20 * meanSquare(part);
    }

    // Look for a folded carrier with a matching three-line comb AND a second
    // carrier with multiple matching sidebands. A pulse harmonic alone is not
    // evidence of interference. Measure on observed samples before subtraction.
    private static double interferenceSpacing(int[] km, double[] signal, double fs,
                                               double power, double[] tones, int count) {
        if (count < 2) return 0;
        double high = tones[0];
        for (int i = 1; i < count; i++) high = Math.max(high, tones[i]);
        double base = fs - 2 * high;
        if (base <= .55 || base >= 1.1) return 0;
        double other = high == tones[0] ? tones[1] : tones[0];
        if (sinCosVarReduction(km, signal, fs, high) < .08 * power
                || sinCosVarReduction(km, signal, fs, other) < .08 * power) return 0;
        double best = 0, bestTotal = 0, weakest = 0;
        for (int j = -10; j <= 10; j++) {
            double f = base + j * .004;
            double total = 0, min = Double.POSITIVE_INFINITY;
            for (int h = 1; h <= 3; h++) {
                double line = sinCosVarReduction(km, signal, fs, h * f);
                total += line;
                min = Math.min(min, line);
            }
            if (total > bestTotal) {
                best = f;
                bestTotal = total;
                weakest = min;
            }
        }
        if (weakest < .01 * power || bestTotal < .10 * power) return 0;
        int matches = 0;
        for (int j = -2; j <= 2; j++) {
            double f = other + j * best;
            if (j != 0 && f > 3.55 && f < fs * .495
                    && sinCosVarReduction(km, signal, fs, f) > .025 * power) matches++;
        }
        return matches >= 2 ? best : 0;
    }

    private static boolean tooClose(double fc, double[] tones, int count, double minSep) {
        for (int i = 0; i < count; i++) {
            if (Math.abs(fc - tones[i]) < minSep) return true;
        }
        return false;
    }

    private static double sinCosVarReduction(int[] km, double[] r, double fs, double fc) {
        int n = km.length;
        double s11 = 0, s12 = 0, s22 = 0, b1 = 0, b2 = 0;
        double w = 2.0 * Math.PI * fc / fs;
        for (int i = 0; i < n; i++) {
            double ph = w * km[i];
            double sn = Math.sin(ph);
            double cs = Math.cos(ph);
            double ri = r[i];
            s11 += sn * sn;
            s12 += sn * cs;
            s22 += cs * cs;
            b1 += sn * ri;
            b2 += cs * ri;
        }
        double det = s11 * s22 - s12 * s12;
        if (Math.abs(det) < 1e-12) return 0.0;
        return ((s22 * b1 - s12 * b2) * b1 + (s11 * b2 - s12 * b1) * b2) / (det * n);
    }

    private static double[] fitMultiCarrier4(int[] km, double[] target, double fs,
                                             double[] tones, int nTones, double invLen) {
        int n = km.length;
        int p = nTones * 4;
        double[][] A = new double[p][p];
        double[] b = new double[p];
        double[] f = new double[p];
        double[] ws = new double[nTones];
        for (int t = 0; t < nTones; t++) ws[t] = 2.0 * Math.PI * tones[t] / fs;

        for (int i = 0; i < n; i++) {
            double tn = km[i] * invLen;
            for (int t = 0; t < nTones; t++) {
                double ph = ws[t] * km[i];
                double sn = Math.sin(ph);
                double cs = Math.cos(ph);
                int base = t * 4;
                f[base] = sn;
                f[base + 1] = cs;
                f[base + 2] = tn * sn;
                f[base + 3] = tn * cs;
            }
            double yi = target[i];
            for (int r = 0; r < p; r++) {
                double fr = f[r];
                b[r] += fr * yi;
                for (int c = r; c < p; c++) {
                    A[r][c] += fr * f[c];
                }
            }
        }
        for (int r = 0; r < p; r++) {
            A[r][r] += 1e-9;
            for (int c = 0; c < r; c++) A[r][c] = A[c][r];
        }
        double[] coef = solveLinearSystem(A, b, p);
        double[] fit = new double[n];
        for (int i = 0; i < n; i++) {
            double tn = km[i] * invLen;
            double v = 0.0;
            for (int t = 0; t < nTones; t++) {
                double ph = ws[t] * km[i];
                double sn = Math.sin(ph);
                double cs = Math.cos(ph);
                int base = t * 4;
                v += coef[base] * sn + coef[base + 1] * cs
                        + coef[base + 2] * tn * sn + coef[base + 3] * tn * cs;
            }
            fit[i] = v;
        }
        return fit;
    }

    private static double[] solveLinearSystem(double[][] a, double[] b, int n) {
        double[][] m = new double[n][n + 1];
        for (int i = 0; i < n; i++) {
            System.arraycopy(a[i], 0, m[i], 0, n);
            m[i][n] = b[i];
        }
        for (int col = 0; col < n; col++) {
            int piv = col;
            double maxVal = Math.abs(m[col][col]);
            for (int r = col + 1; r < n; r++) {
                double v = Math.abs(m[r][col]);
                if (v > maxVal) {
                    maxVal = v;
                    piv = r;
                }
            }
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            double d = m[col][col];
            if (Math.abs(d) < 1e-12) continue;
            for (int c = col; c <= n; c++) m[col][c] /= d;
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                double fac = m[r][col];
                for (int c = col; c <= n; c++) m[r][c] -= fac * m[col][c];
            }
        }
        double[] x = new double[n];
        for (int i = 0; i < n; i++) x[i] = m[i][n];
        return x;
    }

    // ---------------------------------------------------------------- safe harmonic-gated mod-8 clean

    private static double[] safeMod8Clean(int[] uk, double[] yClean, double fsG) {
        int n = uk.length;
        double[] slow = movingAvg(yClean, Math.max(5, (int) Math.round(fsG * 0.8)));
        double[] m8 = new double[8];
        int[] cnt = new int[8];
        for (int i = 0; i < n; i++) {
            int r = uk[i] & 7;
            m8[r] += (yClean[i] - slow[i]);
            cnt[r]++;
        }
        for (int r = 0; r < 8; r++) {
            m8[r] = cnt[r] >= 3 ? (m8[r] / cnt[r]) : 0.0;
        }
        double[] m8Fill = m8.clone();
        for (int r = 0; r < 8; r++) {
            if (cnt[r] < 3) {
                m8Fill[r] = 0.5 * (m8[(r + 7) & 7] + m8[(r + 1) & 7]);
            }
        }

        // Exact 8-point DFT
        double[] re = new double[8];
        double[] im = new double[8];
        for (int k = 0; k < 8; k++) {
            double sr = 0.0, si = 0.0;
            for (int r = 0; r < 8; r++) {
                double ang = -2.0 * Math.PI * k * r / 8.0;
                sr += m8Fill[r] * Math.cos(ang);
                si += m8Fill[r] * Math.sin(ang);
            }
            re[k] = sr;
            im[k] = si;
        }
        double a1 = Math.hypot(re[1], im[1]);
        double a34 = Math.hypot(re[3], im[3]) + Math.hypot(re[4], im[4]);
        double ratio = a34 / (a1 + 1e-9);
        double k1Weight = clamp((ratio - 0.28) / 0.22, 0.0, 1.0);

        re[0] = 0.0;
        im[0] = 0.0;
        re[1] *= k1Weight;
        im[1] *= k1Weight;
        re[7] *= k1Weight;
        im[7] *= k1Weight;

        // Exact 8-point inverse DFT
        double[] m8Sub = new double[8];
        for (int r = 0; r < 8; r++) {
            double sr = 0.0;
            for (int k = 0; k < 8; k++) {
                double ang = 2.0 * Math.PI * k * r / 8.0;
                sr += re[k] * Math.cos(ang) - im[k] * Math.sin(ang);
            }
            m8Sub[r] = sr / 8.0;
        }

        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            int r = uk[i] & 7;
            out[i] = cnt[r] >= 3 ? (yClean[i] - m8Sub[r]) : yClean[i];
        }
        return out;
    }

    // ---------------------------------------------------------------- harmonic + ACF spectral likelihood

    private static final class SpectralLikelihood {
        final double[] snrGrid;
        final double[] acfGrid;
        final double[] prob;
        final double hrRaw;
        final double snrRaw;
        final double hrEst;

        SpectralLikelihood(double[] snrGrid, double[] acfGrid, double[] prob,
                           double hrRaw, double snrRaw, double hrEst) {
            this.snrGrid = snrGrid;
            this.acfGrid = acfGrid;
            this.prob = prob;
            this.hrRaw = hrRaw;
            this.snrRaw = snrRaw;
            this.hrEst = hrEst;
        }
    }

    private static SpectralLikelihood spectralAcfLikelihood(double[] bp, double fsG) {
        int n = bp.length;
        double m = mean(bp);
        double[] bp0 = new double[n];
        double[] xw = new double[n];
        double e0 = 1e-18;
        double invNm1 = 1.0 / Math.max(1, n - 1);
        for (int i = 0; i < n; i++) {
            double v = bp[i] - m;
            bp0[i] = v;
            e0 += v * v;
            double hann = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i * invNm1);
            xw[i] = v * hann;
        }

        // High-res DFT at 0.5 bpm grid from 40.0 up to min(396.0, 0.48*fsG*60) via exact Goertzel
        double maxBpmEval = Math.min(396.0, fsG * 0.48 * 60.0);
        int nEval = Math.max(1, (int) Math.floor((maxBpmEval - 40.0) * 2.0) + 1);
        double[] spec = new double[nEval];
        for (int k = 0; k < nEval; k++) {
            double fHz = (40.0 + 0.5 * k) / 60.0;
            spec[k] = goertzelPower(xw, fsG, fHz);
        }

        double[] pFund = new double[BPM_CLASSES];
        for (int i = 0; i < BPM_CLASSES; i++) {
            int idx = ((BPM_MIN + i) - 40) * 2;
            pFund[i] = (idx >= 0 && idx < nEval) ? spec[idx] : 0.0;
        }
        double medP = medianDouble(pFund) + 1e-18;
        double[] snrGrid = new double[BPM_CLASSES];
        int rawIdx = 0;
        double peakSnr = -1.0;
        for (int i = 0; i < BPM_CLASSES; i++) {
            double s = pFund[i] / medP;
            snrGrid[i] = s;
            if (s > peakSnr) {
                peakSnr = s;
                rawIdx = i;
            }
        }

        // Biased normalized autocorrelation
        int maxLag = Math.min(n - 2, (int) Math.ceil(fsG * 60.0 / 40.0) + 2);
        double[] acf = new double[Math.max(2, maxLag + 1)];
        for (int lag = 1; lag <= maxLag; lag++) {
            double s = 0.0;
            for (int i = 0; i + lag < n; i++) s += bp0[i] * bp0[i + lag];
            acf[lag] = s / e0;
        }

        double[] acfGrid = new double[BPM_CLASSES];
        for (int i = 0; i < BPM_CLASSES; i++) {
            double lagF = fsG * 60.0 / (BPM_MIN + i);
            int l0 = (int) Math.floor(lagF);
            if (l0 >= 1 && l0 < maxLag) {
                double frac = lagF - l0;
                acfGrid[i] = acf[l0] + frac * (acf[l0 + 1] - acf[l0]);
            }
        }

        // Harmonic + ACF score with sub-harmonic disambiguation
        double[] score = new double[BPM_CLASSES];
        int bestIdx = 0;
        double bestScore = -1.0;
        for (int i = 0; i < BPM_CLASSES; i++) {
            double b = BPM_MIN + i;
            double pf = snrGrid[i];
            int idx2 = (int) Math.round((2.0 * b - 40.0) * 2.0);
            double p2 = (2.0 * b <= 395.0 && idx2 >= 0 && idx2 < nEval) ? (spec[idx2] / medP) : 0.0;
            double gate = clamp((pf - 2.0) / 3.0, 0.0, 1.0);
            double s = (pf + 0.55 * gate * p2) * (1.0 + 1.8 * Math.max(0.0, acfGrid[i]));

            if (b > 105.0 && 0.5 * b >= BPM_MIN) {
                int jHalf = (int) Math.round(0.5 * b) - BPM_MIN;
                int loH = Math.max(0, jHalf - 5);
                int hiH = Math.min(BPM_CLASSES - 1, jHalf + 5);
                double pHalf = 0.0;
                double acfHalf = -2.0;
                for (int j = loH; j <= hiH; j++) {
                    if (snrGrid[j] > pHalf) pHalf = snrGrid[j];
                    if (acfGrid[j] > acfHalf) acfHalf = acfGrid[j];
                }
                if (pHalf >= 3.0 && acfHalf > acfGrid[i] + 0.03) {
                    s *= 0.25;
                }
            }
            score[i] = s;
            if (s > bestScore) {
                bestScore = s;
                bestIdx = i;
            }
        }

        // Parabolic peak refinement for continuous sub-bpm estimate
        double hrEst = BPM_MIN + bestIdx;
        if (bestIdx > 0 && bestIdx < BPM_CLASSES - 1) {
            double a = score[bestIdx - 1], b = score[bestIdx], c = score[bestIdx + 1];
            double den = a - 2.0 * b + c;
            if (Math.abs(den) > 1e-12) {
                double off = clamp(0.5 * (a - c) / den, -0.5, 0.5);
                hrEst += off;
            }
        }

        // BeliefPPG discrete emission PMF
        double temp = 3.0 * clamp((peakSnr - 2.5) / 10.0, 0.15, 1.0);
        double[] logS = new double[BPM_CLASSES];
        double maxLog = -1e18;
        for (int i = 0; i < BPM_CLASSES; i++) {
            double v = Math.log1p(Math.max(0.0, score[i]));
            logS[i] = v;
            if (v > maxLog) maxLog = v;
        }
        double[] prob = new double[BPM_CLASSES];
        for (int i = 0; i < BPM_CLASSES; i++) {
            prob[i] = Math.exp(temp * (logS[i] - maxLog));
        }
        normalizeInPlace(prob);

        return new SpectralLikelihood(snrGrid, acfGrid, prob, BPM_MIN + rawIdx, peakSnr, hrEst);
    }

    private static double goertzelPower(double[] x, double fs, double fHz) {
        double w = 2.0 * Math.PI * fHz / fs;
        double cw = Math.cos(w);
        double sw = Math.sin(w);
        double coeff = 2.0 * cw;
        double s1 = 0.0, s2 = 0.0;
        for (double xi : x) {
            double s0 = xi + coeff * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        double re = s1 * cw - s2;
        double im = s1 * sw;
        return re * re + im * im;
    }

    // ---------------------------------------------------------------- MSPTDfast v2 + Huang DAG

    private static final class BeatDetections {
        final int[] peaks;
        final int[] onsets;

        BeatDetections(int[] peaks, int[] onsets) {
            this.peaks = peaks;
            this.onsets = onsets;
        }
    }

    private static final class RefinedBeats {
        final double[] tPeaks;
        final double[] tOnsets;
        final double[] tMids;

        RefinedBeats(double[] tPeaks, double[] tOnsets, double[] tMids) {
            this.tPeaks = tPeaks;
            this.tOnsets = tOnsets;
            this.tMids = tMids;
        }
    }

    /** MSPTDfast v2 (Charlton et al., Physiol. Meas. 2025) on systolic-up PPG at ~25 Hz. */
    private static BeatDetections msptdfastV2(double[] sig, double fs, double winSec, double overlapSec) {
        int n = sig.length;
        if (n < (int) (fs * 2.5)) return new BeatDetections(new int[0], new int[0]);
        int winN = Math.min(n, Math.max((int) Math.round(winSec * fs), (int) Math.round(3.0 * fs)));
        int stepN = Math.max(1, winN - (int) Math.round(overlapSec * fs));
        List<Integer> starts = new ArrayList<>();
        for (int s0 = 0; s0 <= Math.max(0, n - winN); s0 += stepN) starts.add(s0);
        if (starts.get(starts.size() - 1) + winN < n) starts.add(n - winN);

        boolean[] peakMarks = new boolean[n];
        boolean[] onsetMarks = new boolean[n];
        int gFloor = Math.max(2, (int) Math.round(0.15 * fs)); // <= 200 bpm

        for (int s0 : starts) {
            int m = Math.min(winN, n - s0);
            // Linear detrend
            double st = 0.0, sy = 0.0, stt = 0.0, sty = 0.0;
            for (int i = 0; i < m; i++) {
                double y = sig[s0 + i];
                st += i;
                sy += y;
                stt += (double) i * i;
                sty += i * y;
            }
            double den = m * stt - st * st;
            double sl = Math.abs(den) > 1e-12 ? (m * sty - st * sy) / den : 0.0;
            double ic = (sy - sl * st) / m;
            double[] x = new double[m];
            for (int i = 0; i < m; i++) x[i] = sig[s0 + i] - (sl * i + ic);

            // HR_min = 30 bpm -> half-period 1.0 s -> L = min(m/2 - 1, floor(fs))
            int L = Math.min(m / 2 - 1, (int) Math.floor(fs));
            if (L < 2) continue;

            byte[][] lmsMax = new byte[L][m];
            byte[][] lmsMin = new byte[L][m];
            int gMax = 1, gMin = 1;
            int bestMaxSum = -1, bestMinSum = -1;
            for (int k = 1; k <= L; k++) {
                int sumMax = 0, sumMin = 0;
                byte[] rMax = lmsMax[k - 1];
                byte[] rMin = lmsMin[k - 1];
                for (int i = k; i < m - k; i++) {
                    double c = x[i];
                    if (c > x[i - k] && c > x[i + k]) {
                        rMax[i] = 1;
                        sumMax++;
                    }
                    if (c < x[i - k] && c < x[i + k]) {
                        rMin[i] = 1;
                        sumMin++;
                    }
                }
                if (sumMax > bestMaxSum) {
                    bestMaxSum = sumMax;
                    gMax = k;
                }
                if (sumMin > bestMinSum) {
                    bestMinSum = sumMin;
                    gMin = k;
                }
            }
            gMax = Math.max(gFloor, Math.min(L, gMax));
            gMin = Math.max(gFloor, Math.min(L, gMin));

            for (int i = 0; i < m; i++) {
                boolean isP = true;
                for (int k = 0; k < gMax; k++) {
                    if (lmsMax[k][i] == 0) {
                        isP = false;
                        break;
                    }
                }
                if (isP) peakMarks[s0 + i] = true;

                boolean isO = true;
                for (int k = 0; k < gMin; k++) {
                    if (lmsMin[k][i] == 0) {
                        isO = false;
                        break;
                    }
                }
                if (isO) onsetMarks[s0 + i] = true;
            }
        }

        int minSep = Math.max(2, (int) Math.round(0.20 * fs));
        List<Integer> peaks = dedupMarks(peakMarks, sig, minSep, true);
        List<Integer> onsets = dedupMarks(onsetMarks, sig, minSep, false);
        if (peaks.size() < 2 || onsets.size() < 2) {
            return new BeatDetections(toIntArray(peaks), toIntArray(onsets));
        }

        // Strict alternation tidy: onset -> peak -> onset (Charlton 2025 Sec 2.4)
        List<int[]> events = new ArrayList<>(peaks.size() + onsets.size());
        for (int idx : onsets) events.add(new int[]{idx, 0}); // 0 = onset
        for (int idx : peaks) events.add(new int[]{idx, 1});  // 1 = peak
        events.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));

        List<int[]> clean = new ArrayList<>();
        for (int[] ev : events) {
            if (clean.isEmpty()) {
                if (ev[1] == 0) clean.add(ev);
                continue;
            }
            int[] prev = clean.get(clean.size() - 1);
            if (ev[1] == prev[1]) {
                if ((ev[1] == 1 && sig[ev[0]] > sig[prev[0]]) || (ev[1] == 0 && sig[ev[0]] < sig[prev[0]])) {
                    clean.set(clean.size() - 1, ev);
                }
            } else if (ev[0] > prev[0]) {
                clean.add(ev);
            }
        }
        if (!clean.isEmpty() && clean.get(clean.size() - 1)[1] == 0) {
            clean.remove(clean.size() - 1);
        }

        List<Integer> tidyP = new ArrayList<>();
        List<Integer> tidyO = new ArrayList<>();
        for (int[] ev : clean) {
            if (ev[1] == 1) tidyP.add(ev[0]);
            else tidyO.add(ev[0]);
        }
        return new BeatDetections(toIntArray(tidyP), toIntArray(tidyO));
    }

    private static List<Integer> dedupMarks(boolean[] marks, double[] sig, int minSep, boolean keepMax) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < marks.length; i++) {
            if (!marks[i]) continue;
            if (!out.isEmpty() && i - out.get(out.size() - 1) < minSep) {
                int prev = out.get(out.size() - 1);
                if ((keepMax && sig[i] > sig[prev]) || (!keepMax && sig[i] < sig[prev])) {
                    out.set(out.size() - 1, i);
                }
            } else {
                out.add(i);
            }
        }
        return out;
    }

    /**
     * Refine MSPTDfast v2 peaks/onsets on 120 Hz natural cubic spline, extract systolic upslope
     * midpoints (Peralta 2019), and apply Huang (2024) DAG shortest-path beat selection.
     */
    private static RefinedBeats refineAndDagBeats(NaturalSpline waveSpline, int nGrid, double fsG,
                                                  int[] peaksDet, int[] onsetsDet, double fsDet,
                                                  double hrPriorBpm) {
        double fsUp = 120.0;
        double durSec = (nGrid - 1) / fsG;
        int nUp = Math.max(20, (int) Math.floor(durSec * fsUp) + 1);
        double[] wUp = new double[nUp];
        for (int i = 0; i < nUp; i++) {
            wUp[i] = waveSpline.eval((i / fsUp) * fsG);
        }
        int r = (int) Math.round(0.08 * fsUp);
        double wSd = stddev(wUp) + 1e-12;

        int nPairs = Math.min(peaksDet.length, onsetsDet.length);
        List<Double> tP = new ArrayList<>();
        List<Double> tO = new ArrayList<>();
        List<Double> tM = new ArrayList<>();
        List<Double> amps = new ArrayList<>();

        for (int j = 0; j < nPairs; j++) {
            double to0 = onsetsDet[j] / fsDet;
            double tp0 = peaksDet[j] / fsDet;
            if (tp0 <= to0) continue;
            int io0 = (int) Math.round(to0 * fsUp);
            int ip0 = (int) Math.round(tp0 * fsUp);
            int loO = Math.max(0, io0 - r), hiO = Math.min(nUp - 1, io0 + r);
            int loP = Math.max(0, ip0 - r), hiP = Math.min(nUp - 1, ip0 + r);
            if (loO >= hiO || loP >= hiP) continue;
            int io = loO;
            for (int k = loO + 1; k <= hiO; k++) if (wUp[k] < wUp[io]) io = k;
            int ip = loP;
            for (int k = loP + 1; k <= hiP; k++) if (wUp[k] > wUp[ip]) ip = k;
            if (ip <= io + 2) continue;
            double amp = wUp[ip] - wUp[io];
            if (amp < 0.25 * wSd) continue;

            double midVal = 0.5 * (wUp[io] + wUp[ip]);
            double tm = 0.5 * (io + ip) / fsUp;
            for (int k = io + 1; k <= ip; k++) {
                if (wUp[k] >= midVal) {
                    double frac = (midVal - wUp[k - 1]) / Math.max(wUp[k] - wUp[k - 1], 1e-12);
                    tm = (k - 1 + frac) / fsUp;
                    break;
                }
            }
            tO.add(io / fsUp);
            tP.add(ip / fsUp);
            tM.add(tm);
            amps.add(amp);
        }

        double[] tpArr = toDoubleArray(tP);
        double[] toArr = toDoubleArray(tO);
        double[] tmArr = toDoubleArray(tM);
        double[] ampArr = toDoubleArray(amps);
        int m = tmArr.length;
        if (m < 4 || !Double.isFinite(hrPriorBpm) || hrPriorBpm < 40.0) {
            return new RefinedBeats(tpArr, toArr, tmArr);
        }

        // Huang (2024) DAG shortest path
        double ibiAvg = 60.0 / hrPriorBpm;
        double medAmp = medianDouble(ampArr) + 1e-9;
        double[] dp = new double[m];
        int[] prev = new int[m];
        Arrays.fill(dp, 1e9);
        Arrays.fill(prev, -1);

        for (int i = 0; i < m; i++) {
            if (tmArr[i] - tmArr[0] <= 1.8 * ibiAvg) {
                dp[i] = 0.4 * ((tmArr[i] - tmArr[0]) / ibiAvg);
            }
        }
        for (int i = 0; i < m; i++) {
            if (dp[i] >= 1e8) continue;
            for (int j = i + 1; j < m; j++) {
                double dt = tmArr[j] - tmArr[i];
                if (dt < 0.55 * ibiAvg) continue;
                if (dt > 2.35 * ibiAvg) break;
                double e1 = (dt - ibiAvg) / ibiAvg;
                double e2 = (dt - 2.0 * ibiAvg) / ibiAvg;
                double stepCost = Math.min(e1 * e1, e2 * e2 + 0.45);
                double ampPen = 0.08 * Math.max(0.0, 1.0 - ampArr[j] / medAmp);
                double cand = dp[i] + stepCost + ampPen;
                if (cand < dp[j]) {
                    dp[j] = cand;
                    prev[j] = i;
                }
            }
        }
        int bestEnd = -1;
        double bestCost = 1e9;
        for (int i = 0; i < m; i++) {
            if (tmArr[m - 1] - tmArr[i] <= 1.8 * ibiAvg && dp[i] < 1e8) {
                double endCost = dp[i] + 0.4 * ((tmArr[m - 1] - tmArr[i]) / ibiAvg);
                if (endCost < bestCost) {
                    bestCost = endCost;
                    bestEnd = i;
                }
            }
        }
        if (bestEnd < 0) return new RefinedBeats(tpArr, toArr, tmArr);

        List<Integer> sel = new ArrayList<>();
        for (int cur = bestEnd; cur >= 0; cur = prev[cur]) sel.add(cur);
        Collections.reverse(sel);
        if (sel.size() < 3) return new RefinedBeats(tpArr, toArr, tmArr);

        int k = sel.size();
        double[] fp = new double[k], fo = new double[k], fm = new double[k];
        for (int i = 0; i < k; i++) {
            int idx = sel.get(i);
            fp[i] = tpArr[idx];
            fo[i] = toArr[idx];
            fm[i] = tmArr[idx];
        }
        return new RefinedBeats(fp, fo, fm);
    }

    /** Orphanidou (2015) / pyPPG fixed-width beat-centered template correlation SQI. */
    private static double fixedWidthTsqi(double[] waveUp, double fsG, double[] tPeaks, double medIbi) {
        if (tPeaks.length < 3 || !Double.isFinite(medIbi) || medIbi < 0.30 || medIbi > 1.50) return 0.0;
        double half = 0.5 * medIbi;
        double dur = (waveUp.length - 1) / fsG;
        int nTmpl = 32;
        List<double[]> beats = new ArrayList<>();
        for (double tp : tPeaks) {
            if (tp - half < 0.0 || tp + half > dur) continue;
            double[] seg = new double[nTmpl];
            double s = 0.0;
            for (int k = 0; k < nTmpl; k++) {
                double t = (tp - half) + (2.0 * half) * k / (nTmpl - 1);
                double v = linearInterpUniform(waveUp, t * fsG);
                seg[k] = v;
                s += v;
            }
            double mu = s / nTmpl;
            double ss = 0.0;
            for (int k = 0; k < nTmpl; k++) {
                seg[k] -= mu;
                ss += seg[k] * seg[k];
            }
            double sd = Math.sqrt(ss / nTmpl);
            if (sd > 1e-9) {
                for (int k = 0; k < nTmpl; k++) seg[k] /= sd;
                beats.add(seg);
            }
        }
        if (beats.size() < 3) return 0.0;
        double[] tmpl = new double[nTmpl];
        for (double[] b : beats) {
            for (int k = 0; k < nTmpl; k++) tmpl[k] += b[k];
        }
        double tm = 0.0;
        for (int k = 0; k < nTmpl; k++) {
            tmpl[k] /= beats.size();
            tm += tmpl[k];
        }
        tm /= nTmpl;
        double tNormSq = 0.0;
        for (int k = 0; k < nTmpl; k++) {
            tmpl[k] -= tm;
            tNormSq += tmpl[k] * tmpl[k];
        }
        double tNorm = Math.sqrt(tNormSq) + 1e-12;
        double corrSum = 0.0;
        for (double[] b : beats) {
            double dot = 0.0, bNormSq = 0.0;
            for (int k = 0; k < nTmpl; k++) {
                dot += b[k] * tmpl[k];
                bNormSq += b[k] * b[k];
            }
            corrSum += dot / (Math.sqrt(bNormSq) * tNorm + 1e-12);
        }
        return corrSum / beats.size();
    }

    // ---------------------------------------------------------------- natural cubic spline

    private static final class NaturalSpline {
        final double[] y, b, c, d;
        final int n;

        NaturalSpline(double[] y, double[] b, double[] c, double[] d) {
            this.y = y;
            this.b = b;
            this.c = c;
            this.d = d;
            this.n = y.length;
        }

        double eval(double x) {
            if (n < 2) return n == 1 ? y[0] : 0.0;
            if (x <= 0.0) return y[0];
            if (x >= n - 1) return y[n - 1];
            int seg = Math.min(n - 2, Math.max(0, (int) Math.floor(x)));
            double dx = x - seg;
            return y[seg] + dx * (b[seg] + dx * (c[seg] + dx * d[seg]));
        }
    }

    private static NaturalSpline fitUniformNaturalSpline(double[] y) {
        int n = y.length;
        double[] b = new double[Math.max(1, n - 1)];
        double[] c = new double[n];
        double[] d = new double[Math.max(1, n - 1)];
        if (n < 4) {
            for (int i = 0; i < n - 1; i++) b[i] = y[i + 1] - y[i];
            return new NaturalSpline(y, b, c, d);
        }
        double[] alpha = new double[n];
        for (int i = 1; i < n - 1; i++) {
            alpha[i] = 3.0 * (y[i + 1] - 2.0 * y[i] + y[i - 1]);
        }
        double[] l = new double[n], mu = new double[n], z = new double[n];
        l[0] = 1.0;
        for (int i = 1; i < n - 1; i++) {
            l[i] = 4.0 - mu[i - 1];
            mu[i] = 1.0 / l[i];
            z[i] = (alpha[i] - z[i - 1]) / l[i];
        }
        l[n - 1] = 1.0;
        for (int j = n - 2; j >= 0; j--) {
            c[j] = z[j] - mu[j] * c[j + 1];
            b[j] = (y[j + 1] - y[j]) - (c[j + 1] + 2.0 * c[j]) / 3.0;
            d[j] = (c[j + 1] - c[j]) / 3.0;
        }
        return new NaturalSpline(y, b, c, d);
    }

    /** Natural cubic spline evaluated on integer grid 0..nGrid-1 given strictly increasing knots uk[]. */
    private static double[] cubicSplineGrid(int[] uk, double[] y, int nGrid) {
        int n = uk.length;
        double[] out = new double[nGrid];
        if (n < 4) {
            int j = 0;
            for (int k = 0; k < nGrid; k++) {
                while (j < n - 2 && uk[j + 1] < k) j++;
                double d = uk[j + 1] - uk[j];
                double a = d > 0 ? (k - uk[j]) / d : 0;
                out[k] = y[j] + a * (y[j + 1] - y[j]);
            }
            return out;
        }
        double[] h = new double[n - 1];
        for (int i = 0; i < n - 1; i++) h[i] = uk[i + 1] - uk[i];
        double[] alpha = new double[n];
        for (int i = 1; i < n - 1; i++) {
            alpha[i] = (3.0 / h[i]) * (y[i + 1] - y[i]) - (3.0 / h[i - 1]) * (y[i] - y[i - 1]);
        }
        double[] l = new double[n], mu = new double[n], z = new double[n];
        l[0] = 1.0;
        for (int i = 1; i < n - 1; i++) {
            l[i] = 2.0 * (uk[i + 1] - uk[i - 1]) - h[i - 1] * mu[i - 1];
            mu[i] = h[i] / l[i];
            z[i] = (alpha[i] - h[i - 1] * z[i - 1]) / l[i];
        }
        l[n - 1] = 1.0;
        double[] c = new double[n], b = new double[n - 1], d = new double[n - 1];
        for (int j = n - 2; j >= 0; j--) {
            c[j] = z[j] - mu[j] * c[j + 1];
            b[j] = (y[j + 1] - y[j]) / h[j] - h[j] * (c[j + 1] + 2.0 * c[j]) / 3.0;
            d[j] = (c[j + 1] - c[j]) / (3.0 * h[j]);
        }
        int seg = 0;
        for (int k = 0; k < nGrid; k++) {
            while (seg < n - 2 && uk[seg + 1] < k) seg++;
            double dx = k - uk[seg];
            out[k] = y[seg] + dx * (b[seg] + dx * (c[seg] + dx * d[seg]));
        }
        return out;
    }

    // ---------------------------------------------------------------- helpers & filters

    private static double[] fuseNormalizedPct(double[] h0, double[] h5, double[] h6) {
        int n = h0.length;
        double m0 = mean(h0), m5 = mean(h5), m6 = mean(h6);
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            double s = 0;
            int cnt = 0;
            if (Math.abs(m0) > 1e-3) { s += (h0[i] - m0) / m0 * 100.0; cnt++; }
            if (Math.abs(m5) > 1e-3) { s += (h5[i] - m5) / m5 * 100.0; cnt++; }
            if (Math.abs(m6) > 1e-3) { s += (h6[i] - m6) / m6 * 100.0; cnt++; }
            out[i] = cnt > 0 ? s / cnt : 0.0;
        }
        return out;
    }

    /** Fit the ~64 ms sensor lattice. Fills the slot number of each time, returns seconds per slot. */
    static double fitSlots(double[] tRel, int[] slots) {
        return fitLattice(tRel, slots).spacingS;
    }

    static final class Lattice {
        final double spacingS, rmsMs;

        Lattice(double spacingS, double rmsMs) {
            this.spacingS = spacingS;
            this.rmsMs = rmsMs;
        }
    }

    static Lattice fitLattice(double[] tRel, int[] slots) {
        double bestT = 0.064;
        double bestErr = Double.MAX_VALUE;
        for (int step = 0; step <= 200; step++) {
            double T = 0.0630 + step * (0.0020 / 200.0);
            double[] fit = linearFitLattice(tRel, T);
            if (fit[2] < bestErr) {
                bestErr = fit[2];
                bestT = fit[0];
            }
        }
        double[] finalFit = linearFitLattice(tRel, bestT);
        double slope = finalFit[0];
        double ic = finalFit[1];
        if (slope < 0.055 || slope > 0.075) slope = 0.064;
        int kMin = Integer.MAX_VALUE;
        for (int i = 0; i < tRel.length; i++) {
            slots[i] = (int) Math.round((tRel[i] - ic) / slope);
            kMin = Math.min(kMin, slots[i]);
        }
        for (int i = 0; i < slots.length; i++) slots[i] -= kMin;
        // Same candidate RMS as phase_lock.fit_slots. No new gate on the residual.
        return new Lattice(slope, bestErr * 1000);
    }

    /** Returns {slope, intercept, residualStd} fitting t[i] ~ slope * round(t[i]/T) + intercept. */
    private static double[] linearFitLattice(double[] t, double T) {
        int n = t.length;
        double sk = 0, st = 0, skk = 0, skt = 0;
        for (int i = 0; i < n; i++) {
            double k = Math.round(t[i] / T);
            sk += k;
            st += t[i];
            skk += k * k;
            skt += k * t[i];
        }
        double den = n * skk - sk * sk;
        if (Math.abs(den) < 1e-12) return new double[]{T, 0, 1e9};
        double slope = (n * skt - sk * st) / den;
        double ic = (st - slope * sk) / n;
        double ss = 0;
        for (int i = 0; i < n; i++) {
            double k = Math.round(t[i] / T);
            double e = t[i] - (slope * k + ic);
            ss += e * e;
        }
        return new double[]{slope, ic, Math.sqrt(ss / n)};
    }

    private static BeliefState summarizeDistribution(double[] p) {
        double mu = 0.0;
        int mapIdx = 0;
        double mapP = -1.0;
        double h = 0.0;
        for (int i = 0; i < p.length; i++) {
            double pi = p[i];
            mu += (BPM_MIN + i) * pi;
            if (pi > mapP) {
                mapP = pi;
                mapIdx = i;
            }
            if (pi > 1e-18) h -= pi * Math.log(pi);
        }
        double var = 0.0;
        for (int i = 0; i < p.length; i++) {
            double d = (BPM_MIN + i) - mu;
            var += d * d * p[i];
        }
        double hNorm = h / Math.log(p.length);
        return new BeliefState(mu, BPM_MIN + mapIdx, Math.sqrt(Math.max(0.0, var)), hNorm);
    }

    private static void normalizeInPlace(double[] p) {
        double s = 0.0;
        for (double v : p) s += v;
        if (s <= 1e-18) {
            double uni = 1.0 / p.length;
            Arrays.fill(p, uni);
            return;
        }
        for (int i = 0; i < p.length; i++) p[i] /= s;
    }

    private static double linearInterpUniform(double[] x, double idxF) {
        if (idxF <= 0.0) return x[0];
        if (idxF >= x.length - 1) return x[x.length - 1];
        int i0 = (int) idxF;
        double a = idxF - i0;
        return x[i0] + a * (x[i0 + 1] - x[i0]);
    }

    private static double[] movingAvg(double[] x, int halfWin) {
        int n = x.length;
        double[] c = new double[n + 1];
        for (int i = 0; i < n; i++) c[i + 1] = c[i] + x[i];
        double[] out = new double[n];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - halfWin), b = Math.min(n - 1, i + halfWin);
            out[i] = (c[b + 1] - c[a]) / (b - a + 1);
        }
        return out;
    }

    public static double[] resample(double[] x, double[] tMs, double fs) {
        if (x.length < 2) return x.clone();
        double t0 = tMs[0];
        double t1 = tMs[tMs.length - 1];
        int n = Math.max(2, (int) Math.floor((t1 - t0) / 1000.0 * fs) + 1);
        double[] out = new double[n];
        int j = 0;
        for (int k = 0; k < n; k++) {
            double tt = t0 + k * 1000.0 / fs;
            while (j < tMs.length - 2 && tMs[j + 1] < tt) j++;
            double d = tMs[j + 1] - tMs[j];
            double a = d > 0 ? (tt - tMs[j]) / d : 0;
            out[k] = x[j] + a * (x[j + 1] - x[j]);
        }
        return out;
    }

    /** Zero-phase bandpass (2nd-order Butterworth HPF + LPF applied forward & backward). */
    public static double[] bandpass(double[] x, double fs, double fLow, double fHigh) {
        int n = x.length;
        if (n < 12) return new double[n];
        double m = mean(x);
        double[] centered = new double[n];
        for (int i = 0; i < n; i++) centered[i] = x[i] - m;
        double[] hp = biquadFiltFilt(centered, hpfCoeffs(fs, fLow));
        return biquadFiltFilt(hp, lpfCoeffs(fs, fHigh));
    }

    private static double[] lpfCoeffs(double fs, double fc) {
        double k = Math.tan(Math.PI * Math.min(fc, fs * 0.45) / fs);
        double k2 = k * k;
        double norm = 1.0 / (1.0 + SQRT2 * k + k2);
        double b0 = k2 * norm;
        double b1 = 2.0 * b0;
        double b2 = b0;
        double a1 = 2.0 * (k2 - 1.0) * norm;
        double a2 = (1.0 - SQRT2 * k + k2) * norm;
        return new double[]{b0, b1, b2, a1, a2};
    }

    private static double[] hpfCoeffs(double fs, double fc) {
        double k = Math.tan(Math.PI * Math.min(fc, fs * 0.45) / fs);
        double k2 = k * k;
        double norm = 1.0 / (1.0 + SQRT2 * k + k2);
        double b0 = norm;
        double b1 = -2.0 * b0;
        double b2 = b0;
        double a1 = 2.0 * (k2 - 1.0) * norm;
        double a2 = (1.0 - SQRT2 * k + k2) * norm;
        return new double[]{b0, b1, b2, a1, a2};
    }

    private static double[] biquadFiltFilt(double[] x, double[] c) {
        int n = x.length;
        int pad = Math.min(24, n - 1);
        double[] ext = new double[n + 2 * pad];
        for (int i = 0; i < pad; i++) ext[i] = 2.0 * x[0] - x[pad - i];
        System.arraycopy(x, 0, ext, pad, n);
        for (int i = 0; i < pad; i++) ext[pad + n + i] = 2.0 * x[n - 1] - x[n - 2 - i];

        double[] fwd = biquadRun(ext, c);
        reverseInPlace(fwd);
        double[] bwd = biquadRun(fwd, c);
        reverseInPlace(bwd);

        double[] out = new double[n];
        System.arraycopy(bwd, pad, out, 0, n);
        return out;
    }

    private static double[] biquadRun(double[] x, double[] c) {
        double b0 = c[0], b1 = c[1], b2 = c[2], a1 = c[3], a2 = c[4];
        double[] y = new double[x.length];
        double z1 = 0, z2 = 0;
        for (int i = 0; i < x.length; i++) {
            double xi = x[i];
            double yi = b0 * xi + z1;
            z1 = b1 * xi - a1 * yi + z2;
            z2 = b2 * xi - a2 * yi;
            y[i] = yi;
        }
        return y;
    }

    private static void reverseInPlace(double[] a) {
        for (int i = 0, j = a.length - 1; i < j; i++, j--) {
            double t = a[i];
            a[i] = a[j];
            a[j] = t;
        }
    }

    public static double[] acfBpm(double[] x, double fs) {
        int n = x.length;
        if (n < fs * 3) return new double[]{0, 0};
        double m = mean(x);
        double[] y = new double[n];
        double e0 = 0;
        for (int i = 0; i < n; i++) {
            y[i] = x[i] - m;
            e0 += y[i] * y[i];
        }
        if (e0 <= 1e-12) return new double[]{0, 0};
        int lo = Math.max(2, (int) Math.round(fs * 60.0 / 200.0));
        int hi = Math.min(n - 2, (int) Math.round(fs * 60.0 / 40.0));
        if (lo >= hi) return new double[]{0, 0};
        double[] ac = new double[hi + 2];
        for (int lag = lo - 1; lag <= hi + 1 && lag < n; lag++) {
            double s = 0;
            for (int i = 0; i + lag < n; i++) s += y[i] * y[i + lag];
            ac[lag] = s / e0;
        }
        int best = 0;
        double bv = 0;
        for (int lag = lo; lag <= hi && lag + 1 < n; lag++) {
            if (ac[lag] > bv && ac[lag] >= ac[lag - 1] && ac[lag] >= ac[lag + 1]) {
                bv = ac[lag];
                best = lag;
            }
        }
        if (best == 0) return new double[]{0, 0};
        double a = ac[best - 1], b = ac[best], c = ac[best + 1];
        double den = a - 2.0 * b + c;
        double off = Math.abs(den) > 1e-12 ? 0.5 * (a - c) / den : 0;
        return new double[]{60.0 * fs / (best + off), bv};
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double[] toDoubleArray(List<Double> list) {
        double[] out = new double[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    public static double mean(double[] x) {
        if (x.length == 0) return 0;
        double s = 0;
        for (double v : x) s += v;
        return s / x.length;
    }

    public static double variance(double[] x) {
        if (x.length < 2) return 0;
        double m = mean(x);
        double s = 0;
        for (double v : x) {
            double d = v - m;
            s += d * d;
        }
        return s / x.length;
    }

    public static double stddev(double[] x) {
        return Math.sqrt(variance(x));
    }

    public static double medianDouble(double[] vals) {
        if (vals.length == 0) return 0;
        double[] c = vals.clone();
        Arrays.sort(c);
        int mid = c.length / 2;
        if ((c.length & 1) == 1) return c[mid];
        return 0.5 * (c[mid - 1] + c[mid]);
    }

    public static int median(int[] vals, int count) {
        if (count <= 0) return -1;
        int[] copy = Arrays.copyOf(vals, count);
        Arrays.sort(copy);
        return copy[count / 2];
    }
}
