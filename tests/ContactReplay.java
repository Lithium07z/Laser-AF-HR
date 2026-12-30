package kr.kjh.lafhr;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Deterministic fixture + desktop replay using the app's production window and estimator. */
public final class ContactReplay {
    private static void check(boolean value, String what) {
        if (!value) throw new AssertionError(what);
    }

    private static float[] channels(float level) {
        return new float[]{level, 0, 0, 0, 0, level * .29f, level * .055f};
    }

    private static SignalProcessor.LafPpgResult signal(double bpm, boolean comb) {
        ContactWindow live = new ContactWindow();
        Random random = new Random(3);
        for (int k = 0; k < 196; k++) {
            if (k % 8 == 7) continue;
            double phase = 2 * Math.PI * k * .064;
            double x = 950 + 3 * random.nextGaussian() + (bpm == 0 ? 0 : 40 * Math.sin(phase * bpm / 60));
            if (comb) {
                x += 58 * Math.cos(phase * 7.4375) + 56 * Math.sin(phase * 5.703125)
                        + 38 * Math.cos(phase * 6.453125) + 34 * Math.cos(phase * 4.203125)
                        + 32 * Math.sin(phase * .75) + 28 * Math.cos(phase * 1.5)
                        + 33 * Math.sin(phase * 2.25);
            }
            live.update(k*64, k*64, channels((float)x), 64, 10);
        }
        return ContactWindow.estimate(live.snapshot(12500, true).history);
    }

    // Percent-level pulse below interference of a stored, unknown or absent waveform. Same fixture as Python.
    private static void phaseLock(short[] shape, double bpm) {
        phaseLock(shape, bpm, false);
    }

    private static void phaseLock(short[] shape, double bpm, boolean earlyOutliers) {
        Random random = new Random(7);
        ContactWindow live = new ContactWindow();
        PhaseLock.Tracker tracker = new PhaseLock.Tracker();
        SignalProcessor.BeliefState belief = null;
        SignalProcessor.LafPpgResult result = null;
        boolean sawWarmup = false;
        for (int k = 0; k < 470; k++) {
            if (k % 8 == 7) continue;
            double t = k * 64.04, phase = .81 * (k / 8) + .4651 * (k % 8);
            double x = random.nextGaussian() + (bpm == 0 ? 0 : 1.2 * Math.sin(2 * Math.PI * bpm / 60000 * t));
            if (earlyOutliers && (k == 2 || k == 5)) x -= 8.0;
            if (shape != null) {
                double p = (phase - Math.floor(phase)) * shape.length;
                int a = (int) p % shape.length;
                double f = p - Math.floor(p);
                x += (shape[a] * (1 - f) + shape[(a + 1) % shape.length] * f) / 100.0;
            }
            live.update(t, t, channels((float) (1500 * Math.exp(x / 100))), 64, 10);
            if (k < 60 || k % 16 != 0) continue;
            result = ContactWindow.estimate(live.snapshot(t, true).history);
            check(result.gridRmsMs < 1e-6, "grid residual on exact lattice");
            if (result.warmingUp) {
                sawWarmup = true;
                check(t < 8000 && result.interferenceHz > 0, "warmup bypassed lock guard");
            }
            belief = null;
            if (result.interferenceHz > 0) tracker.reset();
            else belief = tracker.update(result.evidenceStartS, result.evidenceEndS, result.evidence);
            check(!ContactWindow.canDisplay(result, belief) || Math.abs(belief.hrMeanBpm - bpm) < 5,
                    "false rate at " + bpm);
        }
        check(result.recoveredHz > 0 == (shape != null), "lock at " + bpm);
        check(ContactWindow.canDisplay(result, belief) == (bpm > 0), "display at " + bpm);
        if (shape == PhaseLock.TEMPLATE_B && bpm == 72 && !earlyOutliers) {
            check(sawWarmup, "expected a warmup on the stored B fixture");
        }
    }

    private static void medianTests() {
        Random random = new Random(31);
        double[] scratch = new double[500];
        for (int n = 0; n <= scratch.length; n++) {
            double[] q = new double[n];
            for (int kind = 0; kind < 5; kind++) {
                for (int i = 0; i < n; i++) {
                    q[i] = kind == 0 ? i : kind == 1 ? n - i : kind == 2 ? 1
                            : kind == 3 ? random.nextInt(5) : random.nextDouble();
                }
                double[] original = q.clone();
                double median = PhaseLock.selectMedian(q, scratch);
                check(Arrays.equals(q, original), "median modified noise fit input");
                check(median == SignalProcessor.medianDouble(original), "median mismatch n=" + n);
            }
        }
    }

    private static void tests() {
        medianTests();
        collectionTests();
        ContactWindow c = new ContactWindow();
        for (int i = 0; i < 64; i++) c.update(i*70, i*70, channels(640+i), 64, 10);
        ContactWindow.Snapshot on = c.snapshot(4450, true);
        check(on.contact && on.window.length == 64, "low return at close range");
        c.update(4480,4480,channels(165),64,300);
        check(c.snapshot(4620, false).contact, "one bad update");
        c.update(4700,4700,channels(720),64,10);
        check(c.snapshot(4770, true).window.length == 65, "bad sample omitted");
        for (int i = 1; i <= 9; i++) c.update(4700+i*70,4700+i*70,channels(1540+i),64,100);
        check(!c.snapshot(5330, false).contact, "sustained far");
        for (int i = 0; i < 3; i++) c.update(5400+i*70,5400+i*70,channels(640+i),64,10);
        ContactWindow.Snapshot again = c.snapshot(5540, true);
        check(again.contact && again.window == null && again.generation != on.generation, "new segment");
        check(!c.snapshot(6090, true).contact && !c.snapshot(6090, false).fresh, "stalled data");
        check(!ContactWindow.accepts(channels(850),0,-1), "missing depth, weak");
        check(!ContactWindow.accepts(channels(850),1,10), "sparse depth, weak");
        check(!ContactWindow.accepts(channels(Float.NaN),64,10), "nonfinite");
        check(!ContactWindow.accepts(new float[2],64,10), "short array");
        check(ContactWindow.accepts(channels(1700),0,-1), "AF_AUTO without depth");
        for (int i = 0; i < 4; i++) c.update(6200+i*200,6200+i*200,channels(960+i),64,10);
        check(!c.snapshot(6800,false).contact, "slow candidates");
        c.reset();
        for (int i = 0; i < 90; i++) c.update(i*70,i*70,channels(i == 10 ? 3000 : 810+i),64,10);
        ContactWindow.Sample[] win = c.snapshot(6300, true).window;
        check(ContactWindow.isolatedSpike(win,10) && !ContactWindow.isolatedSpike(win,9), "impulse");
        win[0] = new ContactWindow.Sample(0,0,channels(2600));
        win[win.length - 1] = new ContactWindow.Sample(6230,6230,channels(2900));
        check(ContactWindow.isolatedSpike(win,0) && ContactWindow.isolatedSpike(win,win.length-1), "endpoints");
        c.reset();
        check(!c.snapshot(6300,true).contact, "stage reset");
        for (double bpm : new double[]{45, 75, 90, 117.1875, 135}) {
            SignalProcessor.LafPpgResult r = signal(bpm,false);
            check(r.interferenceHz == 0 && r.recoveredHz == 0 && Math.abs(r.hrBpm - bpm) < 2,
                    "clean " + bpm + " measured " + r.hrBpm);
        }
        // Several unrelated tones fit no single clock. Withhold the rate.
        for (double bpm : new double[]{0, 72, 82, 102, 117.1875, 150}) {
            SignalProcessor.LafPpgResult r = signal(bpm,true);
            check(r.interferenceHz > 0 && !ContactWindow.canDisplay(r,
                    new PhaseLock.Tracker().update(r.evidenceStartS, r.evidenceEndS, r.evidence)),
                    "unresolved tones at " + bpm);
        }
        // Saturated constant h0 (e.g. LED-on captures) must stay finite and display no rate.
        ContactWindow flat = new ContactWindow();
        for (int k = 0; k < 140; k++) {
            if (k % 8 == 7) continue;
            float[] ch = channels(4118400f);
            ch[5] = 1000f + (k % 5);
            flat.update(k * 64, k * 64, ch, 64, 10);
        }
        SignalProcessor.LafPpgResult flatRes = ContactWindow.estimate(flat.snapshot(9000, true).history);
        SignalProcessor.BeliefState flatBelief = new PhaseLock.Tracker().update(
                flatRes.evidenceStartS, flatRes.evidenceEndS, flatRes.evidence);
        check(Double.isFinite(flatBelief.confidence) && flatRes.interferenceHz == 0
                && !ContactWindow.canDisplay(flatRes, flatBelief), "saturated constant h0");

        // Reversed B: realistic bandwidth, no stored template matches its phase asymmetry.
        short[] unknown = new short[160];
        for (int i = 0; i < 160; i++) unknown[i] = PhaseLock.TEMPLATE_B[159 - i];
        for (short[] shape : new short[][]{null, PhaseLock.TEMPLATE_A, PhaseLock.TEMPLATE_B, unknown}) {
            for (double bpm : new double[]{0, 72, 104}) phaseLock(shape, bpm);
        }
        // Early settling outliers must not inflate flat-sample noise and bury a pulse.
        phaseLock(PhaseLock.TEMPLATE_B, 72, true);
        trackerOverlapAndJitterTests();
        liveStaleDisplayAndLatencyTests();
        startupStepTests();
        displaySmootherTests();
        System.out.println("Contact tests passed");
    }

