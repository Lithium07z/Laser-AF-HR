package kr.kjh.lafhr;

import java.util.ArrayDeque;
import java.util.Arrays;

/** One contiguous segment of distinct optical updates. Times are monotonic milliseconds. */
final class ContactWindow {
    static final int WINDOW_MS = 12500;
    static final int MIN_UPDATES = 55;
    static final int TIMEOUT_MS = 550;
    private static final int ENTER_UPDATES = 3;
    private static final int ENTER_MS = 350;
    static final double STARTUP_EVAL_MS = 4000.0;
    static final double STARTUP_CUT_MS = 3000.0;
    private static final int STARTUP_MIN_BIN = 8;
    private static final double STARTUP_PLATEAU_MAX_RATIO = 1.10;
    private static final double STARTUP_STEP_MIN_RATIO = 1.20;
    private final boolean trimStartupStep;
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private int generation;
    private boolean active;
    private double segmentStartCameraMs = Double.NaN;
    private boolean startupDecided;
    private double lastUpdate = Double.NEGATIVE_INFINITY;

    ContactWindow() {
        this(true);
    }

    ContactWindow(boolean trimStartupStep) {
        this.trimStartupStep = trimStartupStep;
    }

    static final class Sample {
        final double cameraMs, arrivalMs;
        final float h0, h5, h6;

        Sample(double cameraMs, double arrivalMs, float[] hrm) {
            this.cameraMs = cameraMs;
            this.arrivalMs = arrivalMs;
            h0 = hrm[0];
            h5 = hrm[5];
            h6 = hrm[6];
        }
    }

    static final class Snapshot {
        final int generation;
        final boolean contact, fresh;
        final Sample[] history, window;     // window is the newest WINDOW_MS of history

        Snapshot(int generation, boolean contact, boolean fresh, Sample[] history, Sample[] window) {
            this.generation = generation;
            this.contact = contact;
            this.fresh = fresh;
            this.history = history;
            this.window = window;
        }
    }

    synchronized void reset() {
        clearContact();
        lastUpdate = Double.NEGATIVE_INFINITY;
    }

    private void clearContact() {
        samples.clear();
        active = false;
        segmentStartCameraMs = Double.NaN;
        startupDecided = false;
        generation++;
    }

    /**
     * Evaluate startup baseline step down on accepted distinct samples in [0, 4) s before spike rejection.
     * Returns 1 when >=4 s elapsed and step down matched, -1 when ruled out, 0 when <4 s and still possible.
     */
    private int startupStepState() {
        Sample last = samples.peekLast();
        if (last == null || !Double.isFinite(segmentStartCameraMs)) return 0;
        double elapsedMs = last.cameraMs - segmentStartCameraMs;
        int completedBins = elapsedMs >= STARTUP_EVAL_MS ? 4
                : elapsedMs >= 3000.0 ? 3
                : elapsedMs >= 2000.0 ? 2
                : elapsedMs >= 1000.0 ? 1 : 0;
        if (completedBins == 0) return 0;
        double[][] bins = new double[4][16];
        int[] counts = new int[4];
        for (Sample s : samples) {
            double relMs = s.cameraMs - segmentStartCameraMs;
            if (relMs < 0.0) continue;
            if (relMs >= STARTUP_EVAL_MS) break;
            int b = relMs < 1000.0 ? 0 : relMs < 2000.0 ? 1 : relMs < 3000.0 ? 2 : 3;
            if (counts[b] == bins[b].length) bins[b] = Arrays.copyOf(bins[b], bins[b].length * 2);
            bins[b][counts[b]++] = s.h0;
        }
        for (int b = 0; b < completedBins; b++) {
            if (counts[b] < STARTUP_MIN_BIN) return -1;
        }
        if (completedBins < 2) return 0;
        double m0 = SignalProcessor.medianDouble(Arrays.copyOf(bins[0], counts[0]));
        double m1 = SignalProcessor.medianDouble(Arrays.copyOf(bins[1], counts[1]));
        double lo01 = Math.min(m0, m1), hi01 = Math.max(m0, m1);
        if (lo01 <= 0.0 || hi01 / lo01 > STARTUP_PLATEAU_MAX_RATIO) return -1;
        if (completedBins < 3) return 0;
        double m2 = SignalProcessor.medianDouble(Arrays.copyOf(bins[2], counts[2]));
        if (m2 <= 0.0 || lo01 < STARTUP_STEP_MIN_RATIO * m2) return -1;
        if (completedBins < 4) return 0;
        double m3 = SignalProcessor.medianDouble(Arrays.copyOf(bins[3], counts[3]));
        double lo23 = Math.min(m2, m3), hi23 = Math.max(m2, m3);
        if (lo23 <= 0.0 || hi23 / lo23 > STARTUP_PLATEAU_MAX_RATIO || lo01 < STARTUP_STEP_MIN_RATIO * hi23) {
            return -1;
        }
        return 1;
    }

