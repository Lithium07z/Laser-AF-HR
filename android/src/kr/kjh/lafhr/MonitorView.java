package kr.kjh.lafhr;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.os.SystemClock;
import android.text.Layout;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.Locale;

/** Presentation of one capture. The activity owns camera state and original wire identifiers. */
final class MonitorView extends LinearLayout {
    private static final int NAVY = 0xff10255b, PAPER = 0xfff6f8fd;
    private static final int INK = 0xff14274b, BLUE = 0xff2354d8, MUTED = 0xff566a88;
    private static final int CYAN = 0xff54e3f1, HAZE = 0xffc0d4fa, WHITE = Color.WHITE;
    private static final int FILL = LayoutParams.MATCH_PARENT, WRAP = LayoutParams.WRAP_CONTENT;
    private static final int LOG = 0, CLOCK = 1, FRAMES = 2, FOCUS = 3, DOWN = 4, PLAY = 5, STOP = 6, GLOBE = 7;
    private static final int[] NO_BEATS = new int[0];
    private final MainActivity host;
    private final boolean compact;
    private final String[] modes, focus;
    private final LinearLayout guide, scope, action, language;
    private final TextView title, detail, bpm, quality, state, timer, actionText, info, events;
    private final TextView[] numbers = new TextView[3], values = new TextView[3];
    private final LinearLayout[] controls = new LinearLayout[3];
    private final ArrayDeque<String> messages = new ArrayDeque<>();
    private final Glyph actionIcon;
    private final Trace trace;
    private final Trace raw;
    private final View target, intervals;
    private final TextView finished, historyButton, checkButton, optionsButton;
    private final boolean knownLayout = Build.MODEL.startsWith("SM-S928");
    private final View fill;
    private final LinearLayout track;
    private final ScrollView scroll;
    private boolean signalVisible, preparing;
    private String sensorInfo = "";
    private String telemetry = "";
    private int currentStage = -1;

    MonitorView(MainActivity activity) {
        super(activity);
        host = activity;
        compact = getResources().getConfiguration().screenWidthDp < 360;
        modes = getResources().getStringArray(R.array.capture_modes);
        focus = getResources().getStringArray(R.array.focus_modes);
        setOrientation(VERTICAL);
        setBackgroundColor(PAPER);
        scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        addView(scroll, new LayoutParams(FILL, 0, 1));
        LinearLayout body = column();
        body.setBackgroundColor(NAVY);
        scroll.addView(body, FILL, WRAP);

        LinearLayout header = row();
        header.setPadding(dp(21), dp(5), dp(12), dp(4));
        header.addView(new Glyph(host, FOCUS, WHITE), dp(27), dp(27));
        TextView brand = label(host.getApplicationInfo().loadLabel(host.getPackageManager()), 21, WHITE, true);
        brand.setLetterSpacing(-.035f);
        brand.setPadding(dp(9), 0, 0, 0);
        brand.setMaxLines(1);
        brand.setAutoSizeTextTypeUniformWithConfiguration(14, 21, 1, TypedValue.COMPLEX_UNIT_SP);
        header.addView(brand, wide());
        language = row();
        language.setGravity(Gravity.CENTER);
        language.setContentDescription(host.getString(R.string.language));
        language.setTooltipText(host.getString(R.string.language));
        language.addView(new Glyph(host, GLOBE, HAZE), dp(22), dp(22));
        clickable(language, 0, 14, v -> AppLanguage.choose(host));
        header.addView(language, dp(48), dp(48));
        LinearLayout log = row();
        log.setGravity(Gravity.CENTER);
        log.setPadding(dp(10), 0, dp(10), 0);
        log.setMinimumHeight(dp(48));
        log.addView(new Glyph(host, LOG, HAZE), dp(19), dp(19));
        TextView logTitle = label(host.getString(R.string.log), 14, WHITE, false);
        logTitle.setPadding(dp(6), 0, 0, 0);
        log.addView(logTitle);
        clickable(log, 0, 14, v -> diagnostics());
        header.addView(log);
        body.addView(header, FILL, WRAP);

        // Both views occupy the same instrument area. There is no synthetic trace at rest.
        int hero = dp(compact ? 198 : 222);
        guide = row();
        guide.setMinimumHeight(hero);
        target = knownLayout ? new SensorGuide(host) : new Glyph(host, FOCUS, CYAN);
        target.setPadding(dp(15), dp(15), dp(15), dp(15));
        guide.addView(target, new LayoutParams(0, hero, .48f));
        LinearLayout instructions = column();
        instructions.setPadding(dp(6), dp(16), dp(12), dp(14));
        title = label("", compact ? 20 : 23, WHITE, true);
        title.setLineSpacing(dp(2), 1f);
        title.setLetterSpacing(-.035f);
        instructions.addView(title);
        detail = label("", 14, HAZE, false);
        detail.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED);
        detail.setPadding(0, dp(12), 0, 0);
        detail.setLineSpacing(dp(2), 1f);
        instructions.addView(detail);
        guide.addView(instructions, new LayoutParams(0, WRAP, .52f));
        body.addView(guide, FILL, WRAP);