    private static void trackerOverlapAndJitterTests() {
        double[] ev72 = new double[SignalProcessor.BPM_CLASSES];
        ev72[72 - SignalProcessor.BPM_MIN] = 4.0;
        SignalProcessor.BeliefState fresh = new PhaseLock.Tracker().update(12.5, 25.0, ev72);

        // Equal boundary (prevEnd == currStart) must NOT reuse prior.
        PhaseLock.Tracker eq = new PhaseLock.Tracker();
        eq.update(0.0, 12.5, ev72);
        SignalProcessor.BeliefState bEq = eq.update(12.5, 25.0, ev72);
        check(Math.abs(bEq.confidence - fresh.confidence) < 1e-12
                && Math.abs(bEq.hrMeanBpm - fresh.hrMeanBpm) < 1e-12, "equal boundary reused prior");

        // Overlap inside old +0.25 tolerance must NOT reuse prior.
        PhaseLock.Tracker ov = new PhaseLock.Tracker();
        ov.update(0.0, 12.5, ev72);
        SignalProcessor.BeliefState bOv = ov.update(12.3, 24.8, ev72);
        check(Math.abs(bOv.confidence - fresh.confidence) < 1e-12, "overlapping prior reused");

        // Strictly disjoint prior IS reused, using elapsed difference of sample ends for dt.
        PhaseLock.Tracker dis = new PhaseLock.Tracker();
        dis.update(0.0, 12.436, ev72);
        SignalProcessor.BeliefState bDis = dis.update(12.5, 25.0, ev72);
        check(bDis.confidence > fresh.confidence + 0.15, "disjoint prior not used");

        PhaseLock.Tracker dtShort = new PhaseLock.Tracker();
        dtShort.update(0.0, 12.0, ev72);
        SignalProcessor.BeliefState bShort = dtShort.update(12.1, 24.6, ev72);
        PhaseLock.Tracker dtLong = new PhaseLock.Tracker();
        dtLong.update(0.0, 12.0, ev72);
        SignalProcessor.BeliefState bLong = dtLong.update(12.1, 32.0, ev72);
        check(bShort.confidence > bLong.confidence + 1e-3, "transition dt did not use sample end difference");

        // Jitter and skipped frames: backward jitter of startS selects strictly earlier prior.
        PhaseLock.Tracker jit = new PhaseLock.Tracker();
        jit.update(0.0, 12.400, ev72);
        jit.update(0.064, 12.528, ev72);
        jit.update(12.564, 25.000, ev72);
        SignalProcessor.BeliefState bJit = jit.update(12.500, 25.064, ev72);
        PhaseLock.Tracker jitRef = new PhaseLock.Tracker();
        jitRef.update(0.0, 12.400, ev72);
        SignalProcessor.BeliefState bJitRef = jitRef.update(12.500, 25.064, ev72);
        check(Math.abs(bJit.confidence - bJitRef.confidence) < 1e-12
                && Math.abs(bJit.hrMeanBpm - bJitRef.hrMeanBpm) < 1e-12, "jitter selected wrong prior");

        // Repeated end times must never double-count or evict earlier priors.
        PhaseLock.Tracker rep = new PhaseLock.Tracker();
        SignalProcessor.BeliefState firstRep = rep.update(0.0, 10.0, ev72);
        for (int i = 0; i < 400; i++) {
            SignalProcessor.BeliefState again = rep.update(0.0, 10.0, ev72);
            check(Math.abs(again.confidence - firstRep.confidence) < 1e-12, "repeated end time double-counted");
        }
        check(rep.historySize() == 1, "repeated end time grew history");
        SignalProcessor.BeliefState afterRep = rep.update(10.064, 22.5, ev72);
        check(afterRep.confidence > fresh.confidence + 0.15, "repeated end time lost prior");
        for (int i = 0; i < 50; i++) {
            SignalProcessor.BeliefState again = rep.update(10.064, 22.5, ev72);
            check(Math.abs(again.confidence - afterRep.confidence) < 1e-12, "repeated second end time drifted");
        }
        check(rep.historySize() == 2, "repeated second end time grew history");

        // Bounded history and time discontinuities.
        PhaseLock.Tracker bounded = new PhaseLock.Tracker();
        for (int i = 0; i < 500; i++) {
            double s = i * 0.05;
            bounded.update(s, s + 12.5, ev72);
            check(bounded.historySize() <= 320, "tracker history unbounded");
        }
        PhaseLock.Tracker backJump = new PhaseLock.Tracker();
        backJump.update(0.0, 12.0, ev72);
        SignalProcessor.BeliefState bBack = backJump.update(0.0, 11.9, ev72);
        check(Math.abs(bBack.confidence - fresh.confidence) < 1e-12, "backward jump did not reset");
        PhaseLock.Tracker fwdGap = new PhaseLock.Tracker();
        fwdGap.update(0.0, 12.0, ev72);
        SignalProcessor.BeliefState bGap = fwdGap.update(50.0, 62.0, ev72);
        check(Math.abs(bGap.confidence - fresh.confidence) < 1e-12, "forward discontinuity did not reset");

        // PhaseLock.fit maps evidence window bounds through kept indices to original camera timestamps.
        int count = 0;
        double[] rawT = new double[280], rawH = new double[280];
        for (int k = 0; k < 310 && count < 279; k++) {
            if (k % 8 == 7) continue;
            double ts = 100.0 + k * 0.064;
            double val = 1000.0 + 20.0 * Math.sin(2 * Math.PI * 1.2 * ts);
            rawT[count] = ts;
            rawH[count++] = val;
            if (k == 5) {
                rawT[count] = ts + 0.005; // duplicate same slot
                rawH[count++] = val;
            }
        }
        double[] tSlice = Arrays.copyOf(rawT, count), hSlice = Arrays.copyOf(rawH, count);
        PhaseLock lock = PhaseLock.fit(tSlice, hSlice);
        check(lock.evidenceEndS == tSlice[lock.kept[lock.kept.length - 1]], "evidenceEndS mismatch");
        check(lock.evidenceStartS >= 100.0 && lock.evidenceStartS < lock.evidenceEndS
                && lock.evidenceEndS - lock.evidenceStartS <= 12.5 + 0.1, "evidenceStartS out of range");
    }

