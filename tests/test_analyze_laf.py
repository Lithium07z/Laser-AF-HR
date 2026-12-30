from contextlib import redirect_stdout
from io import StringIO
import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import analyze_laf as laf
from tools import phase_lock as pl

PHASE_LOCK_SCRIPT = Path(__file__).resolve().parents[1] / "tools/phase_lock.py"


def rows_for(h0):
    rows = np.zeros((len(h0), 19))
    rows[:, 2] = rows[:, 3] = np.arange(len(h0)) * 64
    rows[:, 5] = h0
    rows[:, 10] = rows[:, 5] * 0.27
    rows[:, 11] = rows[:, 5] * 0.06
    rows[:, 14:16] = [16, 30]
    return rows


def rows_at(t_sec, h0, stage_idx=0, zones=64, dist_mm=10):
    rows = np.zeros((len(h0), 19))
    rows[:, 0] = stage_idx
    rows[:, 1] = rows[:, 2] = rows[:, 3] = np.asarray(t_sec, dtype=float) * 1000.0
    rows[:, 5] = h0
    rows[:, 10] = rows[:, 5] * 0.27
    rows[:, 11] = rows[:, 5] * 0.06
    rows[:, 14] = zones
    rows[:, 15] = dist_mm
    return rows


def comb(t, residual_hz=0, omit=()):
    """Synthetic folded carrier, second carrier, sidebands and three in-band lines."""
    lines = [(7.4375, 1), (5.7, 0.9), (4.95, 0.5), (6.45, 0.5),
             (0.75, 0.47), (1.5, 0.47), (2.25, 0.47)]
    x = sum(amp * np.cos(2 * np.pi * f * t) for f, amp in lines if f not in omit)
    if residual_hz:
        x += 0.4 * np.cos(2 * np.pi * residual_hz * t)
    return 1000 + 30 * x


class ContactTest(unittest.TestCase):
    def test_acquisition_expiry_and_invalid_camera_timestamp(self):
        rows = rows_for([400, 405, 410, 415, 420, 425, 430, 435, 440])
        rows[1, 4] = 1  # duplicate does not vote
        rows[4, 15] = 31
        rows[4, 2] = 0  # rejected row cannot break camera time continuity
        rows[6:, 3] += 550 - 64  # exactly 550 ms since the previous accepted arrival
        runs = list(laf._contact_runs(rows))
        self.assertEqual([r[:, 5].tolist() for r in runs], [[400, 410, 415, 425], [430, 435, 440]])
        rows[:, 14] = 15
        self.assertEqual(list(laf._contact_runs(rows)), [])
        rows[:, 15] = -1
        rows[:, 5] += 500
        self.assertEqual(len(list(laf._contact_runs(rows))), 2)

    def test_spikes_at_both_edges_and_sustained_step(self):
        rows = rows_for([1800, 1000, 1000, 400, 1000, 1000, 2000, 2000, 1000])
        clean = laf._without_spikes(rows)
        self.assertEqual(clean[:, 5].tolist(), [1000, 1000, 1000, 1000, 2000, 2000])
        self.assertEqual(rows[0, 5], 1800)
        self.assertEqual(len(laf._without_spikes(rows_for([1750, 1000, 1000]))), 3)
        self.assertEqual(len(laf._without_spikes(rows_for([1000, 400]))), 2)