        scope = column();
        scope.setMinimumHeight(hero);
        LinearLayout reading = row();
        reading.setPadding(dp(22), 0, dp(22), 0);
        reading.setGravity(Gravity.BOTTOM);
        bpm = label("—", compact ? 48 : 60, WHITE, true);
        bpm.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        bpm.setLetterSpacing(-.045f);
        bpm.setMaxLines(1);
        bpm.setAutoSizeTextTypeUniformWithConfiguration(26, compact ? 48 : 60, 1, TypedValue.COMPLEX_UNIT_SP);
        TextView unit = label("bpm", 17, HAZE, false);
        unit.setPadding(dp(7), 0, 0, dp(7));
        quality = label("", 14, CYAN, true);
        quality.setGravity(Gravity.END);
        quality.setPadding(dp(6), 0, 0, dp(7));
        reading.addView(bpm, new LayoutParams(WRAP, dp(74)));
        reading.addView(unit);
        reading.addView(quality, wide());
        scope.addView(reading, FILL, WRAP);
        trace = new Trace(host);
        scope.addView(trace, FILL, hero - dp(74));
        body.addView(scope, FILL, WRAP);

        LinearLayout sheet = column();
        GradientDrawable surface = rounded(PAPER, 0);
        float r = dp(24);
        surface.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        sheet.setBackground(surface);
        sheet.setPadding(dp(21), dp(20), dp(21), dp(6));
        body.addView(sheet, new LayoutParams(FILL, WRAP, 1));

        LinearLayout status = row();
        state = label("", 15, INK, true);
        state.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(state, wide());
        timer = label("", 14, MUTED, true);
        timer.setFontFeatureSettings("tnum");
        timer.setPadding(dp(8), 0, 0, 0);
        status.addView(timer);
        sheet.addView(status);
        track = row();
        track.setBackground(rounded(0xffdae3f3, 2));
        fill = new View(host);
        fill.setBackground(rounded(BLUE, 2));
        track.addView(fill, 0, FILL);
        LayoutParams trackSize = new LayoutParams(FILL, dp(4));
        trackSize.topMargin = dp(12);
        sheet.addView(track, trackSize);
        LinearLayout intervals = row();
        this.intervals = intervals;
        intervals.setPadding(0, dp(20), 0, dp(20));
        String[] names = {"IBI", "RMSSD", "SDNN"};
        for (int i = 0; i < 3; i++) {
            LinearLayout stat = column();
            stat.setGravity(Gravity.CENTER);
            stat.addView(label(names[i], 13, MUTED, true), WRAP, WRAP);
            LinearLayout value = row();
            value.setPadding(0, dp(5), 0, 0);
            numbers[i] = label("—", compact ? 20 : 23, INK, true);
            numbers[i].setFontFeatureSettings("tnum");
            value.addView(numbers[i]);
            value.addView(label(" ms", 13, MUTED, false));
            stat.addView(value, WRAP, WRAP);
            if (i > 0) intervals.addView(line(), dp(1), dp(32));
            intervals.addView(stat, wide());
        }
        sheet.addView(intervals);
        finished = label("", 15, INK, false);
        finished.setPadding(0, dp(14), 0, dp(14));
        finished.setLineSpacing(dp(4), 1);
        finished.setVisibility(GONE);
        sheet.addView(finished, FILL, WRAP);
        sheet.addView(line(), FILL, dp(1));