    private static final class SimDisplay implements ContactWindow.LiveSink {
        double clockMs;
        boolean contactVisible;
        boolean hasDisplay;
        double displayedBpm = Double.NaN;
        double displayedIbiMs = Double.NaN, displayedRmssdMs = Double.NaN, displayedSdnnMs = Double.NaN;
        float[] displayedWave;
        int[] displayedBeats = new int[0];
        boolean expiryScheduled;
        double expiryAtMs = Double.POSITIVE_INFINITY;
        int activeTimers;
        int maxActiveTimers;
        int clearWhileBusyCount;
        int contactExitCount;
        ContactWindow.LiveController controller;
        final List<ContactWindow.LiveRecord> records = new ArrayList<>();

        private void clearFields() {
            hasDisplay = false;
            displayedBpm = Double.NaN;
            displayedIbiMs = Double.NaN;
            displayedRmssdMs = Double.NaN;
            displayedSdnnMs = Double.NaN;
            displayedWave = null;
            displayedBeats = new int[0];
        }

        @Override
        public void onNoSignal() {
            if (contactVisible) contactExitCount++;
            contactVisible = false;
            clearFields();
        }

        @Override
        public void onContactTick(boolean contact, boolean fresh, double nowMs) {
            if (contactVisible && !contact) contactExitCount++;
            contactVisible = contact;
        }

        @Override
        public void onClearReading() {
            if (controller != null && controller.isBusy()) clearWhileBusyCount++;
            clearFields();
        }

        @Override
        public double onResult(SignalProcessor.LafPpgResult res, SignalProcessor.BeliefState belief,
                               double displayBpm) {
            if (!contactVisible) return Double.NaN;
            boolean showBpm = ContactWindow.canDisplay(res, belief) && Double.isFinite(displayBpm);
            boolean showIntervals = showBpm && res.recoveredHz == 0 && res.sqi >= 0.30;
            displayedBpm = showBpm ? displayBpm : Double.NaN;
            displayedIbiMs = showIntervals ? res.meanIbiMs : Double.NaN;
            displayedRmssdMs = showIntervals ? res.rmssdMs : Double.NaN;
            displayedSdnnMs = showIntervals ? res.sdnnMs : Double.NaN;
            displayedWave = res.wave;
            displayedBeats = showIntervals ? res.beatIndices : new int[0];
            hasDisplay = true;
            return showBpm ? displayBpm : Double.NaN;
        }

        @Override
        public void onRecord(ContactWindow.LiveRecord record) {
            records.add(record);
        }

        @Override
        public void onScheduleExpiry(long deadlineMs) {
            activeTimers++;
            maxActiveTimers = Math.max(maxActiveTimers, activeTimers);
            expiryScheduled = true;
            expiryAtMs = deadlineMs;
        }

        @Override
        public void onCancelExpiry() {
            activeTimers = 0;
            expiryScheduled = false;
            expiryAtMs = Double.POSITIVE_INFINITY;
        }
    }