class InterferenceTest(unittest.TestCase):
    def test_java_half_bpm_rounding(self):
        # For 133 bpm Java centers the half-rate check on 67, excluding the 61 bpm ACF peak.
        t = np.arange(188) * 0.064
        x = np.cos(109 * np.pi * t / 30) + 0.75 * np.cos(47 * np.pi * t / 30)
        spec = laf.spectral_acf_likelihood(x, 15.625)
        self.assertAlmostEqual(spec["score"][133 - laf.BPM_MIN], 2.42490421, places=6)

    def test_interference_requires_both_carriers_sidebands_and_comb(self):
        t = np.arange(200) * 0.064
        for omitted in (7.4375, 5.7, 4.95, 2.25):
            with self.subTest(omitted=omitted):
                x = comb(t, omit=(omitted,))
                result = laf.dealias_stage(t, x, x, x)
                self.assertEqual((result["interference_hz"], result["recovered_hz"]), (0, 0))

    def test_recovery_rejects_aliases_and_short_or_one_sided_support(self):
        t = np.arange(200) * 0.064
        for f in (0, 1.2, 1.5, 15.625 / 8):
            with self.subTest(residual_hz=f):
                x = comb(t, f)
                result = laf.dealias_stage(t, x, x, x)
                self.assertAlmostEqual(result["interference_hz"], 0.75, delta=0.005)
                self.assertEqual(result["recovered_hz"], 0)
        tone = np.cos(2 * np.pi * 1.33 * t)
        for n, x in ((150, tone[:150]), (200, tone * (t < 6.4))):
            self.assertIsNone(laf._recover_interference(np.arange(n), x, 15.625,
                                                       [7.4375, 5.7], 0.75, 1 / n))

    def test_recovered_rate_requires_agreement_with_every_segment(self):
        t = np.arange(400) * 0.064
        x = comb(t, 1.33)
        result = laf.dealias_stage(t, x, x, x)
        self.assertAlmostEqual(result["recovered_hz"], 0.75, delta=0.005)
        self.assertAlmostEqual(result["hr_est"], 79.8, delta=0.5)
        self.assertEqual(result["interference_hz"], 0)
        recover = laf._recover_interference
        for first_candidate in (100, None):
            first = True

            def disagree(km, *args):
                nonlocal first
                recovery = recover(km, *args)
                if first:
                    first = False
                    return (recovery[0], first_candidate) if first_candidate else None
                return recovery

            with patch.object(laf, "_recover_interference", disagree):
                self.assertGreater(laf.dealias_stage(t, x, x, x)["interference_hz"], 0)

    def test_blocked_and_recovered_reports_withhold_intervals(self):
        t = np.arange(220) * 0.064
        for f, message in ((0, "HR and intervals withheld"), (1.33, "after removing interference. Intervals withheld.")):
            obj = {"meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": "test"}]},
                   "lafRows": rows_for(comb(t, f)).tolist()}
            with redirect_stdout(StringIO()) as output:
                laf.analyze_file("test.json", obj=obj, no_plot=True)
            text = output.getvalue()
            self.assertIn(message, text)
            for field in ("HR(IBI)", "RMSSD", "SDNN", "beats="):
                self.assertNotIn(field, text)
            if f == 0:
                self.assertNotIn("HR(v6)", text)

    def test_tracker_restarts_after_a_blocked_window(self):
        rows = rows_for(np.full(228, 1000.0))
        ev_hi = np.full(laf.BPM_CLASSES, -5.0)
        ev_hi[30] = 20.0
        ev_hi2 = np.full(laf.BPM_CLASSES, -5.0)
        ev_hi2[60] = 20.0
        windows = [{"interference_hz": 0, "recovered_hz": 0, "evidence": ev_hi},
                   {"interference_hz": 7.26, "recovered_hz": 0, "evidence": ev_hi},
                   {"interference_hz": 0, "recovered_hz": 7.26, "evidence": ev_hi2}] + [
            {"interference_hz": 0, "recovered_hz": 0, "evidence": np.full(laf.BPM_CLASSES, -5.0)}
        ] * 10
        created = []
        real_tracker = pl.PulseTracker

        def make_tracker():
            t = real_tracker()
            created.append(t)
            return t

        timed = [dict(w, evidence_start_s=max(0.0, i + 5 - pl.WINDOW_S), evidence_end_s=i + 5.0)
                 for i, w in enumerate(windows)]
        with patch.object(laf, "estimate_contact", side_effect=timed), \
                patch.object(pl, "PulseTracker", side_effect=make_tracker):
            summary = laf._tracking_summary({"contact_rows": rows})
        self.assertEqual(len(created), 2)
        self.assertEqual(summary["flagged"], 1)
        self.assertEqual(summary["recovered"], 1)
        self.assertEqual(len(summary["shown"]), 2)
        self.assertAlmostEqual(summary["shown"][0][1], 72.0, delta=1.0)
        self.assertAlmostEqual(summary["shown"][1][1], 102.0, delta=1.0)