        TextView settings = label(host.getString(R.string.settings), 18, INK, true);
        settings.setPadding(0, dp(20), 0, dp(6));
        sheet.addView(settings);
        String[] fields = getResources().getStringArray(R.array.setting_labels);
        for (int i = 0; i < 3; i++) {
            final int index = i;
            LinearLayout item = controls[i] = row();
            item.setMinimumHeight(dp(compact ? 51 : 56));
            item.setPadding(0, dp(6), 0, dp(6));
            item.addView(new Glyph(host, CLOCK + i, MUTED), dp(21), dp(21));
            TextView field = label(fields[i], 15, INK, false);
            field.setPadding(dp(11), 0, dp(3), 0);
            item.addView(field, new LayoutParams(0, WRAP, .83f));
            values[i] = label("", 15, BLUE, true);
            values[i].setGravity(Gravity.END);
            values[i].setPadding(0, 0, dp(6), 0);
            item.addView(values[i], wide());
            item.addView(new Glyph(host, DOWN, MUTED), dp(18), dp(18));
            clickable(item, 0, 10, v -> choose(index, fields[index]));
            sheet.addView(item);
        }

        sheet.addView(line(), FILL, dp(1));
        LinearLayout tools = row();
        checkButton = tool(R.string.diagnostic, v -> host.startDiagnostic());
        historyButton = tool(R.string.history, v -> host.history());
        optionsButton = tool(R.string.options, v -> options());
        tools.addView(checkButton, wide());
        tools.addView(historyButton, wide());
        tools.addView(optionsButton, wide());
        sheet.addView(tools, FILL, WRAP);

        action = row();
        action.setGravity(Gravity.CENTER);
        action.setMinimumHeight(dp(58));
        action.setPadding(dp(10), dp(10), dp(10), dp(10));
        actionIcon = new Glyph(host, PLAY, WHITE);
        action.addView(actionIcon, dp(21), dp(21));
        actionText = label("", 18, WHITE, true);
        actionText.setPadding(dp(8), 0, 0, 0);
        action.addView(actionText);
        LayoutParams primary = new LayoutParams(FILL, WRAP);
        primary.setMargins(dp(20), dp(10), dp(20), dp(16));
        addView(action, primary);