    private static void liveStaleDisplayAndLatencyTests() {
        // 1. 75 -> 105 bpm simulation with 10 consecutive 600 ms completions while contact persists.
        ContactWindow cw = new ContactWindow();
        PhaseLock.Tracker tracker = new PhaseLock.Tracker();
        SimDisplay sink = new SimDisplay();
        ContactWindow.LiveController ctrl = new ContactWindow.LiveController(cw, tracker, sink);
        sink.controller = ctrl;
        ctrl.start(1);

        Random rng = new Random(11);
        double phi = 0.0, prevSampleMs = 0.0;
        int k = 0;
        double nextSampleMs = 0.0;
        double nextTickMs = 300.0;
        ContactWindow.Attempt inFlight = null;
        SignalProcessor.LafPpgResult inFlightRes = null;
        double completeAtMs = Double.POSITIVE_INFINITY;

        int slowRemaining = 10;
        int slowStarted = 0;
        int skippedBusyTicksDuringSlow = 0;
        double last75Bpm = Double.NaN;
        boolean saw75BeatsAndWave = false;
        double last105Bpm = Double.NaN;
        int genBeforeSlow = -1;
        boolean clearedDuringFirstSlow = false;

        final double endSimMs = 42000.0;
        while (true) {
            double nextEv = Math.min(Math.min(nextSampleMs, nextTickMs),
                    Math.min(completeAtMs, sink.expiryAtMs));
            if (nextEv > endSimMs) break;
            sink.clockMs = nextEv;

            // Sensor updates at nextEv
            if (nextSampleMs <= nextEv) {
                double dtS = (nextSampleMs - prevSampleMs) / 1000.0;
                double hz = nextSampleMs < 18000.0 ? (75.0 / 60.0) : (105.0 / 60.0);
                phi += 2.0 * Math.PI * hz * dtS;
                prevSampleMs = nextSampleMs;
                double h0 = 1000.0 + 35.0 * Math.sin(phi) + 3.0 * rng.nextGaussian();
                cw.update(nextSampleMs, nextSampleMs, channels((float) h0), 64, 10);
                k++;
                while (k % 8 == 7) k++;
                nextSampleMs = k * 64.0;
            }

            // Expiry timer firing at nextEv (even while worker is busy!)
            if (sink.expiryScheduled && sink.expiryAtMs <= nextEv) {
                sink.onCancelExpiry();
                ctrl.onExpiryTimer(nextEv, 0);
                if (slowStarted == 1 && !sink.hasDisplay && sink.contactVisible) {
                    clearedDuringFirstSlow = true;
                }
            }

            // Worker completion at nextEv
            if (inFlight != null && completeAtMs <= nextEv) {
                ContactWindow.Attempt done = inFlight;
                SignalProcessor.LafPpgResult doneRes = inFlightRes;
                inFlight = null;
                inFlightRes = null;
                completeAtMs = Double.POSITIVE_INFINITY;
                ctrl.complete(done, doneRes, nextEv, 0);
                if (nextEv < 18000.0 && Double.isFinite(sink.displayedBpm)) {
                    last75Bpm = sink.displayedBpm;
                    if (sink.displayedWave != null && sink.displayedBeats.length > 0
                            && Double.isFinite(sink.displayedIbiMs)) {
                        saw75BeatsAndWave = true;
                    }
                }
                if (nextEv > 32000.0 && Double.isFinite(sink.displayedBpm)) {
                    last105Bpm = sink.displayedBpm;
                }
            }

            // 300 ms UI tick at nextEv
            if (nextTickMs <= nextEv) {
                if (slowStarted > 0 && slowStarted <= 10 && ctrl.isBusy()) {
                    skippedBusyTicksDuringSlow++;
                }
                if (nextEv >= 18000.0 && genBeforeSlow < 0) {
                    genBeforeSlow = cw.snapshot(nextEv, false).generation;
                }
                ContactWindow.Attempt launched = ctrl.tick(nextEv, 0);
                if (launched != null) {
                    inFlight = launched;
                    inFlightRes = ContactWindow.estimate(launched.history);
                    double latencyMs = (nextEv >= 18000.0 && slowRemaining > 0) ? 600.0 : 50.0;
                    if (latencyMs == 600.0) {
                        slowRemaining--;
                        slowStarted++;
                    }
                    completeAtMs = nextEv + latencyMs;
                }
                nextTickMs += 300.0;
            }

            // Hard freshness invariant at every event timestamp: stale display is impossible.
            check(sink.maxActiveTimers <= 1, "expiry timers piled up");
            if (sink.hasDisplay) {
                check(nextEv - ctrl.displayedSampleArrivalMs() < ContactWindow.TIMEOUT_MS,
                        "stale display persisted at " + nextEv);
            }
            if (slowStarted >= 2 && slowRemaining > 0 && inFlight != null) {
                check(!sink.hasDisplay && !Double.isFinite(sink.displayedBpm)
                        && sink.displayedWave == null && sink.displayedBeats.length == 0
                        && !Double.isFinite(sink.displayedIbiMs), "old 75 bpm data leaked during slow phase");
                check(sink.contactVisible, "contact lost during slow phase");
            }
        }

        check(Double.isFinite(last75Bpm) && Math.abs(last75Bpm - 75.0) < 5.0 && saw75BeatsAndWave,
                "initial 75 bpm display failed: " + last75Bpm);
        check(slowStarted == 10 && slowRemaining == 0, "did not run 10 slow completions");
        check(clearedDuringFirstSlow && sink.clearWhileBusyCount >= 1,
                "display did not clear via expiry while worker busy");
        check(skippedBusyTicksDuringSlow >= 10, "expected skipped busy ticks during 600ms completions");
        check(ctrl.busyTicks() == skippedBusyTicksDuringSlow, "busy ticks missing from run total");
        check(ctrl.expiryCount() == 1, "expected just one visible BPM expiry during slowdown");
        check(sink.contactExitCount == 0 && cw.snapshot(endSimMs, false).generation == genBeforeSlow,
                "contact did not persist across slow phase");
        check(Double.isFinite(last105Bpm) && Math.abs(last105Bpm - 105.0) < 5.0,
                "failed to recover 105 bpm after slow phase: " + last105Bpm);

        int lateCount = 0;
        for (ContactWindow.LiveRecord rec : sink.records) {
            if (rec.late) {
                lateCount++;
                check(rec.reason.equals("late") && Double.isNaN(rec.confidence), "late reason/confidence");
                check(rec.hasWindow && rec.contact && !rec.hasResult, "late record metadata mismatch");
                check(rec.updates >= ContactWindow.MIN_UPDATES && rec.startArrivalMs < rec.endArrivalMs,
                        "late record window bounds invalid");
                check(rec.monoMs - rec.endArrivalMs >= ContactWindow.TIMEOUT_MS, "late record not actually late");
                check(!Double.isFinite(rec.shownBpm) && !Double.isFinite(rec.sqi), "late record had bpm/sqi");
            }
        }
        check(lateCount == 10, "expected 10 late attempts, got " + lateCount);

        // 2. Rejected late / out-of-order completion and early timer cannot overwrite or clear newer display.
        ContactWindow cw2 = new ContactWindow();
        PhaseLock.Tracker tr2 = new PhaseLock.Tracker();
        SimDisplay sink2 = new SimDisplay();
        ContactWindow.LiveController ctrl2 = new ContactWindow.LiveController(cw2, tr2, sink2);
        sink2.controller = ctrl2;
        ctrl2.start(1);
        for (int i = 0; i < 160; i++) {
            if (i % 8 == 7) continue;
            double ms = i * 64.0;
            double h0 = 1000.0 + 35.0 * Math.sin(2 * Math.PI * 1.25 * ms / 1000.0);
            cw2.update(ms, ms, channels((float) h0), 64, 10);
        }
        double t1 = 10200.0;
        sink2.clockMs = t1;
        ContactWindow.Attempt a1 = ctrl2.tick(t1, 0);
        check(a1 != null, "attempt 1 not launched");
        SignalProcessor.LafPpgResult r1 = ContactWindow.estimate(a1.history);
        ctrl2.complete(a1, r1, 10220.0, 0);

        // Advance samples and complete a newer attempt on time.
        for (int i = 160; i < 166; i++) {
            if (i % 8 == 7) continue;
            double ms = i * 64.0;
            double h0 = 1000.0 + 35.0 * Math.sin(2 * Math.PI * 1.25 * ms / 1000.0);
            cw2.update(ms, ms, channels((float) h0), 64, 10);
        }
        ContactWindow.Attempt a2 = ctrl2.tick(10580.0, 0);
        check(a2 != null, "attempt 2 not launched");
        SignalProcessor.LafPpgResult r2 = ContactWindow.estimate(a2.history);
        sink2.clockMs = 10620.0;
        ctrl2.complete(a2, r2, 10620.0, 0);
        check(sink2.hasDisplay && ctrl2.displayedSampleArrivalMs() == a2.window[a2.window.length - 1].arrivalMs,
                "newer attempt did not display");
        double newerArrival = ctrl2.displayedSampleArrivalMs();

        // Now deliver a1 late (at 10800 ms, while a2's newest sample 10560 ms is still fresh: 240 < 550).
        sink2.clockMs = 10800.0;
        ctrl2.complete(a1, r1, 10800.0, 0);
        check(sink2.records.size() == 2, "one attempt was recorded twice");
        check(sink2.hasDisplay && ctrl2.displayedSampleArrivalMs() == newerArrival,
                "late older completion overwrote or cleared newer display");

        // Early expiry timer cannot clear newer display; exact boundary >= TIMEOUT_MS does clear it.
        cw2.update(10880, 10880, channels(1010), 64, 10);
        sink2.clockMs = newerArrival + ContactWindow.TIMEOUT_MS - 1.0;
        ctrl2.onExpiryTimer(sink2.clockMs, 0);
        check(sink2.hasDisplay, "expiry cleared display 1 ms early");
        sink2.clockMs = newerArrival + ContactWindow.TIMEOUT_MS;
        ctrl2.onExpiryTimer(sink2.clockMs, 0);
        check(!sink2.hasDisplay && sink2.contactVisible, "expiry did not clear display at boundary");

        // Scope mismatches (wrong stage, wrong generation, wrong runId) are ignored completely.
        int recordsBefore = sink2.records.size();
        cw2.update(11136, 11136, channels(1015), 64, 10);
        ContactWindow.Attempt a3 = ctrl2.tick(11150, 0);
        check(a3 != null, "missing stage test attempt");
        ctrl2.complete(a3, r1, 11180, 1);
        ContactWindow.Attempt a4 = ctrl2.tick(11190, 0);
        check(a4 != null, "missing run test attempt");
        ctrl2.stop();
        ctrl2.start(2);
        check(ctrl2.busyTicks() == 0 && ctrl2.expiryCount() == 0, "telemetry leaked between runs");
        ctrl2.complete(a4, r1, 11200, 0);
        ContactWindow.Attempt a5 = ctrl2.tick(11210, 0);
        check(a5 != null, "missing generation test attempt");
        cw2.reset();
        ctrl2.complete(a5, r1, 11220, 0);
        check(sink2.records.size() == recordsBefore && !sink2.hasDisplay, "scoped-out completions were not ignored");
    }