class StartupStepAndSmoothingTest(unittest.TestCase):
    @staticmethod
    def _dummy_est(t, h0, h5, h6):
        return {
            "interference_hz": 0.0,
            "recovered_hz": 0.0,
            "evidence": np.full(laf.BPM_CLASSES, -5.0),
            "evidence_start_s": float(t[0]),
            "evidence_end_s": float(t[-1]),
        }

    def test_startup_step_vs_flat_slope_rising_sparse_and_boundaries(self):
        t_ms = np.arange(200) * 64.0
        step_rows = rows_for(np.where(t_ms < 2000.0, 2000.0, 1200.0))
        flat_rows = rows_for(np.full(200, 1000.0))
        slope_rows = rows_for(np.maximum(1100.0, 2200.0 - 0.25 * t_ms))
        rising_rows = rows_for(np.where(t_ms < 2000.0, 1200.0, 2000.0))
        bounce_rows = rows_for(np.where((t_ms < 2000.0) | (t_ms >= 3000.0), 2000.0, 1200.0))

        self.assertTrue(laf._has_startup_step_down(step_rows))
        for name, r in (("flat", flat_rows), ("slope", slope_rows),
                        ("rising", rising_rows), ("bounce", bounce_rows)):
            with self.subTest(case=name):
                self.assertFalse(laf._has_startup_step_down(r))

        # Sparse bin (<8 in [0,1)s) must be ignored.
        t_sparse = np.concatenate([np.arange(7) * 0.14, 1.0 + np.arange(60) * 0.064])
        h_sparse = np.where(t_sparse < 2.0, 2000.0, 1200.0)
        self.assertFalse(laf._has_startup_step_down(rows_at(t_sparse, h_sparse)))

        # Exact boundaries and even-count median averaging (8 samples/bin = exact minimum count).
        t_even = np.arange(40) * 0.125
        in_bin = np.arange(40) % 8
        h_exact = np.where(t_even < 2.0, np.where(in_bin < 4, 1400.0, 1600.0), 1250.0)
        h_below = np.where(t_even < 2.0, 1499.0, 1250.0)
        h_bad_plateau = np.where(t_even < 1.0, 2220.0, np.where(t_even < 2.0, 2000.0, 1000.0))
        self.assertTrue(laf._has_startup_step_down(rows_at(t_even, h_exact)))
        self.assertFalse(laf._has_startup_step_down(rows_at(t_even, h_below)))
        self.assertFalse(laf._has_startup_step_down(rows_at(t_even, h_bad_plateau)))

        # Streaming _tracking_summary trims before +3s causally, preserves raw rows, enforces normal minima.
        seen_step = []

        def spy_step(t, h0, h5, h6):
            seen_step.append((float(t[0]), float(t[-1]), len(t)))
            return self._dummy_est(t, h0, h5, h6)

        with patch.object(laf, "estimate_contact", side_effect=spy_step):
            laf._tracking_summary({"contact_rows": step_rows})
        self.assertEqual(len(seen_step), 6)  # end = 7..12; end=5,6 skipped after +3s cut
        self.assertAlmostEqual(seen_step[0][0], 3.008, places=6)
        self.assertLessEqual(seen_step[0][1], 7.0)
        self.assertTrue(all(t0 >= 3.0 for t0, _, _ in seen_step))
        self.assertEqual(step_rows[0, 2], 0.0)
        self.assertEqual(step_rows[0, 5], 2000.0)

        seen_slope = []

        def spy_slope(t, h0, h5, h6):
            seen_slope.append((float(t[0]), float(t[-1])))
            return self._dummy_est(t, h0, h5, h6)

        with patch.object(laf, "estimate_contact", side_effect=spy_slope):
            laf._tracking_summary({"contact_rows": slope_rows})
        self.assertEqual(seen_slope[0][0], 0.0)
        self.assertEqual(len(seen_slope), 8)  # end = 5..12

        # Extracted stage detects step relative to FIRST accepted sample while leaving whole-stage t_u untouched.
        obj = {"meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": "step"}]},
               "lafRows": step_rows.tolist()}
        st = laf._extract_stages_from_obj(obj)[0]
        self.assertAlmostEqual(float(st["raw_contact_rows"][0, 2]), 0.0, places=6)
        self.assertGreater(float(st["t_u"][-1]), 11.0)
        seen_obj = []

        def spy_obj(t, h0, h5, h6):
            seen_obj.append((float(t[0]), float(t[-1])))
            return self._dummy_est(t, h0, h5, h6)

        with patch.object(laf, "estimate_contact", side_effect=spy_obj):
            laf._tracking_summary(st)
        self.assertAlmostEqual(seen_obj[0][0], 3.008, places=6)
        self.assertTrue(all(t0 >= 3.0 for t0, _ in seen_obj))

    def test_startup_step_once_only_long_history_and_fresh_segment(self):
        # Mid-segment drop at 12s in a 45s segment must never trigger a trim.
        t_long = np.arange(710) * 64.0
        long_rows = rows_for(np.where(t_long < 12000.0, 2000.0, 1000.0))
        seen_long = []

        def spy_long(t, h0, h5, h6):
            seen_long.append((float(t[0]), float(t[-1])))
            return self._dummy_est(t, h0, h5, h6)

        with patch.object(laf, "estimate_contact", side_effect=spy_long):
            laf._tracking_summary({"contact_rows": long_rows})
        self.assertEqual(seen_long[0][0], 0.0)
        self.assertEqual(seen_long[15][0], 0.0)  # end = 20s still keeps t=0
        self.assertGreaterEqual(seen_long[-1][1] - seen_long[-1][0], 29.5)

        # Startup step at 2s followed by a second drop at 20s cuts only once at +3s.
        t_two = np.arange(450) * 64.0
        two_rows = rows_for(np.where(t_two < 2000.0, 3000.0, np.where(t_two < 20000.0, 2000.0, 1000.0)))
        seen_two = []

        def spy_two(t, h0, h5, h6):
            seen_two.append((float(t[0]), float(t[-1])))
            return self._dummy_est(t, h0, h5, h6)

        with patch.object(laf, "estimate_contact", side_effect=spy_two):
            laf._tracking_summary({"contact_rows": two_rows})
        self.assertAlmostEqual(seen_two[-1][0], 3.008, places=6)

        # Fresh segment after contact loss gets its own independent startup decision.
        t1 = np.arange(160) * 0.064
        t2 = 11.5 + np.arange(190) * 0.064
        seg1 = rows_at(t1, np.full(len(t1), 1000.0))
        seg2 = rows_at(t2, np.where(t2 - 11.5 < 2.0, 2000.0, 1200.0))
        both = np.vstack([seg1, seg2])
        obj = {"meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": "multi"}]},
               "lafRows": both.tolist()}
        stages = laf._extract_stages_from_obj(obj)
        self.assertEqual(len(stages), 2)
        seen1, seen2 = [], []
        with patch.object(laf, "estimate_contact", side_effect=lambda t, h0, h5, h6: (seen1.append(float(t[0])), self._dummy_est(t, h0, h5, h6))[1]):
            laf._tracking_summary(stages[0])
        with patch.object(laf, "estimate_contact", side_effect=lambda t, h0, h5, h6: (seen2.append(float(t[0])), self._dummy_est(t, h0, h5, h6))[1]):
            laf._tracking_summary(stages[1])
        self.assertLess(seen1[0], 1.5)
        self.assertGreaterEqual(seen2[0], 14.5)

    def test_display_smoother_timing_resets_and_streaming_summary(self):
        sm = laf.DisplaySmoother()
        self.assertEqual(sm.apply(10.0, 70.0, True, True), 70.0)
        exp1 = 70.0 + (1.0 - math.exp(-1.0 / 2.0)) * 2.0
        y1 = sm.apply(11.0, 72.0, True, True)
        self.assertAlmostEqual(y1, exp1, places=12)
        # Repeated evidence end must not accumulate extra smoothing.
        self.assertEqual(sm.apply(11.0, 72.0, True, True), y1)
        # Exact 1.5s gap and 3.0 bpm step still smooth.
        exp2 = y1 + (1.0 - math.exp(-1.5 / 2.0)) * 3.0
        y2 = sm.apply(12.5, y1 + 3.0, True, True)
        self.assertAlmostEqual(y2, exp2, places=12)
        # Gap > 1.5s snaps to immediate raw.
        y_gap = sm.apply(14.01, y2 + 1.0, True, True)
        self.assertEqual(y_gap, y2 + 1.0)
        # Step > 3.0 bpm snaps to immediate raw.
        y_step = sm.apply(14.51, y_gap + 3.01, True, True)
        self.assertEqual(y_step, y_gap + 3.01)
        # Backwards evidence end restarts.
        y_back = sm.apply(14.40, y_step + 1.0, True, True)
        self.assertEqual(y_back, y_step + 1.0)
        # Unfiltered returns raw and resets state.
        self.assertEqual(sm.apply(15.0, 80.0, False, True), 80.0)
        self.assertEqual(sm.apply(15.5, 81.0, True, True), 81.0)
        # Non-displayable returns NaN and resets state without filling hidden window.
        self.assertTrue(math.isnan(sm.apply(16.0, 81.5, True, False)))
        self.assertEqual(sm.apply(16.5, 82.0, True, True), 82.0)

        # Streaming _tracking_summary applies causal smoothing only to consecutive displayable filtered windows.
        def ev(bpm):
            a = np.full(laf.BPM_CLASSES, -5.0)
            a[bpm - laf.BPM_MIN] = 20.0
            return a

        flat_ev = np.full(laf.BPM_CLASSES, -5.0)
        windows = [
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(72), "evidence_start_s": 0.0, "evidence_end_s": 5.0},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(74), "evidence_start_s": 0.0, "evidence_end_s": 6.0},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(74), "evidence_start_s": 0.0, "evidence_end_s": 6.0},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": flat_ev, "evidence_start_s": 0.0, "evidence_end_s": 6.5},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(75), "evidence_start_s": 0.0, "evidence_end_s": 7.0},
            {"interference_hz": 7.26, "recovered_hz": 0.0, "evidence": ev(76), "evidence_start_s": 0.0, "evidence_end_s": 7.5},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(76), "evidence_start_s": 0.0, "evidence_end_s": 8.0},
            {"interference_hz": 0.0, "recovered_hz": 0.0, "evidence": ev(77), "evidence_start_s": 0.0, "evidence_end_s": 8.5},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(78), "evidence_start_s": 0.0, "evidence_end_s": 9.0},
            {"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(79), "evidence_start_s": 0.0, "evidence_end_s": 10.0},
        ]
        rows = rows_for(np.full(235, 1000.0))
        with patch.object(laf, "estimate_contact", side_effect=windows):
            summary = laf._tracking_summary({"contact_rows": rows})
        self.assertEqual(summary["windows"], 10)
        self.assertEqual(summary["flagged"], 1)
        self.assertEqual(summary["recovered"], 7)
        self.assertEqual(len(summary["shown"]), 8)
        rates = [r for _, r in summary["shown"]]
        self.assertAlmostEqual(rates[0], 72.0, places=5)
        self.assertAlmostEqual(rates[1], 72.0 + (1.0 - math.exp(-0.5)) * 2.0, places=5)
        self.assertAlmostEqual(rates[2], rates[1], places=12)  # repeated evidence_end_s
        self.assertAlmostEqual(rates[3], 75.0, places=5)       # reset by rejected confidence
        self.assertAlmostEqual(rates[4], 76.0, places=5)       # reset by interference
        self.assertAlmostEqual(rates[5], 77.0, places=5)       # unfiltered unsmoothed
        self.assertAlmostEqual(rates[6], 78.0, places=5)       # reset by unfiltered
        self.assertAlmostEqual(rates[7], 78.0 + (1.0 - math.exp(-0.5)) * 1.0, places=5)

        # Exact confidence == 0.80 remains hidden (threshold > 0.80 untouched).
        one_win = [{"interference_hz": 0.0, "recovered_hz": 7.26, "evidence": ev(72),
                    "evidence_start_s": 0.0, "evidence_end_s": 5.0}]
        with patch.object(laf, "estimate_contact", side_effect=one_win), \
                patch.object(pl.PulseTracker, "update", return_value=(72.0, pl.SHOW_CONFIDENCE, None)):
            at_thresh = laf._tracking_summary({"contact_rows": rows_for(np.full(90, 1000.0))})
        self.assertEqual(at_thresh["shown"], [])
        self.assertEqual(at_thresh["recovered"], 0)