    // Close, well-populated depth permits lower optical levels. Unknown depth
    // retains the old acquisition threshold. A far reading is never a vote.
    static boolean accepts(float[] h, int zones, int distanceMm) {
        if (h == null || h.length < 7 || !Float.isFinite(h[0]) || !Float.isFinite(h[5])
                || !Float.isFinite(h[6]) || h[5] <= 0 || h[6] <= 0 || distanceMm > 30) return false;
        boolean near = distanceMm > 0 && zones >= 16;
        return h[0] >= (near ? 400 : 900);
    }

    // Only call on changes in (h0, h5, h6). Repeated frames cannot keep a stale
    // reading alive or count towards acquisition.
    synchronized void update(double cameraMs, double arrivalMs, float[] h, int zones, int distanceMm) {
        expire(arrivalMs);
        if (h == null || h.length < 7) return;
        lastUpdate = arrivalMs;
        if (!accepts(h, zones, distanceMm)) {
            if (!active) samples.clear();
            return;
        }
        Sample prev = samples.peekLast();
        if (prev != null && (cameraMs <= prev.cameraMs || cameraMs - prev.cameraMs > TIMEOUT_MS)) {
            clearContact();
        }
        while (!active && !samples.isEmpty() && arrivalMs - samples.peekFirst().arrivalMs > ENTER_MS) {
            samples.removeFirst();
        }
        samples.addLast(new Sample(cameraMs, arrivalMs, h));
        while (cameraMs - samples.peekFirst().cameraMs > PhaseLock.HISTORY_MS) samples.removeFirst();
        if (!active && samples.size() >= ENTER_UPDATES) {
            active = true;
            segmentStartCameraMs = samples.peekFirst().cameraMs;
        }
        if (active && trimStartupStep && !startupDecided
                && cameraMs - segmentStartCameraMs >= STARTUP_EVAL_MS) {
            startupDecided = true;
            if (startupStepState() > 0) {
                while (!samples.isEmpty()
                        && samples.peekFirst().cameraMs - segmentStartCameraMs < STARTUP_CUT_MS) {
                    samples.removeFirst();
                }
            }
        }
    }

    private void expire(double nowMs) {
        if (!samples.isEmpty() && nowMs - samples.peekLast().arrivalMs >= TIMEOUT_MS) clearContact();
    }

    /** Collection progress only. A full history does not guarantee a displayable rate. */
    synchronized int progress() {
        if (!active) return 0;
        double newest = samples.peekLast().cameraMs;
        double spanMs = newest - samples.peekFirst().cameraMs;
        int updates = 0;
        for (java.util.Iterator<Sample> it = samples.descendingIterator(); it.hasNext();) {
            if (newest - it.next().cameraMs > WINDOW_MS) break;
            if (++updates == MIN_UPDATES) break;
        }
        return Math.min(100 * updates / MIN_UPDATES, (int) (100 * spanMs / (1000 * PhaseLock.LOCK_S)));
    }