        info = label("", 14, INK, false);
        raw = new Trace(host);
        raw.setBackground(rounded(NAVY, 12));
        events = label("", 13, MUTED, false);
        events.setTextIsSelectable(true);
        noSignal();
        settings();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LayoutParams wide() { return new LayoutParams(0, WRAP, 1); }
    private LinearLayout column() {
        LinearLayout view = new LinearLayout(host);
        view.setOrientation(VERTICAL);
        return view;
    }
    private LinearLayout row() {
        LinearLayout view = new LinearLayout(host);
        view.setOrientation(HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setBaselineAligned(false);
        return view;
    }
    private TextView label(CharSequence value, int sp, int color, boolean bold) {
        TextView text = new TextView(host);
        text.setText(value);
        text.setTextColor(color);
        text.setTextSize(sp);
        text.setIncludeFontPadding(false);
        text.setTypeface(Typeface.create(Typeface.SANS_SERIF, bold ? 650 : 400, false));
        return text;
    }
    private View line() {
        View line = new View(host);
        line.setBackgroundColor(0xffdbe3f0);
        return line;
    }
    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }
    private void clickable(LinearLayout item, int color, int radius, OnClickListener click) {
        item.setBackground(new RippleDrawable(ColorStateList.valueOf(color == 0 ? 0x405286ce : 0x38ffffff),
                rounded(color, radius), rounded(WHITE, radius)));
        item.setFocusable(true);
        item.setScreenReaderFocusable(true);
        item.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View v, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(v, info);
                info.setClassName(Button.class.getName());
            }
        });
        item.setOnClickListener(click);
    }

    private TextView tool(int name, OnClickListener click) {
        TextView tool = label(host.getString(name), 14, BLUE, true);
        tool.setGravity(Gravity.CENTER);
        tool.setMinimumHeight(dp(48));
        tool.setBackground(new RippleDrawable(ColorStateList.valueOf(0x305286ce), null, rounded(WHITE, 10)));
        tool.setOnClickListener(click);
        tool.setFocusable(true);
        return tool;
    }

    private void options() {
        boolean[] flags = {host.lowPower, host.autoUpload, host.completionHaptic};
        String[] labels = {host.getString(R.string.low_power), host.getString(R.string.auto_upload),
                host.getString(R.string.feedback)};
        new AlertDialog.Builder(host).setTitle(R.string.options)
                .setMultiChoiceItems(labels, flags, (d, i, selected) -> flags[i] = selected)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, (d, i) -> host.preferences(flags[0], flags[1], flags[2])).show();
    }

    private String[] rates() {
        String[] options = new String[host.fpsRanges.size()];
        for (int i = 0; i < options.length; i++) options[i] = MainActivity.fpsLabel(host.fpsRanges.get(i)) + " fps";
        return options;
    }

    private void choose(int field, String name) {
        if (host.running) return;
        String[] available = new String[host.afChoices.size()];
        for (int i = 0; i < available.length; i++) available[i] = focus[host.afChoices.get(i)];
        String[] items = field == 0 ? modes : field == 1 ? rates() : available;
        int selected = field == 0 ? host.modeIdx : field == 1 ? host.fpsIdx : host.afChoices.indexOf(host.afIdx);
        new AlertDialog.Builder(host)
                .setTitle(name)
                .setSingleChoiceItems(items, selected, (dialog, position) -> {
                    host.choose(field, position);
                    dialog.dismiss();
                    settings();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    void settings() {
        updateControls(true);
    }

    private void updateControls(boolean reset) {
        boolean running = host.running;
        for (TextView button : new TextView[]{historyButton, optionsButton, checkButton}) {
            button.setEnabled(!running);
            button.setAlpha(running ? .45f : 1f);
        }
        language.setEnabled(!running);
        language.setAlpha(running ? .45f : 1f);
        String mode = MainActivity.MODES[host.modeIdx];
        boolean sweepFps = "SWEEP_FPS".equals(mode), sweepAf = "SWEEP_AF".equals(mode);
        boolean available = !host.camIds.isEmpty() && !host.fpsRanges.isEmpty() && !host.afChoices.isEmpty();
        String all = host.getString(R.string.sweep);
        values[0].setText(modes[host.modeIdx]);
        values[1].setText(available ? (sweepFps ? all : rates()[host.fpsIdx]) : "—");
        values[2].setText(sweepAf ? all : focus[host.afIdx]);
        for (int i = 0; i < 3; i++) {
            boolean locked = running || (i == 1 && (sweepFps || !available)) || (i == 2 && (sweepAf || !available));
            controls[i].setEnabled(!locked);
            controls[i].getChildAt(3).setVisibility(locked ? INVISIBLE : VISIBLE);
            values[i].setTextColor(locked ? MUTED : BLUE);
        }
        actionIcon.kind = running ? STOP : PLAY;
        actionIcon.invalidate();
        actionText.setText(running ? host.getString(R.string.stop) : host.getString(R.string.start));
        clickable(action, running ? 0xffb9344d : BLUE, 18,
                v -> {
                    if (host.running) host.stopRun(true);
                    else if (host.isLumaMode()) new AlertDialog.Builder(host)
                            .setTitle(R.string.experiment).setMessage(R.string.luma_consent)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.start, (d, i) -> host.startRun()).show();
                    else host.startRun();
                });
        int duration = 0;
        if (available) {
            for (MainActivity.StageSpec st : host.buildStagePlan()) duration += st.durationSec;
        }
        boolean nothingToCompare = available && sweepFps && duration == 0;
        // Without camera access Start asks for it again.
        boolean allowed = host.cameraAllowed();
        action.setEnabled(running || !allowed || available && !nothingToCompare);
        action.setAlpha(action.isEnabled() ? 1f : .55f);
        if (!running && reset) {
            state.setText(!allowed ? R.string.allow_camera : !available ? R.string.no_camera
                    : nothingToCompare ? R.string.no_fixed_fps : R.string.ready);
            timer.setText(duration == 0 ? "00:00" : "00:00 / " + clock(duration));
            progress(0);
            finished.setVisibility(GONE);
            intervals.setVisibility(host.isLumaMode() ? GONE : VISIBLE);
            noSignal();
        }
    }

    private String clock(int seconds) {
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private void progress(float fraction) {
        LayoutParams p = (LayoutParams) fill.getLayoutParams();
        int width = Math.round(track.getWidth() * Math.min(1, fraction));
        if (p.width != width) {
            p.width = width;
            fill.setLayoutParams(p);
        }
    }

    void started() {
        currentStage = -1;
        finished.setVisibility(GONE);
        intervals.setVisibility(host.isLumaMode() ? GONE : VISIBLE);
        scroll.scrollTo(0, 0);
        settings();
        noSignal();
        state.setText(host.getString(R.string.opening));
        progress(0);
    }

    void noSignal() {
        signalVisible = preparing = false;
        guide.setVisibility(VISIBLE);
        scope.setVisibility(GONE);
        boolean pixels = host.isLumaMode() && !host.probing;
        target.setVisibility(!pixels && knownLayout ? VISIBLE : GONE);
        guide.setPadding(pixels || !knownLayout ? dp(18) : 0, 0, 0, 0);
        title.setText(pixels ? R.string.luma_title : R.string.guide_title);
        detail.setText(pixels ? R.string.luma_guide : knownLayout ? R.string.guide_detail : R.string.generic_guide);
        bpm.setText("—");
        quality.setText("");
        for (TextView number : numbers) number.setText("—");
        trace.set(null, NO_BEATS);
        sensorInfo = "";
        telemetry = "";
        info.setText("");
    }

    void tick(boolean contact, boolean hasData, float h0, int dist) {
        if (host.stageStartMs == 0 || host.currentStageIdx >= host.stages.size()) return;
        int idx = host.currentStageIdx;
        MainActivity.StageSpec st = host.stages.get(idx);
        if (currentStage != idx) {
            currentStage = idx;
            noSignal();
        }
        float elapsed = Math.max(0, SystemClock.elapsedRealtime() - host.stageStartMs) / 1000f;
        int duration = st.durationSec;
        int before = 0, total = 0;
        for (int i = 0; i < host.stages.size(); i++) {
            int sec = host.stages.get(i).durationSec;
            if (i < idx) before += sec;
            total += sec;
        }
        float current = before + (duration > 0 ? Math.min(duration, elapsed) : elapsed);
        timer.setText(clock((int) current) + (total == 0 ? "" : " / " + clock(total)));
        progress(total > 0 ? current / total : 0);
        if (!contact && signalVisible) noSignal();
        if (contact && !signalVisible) {
            signalVisible = true;
            guide.setVisibility(GONE);
            scope.setVisibility(VISIBLE);
            collecting();
        }
        int problem = !contact && elapsed >= 4 ? host.captureProblem() : 0;
        String status;
        if (problem != 0) {
            status = host.getString(problem);
        } else if (host.stages.size() > 1) {
            status = host.getString(R.string.stage) + " " + (idx + 1) + "/" + host.stages.size()
                    + "  " + ("SWEEP_AF".equals(MainActivity.MODES[host.modeIdx])
                    ? focus[MainActivity.focusIndex(st.afCode)] : MainActivity.fpsLabel(st.fps) + " fps");
        } else if (contact) {
            status = duration > 0 ? host.getString(R.string.recording) : host.getString(R.string.live);
        } else if (!hasData && elapsed >= 4) {
            status = host.getString(R.string.no_sensor_data);
        } else if (hasData && !host.isLumaMode() && dist > 30) {
            status = host.getString(R.string.nearer);
        } else if (hasData && !host.isLumaMode() && dist < 0) {
            status = host.getString(R.string.no_depth);
        } else {
            status = host.getString(R.string.waiting_contact);
        }
        if (!state.getText().toString().equals(status)) state.setText(status);
        if (host.isLumaMode()) return;
        if (raw.isAttachedToWindow()) raw.set(host.rawSignal(), NO_BEATS);
        if (preparing) showProgress();
        sensorInfo = String.format(Locale.US,
                "LAF   %s     h0   %.0f\n%s   %.1f Hz     HRM   %.2f Hz\n",
                dist >= 0 ? dist + " mm" : "—", h0, host.getString(R.string.camera), host.cameraHz(), hasData ? host.liveHrmHz : 0.0);
        info.setText(sensorInfo + telemetry);
    }

    private void showProgress() {
        int progress = host.contact.progress();
        if (host.isLumaMode()) quality.setText(R.string.collecting);
        else if (progress < 100) quality.setText(host.getString(R.string.prepare, progress));
        else quality.setText(R.string.uncertain);
    }

    void collecting() {
        bpm.setText("—");
        preparing = true;
        showProgress();
        for (TextView number : numbers) number.setText("—");
        trace.set(null, NO_BEATS);
        telemetry = "";
        info.setText(sensorInfo);
    }

    double result(SignalProcessor.LafPpgResult res, SignalProcessor.BeliefState belief, double displayBpm) {
        if (!signalVisible) return Double.NaN;
        double uncBpm = (belief != null && Double.isFinite(belief.sigmaBpm)) ? belief.sigmaBpm : res.sigmaBpm;
        boolean showBpm = ContactWindow.canDisplay(res, belief) && Double.isFinite(displayBpm);
        bpm.setText(showBpm ? String.format(Locale.US, "%.1f", displayBpm) : "—");
        String level = res.sqi >= 0.75 ? host.getString(R.string.quality_excellent) :
                res.sqi >= 0.52 ? host.getString(R.string.quality_good) :
                res.sqi >= 0.30 ? host.getString(R.string.quality_fair) : host.getString(R.string.quality_weak);
        // Too little history is not interference. Keep one message until the history is long enough.
        preparing = res.warmingUp || !showBpm && res.interferenceHz == 0 && host.contact.progress() < 100;
        if (preparing) showProgress();
        else if (res.interferenceHz > 0) quality.setText(R.string.interference);
        else if (!showBpm) quality.setText(R.string.uncertain);
        else if (res.recoveredHz > 0) quality.setText(R.string.filtered);
        else quality.setText(String.format(Locale.US, "%s\nSQI %d%% · SNR %.0f",
                level, Math.round(res.sqi * 100.0), res.snr));
        boolean showIntervals = showBpm && res.recoveredHz == 0 && res.sqi >= 0.30;
        double[] ms = {res.meanIbiMs, res.rmssdMs, res.sdnnMs};
        for (int i = 0; i < ms.length; i++) {
            numbers[i].setText(showIntervals && Double.isFinite(ms[i]) ? String.format(Locale.US, "%.0f", ms[i]) : "—");
        }
        telemetry = String.format(Locale.US,
                "SQI   %d%%     ±%.1f bpm     SNR   %.1f\nTSQI   %.2f     RSQI   %.2f     ACF   %.2f\nAC/DC   %.2f%%     fc   %.3f Hz\n%s   %.2f Hz     %s   %d",
                Math.round(res.sqi * 100.0), uncBpm, res.snr,
                res.tsqi, res.rsqi, res.acfQuality,
                res.acDcPct, res.fcHz,
                host.getString(R.string.grid), res.fsLattice, host.getString(R.string.beats), res.beatCount);
        if (!showIntervals) {
            telemetry = String.format(Locale.US, "AC/DC   %.2f%%     fc   %.3f Hz\n%s   %.2f Hz",
                    res.acDcPct, res.fcHz, host.getString(R.string.grid), res.fsLattice);
        }
        double spacing = Math.max(res.interferenceHz, res.recoveredHz);
        if (Double.isFinite(res.gridRmsMs)) telemetry += String.format(Locale.US, "\nGrid RMS   %.2f ms", res.gridRmsMs);
        if (spacing > 0) telemetry += String.format(Locale.US, "\nΔf   %.3f Hz", spacing);
        info.setText(sensorInfo + telemetry);
        trace.set(res.wave, showIntervals ? res.beatIndices : NO_BEATS);
        return showBpm ? displayBpm : Double.NaN;
    }

    void completed() {
        if (host.completionHaptic) action.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        int total = 0;
        for (MainActivity.StageSpec st : host.stages) total += st.durationSec;
        timer.setText(clock(total) + " / " + clock(total));
        progress(1);
    }

    void stopped(int rows, boolean save) {
        noSignal();
        updateControls(false);
        if (save && rows > 60) {
            state.setText(host.getString(R.string.saving));
        } else {
            state.setText(host.getString(R.string.too_few));
        }
    }

    void summary(Recording entry) {
        intervals.setVisibility(GONE);
        int scope = host.isLumaMode() ? R.string.experiment : "LIVE".equals(entry.mode) ? R.string.live_tail : 0;
        finished.setText(entry.title(host) + (scope == 0 ? "" : "\n" + host.getString(scope)));
        finished.setVisibility(VISIBLE);
        title.setText(R.string.final_summary);
        detail.setText(entry.summary(host));
        target.setVisibility(GONE);
        guide.setPadding(dp(18), 0, 0, 0);
        scroll.scrollTo(0, 0);
    }

    void lumaTick(LumaEstimator.Sample[] samples, double span, LumaEstimator.Sample last) {
        tick(samples.length > 0, last != null && SystemClock.elapsedRealtime() - last.arrivalMs < 550, 0, -1);
        if (raw.isAttachedToWindow()) {
            float[] values = new float[samples.length];
            for (int i = 0; i < values.length; i++) values[i] = (float) samples[i].y;
            raw.set(values, NO_BEATS);
        }
        if (samples.length > 0 && span < LumaEstimator.MIN_MS) {
            collecting();
            quality.setText(host.getString(R.string.prepare, (int) (100 * span / LumaEstimator.MIN_MS)));
        }
        if (last != null) {
            sensorInfo = String.format(Locale.US, "Y   %.1f     Cr   %.1f     %.1f fps\n", last.y, last.cr, host.cameraHz());
            info.setText(sensorInfo);
        }
    }

    void lumaResult(LumaEstimator.Result result) {
        if (result == null) { collecting(); return; }
        boolean shown = Double.isFinite(result.bpm);
        bpm.setText(shown ? String.format(Locale.US, "%.0f", result.bpm) : "—");
        quality.setText(shown ? R.string.experiment : R.string.uncertain);
        trace.set(result.wave, NO_BEATS);
    }

    void showHistory(Recording.History history) {
        ScrollView wrap = new ScrollView(host);
        LinearLayout body = column();
        body.setPadding(dp(22), dp(8), dp(22), dp(10));
        if (history.entries.isEmpty()) body.addView(label(host.getString(R.string.history_empty), 15, MUTED, false));
        if (history.unreadable > 0) body.addView(label(host.getString(R.string.skipped, history.unreadable), 14, MUTED, false));
        float[] medians = new float[history.entries.size()];
        int n = 0;
        for (int i = history.entries.size() - 1; i >= 0; i--) {
            Recording r = history.entries.get(i);
            if (Double.isFinite(r.median) && !"CAMERA_LUMA_30s".equals(r.mode)) medians[n++] = (float) r.median;
        }
        if (n > 1) {
            body.addView(label(host.getString(R.string.trend) + String.format(Locale.US,
                    "   %.1f → %.1f", medians[0], medians[n - 1]), 13, BLUE, true));
            Trace chart = new Trace(host);
            chart.setBackground(rounded(NAVY, 10));
            chart.set(java.util.Arrays.copyOf(medians, n), NO_BEATS);
            body.addView(chart, FILL, dp(100));
        }
        wrap.addView(body, FILL, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle(R.string.history)
                .setView(wrap).setPositiveButton(R.string.ok, null).create();
        for (Recording entry : history.entries) {
            TextView name = label(entry.title(host), 14, INK, true);
            name.setPadding(0, dp(14), 0, dp(5));
            body.addView(name);
            body.addView(label(entry.summary(host), 14, MUTED, false));
            TextView send = tool(R.string.send, v -> new AlertDialog.Builder(host).setTitle(R.string.send)
                    .setMessage(entry.file.getName()).setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.send, (d, which) -> {
                        dialog.dismiss();
                        host.retry(entry);
                    }).show());
            send.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            body.addView(send, FILL, WRAP);
            body.addView(line(), FILL, dp(1));
        }
        dialog.show();
    }

    void status(String message) { state.setText(message); }

    void log(String message) {
        if (messages.size() >= 100) messages.removeLast();
        messages.addFirst(message);
        events.setText(String.join("\n\n", messages));
    }

    private void diagnostics() {
        if (info.getParent() != null) return;
        ScrollView wrap = new ScrollView(host);
        LinearLayout contents = column();
        contents.setPadding(dp(22), dp(15), dp(22), dp(12));
        contents.addView(label("Camera2   /   " + (host.isLumaMode() ? "luma-periodicity-1" : MainActivity.PROCESSING),
                13, BLUE, true));
        if (host.running && !host.probing) {
            contents.addView(label(host.getString(R.string.raw_signal) + (host.isLumaMode() ? " · Y" : " · h0"),
                    13, MUTED, false));
            raw.set(null, NO_BEATS);
            contents.addView(raw, FILL, dp(100));
        }
        info.setPadding(0, dp(10), 0, dp(12));
        contents.addView(info);
        TextView capabilities = label(host.cameraReport(), 13, INK, false);
        capabilities.setPadding(0, 0, 0, dp(12));
        capabilities.setTextIsSelectable(true);
        contents.addView(capabilities);
        contents.addView(line(), FILL, dp(1));
        events.setPadding(0, dp(14), 0, 0);
        contents.addView(events);
        wrap.addView(contents, FILL, WRAP);
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(host.getString(R.string.signal_log))
                .setView(wrap).setPositiveButton(R.string.ok, null).create();
        dialog.setOnDismissListener(d -> contents.removeAllViews());
        dialog.show();
    }

    /** Line icons share a 24-unit viewport with the focus mark on the launcher. */
    private static final class Glyph extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int kind;
        Glyph(Context context, int kind, int color) {
            super(context);
            this.kind = kind;
            p.setColor(color);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(1.85f);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override protected void onDraw(Canvas c) {
            c.save();
            c.scale(getWidth() / 24f, getHeight() / 24f);
            p.setStyle(Paint.Style.STROKE);
            switch (kind) {
                case GLOBE:
                    p.setStrokeWidth(1.65f);
                    c.drawCircle(12, 12, 9.5f, p);
                    c.drawOval(7.7f, 2.5f, 16.3f, 21.5f, p);
                    c.drawLine(2.5f, 12, 21.5f, 12, p);
                    break;
                case FOCUS:
                    for (int i = 0; i < 4; i++) {
                        c.drawLine(3, 8, 3, 4, p);
                        c.drawArc(3, 3, 5, 5, 180, 90, false, p);
                        c.drawLine(4, 3, 8, 3, p);
                        c.rotate(90, 12, 12);
                    }
                    int color = p.getColor();
                    if (color == WHITE) p.setColor(CYAN);
                    c.drawCircle(12, 12, 5.2f, p);
                    p.setStyle(Paint.Style.FILL);
                    c.drawCircle(12, 12, 1.8f, p);
                    p.setColor(color);
                    break;
                case CLOCK:
                    c.drawCircle(12, 12, 9, p);
                    c.drawLine(12, 7, 12, 12, p);
                    c.drawLine(12, 12, 15, 14, p);
                    break;
                case LOG:
                    c.drawRoundRect(4, 2.5f, 20, 21.5f, 3, 3, p);
                    c.drawLine(8, 8, 16, 8, p);
                    c.drawLine(8, 12, 16, 12, p);
                    c.drawLine(8, 16, 12, 16, p);
                    break;
                case FRAMES:
                    c.drawRoundRect(2, 5, 18, 17, 2, 2, p);
                    c.drawLine(6, 20.5f, 19, 20.5f, p);
                    c.drawArc(16, 14.5f, 22, 20.5f, 0, 90, false, p);
                    c.drawLine(22, 17.5f, 22, 9, p);
                    break;
                case DOWN:
                    c.drawLine(6, 9, 12, 15, p);
                    c.drawLine(12, 15, 18, 9, p);
                    break;
                case PLAY:
                    Path path = new Path();
                    path.moveTo(6, 4);
                    path.lineTo(19, 12);
                    path.lineTo(6, 20);
                    path.close();
                    p.setStyle(Paint.Style.FILL_AND_STROKE);
                    c.drawPath(path, p);
                    break;
                case STOP:
                    p.setStyle(Paint.Style.FILL);
                    c.drawRoundRect(4, 4, 20, 20, 3, 3, p);
                    break;
            }
            c.restore();
        }
    }

    private static final class Trace extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float[] data;
        private int[] beats;
        private final float density;
        Trace(Context context) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        void set(float[] values, int[] peaks) {
            data = values;
            beats = peaks;
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            float d = density, x0 = 22 * d, w = getWidth() - 2 * x0;
            float top = 13 * d, h = getHeight() - top - 24 * d;
            p.setStyle(Paint.Style.STROKE);
            p.setColor(0x3024d2f0);
            p.setStrokeWidth(.6f * d);
            for (int i = 0; i <= 16; i++) {
                float x = x0 + w * i / 16;
                c.drawLine(x, top, x, top + h, p);
            }
            for (int i = 0; i <= 6; i++) {
                float y = top + h * i / 6;
                c.drawLine(x0, y, x0 + w, y, p);
            }
            if (data == null || data.length < 2) return;
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (float v : data) { lo = Math.min(lo, v); hi = Math.max(hi, v); }
            float dy = .84f * h / Math.max(hi - lo, 1e-6f);
            float mid = top + .5f * h + .5f * (hi + lo) * dy;
            float dx = w / (data.length - 1);
            path.rewind();
            path.moveTo(x0, mid - data[0] * dy);
            for (int i = 1; i < data.length; i++) path.lineTo(x0 + dx * i, mid - data[i] * dy);
            p.setColor(CYAN);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(1.85f * d);
            c.drawPath(path, p);
            p.setStyle(Paint.Style.FILL);
            for (int index : beats) {
                if (index < 0 || index >= data.length) continue;
                float x = x0 + index * dx, y = mid - data[index] * dy;
                p.setColor(NAVY);
                c.drawCircle(x, y, 4 * d, p);
                p.setColor(WHITE);
                c.drawCircle(x, y, 2.6f * d, p);
            }
        }
    }
}