class PhaseLockTest(unittest.TestCase):
    def test_constant_h0_is_finite_and_withheld(self):
        k = np.array([i for i in range(160) if i % 8 != 7])
        t = k * 0.064
        mod, used = pl.lock(t, np.full(len(k), 4118400.0))
        self.assertEqual(mod.name, "none")
        self.assertEqual(mod.unresolved_hz, 0.0)
        self.assertTrue(np.all(np.isfinite(mod.lb)))
        _, conf, _ = pl.PulseTracker().update(mod.evidence_start_s, mod.evidence_end_s, mod.lb)
        self.assertLess(conf, pl.SHOW_CONFIDENCE)

    def test_stored_unknown_and_early_outliers(self):
        k = np.array([i for i in range(470) if i % 8 != 7])
        t = k * 0.06404
        phase = 0.81 * (k // 8) + 0.4651 * (k % 8)
        shapes = [
            ("none", None, False),
            ("A", pl.TEMPLATES["A"], False),
            ("B", pl.TEMPLATES["B"], False),
            ("B_outliers", pl.TEMPLATES["B"], True),
            ("B_rev", pl.TEMPLATES["B"][::-1], False),
        ]
        for label, shape, add_outliers in shapes:
            for bpm in (0, 72, 104):
                with self.subTest(shape=label, bpm=bpm):
                    rng = np.random.default_rng(7)
                    x = rng.standard_normal(len(k)) + (0 if bpm == 0 else 1.2 * np.sin(2 * np.pi * bpm / 60 * t))
                    if add_outliers:
                        x[2] -= 8.0
                        x[5] -= 8.0
                    if shape is not None:
                        x += pl._curve(shape, phase)
                    mod, _ = pl.lock(t, 1500.0 * np.exp(x / 100.0))
                    self.assertEqual(mod.removed is not None, shape is not None)
                    self.assertEqual(mod.unresolved_hz, 0.0)
                    rate, conf, _ = pl.PulseTracker().update(mod.evidence_start_s, mod.evidence_end_s, mod.lb)
                    if bpm == 0:
                        self.assertLess(conf, pl.SHOW_CONFIDENCE)
                    else:
                        self.assertGreater(conf, pl.SHOW_CONFIDENCE)
                        self.assertLess(abs(rate - bpm), 5.0)

    def test_leftover_blocks_unrelated_comb_at_82_bpm(self):
        k = np.array([i for i in range(196) if i % 8 != 7])
        t = k * 0.064
        ph = 2 * np.pi * t
        rng = np.random.default_rng(3)
        x = (950 + 3 * rng.standard_normal(len(k)) + 40 * np.sin(ph * 82 / 60)
             + 58 * np.cos(ph * 7.4375) + 56 * np.sin(ph * 5.703125)
             + 38 * np.cos(ph * 6.453125) + 34 * np.cos(ph * 4.203125)
             + 32 * np.sin(ph * 0.75) + 28 * np.cos(ph * 1.5) + 33 * np.sin(ph * 2.25))
        mod, _ = pl.lock(t, x)
        self.assertGreater(mod.unresolved_hz, 0.0)

    def test_tracker_equal_boundary_jitter_repeated_end_and_discontinuity(self):
        ev72 = np.zeros(laf.BPM_CLASSES, dtype=float)
        ev72[72 - laf.BPM_MIN] = 4.0
        fresh_rate, fresh_conf, _ = pl.PulseTracker().update(12.5, 25.0, ev72)

        # Equal boundary (prev_end == curr_start) must not reuse prior.
        tr_eq = pl.PulseTracker()
        tr_eq.update(0.0, 12.5, ev72)
        rate_eq, conf_eq, _ = tr_eq.update(12.5, 25.0, ev72)
        self.assertAlmostEqual(conf_eq, fresh_conf, places=12)
        self.assertAlmostEqual(rate_eq, fresh_rate, places=12)

        # Overlap within old +0.25 tolerance must not reuse prior.
        tr_ov = pl.PulseTracker()
        tr_ov.update(0.0, 12.5, ev72)
        _, conf_ov, _ = tr_ov.update(12.3, 24.8, ev72)
        self.assertAlmostEqual(conf_ov, fresh_conf, places=12)

        # Strictly disjoint prior is reused using elapsed difference of sample ends.
        tr_dis = pl.PulseTracker()
        tr_dis.update(0.0, 12.436, ev72)
        _, conf_dis, _ = tr_dis.update(12.5, 25.0, ev72)
        self.assertGreater(conf_dis, fresh_conf + 0.15)

        tr_short = pl.PulseTracker()
        tr_short.update(0.0, 12.0, ev72)
        _, conf_short, _ = tr_short.update(12.1, 24.6, ev72)
        tr_long = pl.PulseTracker()
        tr_long.update(0.0, 12.0, ev72)
        _, conf_long, _ = tr_long.update(12.1, 32.0, ev72)
        self.assertGreater(conf_short, conf_long + 1e-3)

        # Jittered start_s moving backward after a skipped frame selects strictly earlier prior.
        tr_jit = pl.PulseTracker()
        tr_jit.update(0.0, 12.400, ev72)
        tr_jit.update(0.064, 12.528, ev72)
        tr_jit.update(12.564, 25.000, ev72)
        rate_jit, conf_jit, _ = tr_jit.update(12.500, 25.064, ev72)
        tr_ref = pl.PulseTracker()
        tr_ref.update(0.0, 12.400, ev72)
        rate_ref, conf_ref, _ = tr_ref.update(12.500, 25.064, ev72)
        self.assertAlmostEqual(conf_jit, conf_ref, places=12)
        self.assertAlmostEqual(rate_jit, rate_ref, places=12)

        # Repeated end times never double-count or evict earlier priors.
        tr_rep = pl.PulseTracker()
        _, c0, _ = tr_rep.update(0.0, 10.0, ev72)
        for _ in range(400):
            _, ci, _ = tr_rep.update(0.0, 10.0, ev72)
            self.assertAlmostEqual(ci, c0, places=12)
        self.assertEqual(len(tr_rep.past), 1)
        _, c_next, _ = tr_rep.update(10.064, 22.5, ev72)
        self.assertGreater(c_next, fresh_conf + 0.15)
        self.assertEqual(len(tr_rep.past), 2)

        # Bounded history and time discontinuities.
        tr_bound = pl.PulseTracker()
        for i in range(500):
            s = i * 0.05
            tr_bound.update(s, s + 12.5, ev72)
            self.assertLessEqual(len(tr_bound.past), pl.PulseTracker.MAX_HISTORY)
        tr_back = pl.PulseTracker()
        tr_back.update(0.0, 12.0, ev72)
        _, conf_back, _ = tr_back.update(0.0, 11.9, ev72)
        self.assertAlmostEqual(conf_back, fresh_conf, places=12)
        tr_gap = pl.PulseTracker()
        tr_gap.update(0.0, 12.0, ev72)
        _, conf_gap, _ = tr_gap.update(50.0, 62.0, ev72)
        self.assertAlmostEqual(conf_gap, fresh_conf, places=12)

        # Evidence timestamps map through kept indices back to original camera timestamps.
        k = np.array([i for i in range(310) if i % 8 != 7])
        t_orig = 100.0 + k * 0.064
        t_dup = np.insert(t_orig, 6, t_orig[5] + 0.005)
        h_dup = 1000.0 + 20.0 * np.sin(2 * np.pi * 1.2 * t_dup)
        mod, used = pl.lock(t_dup, h_dup)
        self.assertEqual(mod.evidence_end_s, float(t_dup[used[-1]]))
        self.assertGreaterEqual(mod.evidence_start_s, 100.0)
        self.assertLess(mod.evidence_start_s, mod.evidence_end_s)
        self.assertLessEqual(mod.evidence_end_s - mod.evidence_start_s, pl.WINDOW_S + 0.1)

    def test_clocks_grid_matches_java_at_folding_boundaries(self):
        # For span = 16 cycles, step = 0.0025: np.arange(0.78, 0.86, step)[8] drifts 4 ULPs below 0.8,
        # splitting cyc=5,10,15 from cyc=0 into bin 39 instead of bin 0.
        cyc = np.arange(17, dtype=int)
        pos = np.zeros(17, dtype=int)
        ts = cyc * 8 * 0.064
        D, pd = pl._drift(ts)
        y = np.zeros(17, dtype=float)
        y[[0, 5, 10, 15]] = 10.0

        r, q, _, energy = pl._clocks(y, D, pd, cyc, pos)
        step = 0.04 / max(4, cyc[-1] - cyc[0])
        expected_size = math.ceil((pl.CYCLE_PHASE[1] - pl.CYCLE_PHASE[0]) / step)
        expected_q = pl.CYCLE_PHASE[0] + np.arange(expected_size, dtype=float) * step
        self.assertEqual(len(q), expected_size)
        self.assertTrue(np.array_equal(q, expected_q))
        self.assertEqual(q[8], 0.8)

        # Verify exact folding bins at q[8] == 0.8 place cyc 0, 5, 10, 15 together in bin 0.
        p_java = q[8] * cyc + (q[8] + pl.SLOT_LAG) / 8 * pos
        bins_java = ((p_java - np.floor(p_java)) * 40).astype(int)
        self.assertEqual(bins_java[[0, 5, 10, 15]].tolist(), [0, 0, 0, 0])
        expected_e8 = float(np.sum(np.bincount(bins_java, r, 40) ** 2 / np.maximum(1, np.bincount(bins_java, minlength=40))))
        self.assertAlmostEqual(float(energy[8]), expected_e8, places=12)


class WholeStageAndEligibilityTest(unittest.TestCase):
    def test_partial_interference_withholds_hrv_and_clean_stage_keeps_hrv(self):
        k = np.arange(235)
        t = k[k % 8 != 7] * 0.064
        base = 1000.0 + 15.0 * np.sin(2 * np.pi * 1.2 * t)
        blocked_h0 = base + (t > 9.5) * 60.0 * np.cos(2 * np.pi * 4.7 * t)
        # The 72 bpm sine alone also trips two early interference gates.
        # Use a separate unblocked control to exercise the positive HRV path.
        clean_h0 = 1000.0 + 15.0 * np.sin(2 * np.pi * 1.5 * t)

        blocked_obj = {
            "meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": "partial"}]},
            "lafRows": rows_at(t, blocked_h0).tolist(),
        }
        clean_obj = {
            "meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": "clean"}]},
            "lafRows": rows_at(t, clean_h0).tolist(),
        }

        st_blocked = laf._extract_stages_from_obj(blocked_obj)[0]
        d_blocked = laf._whole_stage(st_blocked)
        d_blocked.update(laf._tracking_summary(st_blocked))
        rates_b = [rate for _, rate in d_blocked["shown"]]
        d_blocked["hr_shown"] = float(np.median(rates_b)) if rates_b else None
        self.assertIsNotNone(d_blocked["hr_shown"])
        self.assertAlmostEqual(d_blocked["hr_shown"], 72.0, delta=2.0)
        self.assertGreater(d_blocked["flagged"], 0)
        self.assertGreater(d_blocked["interference_hz"], 0.0)
        self.assertFalse(laf.stage_intervals_eligible(d_blocked))
        self.assertTrue(np.all(np.isfinite(d_blocked["bp_cln"])) and len(d_blocked["bp_cln"]) > 100)

        with redirect_stdout(StringIO()) as out_blocked:
            laf.analyze_file("partial.json", obj=blocked_obj, no_plot=True)
        text_blocked = out_blocked.getvalue()
        self.assertIn("HR(v6)=", text_blocked)
        self.assertIn("Intervals withheld", text_blocked)
        for field in ("HR(IBI)", "RMSSD", "SDNN", "beats="):
            self.assertNotIn(field, text_blocked)

        st_clean = laf._extract_stages_from_obj(clean_obj)[0]
        d_clean = laf._whole_stage(st_clean)
        d_clean.update(laf._tracking_summary(st_clean))
        rates_c = [rate for _, rate in d_clean["shown"]]
        d_clean["hr_shown"] = float(np.median(rates_c)) if rates_c else None
        self.assertTrue(laf.stage_intervals_eligible(d_clean))
        self.assertFalse(laf.stage_intervals_eligible({**d_clean, "any_filtered": True}))
        self.assertFalse(laf.stage_intervals_eligible({**d_clean, "flagged": 1}))

        with redirect_stdout(StringIO()) as out_clean:
            laf.analyze_file("clean.json", obj=clean_obj, no_plot=True)
        text_clean = out_clean.getvalue()
        for field in ("HR(v6)=", "HR(IBI)=", "RMSSD=", "SDNN=", "beats="):
            self.assertIn(field, text_clean)

        # Also verify plot path withholds beat markers and interval titles on blocked stage.
        try:
            import matplotlib
            matplotlib.use("Agg")
            import matplotlib.pyplot as plt
        except ImportError:
            return
        with tempfile.TemporaryDirectory() as tmp:
            captured = []
            orig_close = plt.close

            def spy_close(fig=None):
                if hasattr(fig, "axes") and fig.axes:
                    captured.append((fig.axes[0].get_title(), len(fig.axes[0].lines)))
                return orig_close(fig)

            with patch.object(plt, "close", side_effect=spy_close):
                with redirect_stdout(StringIO()):
                    laf.analyze_file(str(Path(tmp) / "partial.json"), obj=blocked_obj, out_dir=tmp, no_plot=False)
                    laf.analyze_file(str(Path(tmp) / "clean.json"), obj=clean_obj, out_dir=tmp, no_plot=False)
            self.assertEqual(len(captured), 2)
            blocked_title, blocked_lines = captured[0]
            clean_title, clean_lines = captured[1]
            self.assertEqual(blocked_lines, 1)  # diagnostic waveform only, no beat markers
            self.assertIn("HR=", blocked_title)
            self.assertIn("intervals withheld", blocked_title)
            for field in ("IBI=", "RMSSD=", "SDNN="):
                self.assertNotIn(field, blocked_title)
            self.assertEqual(clean_lines, 2)  # waveform + beat markers
            for field in ("IBI=", "RMSSD=", "SDNN="):
                self.assertIn(field, clean_title)

    def test_whole_stage_over_30s_keeps_leading_block_and_earlier_rejection(self):
        k = np.arange(521)
        k = k[k % 8 != 7]
        t = k * 0.064
        h0 = 1000.0 + 25.0 * np.sin(2 * np.pi * 72.0 / 60.0 * t)
        st = {"t_u": t, "h0": h0, "h5": 0.27 * h0, "h6": 0.06 * h0}

        d = laf._whole_stage(st)
        self.assertEqual(float(d["tg"][0]), 0.0)
        self.assertAlmostEqual(float(d["tg"][-1]), 33.280, places=6)
        self.assertEqual(len(d["f"]), len(d["pr"]))
        self.assertEqual(len(d["f"]), len(d["pc"]))
        self.assertEqual(d["interference_hz"], 0.0)
        self.assertAlmostEqual(d["hr_est"], 72.0, delta=1.0)

        # Unresolved interference in the first block must not be overridden by a clean final block.
        h0_early_bad = h0 + (t < 15.0) * 60.0 * np.cos(2 * np.pi * 4.7 * t)
        st_bad = {"t_u": t, "h0": h0_early_bad, "h5": 0.27 * h0_early_bad, "h6": 0.06 * h0_early_bad}
        d_bad = laf._whole_stage(st_bad)
        self.assertAlmostEqual(float(d_bad["tg"][-1]), 33.280, places=6)
        self.assertGreater(d_bad["interference_hz"], 0.0)
        self.assertEqual(d_bad["recovered_hz"], 0.0)
        self.assertFalse(laf.stage_intervals_eligible({**d_bad, "hr_shown": 72.0, "flagged": 0, "recovered": 0}))