    private static double[] peakedEvidence(int bpm) {
        double[] ev = new double[SignalProcessor.BPM_CLASSES];
        Arrays.fill(ev, -5.0);
        ev[bpm - SignalProcessor.BPM_MIN] = 20.0;
        return ev;
    }

    private static double[] weakEvidence() {
        double[] ev = new double[SignalProcessor.BPM_CLASSES];
        Arrays.fill(ev, -5.0);
        return ev;
    }

    private static SignalProcessor.LafPpgResult mockResult(double startS, double endS, double bpm,
                                                           double interferenceHz, double recoveredHz,
                                                           double[] evidence) {
        return new SignalProcessor.LafPpgResult(
                bpm, bpm, bpm, 12.0, 0.7, 0.8, 0.9, 0.6, 1.0,
                25.0, 30.0, 760.0, 15.625, 7.26, 1.2, 8,
                new double[SignalProcessor.BPM_CLASSES], new float[]{0f, 1f, 0f}, new int[]{0, 2},
                interferenceHz, recoveredHz, evidence, startS, endS);
    }

    private static int feed64(ContactWindow cw, int fromK, int toK, double baseMs, float level) {
        for (int k = fromK; k <= toK; k++) {
            if (k % 8 == 7) continue;
            double ms = baseMs + k * 64.0;
            cw.update(ms, ms, channels(level), 64, 10);
        }
        return toK + 1;
    }

    private static void collectionTests() {
        ContactWindow cw = new ContactWindow();
        SimDisplay sink = new SimDisplay();
        ContactWindow.LiveController ctrl = new ContactWindow.LiveController(cw, new PhaseLock.Tracker(), sink);
        ctrl.start(1);
        ctrl.tick(0, 0);
        ContactWindow.LiveRecord noData = sink.records.get(0);
        check(noData.reason.equals("no_data") && Double.isNaN(noData.dispatchMs)
                && Double.isNaN(noData.dspStartMs) && Double.isNaN(noData.dspEndMs), "no sample telemetry");
        cw.update(50, 50, channels(1000), 64, 300);
        ctrl.tick(60, 0);
        check(cw.progress() == 0 && sink.records.get(1).reason.equals("no_contact"), "no contact reason");
        feed64(cw, 0, 32, 100, 1000);
        ctrl.tick(2150, 0);
        check(cw.progress() == 25 && sink.records.get(2).reason.equals("collecting"), "collecting progress");
        feed64(cw, 33, 128, 100, 1000);
        check(cw.progress() == 100, "progress did not reach 100");
        ctrl.tick(8900, 0);
        check(cw.progress() == 0, "progress retained after expiry");
        feed64(cw, 0, 2, 9000, 1000);
        for (int i = 1; i <= 32; i++) {
            double ms = 9128 + i * 300;
            cw.update(ms, ms, channels(1000), 64, 10);
        }
        check(cw.progress() == 100 * 35 / 55, "progress ignored sparse accepted updates");
    }

    private static void startupStepTests() {
        // 1. Clear step down deferred before 4 s, trimmed < +3 s once 4 s elapsed, normal minima re-enforced.
        ContactWindow cw = new ContactWindow();
        for (int k = 0; k <= 62; k++) {
            if (k % 8 == 7) continue;
            double ms = k * 64.0;
            float h0 = ms < 2000.0 ? (k == 5 ? 5000f : 2000f) : 1000f;
            cw.update(ms, ms, channels(h0), 64, 10);
        }
        ContactWindow.Snapshot pre = cw.snapshot(3980.0, true);
        check(pre.contact && pre.window == null, "step down was not deferred until 4 s");
        cw.update(64 * 64.0, 64 * 64.0, channels(1000f), 64, 10);
        ContactWindow.Snapshot cut = cw.snapshot(4100.0, true);
        check(cw.progress() == 12, "collection progress included discarded startup samples");
        check(cut.contact && cut.generation == pre.generation && cut.window == null, "cut broke contact or minima");
        check(cut.history != null && cut.history.length == 15 && cut.history[0].cameraMs == 3072.0,
                "cut bounds mismatch: " + (cut.history == null ? -1 : cut.history[0].cameraMs));

        for (int k = 65; k <= 108; k++) {
            if (k % 8 == 7) continue;
            cw.update(k * 64.0, k * 64.0, channels(1000f), 64, 10);
        }
        check(cw.snapshot(6920.0, true).window == null, "54 post-cut samples admitted early");
        cw.update(109 * 64.0, 109 * 64.0, channels(1000f), 64, 10);
        ContactWindow.Snapshot post = cw.snapshot(6990.0, true);
        check(post.contact && post.generation == pre.generation && post.window != null
                && post.window.length == 55 && post.window[0].cameraMs == 3072.0
                && post.window[0].arrivalMs == 3072.0 && post.window[54].arrivalMs == 6976.0,
                "post-cut window bounds/count inaccurate");

        // 2. Once-only on long >30 s history: a later 2x step down must not trigger another trim.
        for (int k = 110; k <= 625; k++) {
            if (k % 8 == 7) continue;
            double ms = k * 64.0;
            cw.update(ms, ms, channels(ms < 12000.0 ? 1000f : 500f), 64, 10);
        }
        ContactWindow.Snapshot longSnap = cw.snapshot(40010.0, true);
        check(longSnap.contact && longSnap.generation == pre.generation
                && longSnap.history[0].cameraMs == 10048.0 && longSnap.history.length > 400,
                "later step trimmed long sliding history");

        // 3. Fresh segment after timeout gap or reset() re-arms the once-per-segment check.
        double freshBase = 41000.0;
        for (int k = 0; k <= 64; k++) {
            if (k % 8 == 7) continue;
            double ms = freshBase + k * 64.0;
            cw.update(ms, ms, channels(k * 64.0 < 2000.0 ? 2000f : 1000f), 64, 10);
        }
        ContactWindow.Snapshot freshSnap = cw.snapshot(freshBase + 4100.0, true);
        check(freshSnap.contact && freshSnap.generation != pre.generation && freshSnap.window == null
                && freshSnap.history[0].cameraMs == freshBase + 3072.0, "fresh segment after gap did not trim");

        cw.reset();
        for (int k = 0; k <= 64; k++) {
            if (k % 8 == 7) continue;
            double ms = k * 64.0;
            cw.update(ms, ms, channels(ms < 2000.0 ? 2000f : 1000f), 64, 10);
        }
        check(cw.snapshot(4100.0, true).history[0].cameraMs == 3072.0, "fresh segment after reset did not trim");

        // 4. Flat, gradual slope, rising step, unstable plateaus, small drop and sparse bin must not trim.
        ContactWindow flat = new ContactWindow();
        feed64(flat, 0, 62, 0.0, 1000f);
        check(flat.snapshot(3980.0, true).window != null, "flat signal unnecessarily deferred before 4 s");
        flat.update(64 * 64.0, 64 * 64.0, channels(1000f), 64, 10);
        check(flat.snapshot(4100.0, true).history[0].cameraMs == 0.0, "flat trimmed");

        for (int kind = 0; kind < 5; kind++) {
            ContactWindow neg = new ContactWindow();
            for (int k = 0; k <= 64; k++) {
                if (k % 8 == 7) continue;
                double ms = k * 64.0;
                float h0;
                if (kind == 0) h0 = (float) (2000.0 - 250.0 * (ms / 1000.0));           // gradual slope
                else if (kind == 1) h0 = ms < 2000.0 ? 1000f : 2000f;                    // rising step
                else if (kind == 2) h0 = ms < 1000.0 ? 2400f : ms < 2000.0 ? 2000f : 1000f; // unstable bins 0,1
                else if (kind == 3) h0 = ms < 2000.0 ? 2000f : ms < 3000.0 ? 1000f : 850f;  // unstable bins 2,3
                else h0 = ms < 2000.0 ? 1180f : 1000f;                                   // <1.20x drop
                neg.update(ms, ms, channels(h0), 64, 10);
            }
            check(neg.snapshot(4100.0, true).history[0].cameraMs == 0.0, "non-step trimmed kind=" + kind);
        }

        ContactWindow sparse = new ContactWindow();
        for (int i = 0; i < 10; i++) sparse.update(i * 100.0, i * 100.0, channels(2000f), 64, 10);
        for (int i = 0; i < 7; i++) sparse.update(1040.0 + i * 140.0, 1040.0 + i * 140.0, channels(2000f), 64, 10);
        for (int i = 0; i < 10; i++) sparse.update(2020.0 + i * 100.0, 2020.0 + i * 100.0, channels(1000f), 64, 10);
        for (int i = 0; i < 10; i++) sparse.update(3020.0 + i * 100.0, 3020.0 + i * 100.0, channels(1000f), 64, 10);
        sparse.update(4020.0, 4020.0, channels(1000f), 64, 10);
        check(sparse.snapshot(4030.0, true).history[0].cameraMs == 0.0, "sparse bin trimmed");

        // 5. Even-count bin median uses the normal average of the two middle values.
        for (int pass = 0; pass < 2; pass++) {
            ContactWindow even = new ContactWindow();
            float hi = pass == 0 ? 1400f : 1380f; // median = 1200.0 (match) vs 1190.0 (no match)
            for (int b = 0; b < 4; b++) {
                for (int i = 0; i < 8; i++) {
                    double ms = b * 1000.0 + i * 120.0;
                    float h0 = b < 2 ? (i < 4 ? 1000f : hi) : 1000f;
                    even.update(ms, ms, channels(h0), 64, 10);
                }
            }
            even.update(4000.0, 4000.0, channels(1000f), 64, 10);
            double firstMs = even.snapshot(4010.0, true).history[0].cameraMs;
            check(firstMs == (pass == 0 ? 3000.0 : 0.0), "even median mismatch pass=" + pass);
        }

        // 6. Legacy v5 ContactWindow(false) does not trim startup steps.
        ContactWindow legacy = new ContactWindow(false);
        for (int k = 0; k <= 64; k++) {
            if (k % 8 == 7) continue;
            double ms = k * 64.0;
            legacy.update(ms, ms, channels(ms < 2000.0 ? 2000f : 1000f), 64, 10);
        }
        check(legacy.snapshot(4100.0, true).history[0].cameraMs == 0.0, "legacy v5 ContactWindow trimmed");
    }