    synchronized Snapshot snapshot(double nowMs, boolean wantWindow) {
        expire(nowMs);
        Sample[] history = null, win = null;
        if (active && wantWindow && nowMs - samples.peekLast().arrivalMs < 250) {
            history = samples.toArray(new Sample[0]);
            int from = 0;
            while (samples.peekLast().cameraMs - history[from].cameraMs > WINDOW_MS) from++;
            if (history.length - from >= MIN_UPDATES) {
                boolean defer = false;
                if (trimStartupStep && !startupDecided) {
                    int state = startupStepState();
                    if (state < 0) startupDecided = true;
                    else defer = true;
                }
                if (!defer) win = Arrays.copyOfRange(history, from, history.length);
            }
        }
        return new Snapshot(generation, active, nowMs - lastUpdate < TIMEOUT_MS, history, win);
    }

    // Reject a single excursion relative to BOTH neighbors. Never rewrite the
    // archived rows, the timestamps or a sustained step in baseline intensity.
    static boolean isolatedSpike(Sample[] w, int i) {
        if (w.length < 3) return false;
        float a = w[i == 0 ? 2 : i - 1].h0, b = w[i].h0;
        float c = w[i == w.length - 1 ? i - 2 : i + 1].h0;
        return b > 1.75f * Math.max(a, c) || 1.75f * b < Math.min(a, c);
    }

    static boolean canDisplay(SignalProcessor.LafPpgResult r, SignalProcessor.BeliefState belief) {
        return r.interferenceHz == 0 && belief != null && belief.confidence > PhaseLock.SHOW_CONFIDENCE;
    }

    /** Fit the interference on the whole history. Estimate on its newest WINDOW_MS. */
    static SignalProcessor.LafPpgResult estimate(Sample[] history) {
        int n = 0, size = history.length;
        double[] t = new double[size], h0 = new double[size], h5 = new double[size], h6 = new double[size];
        for (int i = 0; i < size; i++) {
            if (isolatedSpike(history, i)) continue;
            Sample s = history[i];
            t[n] = s.cameraMs / 1000.0;
            h0[n] = s.h0;
            h5[n] = s.h5;
            h6[n++] = s.h6;
        }
        if (n - windowStart(t, n) < MIN_UPDATES) return null;
        PhaseLock lock = PhaseLock.fit(Arrays.copyOf(t, n), Arrays.copyOf(h0, n));
        if (lock.locked()) {
            n = lock.kept.length;
            for (int j = 0; j < n; j++) {
                int i = lock.kept[j];
                double scale = Math.exp(-lock.removed[j] / 100);
                t[j] = t[i];
                h0[j] = h0[i] * scale;
                h5[j] = h5[i] * scale;
                h6[j] = h6[i] * scale;
            }
        }
        int from = windowStart(t, n);
        return SignalProcessor.processLafPpg(Arrays.copyOfRange(t, from, n), Arrays.copyOfRange(h0, from, n),
                Arrays.copyOfRange(h5, from, n), Arrays.copyOfRange(h6, from, n), lock);
    }

    private static int windowStart(double[] t, int n) {
        int from = 0;
        while (from < n && t[n - 1] - t[from] > WINDOW_MS / 1000.0) from++;
        return from;
    }

    /**
     * Display-only causal smoother for consecutive high-confidence filtered BPM estimates.
     * Keeps PhaseLock.Tracker posterior states untouched and never fills hidden windows.
     */
    static final class DisplaySmoother {
        static final double MAX_GAP_S = 1.5;
        static final double MAX_STEP_BPM = 3.0;
        static final double TAU_S = 2.0;

        private double prevEndS = Double.NaN;
        private double prevBpm = Double.NaN;
        private double lastEndS = Double.NaN;
        private double lastBpm = Double.NaN;

        void reset() {
            prevEndS = Double.NaN;
            prevBpm = Double.NaN;
            lastEndS = Double.NaN;
            lastBpm = Double.NaN;
        }