class RefitCliTest(unittest.TestCase):
    @staticmethod
    def _write_recording(path, t, h0, label="stage0"):
        obj = {
            "meta": {"app": "laf-hr-only-v4", "stages": [{"idx": 0, "label": label}]},
            "lafRows": rows_at(t, h0).tolist(),
        }
        path.write_text(json.dumps(obj), encoding="utf-8")

    def test_refit_cli_clean_errors_and_valid_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            # 1. Valid TEMPLATE_A recording (~20.4 s)
            k = np.array([i for i in range(320) if i % 8 != 7])
            t = k * 0.06404
            phase = 0.81 * (k // 8) + 0.4651 * (k % 8)
            rng = np.random.default_rng(7)
            x_a = (0.5 * rng.standard_normal(len(k))
                   + 1.2 * np.sin(2 * np.pi * 72.0 / 60.0 * t)
                   + pl._curve(pl.TEMPLATES["A"], phase))
            valid_a = folder / "valid_a.json"
            self._write_recording(valid_a, t, 1500.0 * np.exp(x_a / 100.0))

            # 2. Too short recording (~6.5 s)
            k_short = np.array([i for i in range(105) if i % 8 != 7])
            t_short = k_short * 0.064
            short_file = folder / "short.json"
            self._write_recording(short_file, t_short, 1000.0 + 20.0 * np.sin(2 * np.pi * 1.2 * t_short))

            # 3. Saturated constant h0 recording (~20.4 s)
            sat_file = folder / "saturated.json"
            self._write_recording(sat_file, t, np.full(len(t), 4118400.0))

            # 4. Unlocked clean pulse recording (~20.4 s, no periodic interference)
            clean_file = folder / "unlocked.json"
            self._write_recording(clean_file, t, 1000.0 + 20.0 * np.sin(2 * np.pi * 1.2 * t))
            malformed = folder / "bad_rows.json"
            malformed.write_text(json.dumps({"meta": {"stages": [{"idx": 0}]},
                                             "lafRows": [[0, 1]] * 100}), encoding="utf-8")
            empty = folder / "empty.json"
            empty.write_text("{}", encoding="utf-8")

            # Error cases must exit non-zero, emit no partial stdout, and give concise stderr (no traceback).
            cases = [
                ("missing", [str(folder / "does_not_exist.json")], "not found"),
                ("empty", [str(empty)], "no usable contact"),
                ("malformed", [str(malformed)], "invalid recording"),
                ("too_short", [str(short_file)], "short"),
                ("unknown_stage", [f"{valid_a}:5"], "unknown stage"),
                ("bad_stage", [f"{valid_a}:abc"], "invalid stage"),
                ("saturated", [str(sat_file)], "saturated"),
                ("unlocked", [str(clean_file)], "did not lock"),
                ("incompatible_iter", [str(valid_a), str(clean_file)], "round 1"),
            ]
            for name, cli_args, expected_substr in cases:
                with self.subTest(case=name):
                    res = subprocess.run([sys.executable, str(PHASE_LOCK_SCRIPT), *cli_args],
                                         capture_output=True, text=True)
                    self.assertNotEqual(res.returncode, 0)
                    self.assertEqual(res.stdout, "")
                    self.assertNotIn("Traceback", res.stderr)
                    self.assertIn(expected_substr, res.stderr.lower())

            # Valid refit path must still succeed and match TEMPLATE_A.
            ok = subprocess.run([sys.executable, str(PHASE_LOCK_SCRIPT), "--name", "T", f"{valid_a}:0"],
                                capture_output=True, text=True, check=True)
            self.assertIn("best correlation with template A:", ok.stdout)
            self.assertIn("static final short[] TEMPLATE_T = {", ok.stdout)
            template, models = pl.refit([(t, 1500.0 * np.exp(x_a / 100.0))], rounds=4)
            self.assertEqual(len(template), 160)
            self.assertEqual(len(models), 1)
            corr = max(np.corrcoef(np.roll(pl.TEMPLATES["A"], i), template)[0, 1] for i in range(160))
            self.assertGreater(corr, 0.95)


if __name__ == "__main__":
    unittest.main()