    private static void displaySmootherTests() {
        check(PhaseLock.SHOW_CONFIDENCE == 0.80, "confidence threshold changed");
        check(ContactWindow.MIN_UPDATES == 55 && ContactWindow.TIMEOUT_MS == 550, "contact thresholds changed");

        // 1. Direct smoother math, boundaries, repeated endS, backwards time, unfiltered and hidden windows.
        ContactWindow.DisplaySmoother s = new ContactWindow.DisplaySmoother();
        SignalProcessor.LafPpgResult rGate = mockResult(0.0, 10.0, 70.0, 0.0, 7.26, peakedEvidence(70));
        SignalProcessor.BeliefState atThresh = new SignalProcessor.BeliefState(70.0, 70.0, 1.0, Double.NaN, 0.80);
        SignalProcessor.BeliefState aboveThresh = new SignalProcessor.BeliefState(70.0, 70.0, 1.0, Double.NaN, 0.8001);
        check(!ContactWindow.canDisplay(rGate, atThresh) && Double.isNaN(s.update(rGate, atThresh)),
                "confidence == 0.80 displayed");
        check(ContactWindow.canDisplay(rGate, aboveThresh) && s.update(rGate, aboveThresh) == 70.0,
                "confidence > 0.80 withheld");

        s.reset();
        check(s.update(70.0, 10.0, true, true) == 70.0, "first reading smoothed");
        double exp1 = 70.0 + (1.0 - Math.exp(-0.5 / 2.0)) * 2.0;
        check(Math.abs(s.update(72.0, 10.5, true, true) - exp1) < 1e-12, "dt=0.5 smoothing mismatch");
        for (int i = 0; i < 10; i++) {
            check(Math.abs(s.update(72.0, 10.5, true, true) - exp1) < 1e-12, "repeated endS accumulated smoothing");
        }
        double exp2 = exp1 + (1.0 - Math.exp(-1.5 / 2.0)) * (72.0 - exp1);
        check(Math.abs(s.update(72.0, 12.0, true, true) - exp2) < 1e-12, "dt=1.5 boundary not smoothed");
        check(s.update(73.0, 13.75, true, true) == 73.0, "dt>1.5 did not return raw");
        check(s.update(76.5, 14.25, true, true) == 76.5, "step>3 bpm did not return raw");
        double exp3 = 76.5 + (1.0 - Math.exp(-0.5 / 2.0)) * 3.0;
        check(Math.abs(s.update(79.5, 14.75, true, true) - exp3) < 1e-12, "step==3 bpm not smoothed");
        check(s.update(78.0, 14.5, true, true) == 78.0, "backwards time did not restart");
        double exp4 = 78.0 + (1.0 - Math.exp(-0.5 / 2.0)) * 1.0;
        check(Math.abs(s.update(79.0, 15.0, true, true) - exp4) < 1e-12, "post-backwards step not smoothed");
        check(s.update(80.0, 15.5, false, true) == 80.0, "unfiltered reading smoothed");
        check(s.update(81.0, 16.0, true, true) == 81.0, "unfiltered did not reset smoother");
        check(Double.isNaN(s.update(82.0, 16.5, true, false)), "non-displayable filled hidden window");
        check(s.update(82.0, 17.0, true, true) == 82.0, "non-displayable did not reset smoother");

        // 2. LiveController integration: identical UI + liveEstimates, unsmoothed Tracker, all reset paths.
        ContactWindow cw = new ContactWindow();
        PhaseLock.Tracker tr = new PhaseLock.Tracker();
        PhaseLock.Tracker refTr = new PhaseLock.Tracker();
        SimDisplay sink = new SimDisplay();
        ContactWindow.LiveController ctrl = new ContactWindow.LiveController(cw, tr, sink);
        sink.controller = ctrl;
        ctrl.start(1);

        int nextK = feed64(cw, 0, 160, 0.0, 1000f); // up to 10240 ms
        ContactWindow.Attempt a1 = ctrl.tick(10250.0, 0);
        check(a1 != null, "smoother test attempt 1 missing");
        double[] ev70 = peakedEvidence(70);
        ctrl.complete(a1, mockResult(0.0, 10.0, 70.0, 0.0, 7.26, ev70), 10260.0, 0, 10251.0, 10258.0);
        SignalProcessor.BeliefState ref1 = refTr.update(0.0, 10.0, ev70);
        ContactWindow.LiveRecord rec1 = sink.records.get(sink.records.size() - 1);
        check(rec1.dispatchMs == 10250.0 && rec1.dspStartMs == 10251.0 && rec1.dspEndMs == 10258.0
                && rec1.monoMs == 10260.0, "worker and UI timestamps mixed");
        check(rec1.reason.equals("shown") && rec1.confidence == ref1.confidence, "shown rate telemetry");
        check(Math.abs(sink.displayedBpm - ref1.hrMeanBpm) < 1e-12 && rec1.shownBpm == sink.displayedBpm,
                "first filtered reading mismatch");
        check(!Double.isFinite(sink.displayedIbiMs) && sink.displayedBeats.length == 0,
                "filtered reading showed intervals");

        nextK = feed64(cw, nextK, 164, 0.0, 1000f); // 10496 ms
        ContactWindow.Attempt a2 = ctrl.tick(10500.0, 0);
        double[] ev72 = peakedEvidence(72);
        ctrl.complete(a2, mockResult(0.5, 10.5, 72.0, 0.0, 7.26, ev72), 10510.0, 0);
        SignalProcessor.BeliefState ref2 = refTr.update(0.5, 10.5, ev72);
        double expSmooth = ref1.hrMeanBpm + (1.0 - Math.exp(-0.5 / 2.0)) * (ref2.hrMeanBpm - ref1.hrMeanBpm);
        ContactWindow.LiveRecord rec2 = sink.records.get(sink.records.size() - 1);
        check(Math.abs(sink.displayedBpm - expSmooth) < 1e-12 && rec2.shownBpm == sink.displayedBpm,
                "smoothed filtered reading mismatch");
        check(Math.abs(sink.displayedBpm - ref2.hrMeanBpm) > 1.0, "filtered reading was not smoothed");

        // Repeated evidenceEndS does not accumulate extra smoothing.
        nextK = feed64(cw, nextK, 165, 0.0, 1000f); // 10560 ms
        ContactWindow.Attempt a3 = ctrl.tick(10570.0, 0);
        ctrl.complete(a3, mockResult(0.5, 10.5, 72.0, 0.0, 7.26, ev72), 10580.0, 0);
        refTr.update(0.5, 10.5, ev72);
        check(Math.abs(sink.displayedBpm - expSmooth) < 1e-12, "live repeated endS drifted");

        // Rejected confidence withholds display and resets smoother.
        nextK = feed64(cw, nextK, 166, 0.0, 1000f); // 10624 ms
        ContactWindow.Attempt a4 = ctrl.tick(10630.0, 0);
        ctrl.complete(a4, mockResult(1.0, 11.0, 72.0, 0.0, 7.26, weakEvidence()), 10640.0, 0);
        refTr.update(1.0, 11.0, weakEvidence());
        check(sink.records.get(sink.records.size() - 1).reason.equals("low_confidence"), "weak reason");
        check(!Double.isFinite(sink.displayedBpm)
                && !Double.isFinite(sink.records.get(sink.records.size() - 1).shownBpm), "weak reading filled");

        nextK = feed64(cw, nextK, 168, 0.0, 1000f); // 10752 ms
        ContactWindow.Attempt a5 = ctrl.tick(10760.0, 0);
        double[] ev73 = peakedEvidence(73);
        ctrl.complete(a5, mockResult(1.25, 11.25, 73.0, 0.0, 7.26, ev73), 10770.0, 0);
        SignalProcessor.BeliefState ref5 = refTr.update(1.25, 11.25, ev73);
        check(Math.abs(sink.displayedBpm - ref5.hrMeanBpm) < 1e-12, "rejected confidence did not reset smoother");

        // Late completion resets smoother.
        nextK = feed64(cw, nextK, 169, 0.0, 1000f); // 10816 ms
        ContactWindow.Attempt aLate = ctrl.tick(10820.0, 0);
        nextK = feed64(cw, nextK, 178, 0.0, 1000f); // 11392 ms
        ctrl.complete(aLate, mockResult(1.5, 11.5, 74.0, 0.0, 7.26, peakedEvidence(74)), 11400.0, 0);
        check(sink.records.get(sink.records.size() - 1).late, "late attempt not marked late");
        ContactWindow.Attempt a6 = ctrl.tick(11410.0, 0);
        double[] ev74 = peakedEvidence(74);
        ctrl.complete(a6, mockResult(1.75, 11.75, 74.0, 0.0, 7.26, ev74), 11420.0, 0);
        SignalProcessor.BeliefState ref6 = refTr.update(1.75, 11.75, ev74);
        check(Math.abs(sink.displayedBpm - ref6.hrMeanBpm) < 1e-12, "late completion did not reset smoother");

        // Expiry timer resets smoother while contact persists.
        nextK = feed64(cw, nextK, 186, 0.0, 1000f); // 11904 ms
        ctrl.onExpiryTimer(11942.0, 0); // 11942 - 11392 == 550 ms
        check(!sink.hasDisplay && sink.contactVisible, "expiry did not clear display");
        nextK = feed64(cw, nextK, 187, 0.0, 1000f); // 11968 ms
        ContactWindow.Attempt a7 = ctrl.tick(11980.0, 0);
        double[] ev75 = peakedEvidence(75);
        ctrl.complete(a7, mockResult(2.25, 12.25, 75.0, 0.0, 7.26, ev75), 11990.0, 0);
        SignalProcessor.BeliefState ref7 = refTr.update(2.25, 12.25, ev75);
        check(Math.abs(sink.displayedBpm - ref7.hrMeanBpm) < 1e-12, "expiry did not reset smoother");

        // Interference resets tracker and smoother.
        nextK = feed64(cw, nextK, 188, 0.0, 1000f); // 12032 ms
        ContactWindow.Attempt a8 = ctrl.tick(12040.0, 0);
        ctrl.complete(a8, mockResult(2.5, 12.5, 75.0, 7.26, 0.0, ev75), 12050.0, 0);
        check(sink.records.get(sink.records.size() - 1).reason.equals("interference"), "interference reason");
        refTr.reset();
        check(!Double.isFinite(sink.displayedBpm), "interference displayed bpm");
        nextK = feed64(cw, nextK, 189, 0.0, 1000f); // 12096 ms
        ContactWindow.Attempt a8b = ctrl.tick(12100.0, 0);
        double[] ev76 = peakedEvidence(76);
        ctrl.complete(a8b, mockResult(2.75, 12.75, 76.0, 0.0, 7.26, ev76), 12110.0, 0);
        SignalProcessor.BeliefState ref8 = refTr.update(2.75, 12.75, ev76);
        check(Math.abs(sink.displayedBpm - ref8.hrMeanBpm) < 1e-12, "interference did not reset smoother");

        // Null result clears display and resets smoother.
        nextK = feed64(cw, nextK, 190, 0.0, 1000f); // 12160 ms
        ContactWindow.Attempt a9 = ctrl.tick(12170.0, 0);
        ctrl.complete(a9, null, 12180.0, 0);
        check(!sink.hasDisplay && !Double.isFinite(sink.displayedBpm), "null result kept display");
        nextK = feed64(cw, nextK, 192, 0.0, 1000f); // 12288 ms
        ContactWindow.Attempt a9b = ctrl.tick(12300.0, 0);
        double[] ev77 = peakedEvidence(77);
        ctrl.complete(a9b, mockResult(3.25, 13.25, 77.0, 0.0, 7.26, ev77), 12310.0, 0);
        SignalProcessor.BeliefState ref9 = refTr.update(3.25, 13.25, ev77);
        check(Math.abs(sink.displayedBpm - ref9.hrMeanBpm) < 1e-12, "null result did not reset smoother");

        // Unfiltered results are unsmoothed, keep intervals/beats, and reset smoother for next filtered.
        nextK = feed64(cw, nextK, 193, 0.0, 1000f); // 12352 ms
        ContactWindow.Attempt a10 = ctrl.tick(12360.0, 0);
        double[] ev79 = peakedEvidence(79);
        ctrl.complete(a10, mockResult(3.75, 13.75, 79.0, 0.0, 0.0, ev79), 12370.0, 0);
        SignalProcessor.BeliefState ref10 = refTr.update(3.75, 13.75, ev79);
        check(Math.abs(sink.displayedBpm - ref10.hrMeanBpm) < 1e-12
                && sink.displayedIbiMs == 760.0 && sink.displayedBeats.length == 2, "unfiltered output altered");
        nextK = feed64(cw, nextK, 194, 0.0, 1000f); // 12416 ms
        ContactWindow.Attempt a10b = ctrl.tick(12420.0, 0);
        double[] ev80 = peakedEvidence(80);
        ctrl.complete(a10b, mockResult(4.25, 14.25, 80.0, 0.0, 7.26, ev80), 12430.0, 0);
        SignalProcessor.BeliefState ref10b = refTr.update(4.25, 14.25, ev80);
        check(Math.abs(sink.displayedBpm - ref10b.hrMeanBpm) < 1e-12, "unfiltered did not reset live smoother");

        // Stage change and run reset both reset smoother.
        nextK = feed64(cw, nextK, 195, 0.0, 1000f); // 12480 ms
        ContactWindow.Attempt a11a = ctrl.tick(12490.0, 0);
        double[] ev81 = peakedEvidence(81);
        ctrl.complete(a11a, mockResult(4.75, 14.75, 81.0, 0.0, 7.26, ev81), 12500.0, 0);
        check(sink.displayedBpm < 80.5, "expected active smoothing before stage change");
        nextK = feed64(cw, nextK, 196, 0.0, 1000f); // 12544 ms
        ContactWindow.Attempt a11b = ctrl.tick(12550.0, 1);
        double[] ev82 = peakedEvidence(82);
        ctrl.complete(a11b, mockResult(5.25, 15.25, 82.0, 0.0, 7.26, ev82), 12560.0, 1);
        refTr.reset();
        SignalProcessor.BeliefState ref11b = refTr.update(5.25, 15.25, ev82);
        check(Math.abs(sink.displayedBpm - ref11b.hrMeanBpm) < 1e-12, "stage change did not reset smoother");

        nextK = feed64(cw, nextK, 197, 0.0, 1000f); // 12608 ms
        ContactWindow.Attempt a12a = ctrl.tick(12610.0, 1);
        double[] ev83 = peakedEvidence(83);
        ctrl.complete(a12a, mockResult(5.75, 15.75, 83.0, 0.0, 7.26, ev83), 12620.0, 1);
        check(sink.displayedBpm < 82.5, "expected active smoothing before run reset");
        ctrl.stop();
        ctrl.start(2);
        feed64(cw, nextK, 198, 0.0, 1000f); // 12672 ms
        ContactWindow.Attempt a12b = ctrl.tick(12680.0, 0);
        double[] ev84 = peakedEvidence(84);
        ctrl.complete(a12b, mockResult(6.25, 16.25, 84.0, 0.0, 7.26, ev84), 12690.0, 0);
        refTr.reset();
        SignalProcessor.BeliefState ref12b = refTr.update(6.25, 16.25, ev84);
        check(Math.abs(sink.displayedBpm - ref12b.hrMeanBpm) < 1e-12, "run reset did not reset smoother");
    }