        double update(SignalProcessor.LafPpgResult result, SignalProcessor.BeliefState belief) {
            boolean show = result != null && canDisplay(result, belief);
            return update(show ? belief.hrMeanBpm : Double.NaN,
                    show ? result.evidenceEndS : Double.NaN,
                    show && result.recoveredHz > 0,
                    show);
        }

        double update(double rawBpm, double evidenceEndS, boolean filtered, boolean displayable) {
            if (!displayable || !Double.isFinite(rawBpm)) {
                reset();
                return Double.NaN;
            }
            if (!filtered || !Double.isFinite(evidenceEndS)) {
                reset();
                return rawBpm;
            }
            if (Double.isFinite(lastEndS) && evidenceEndS < lastEndS) {
                prevEndS = Double.NaN;
                prevBpm = Double.NaN;
                lastEndS = evidenceEndS;
                lastBpm = rawBpm;
                return rawBpm;
            }
            if (Double.isFinite(lastEndS) && evidenceEndS == lastEndS) {
                double out = smoothStep(prevEndS, prevBpm, evidenceEndS, rawBpm);
                lastBpm = out;
                return out;
            }
            double baseEndS = lastEndS, baseBpm = lastBpm;
            double out = smoothStep(baseEndS, baseBpm, evidenceEndS, rawBpm);
            prevEndS = baseEndS;
            prevBpm = baseBpm;
            lastEndS = evidenceEndS;
            lastBpm = out;
            return out;
        }

        private static double smoothStep(double baseEndS, double baseBpm, double endS, double rawBpm) {
            if (Double.isFinite(baseEndS) && Double.isFinite(baseBpm)) {
                double dt = endS - baseEndS;
                if (dt > 0.0 && dt <= MAX_GAP_S && Math.abs(rawBpm - baseBpm) <= MAX_STEP_BPM) {
                    return baseBpm + (1.0 - Math.exp(-dt / TAU_S)) * (rawBpm - baseBpm);
                }
            }
            return rawBpm;
        }
    }

    /** Callbacks from LiveController to the UI and estimate log (no Android dependency). */
    interface LiveSink {
        void onNoSignal();
        void onContactTick(boolean contact, boolean fresh, double nowMs);
        void onClearReading();
        double onResult(SignalProcessor.LafPpgResult result, SignalProcessor.BeliefState belief, double displayBpm);
        void onRecord(LiveRecord record);
        void onScheduleExpiry(long deadlineMs);
        void onCancelExpiry();
    }

    /** Immutable token scoping one in-flight DSP attempt to a run, stage and contact generation. */
    static final class Attempt {
        final int runId, stageIdx, generation;
        final double dispatchMs;
        final Sample[] history, window;

        Attempt(int runId, int stageIdx, int generation, double dispatchMs, Sample[] history, Sample[] window) {
            this.runId = runId;
            this.stageIdx = stageIdx;
            this.generation = generation;
            this.dispatchMs = dispatchMs;
            this.history = history;
            this.window = window;
        }
    }

    /** One liveEstimates record produced by LiveController. */
    static final class LiveRecord {
        final double monoMs;
        final int stageIdx;
        final boolean contact;
        final boolean hasWindow;
        final double startArrivalMs, endArrivalMs;
        final int updates;
        final boolean hasResult;
        final double shownBpm;
        final double sqi;
        final double interferenceHz, recoveredHz;
        final boolean late;
        final String reason;
        final double confidence, gridRmsMs;
        final double dispatchMs, dspStartMs, dspEndMs;