    // Display decisions of v5-contact-4, kept as the baseline of a replay.
    private static double v5(ContactWindow.Sample[] win, SignalProcessor.HrBeliefTracker tracker, long now) {
        int n = 0;
        double[] t = new double[win.length], x = new double[win.length], y = new double[win.length], z = new double[win.length];
        for (int i = 0; i < win.length; i++) {
            if (ContactWindow.isolatedSpike(win, i)) continue;
            t[n] = win[i].cameraMs / 1000;
            x[n] = win[i].h0;
            y[n] = win[i].h5;
            z[n++] = win[i].h6;
        }
        SignalProcessor.LafPpgResult r = n < ContactWindow.MIN_UPDATES ? null : SignalProcessor.processLafPpg(
                Arrays.copyOf(t, n), Arrays.copyOf(x, n), Arrays.copyOf(y, n), Arrays.copyOf(z, n));
        if (r == null) return Double.NaN;
        if (r.interferenceHz > 0) {
            tracker.reset();
            return Double.NaN;
        }
        SignalProcessor.BeliefState b = tracker.update(r.hrProb, now);
        boolean show = Double.isFinite(b.hrMeanBpm) && (r.recoveredHz == 0 || Math.abs(b.hrMeanBpm - r.hrBpm) <= 4)
                && (r.sqi >= .30 || (r.snr >= 6 && b.sigmaBpm <= 12));
        return show ? b.hrMeanBpm : Double.NaN;
    }

    // Input is grouped by file and stage. Use callback time for the 300 ms UI loop.
    // Output one line per attempted window: arrival of its first and last update, updates, rates, state.
    public static void main(String[] args) throws Exception {
        tests();
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        String id;
        while ((id = reader.readLine()) != null) {
            System.out.println("case " + id);
            ContactWindow live = new ContactWindow();
            ContactWindow v5Live = new ContactWindow(false);
            SignalProcessor.HrBeliefTracker old = new SignalProcessor.HrBeliefTracker();
            PhaseLock.Tracker tracker = new PhaseLock.Tracker();
            ContactWindow.DisplaySmoother smoother = new ContactWindow.DisplaySmoother();
            int generation = -1, v5Generation = -1;
            long tick = 300;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                String[] parts = line.split(",");
                double camera = Double.parseDouble(parts[0]), arrival = Double.parseDouble(parts[1]);
                for (; tick < arrival; tick += 300) {
                    ContactWindow.Snapshot v5Snap = v5Live.snapshot(tick, true);
                    if (v5Generation != v5Snap.generation) {
                        v5Generation = v5Snap.generation;
                        old.reset();
                    }
                    double v5Rate = v5Snap.window != null ? v5(v5Snap.window, old, tick) : Double.NaN;
                    ContactWindow.Snapshot snap = live.snapshot(tick, true);
                    if (generation != snap.generation) {
                        generation = snap.generation;
                        tracker.reset();
                        smoother.reset();
                    }
                    if (snap.window == null) {
                        smoother.reset();
                        continue;
                    }
                    ContactWindow.Sample[] win = snap.window;
                    SignalProcessor.LafPpgResult r = ContactWindow.estimate(snap.history);
                    SignalProcessor.BeliefState b = null;
                    if (r != null && r.interferenceHz > 0) tracker.reset();
                    else if (r != null && r.evidence != null) {
                        b = tracker.update(r.evidenceStartS, r.evidenceEndS, r.evidence);
                    }
                    double shown = smoother.update(r, b);
                    System.out.printf(Locale.US, "%.3f,%.3f,%d,%.2f,%.2f,%.4f,%.3f,%.3f%n", win[0].arrivalMs,
                            win[win.length - 1].arrivalMs, win.length, v5Rate, shown,
                            b == null ? 0 : b.confidence, r == null ? 0 : r.interferenceHz, r == null ? 0 : r.recoveredHz);
                }
                float[] h = channels(Float.parseFloat(parts[3]));
                h[5] = Float.parseFloat(parts[4]);
                h[6] = Float.parseFloat(parts[5]);
                if (parts[2].equals("0")) {
                    int zones = Integer.parseInt(parts[6]), dist = Integer.parseInt(parts[7]);
                    live.update(camera, arrival, h, zones, dist);
                    v5Live.update(camera, arrival, h, zones, dist);
                }
            }
        }
    }
}