        LiveRecord(double monoMs, int stageIdx, Snapshot snap, Attempt attempt, double dspStartMs, double dspEndMs,
                   SignalProcessor.LafPpgResult result, SignalProcessor.BeliefState belief, double shownBpm, boolean late) {
            this.monoMs = monoMs;
            this.stageIdx = stageIdx;
            contact = snap.contact;
            hasWindow = attempt != null;
            updates = hasWindow ? attempt.window.length : 0;
            startArrivalMs = hasWindow ? attempt.window[0].arrivalMs : Double.NaN;
            endArrivalMs = hasWindow ? attempt.window[updates - 1].arrivalMs : Double.NaN;
            dispatchMs = hasWindow ? attempt.dispatchMs : Double.NaN;
            this.dspStartMs = dspStartMs;
            this.dspEndMs = dspEndMs;
            hasResult = result != null;
            this.shownBpm = shownBpm;
            sqi = hasResult ? result.sqi : Double.NaN;
            interferenceHz = hasResult ? result.interferenceHz : 0;
            recoveredHz = hasResult ? result.recoveredHz : 0;
            gridRmsMs = hasResult ? result.gridRmsMs : Double.NaN;
            confidence = belief == null ? Double.NaN : belief.confidence;
            this.late = late;
            if (late) reason = "late";
            else if (!contact) reason = snap.fresh ? "no_contact" : "no_data";
            else if (!hasResult) reason = "collecting";
            else if (result.warmingUp) reason = "warmup";
            else if (interferenceHz > 0) reason = "interference";
            else reason = Double.isFinite(shownBpm) ? "shown" : "low_confidence";
        }
    }

    /**
     * Pure-Java coordinator for live display freshness, attempt scoping, HMM tracking and liveEstimates.
     * Keeps displayed-reading freshness separate from PhaseLock.Tracker pulse-evidence history.
     */
    static final class LiveController {
        private final ContactWindow contact;
        private final PhaseLock.Tracker tracker;
        private final DisplaySmoother smoother;
        private final LiveSink sink;
        private boolean running;
        private int runId;
        private int currentStageIdx;
        private int visibleGeneration = -1;
        // One DSP worker. Keep it occupied across segment changes until its callback arrives.
        private Attempt inFlight;
        private double displayedSampleArrivalMs = Double.NaN;
        private boolean bpmVisible;
        private int busyTicks, expiryCount;

        LiveController(ContactWindow contact, PhaseLock.Tracker tracker, LiveSink sink) {
            this(contact, tracker, new DisplaySmoother(), sink);
        }

        LiveController(ContactWindow contact, PhaseLock.Tracker tracker, DisplaySmoother smoother, LiveSink sink) {
            this.contact = contact;
            this.tracker = tracker;
            this.smoother = smoother;
            this.sink = sink;
        }

        void start(int runId) {
            this.running = true;
            this.runId = runId;
            this.currentStageIdx = 0;
            this.visibleGeneration = -1;
            busyTicks = expiryCount = 0;
            tracker.reset();
            cancelDisplay();
        }

        void stop() {
            this.running = false;
            cancelDisplay();
        }

        boolean isBusy() {
            return inFlight != null;
        }

        int busyTicks() {
            return busyTicks;
        }

        int expiryCount() {
            return expiryCount;
        }

        double displayedSampleArrivalMs() {
            return displayedSampleArrivalMs;
        }

        private void resetSegment(int generation, int stageIdx) {
            visibleGeneration = generation;
            currentStageIdx = stageIdx;
            tracker.reset();
            cancelDisplay();
            sink.onNoSignal();
        }

        private void cancelDisplay() {
            displayedSampleArrivalMs = Double.NaN;
            bpmVisible = false;
            smoother.reset();
            sink.onCancelExpiry();
        }

        private void clearDisplayed() {
            smoother.reset();
            if (Double.isNaN(displayedSampleArrivalMs)) return;
            cancelDisplay();
            sink.onClearReading();
        }

        // Count actual UI clears of a visible BPM due to age while contact is retained.
        private void expireDisplayed() {
            if (bpmVisible) expiryCount++;
            clearDisplayed();
        }

        private void scheduleExpiry() {
            sink.onCancelExpiry();
            sink.onScheduleExpiry((long) Math.ceil(displayedSampleArrivalMs + TIMEOUT_MS));
        }

        /** Enforce monotonic display expiry even while a DSP worker is busy. */
        void onExpiryTimer(double nowMs, int stageIdx) {
            if (!running || Double.isNaN(displayedSampleArrivalMs)) return;
            Snapshot snap = contact.snapshot(nowMs, false);
            if (!snap.contact || visibleGeneration != snap.generation || currentStageIdx != stageIdx) {
                resetSegment(snap.generation, stageIdx);
            } else if (nowMs - displayedSampleArrivalMs >= TIMEOUT_MS) {
                expireDisplayed();
            } else {
                scheduleExpiry();
            }
        }

        /**
         * Run one UI tick at monotonic time nowMs.
         * Returns an Attempt to run off the UI thread, or null if busy or no window is ready.
         */
        Attempt tick(double nowMs, int stageIdx) {
            if (!running) return null;
            Snapshot snap = contact.snapshot(nowMs, !isBusy());
            if (visibleGeneration != snap.generation || currentStageIdx != stageIdx) {
                resetSegment(snap.generation, stageIdx);
            }
            sink.onContactTick(snap.contact, snap.fresh, nowMs);
            if (nowMs - displayedSampleArrivalMs >= TIMEOUT_MS) expireDisplayed();
            if (isBusy()) {
                busyTicks++;
                return null;
            }
            if (snap.window == null) {
                clearDisplayed();
                sink.onRecord(new LiveRecord(nowMs, stageIdx, snap, null, Double.NaN, Double.NaN,
                        null, null, Double.NaN, false));
                return null;
            }
            inFlight = new Attempt(runId, stageIdx, snap.generation, nowMs, snap.history, snap.window);
            return inFlight;
        }

        /** Replay may have only the logged UI completion, without worker timestamps. */
        void complete(Attempt attempt, SignalProcessor.LafPpgResult res, double finishedMs, int activeStageIdx) {
            complete(attempt, res, finishedMs, activeStageIdx, Double.NaN, Double.NaN);
        }

        /** All timing inputs use the same elapsed-realtime clock as the capture callback. */
        void complete(Attempt attempt, SignalProcessor.LafPpgResult res, double finishedMs, int activeStageIdx,
                      double dspStartMs, double dspEndMs) {
            if (attempt == null || attempt != inFlight) return;
            inFlight = null;
            if (!running || attempt.runId != runId || attempt.stageIdx != activeStageIdx) return;
            Snapshot snap = contact.snapshot(finishedMs, false);
            if (attempt.generation != snap.generation) return;
            if (visibleGeneration != snap.generation || currentStageIdx != activeStageIdx) {
                resetSegment(snap.generation, activeStageIdx);
                return;
            }
            if (!snap.contact) return;
            if (finishedMs - displayedSampleArrivalMs >= TIMEOUT_MS) smoother.reset();

            Sample[] win = attempt.window;
            double winEnd = win[win.length - 1].arrivalMs;
            boolean late = finishedMs - winEnd >= TIMEOUT_MS;

            if (res != null && res.interferenceHz > 0) {
                tracker.reset();
                smoother.reset();
            }
            if (late) {
                smoother.reset();
                if (finishedMs - displayedSampleArrivalMs >= TIMEOUT_MS) expireDisplayed();
                sink.onRecord(new LiveRecord(finishedMs, attempt.stageIdx, snap, attempt, dspStartMs, dspEndMs,
                        null, null, Double.NaN, true));
                return;
            }

            double shown = Double.NaN;
            SignalProcessor.BeliefState bs = null;
            if (res != null) {
                if (res.interferenceHz == 0 && res.evidence != null) {
                    bs = tracker.update(res.evidenceStartS, res.evidenceEndS, res.evidence);
                }
                double displayBpm = smoother.update(res, bs);
                shown = sink.onResult(res, bs, displayBpm);
                bpmVisible = Double.isFinite(shown);
                if (!bpmVisible) smoother.reset();
                displayedSampleArrivalMs = winEnd;
                scheduleExpiry();
            } else {
                clearDisplayed();
            }
            sink.onRecord(new LiveRecord(finishedMs, attempt.stageIdx, snap, attempt, dspStartMs, dspEndMs,
                    res, bs, shown, false));
        }
    }
}
