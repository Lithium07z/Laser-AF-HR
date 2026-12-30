"""Laser AF-HR v6 offline analyzer with numerical parity to the Android estimator.

phase_lock.py models the periodic light interference on up to 30 s, decides the rate and
its confidence, and divides a locked template out of the channels. The steps below then
produce waveform, beats and quality. A locked window skips steps 3 and 4.

1) Fuse normalized STK6D2X channels (h0, h5, h6) into % of DC
2) Fit ~64.0 ms (15.625 Hz) hardware lattice (preserving missing 8th cal slot)
3) Sliding-window out-of-band OMP carrier cancellation and interference detection on observed points
4) Harmonic-gated mod-8 settling removal (protects genuine 117.2 bpm = fs/8 heartbeats)
5) Natural cubic spline interpolation onto uniform 64 ms lattice
6) Zero-phase 2nd-order Butterworth HPF + LPF bandpass [0.7, 3.3] Hz (exact biquad parity with Java)
7) Harmonic-aware PSD + Biased-ACF discrete likelihood over 42..198 bpm (BeliefPPG emission)
8) MSPTDfast v2 on 25 Hz cubic spline -> 120 Hz cubic refinement -> upslope midpoints (Peralta 2019)
   -> Huang (2024) DAG beat selection -> HeartPy +/-28% IBI/HRV -> Multi-feature SQI
"""
import argparse
import json
import math
import os

import numpy as np
from scipy import interpolate, signal

if __package__:
    from .capture_files import latest_capture
else:
    from capture_files import latest_capture

try:
    import phase_lock
except ImportError:     # imported as tools.analyze_laf
    from tools import phase_lock

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA_DIR = os.path.join(ROOT, ".local_artifact")

SQRT2 = math.sqrt(2.0)
BPM_MIN = 42
BPM_MAX = 198
BPM_GRID = np.arange(BPM_MIN, BPM_MAX + 1, dtype=float)
BPM_CLASSES = len(BPM_GRID)


def _clamp(v: float, lo: float, hi: float) -> float:
    return max(lo, min(hi, v))


def _moving_avg(x: np.ndarray, half_win: int) -> np.ndarray:
    n = len(x)
    c = np.empty(n + 1, dtype=float)
    c[0] = 0.0
    np.cumsum(x, out=c[1:])
    idx = np.arange(n)
    a = np.maximum(0, idx - half_win)
    b = np.minimum(n - 1, idx + half_win)
    return (c[b + 1] - c[a]) / (b - a + 1)


def _biquad_run(x: np.ndarray, coeffs) -> np.ndarray:
    b0, b1, b2, a1, a2 = coeffs
    y = np.empty_like(x, dtype=float)
    z1 = 0.0
    z2 = 0.0
    for i in range(len(x)):
        xi = float(x[i])
        yi = b0 * xi + z1
        z1 = b1 * xi - a1 * yi + z2
        z2 = b2 * xi - a2 * yi
        y[i] = yi
    return y


def _biquad_filtfilt(x: np.ndarray, coeffs) -> np.ndarray:
    n = len(x)
    pad = min(24, n - 1)
    ext = np.empty(n + 2 * pad, dtype=float)
    for i in range(pad):
        ext[i] = 2.0 * x[0] - x[pad - i]
    ext[pad:pad + n] = x
    for i in range(pad):
        ext[pad + n + i] = 2.0 * x[n - 1] - x[n - 2 - i]
    fwd = _biquad_run(ext, coeffs)
    bwd = _biquad_run(fwd[::-1], coeffs)[::-1]
    return bwd[pad:pad + n].copy()


def bandpass_biquad(x: np.ndarray, fs: float, f_low: float, f_high: float) -> np.ndarray:
    """Zero-phase 2nd-order Butterworth HPF + LPF matching SignalProcessor.bandpass exactly."""
    n = len(x)
    if n < 12:
        return np.zeros(n, dtype=float)
    centered = x - float(np.mean(x))

    def hpf(fc: float):
        k = math.tan(math.pi * min(fc, fs * 0.45) / fs)
        k2 = k * k
        norm = 1.0 / (1.0 + SQRT2 * k + k2)
        b0 = norm
        return (b0, -2.0 * b0, b0, 2.0 * (k2 - 1.0) * norm, (1.0 - SQRT2 * k + k2) * norm)

    def lpf(fc: float):
        k = math.tan(math.pi * min(fc, fs * 0.45) / fs)
        k2 = k * k
        norm = 1.0 / (1.0 + SQRT2 * k + k2)
        b0 = k2 * norm
        return (b0, 2.0 * b0, b0, 2.0 * (k2 - 1.0) * norm, (1.0 - SQRT2 * k + k2) * norm)

    hp = _biquad_filtfilt(centered, hpf(f_low))
    return _biquad_filtfilt(hp, lpf(f_high))


def _sin_cos_var_red(km: np.ndarray, res: np.ndarray, fs_g: float, fc: float) -> float:
    w = 2.0 * math.pi * fc / fs_g
    ph = w * km
    sn = np.sin(ph)
    cs = np.cos(ph)
    s11 = float(np.dot(sn, sn))
    s12 = float(np.dot(sn, cs))
    s22 = float(np.dot(cs, cs))
    b1 = float(np.dot(sn, res))
    b2 = float(np.dot(cs, res))
    det = s11 * s22 - s12 * s12
    if abs(det) < 1e-12:
        return 0.0
    return ((s22 * b1 - s12 * b2) * b1 + (s11 * b2 - s12 * b1) * b2) / (det * len(km))


def _fit_multi_carrier4(km: np.ndarray, target: np.ndarray, fs_g: float, tones, inv_len: float) -> np.ndarray:
    tn = km * inv_len
    cols = []
    for fc in tones:
        ph = (2.0 * math.pi * fc / fs_g) * km
        sn = np.sin(ph)
        cs = np.cos(ph)
        cols.extend([sn, cs, tn * sn, tn * cs])
    X = np.column_stack(cols)
    A = X.T @ X
    A[np.diag_indices_from(A)] += 1e-9
    b = X.T @ target
    coef = np.linalg.solve(A, b)
    return X @ coef


def _interference_spacing(km, y_hp, fs, power, tones):
    """Mirror SignalProcessor.interferenceSpacing on observed, pre-subtraction samples."""
    if len(tones) < 2:
        return 0.0
    high = max(tones)
    base = fs - 2 * high
    if not 0.55 < base < 1.1:
        return 0.0
    other = tones[1] if high == tones[0] else tones[0]

    def line(f):
        return _sin_cos_var_red(km, y_hp, fs, f)

    if line(high) < 0.08 * power or line(other) < 0.08 * power:
        return 0.0
    best = best_total = weakest = 0.0
    for j in range(-10, 11):
        f = base + j * 0.004
        lines = [line(h * f) for h in (1, 2, 3)]
        total = sum(lines)
        if total > best_total:
            best, best_total, weakest = f, total, min(lines)
    if weakest < 0.01 * power or best_total < 0.10 * power:
        return 0.0
    # An in-band harmonic series alone is insufficient. Require two sidebands.
    sidebands = (other + j * best for j in (-2, -1, 1, 2))
    matches = sum(3.55 < f < 0.495 * fs and line(f) > 0.025 * power for f in sidebands)
    return best if matches >= 2 else 0.0


def _recover_interference(km, y_hp, fs, tones, spacing, inv_len):
    """Try a residual rate only when both halves support the same non-comb line."""
    if len(km) < 130 or km[-1] - km[0] < 10.0 * fs:
        return None
    high = max(tones)
    other = tones[1] if high == tones[0] else tones[0]
    lines = [j * spacing for j in range(1, 6)] + [high]
    for j in range(-2, 3):
        f = other + j * spacing
        if 3.55 < f < 0.495 * fs and abs(f - high) > 0.12:
            lines.append(f)
    residual = y_hp - _fit_multi_carrier4(km, y_hp, fs, lines, inv_len)
    reductions = [_sin_cos_var_red(km, residual, fs, bpm / 60.0) for bpm in BPM_GRID]
    peak = int(np.argmax(reductions))
    if reductions[peak] < 0.35 * (np.mean(residual ** 2) + 1e-12):
        return None
    f = BPM_GRID[peak] / 60.0
    for j in range(-4, 5):
        if min(abs(f - abs(j * spacing)), abs(f - abs(fs / 8 + j * spacing))) <= 0.09:
            return None
    mid = len(km) // 2
    for samples, values in ((km[:mid], residual[:mid]), (km[mid:], residual[mid:])):
        if _sin_cos_var_red(samples, values, fs, f) < 0.20 * (np.mean(values ** 2) + 1e-12):
            return None
    return residual, float(BPM_GRID[peak])


def oob_omp_clean_window(km: np.ndarray, yw: np.ndarray, fs_g: float, win_len: int):
    """Return cleaned samples, OMP tones, comb spacing and optional residual candidate."""
    ym = yw - float(np.mean(yw))
    half_win = max(5, math.floor(fs_g * 0.8 + 0.5))  # Java Math.round at 12.5
    y_hp = ym - _moving_avg(ym, half_win)
    tot_var = float(np.var(y_hp)) + 1e-12
    res = y_hp.copy()
    f_min = 3.55
    f_max = fs_g * 0.495
    if f_max <= f_min + 0.1:
        return yw.copy(), [], 0.0, None

    f_grid = np.linspace(f_min, f_max, 210)
    tones = []
    inv_len = 1.0 / max(1, win_len)
    for _ in range(3):
        if float(np.var(res)) < 1e-12:
            break
        best_f, best_red = 0.0, 0.0
        for fc in f_grid:
            if any(abs(fc - t) < 0.14 for t in tones):
                continue
            red = _sin_cos_var_red(km, res, fs_g, float(fc))
            if red > best_red:
                best_red, best_f = red, float(fc)
        if best_red / tot_var < 0.03:
            break
        f_lo = max(f_min, best_f - 0.02)
        f_hi = min(f_max, best_f + 0.02)
        for fc in np.linspace(f_lo, f_hi, 31):
            red = _sin_cos_var_red(km, res, fs_g, float(fc))
            if red > best_red:
                best_red, best_f = red, float(fc)
        tones.append(best_f)
        fit = _fit_multi_carrier4(km, y_hp, fs_g, tones, inv_len)
        res = y_hp - fit

    if not tones:
        return yw.copy(), [], 0.0, None
    spacing = _interference_spacing(km, y_hp, fs_g, tot_var, tones)
    if spacing > 0:
        recovery = _recover_interference(km, y_hp, fs_g, tones, spacing, inv_len)
        if recovery is not None:
            residual, candidate_bpm = recovery
            return residual, tones, spacing, candidate_bpm
    return yw - fit, tones, spacing, None


def safe_mod8_clean(uk: np.ndarray, y_clean: np.ndarray, fs_g: float):
    """Harmonic-gated mod-8 settling removal protecting genuine 117.2 bpm (= fs/8) heartbeats."""
    half_win = max(5, math.floor(fs_g * 0.8 + 0.5))
    y_det = y_clean - _moving_avg(y_clean, half_win)
    m8 = np.zeros(8, dtype=float)
    cnt = np.zeros(8, dtype=int)
    for r in range(8):
        mr = (uk & 7) == r
        cnt[r] = int(np.sum(mr))
        if cnt[r] >= 3:
            m8[r] = float(np.mean(y_det[mr]))
    m8_fill = m8.copy()
    for r in range(8):
        if cnt[r] < 3:
            m8_fill[r] = 0.5 * (m8[(r - 1) & 7] + m8[(r + 1) & 7])

    F8 = np.fft.fft(m8_fill)
    a1 = abs(F8[1])
    a34 = abs(F8[3]) + abs(F8[4])
    ratio = a34 / (a1 + 1e-9)
    k1_weight = _clamp((ratio - 0.28) / 0.22, 0.0, 1.0)
    F8[0] = 0.0
    F8[1] *= k1_weight
    F8[7] *= k1_weight
    m8_sub = np.real(np.fft.ifft(F8))

    out = y_clean.copy()
    for r in range(8):
        if cnt[r] >= 3:
            out[(uk & 7) == r] -= m8_sub[r]
    return out, k1_weight, ratio


def spectral_acf_likelihood(bp: np.ndarray, fs_g: float):
    """Harmonic-aware PSD + biased-ACF discrete likelihood over 42..198 bpm (BeliefPPG emission)."""
    n = len(bp)
    bp0 = bp - float(np.mean(bp))
    e0 = float(np.dot(bp0, bp0)) + 1e-18
    hann = 0.5 - 0.5 * np.cos(2.0 * math.pi * np.arange(n) / max(1, n - 1))
    xw = bp0 * hann

    max_bpm_eval = min(396.0, fs_g * 0.48 * 60.0)
    n_eval = max(1, int(math.floor((max_bpm_eval - 40.0) * 2.0)) + 1)
    f_eval = (40.0 + 0.5 * np.arange(n_eval)) / 60.0
    ang = -2.0 * math.pi * np.outer(f_eval, np.arange(n)) / fs_g
    spec = np.abs(np.exp(1j * ang) @ xw) ** 2

    p_fund = np.zeros(BPM_CLASSES, dtype=float)
    for i in range(BPM_CLASSES):
        idx = ((BPM_MIN + i) - 40) * 2
        if 0 <= idx < n_eval:
            p_fund[i] = float(spec[idx])
    med_p = float(np.median(p_fund)) + 1e-18
    snr_grid = p_fund / med_p
    raw_idx = int(np.argmax(snr_grid))
    peak_snr = float(snr_grid[raw_idx])

    max_lag = min(n - 2, int(math.ceil(fs_g * 60.0 / 40.0)) + 2)
    acf = np.zeros(max(2, max_lag + 1), dtype=float)
    for lag in range(1, max_lag + 1):
        acf[lag] = float(np.dot(bp0[:-lag], bp0[lag:])) / e0

    acf_grid = np.zeros(BPM_CLASSES, dtype=float)
    for i in range(BPM_CLASSES):
        lag_f = fs_g * 60.0 / (BPM_MIN + i)
        l0 = int(math.floor(lag_f))
        if 1 <= l0 < max_lag:
            frac = lag_f - l0
            acf_grid[i] = acf[l0] + frac * (acf[l0 + 1] - acf[l0])

    score = np.zeros(BPM_CLASSES, dtype=float)
    for i in range(BPM_CLASSES):
        b = float(BPM_MIN + i)
        pf = float(snr_grid[i])
        idx2 = int(round((2.0 * b - 40.0) * 2.0))
        p2 = float(spec[idx2] / med_p) if (2.0 * b <= 395.0 and 0 <= idx2 < n_eval) else 0.0
        gate = _clamp((pf - 2.0) / 3.0, 0.0, 1.0)
        s = (pf + 0.55 * gate * p2) * (1.0 + 1.8 * max(0.0, float(acf_grid[i])))
        if b > 105.0 and 0.5 * b >= BPM_MIN:
            j_half = math.floor(0.5 * b + 0.5) - BPM_MIN  # Math.round rounds half-integers up
            lo_h = max(0, j_half - 5)
            hi_h = min(BPM_CLASSES - 1, j_half + 5)
            p_half = float(np.max(snr_grid[lo_h:hi_h + 1]))
            acf_half = float(np.max(acf_grid[lo_h:hi_h + 1]))
            if p_half >= 3.0 and acf_half > acf_grid[i] + 0.03:
                s *= 0.25
        score[i] = s

    best_idx = int(np.argmax(score))
    hr_est = float(BPM_MIN + best_idx)
    if 0 < best_idx < BPM_CLASSES - 1:
        a, b_v, c = float(score[best_idx - 1]), float(score[best_idx]), float(score[best_idx + 1])
        den = a - 2.0 * b_v + c
        if abs(den) > 1e-12:
            hr_est += _clamp(0.5 * (a - c) / den, -0.5, 0.5)

    temp = 3.0 * _clamp((peak_snr - 2.5) / 10.0, 0.15, 1.0)
    log_s = np.log1p(np.maximum(0.0, score))
    logits = temp * (log_s - float(np.max(log_s)))
    prob = np.exp(logits)
    prob /= float(np.sum(prob)) + 1e-18

    return {
        "snr_grid": snr_grid,
        "acf_grid": acf_grid,
        "score": score,
        "prob": prob,
        "hr_raw": float(BPM_MIN + raw_idx),
        "snr_raw": peak_snr,
        "hr_est": hr_est,
    }


def msptdfast_v2(sig: np.ndarray, fs: float, win_s: float = 6.0, overlap_s: float = 1.2):
    """MSPTDfast v2 (Charlton et al., Physiol. Meas. 2025) on systolic-up PPG at ~25 Hz."""
    n = len(sig)
    if n < int(fs * 2.5):
        return np.array([], dtype=int), np.array([], dtype=int)
    win_n = min(n, max(int(round(win_s * fs)), int(round(3.0 * fs))))
    step_n = max(1, win_n - int(round(overlap_s * fs)))
    starts = list(range(0, max(1, n - win_n + 1), step_n))
    if starts[-1] + win_n < n:
        starts.append(n - win_n)

    peak_marks = np.zeros(n, dtype=bool)
    onset_marks = np.zeros(n, dtype=bool)
    g_floor = max(2, int(round(0.15 * fs)))

    for s0 in starts:
        m = min(win_n, n - s0)
        seg = sig[s0:s0 + m]
        t_idx = np.arange(m, dtype=float)
        sl, ic = np.polyfit(t_idx, seg, 1)
        x = seg - (sl * t_idx + ic)
        L = min(m // 2 - 1, int(math.floor(fs)))
        if L < 2:
            continue
        lms_max = np.zeros((L, m), dtype=np.uint8)
        lms_min = np.zeros((L, m), dtype=np.uint8)
        for k in range(1, L + 1):
            c = x[k:m - k]
            lms_max[k - 1, k:m - k] = ((c > x[:m - 2 * k]) & (c > x[2 * k:])).astype(np.uint8)
            lms_min[k - 1, k:m - k] = ((c < x[:m - 2 * k]) & (c < x[2 * k:])).astype(np.uint8)
        g_max = max(g_floor, min(L, int(np.argmax(lms_max.sum(axis=1))) + 1))
        g_min = max(g_floor, min(L, int(np.argmax(lms_min.sum(axis=1))) + 1))
        peak_marks[s0 + np.where(lms_max[:g_max].sum(axis=0) == g_max)[0]] = True
        onset_marks[s0 + np.where(lms_min[:g_min].sum(axis=0) == g_min)[0]] = True

    min_sep = max(2, int(round(0.20 * fs)))

    def dedup(marks, keep_max: bool):
        out = []
        for idx in np.where(marks)[0]:
            i = int(idx)
            if out and i - out[-1] < min_sep:
                if (keep_max and sig[i] > sig[out[-1]]) or ((not keep_max) and sig[i] < sig[out[-1]]):
                    out[-1] = i
            else:
                out.append(i)
        return out

    peaks = dedup(peak_marks, True)
    onsets = dedup(onset_marks, False)
    if len(peaks) < 2 or len(onsets) < 2:
        return np.array(peaks, dtype=int), np.array(onsets, dtype=int)

    events = sorted([(i, 0) for i in onsets] + [(i, 1) for i in peaks], key=lambda ev: (ev[0], ev[1]))
    clean = []
    for idx, kind in events:
        if not clean:
            if kind == 0:
                clean.append((idx, kind))
            continue
        p_idx, p_kind = clean[-1]
        if kind == p_kind:
            if (kind == 1 and sig[idx] > sig[p_idx]) or (kind == 0 and sig[idx] < sig[p_idx]):
                clean[-1] = (idx, kind)
        elif idx > p_idx:
            clean.append((idx, kind))
    if clean and clean[-1][1] == 0:
        clean.pop()
    return (
        np.array([i for i, k in clean if k == 1], dtype=int),
        np.array([i for i, k in clean if k == 0], dtype=int),
    )


def refine_and_dag_beats(wave_up: np.ndarray, fs_g: float, peaks_det: np.ndarray,
                         onsets_det: np.ndarray, fs_det: float, hr_prior_bpm: float):
    """120 Hz natural cubic spline refinement -> upslope midpoints -> Huang (2024) DAG beat selection."""
    n_grid = len(wave_up)
    cs = interpolate.CubicSpline(np.arange(n_grid, dtype=float), wave_up, bc_type="natural")
    fs_up = 120.0
    dur_sec = (n_grid - 1) / fs_g
    n_up = max(20, int(math.floor(dur_sec * fs_up)) + 1)
    idx_up = (np.arange(n_up, dtype=float) / fs_up) * fs_g
    w_up = cs(np.clip(idx_up, 0.0, float(n_grid - 1)))
    r = int(round(0.08 * fs_up))
    w_sd = float(np.std(w_up)) + 1e-12

    t_p, t_o, t_m, amps = [], [], [], []
    for j in range(min(len(peaks_det), len(onsets_det))):
        to0 = onsets_det[j] / fs_det
        tp0 = peaks_det[j] / fs_det
        if tp0 <= to0:
            continue
        io0 = int(round(to0 * fs_up))
        ip0 = int(round(tp0 * fs_up))
        lo_o, hi_o = max(0, io0 - r), min(n_up - 1, io0 + r)
        lo_p, hi_p = max(0, ip0 - r), min(n_up - 1, ip0 + r)
        if lo_o >= hi_o or lo_p >= hi_p:
            continue
        io = lo_o + int(np.argmin(w_up[lo_o:hi_o + 1]))
        ip = lo_p + int(np.argmax(w_up[lo_p:hi_p + 1]))
        if ip <= io + 2:
            continue
        amp = float(w_up[ip] - w_up[io])
        if amp < 0.25 * w_sd:
            continue
        mid_v = 0.5 * (w_up[io] + w_up[ip])
        tm = 0.5 * (io + ip) / fs_up
        for k in range(io + 1, ip + 1):
            if w_up[k] >= mid_v:
                frac = (mid_v - w_up[k - 1]) / max(float(w_up[k] - w_up[k - 1]), 1e-12)
                tm = (k - 1 + frac) / fs_up
                break
        t_o.append(io / fs_up)
        t_p.append(ip / fs_up)
        t_m.append(tm)
        amps.append(amp)

    t_p = np.array(t_p, dtype=float)
    t_o = np.array(t_o, dtype=float)
    t_m = np.array(t_m, dtype=float)
    amp_arr = np.array(amps, dtype=float)
    m = len(t_m)
    if m < 4 or (not math.isfinite(hr_prior_bpm)) or hr_prior_bpm < 40.0:
        return t_p, t_o, t_m

    ibi_avg = 60.0 / hr_prior_bpm
    med_amp = float(np.median(amp_arr)) + 1e-9
    dp = np.full(m, 1e9, dtype=float)
    prev = np.full(m, -1, dtype=int)
    for i in range(m):
        if t_m[i] - t_m[0] <= 1.8 * ibi_avg:
            dp[i] = 0.4 * ((t_m[i] - t_m[0]) / ibi_avg)
    for i in range(m):
        if dp[i] >= 1e8:
            continue
        for j in range(i + 1, m):
            dt = t_m[j] - t_m[i]
            if dt < 0.55 * ibi_avg:
                continue
            if dt > 2.35 * ibi_avg:
                break
            e1 = (dt - ibi_avg) / ibi_avg
            e2 = (dt - 2.0 * ibi_avg) / ibi_avg
            step_cost = min(e1 * e1, e2 * e2 + 0.45)
            amp_pen = 0.08 * max(0.0, 1.0 - amp_arr[j] / med_amp)
            cand = dp[i] + step_cost + amp_pen
            if cand < dp[j]:
                dp[j] = cand
                prev[j] = i
    best_end, best_cost = -1, 1e9
    for i in range(m):
        if t_m[-1] - t_m[i] <= 1.8 * ibi_avg and dp[i] < 1e8:
            end_cost = dp[i] + 0.4 * ((t_m[-1] - t_m[i]) / ibi_avg)
            if end_cost < best_cost:
                best_cost, best_end = end_cost, i
    if best_end < 0:
        return t_p, t_o, t_m
    sel = []
    cur = best_end
    while cur >= 0:
        sel.append(cur)
        cur = int(prev[cur])
    sel.reverse()
    if len(sel) < 3:
        return t_p, t_o, t_m
    idx = np.array(sel, dtype=int)
    return t_p[idx], t_o[idx], t_m[idx]


def fixed_width_tsqi(wave_up: np.ndarray, fs_g: float, t_peaks: np.ndarray, med_ibi: float) -> float:
    """Orphanidou (2015) / pyPPG fixed-width beat-centered template correlation SQI."""
    if len(t_peaks) < 3 or (not math.isfinite(med_ibi)) or med_ibi < 0.30 or med_ibi > 1.50:
        return 0.0
    half = 0.5 * med_ibi
    dur = (len(wave_up) - 1) / fs_g
    tg = np.arange(len(wave_up), dtype=float) / fs_g
    n_tmpl = 32
    beats = []
    for tp in t_peaks:
        if tp - half < 0.0 or tp + half > dur:
            continue
        grid = np.linspace(tp - half, tp + half, n_tmpl)
        seg = np.interp(grid, tg, wave_up)
        seg = seg - float(np.mean(seg))
        sd = float(np.std(seg))
        if sd > 1e-9:
            beats.append(seg / sd)
    if len(beats) < 3:
        return 0.0
    B = np.array(beats)
    tmpl = np.mean(B, axis=0)
    tmpl = tmpl - float(np.mean(tmpl))
    tn = float(np.linalg.norm(tmpl)) + 1e-12
    corrs = [float(np.dot(b, tmpl) / (np.linalg.norm(b) * tn + 1e-12)) for b in B]
    return float(np.mean(corrs))


def _fuse_normalized_pct(h0: np.ndarray, h5: np.ndarray, h6: np.ndarray) -> np.ndarray:
    m0, m5, m6 = float(np.mean(h0)), float(np.mean(h5)), float(np.mean(h6))
    acc = np.zeros(len(h0), dtype=float)
    cnt_ch = 0
    for arr, mu in ((h0, m0), (h5, m5), (h6, m6)):
        if abs(mu) > 1e-3:
            acc += (arr - mu) / mu * 100.0
            cnt_ch += 1
    return acc / cnt_ch if cnt_ch > 0 else acc


def _omp_and_mod8_clean(uk_seg: np.ndarray, y_seg: np.ndarray, fs_g: float,
                        win_s: float = 12.0, step_s: float = 4.0):
    uk_rel = uk_seg - int(uk_seg[0])
    n_grid_seg = int(uk_rel[-1]) + 1
    w_k = math.floor(win_s * fs_g + 0.5)
    st_k = max(1, math.floor(step_s * fs_g + 0.5))
    if n_grid_seg <= w_k + 20:
        starts = [0]
        w_k = n_grid_seg
    else:
        starts = list(range(0, n_grid_seg - w_k + 1, st_k))
        if starts[-1] + w_k < n_grid_seg:
            starts.append(n_grid_seg - w_k)

    y_cln = np.zeros_like(y_seg)
    w_sum = np.zeros_like(y_seg)
    fcs = []
    tones_first = []
    interference_hz = 0.0
    recovered_hz = 0.0
    recovered_candidates = []
    for k_a in starts:
        k_b = min(n_grid_seg, k_a + w_k)
        m = (uk_rel >= k_a) & (uk_rel < k_b)
        if int(np.sum(m)) < 40:
            continue
        km = uk_rel[m] - k_a
        res, tones, spacing, candidate = oob_omp_clean_window(km, y_seg[m], fs_g, k_b - k_a)
        if candidate is not None:
            recovered_hz = spacing
            recovered_candidates.append(candidate)
        elif spacing > 0:
            interference_hz = spacing
        if tones:
            fcs.append(tones[0])
            if not tones_first:
                tones_first = tones
        win_w = 0.5 - 0.5 * np.cos(2.0 * math.pi * (km + 0.5) / ((k_b - k_a) + 1.0)) + 1e-3
        y_cln[m] += res * win_w
        w_sum[m] += win_w
    y_cln = np.where(w_sum > 0, y_cln / np.maximum(w_sum, 1e-9), y_seg)
    y_cln2, k1_w, m8_ratio = safe_mod8_clean(uk_seg, y_cln, fs_g)
    return y_cln2, fcs, tones_first, interference_hz, recovered_hz, recovered_candidates, k1_w, m8_ratio


def _finalize_stage_diagnostics(uk: np.ndarray, n_grid: int, fs_g: float, best_err: float, miss_m8,
                                y_raw: np.ndarray, y_cln2: np.ndarray, fcs, tones_first,
                                k1_w: float, m8_ratio: float, interference_hz: float, recovered_hz: float,
                                recovered_candidates=(), hr_est_override=None,
                                evidence=None, evidence_start_s: float = math.nan,
                                evidence_end_s: float = math.nan, check_v5_agreement: bool = False):
    idx = np.arange(n_grid, dtype=float)
    tg = idx / fs_g
    g_raw = np.interp(idx, uk.astype(float), y_raw)
    g_cln = interpolate.CubicSpline(uk.astype(float), y_cln2, bc_type="natural")(idx)

    bp_raw = bandpass_biquad(g_raw, fs_g, 0.7, 3.3)
    bp_cln = bandpass_biquad(g_cln, fs_g, 0.7, 3.3)
    wave_up = -bp_cln

    nperseg = min(len(bp_cln), int(fs_g * 16))
    f, pr = signal.welch(bp_raw, fs=fs_g, nperseg=nperseg, nfft=8192)
    _, pc = signal.welch(bp_cln, fs=fs_g, nperseg=nperseg, nfft=8192)
    bd = (f >= 0.7) & (f <= 3.3)

    def spec_metrics(p):
        med = float(np.median(p[bd])) + 1e-18
        pks, _ = signal.find_peaks(p[bd], distance=15)
        top = sorted([(float(p[bd][i] / med), float(f[bd][i] * 60.0)) for i in pks], reverse=True)[:4]
        c97 = float(p[(f >= 94 / 60) & (f <= 100 / 60)].max() / med)
        c117 = float(p[(f >= 114 / 60) & (f <= 121 / 60)].max() / med)
        c137 = float(p[(f >= 134 / 60) & (f <= 141 / 60)].max() / med)
        return top, c97, c117, c137

    top_raw, r97, r117, r137 = spec_metrics(pr)
    top_cln, c97, c117, c137 = spec_metrics(pc)

    spec = spectral_acf_likelihood(bp_cln, fs_g)
    hr_est = spec["hr_est"] if hr_est_override is None else hr_est_override
    if check_v5_agreement and recovered_hz and not interference_hz and (
            not math.isfinite(hr_est) or any(abs(hr_est - bpm) > 4.0 for bpm in recovered_candidates)):
        interference_hz = recovered_hz
    if interference_hz:
        recovered_hz = 0.0
    snr_est = spec["snr_raw"]

    cs_w = interpolate.CubicSpline(idx, wave_up, bc_type="natural")
    dur_sec = (n_grid - 1) / fs_g
    fs_det = 25.0
    n_det = max(20, int(math.floor(dur_sec * fs_det)) + 1)
    w_det = cs_w(np.clip((np.arange(n_det, dtype=float) / fs_det) * fs_g, 0.0, float(n_grid - 1)))
    peaks_det, onsets_det = msptdfast_v2(w_det, fs_det, win_s=6.0, overlap_s=1.2)
    t_peaks, t_onsets, t_mids = refine_and_dag_beats(wave_up, fs_g, peaks_det, onsets_det, fs_det, hr_est)

    hr_ibi = float("nan")
    rmssd = float("nan")
    sdnn = float("nan")
    mean_ibi = float("nan")
    med_ibi = float("nan")
    valid_ibi_frac = 0.0
    good = np.array([], dtype=float)
    if len(t_mids) >= 3:
        raw_ibi = np.diff(t_mids)
        phys = raw_ibi[(raw_ibi >= 0.30) & (raw_ibi <= 1.50)]
        if len(phys) >= 2:
            med_ibi = float(np.median(phys))
            tol = max(0.28 * med_ibi, 0.16)
            good = phys[np.abs(phys - med_ibi) <= tol]
            valid_ibi_frac = len(good) / max(1, len(raw_ibi))
            if len(good) >= 2:
                mean_s = float(np.mean(good))
                mean_ibi = mean_s * 1000.0
                hr_ibi = 60.0 / mean_s
                sdnn = float(np.std(good) * 1000.0)
                if len(good) >= 3:
                    rmssd = float(np.sqrt(np.mean(np.diff(good) ** 2)) * 1000.0)

    ibi_tmpl = med_ibi if math.isfinite(med_ibi) else (60.0 / max(hr_est, 42.0))
    tsqi = fixed_width_tsqi(wave_up, fs_g, t_peaks, ibi_tmpl)
    p_tot = float(np.sum(spec["snr_grid"])) + 1e-12
    m_card = (np.abs(BPM_GRID - hr_est) <= 6.0) | (np.abs(BPM_GRID - 2.0 * hr_est) <= 10.0)
    rsqi = float(np.sum(spec["snr_grid"][m_card]) / p_tot)
    hr_bin = max(0, min(BPM_CLASSES - 1, int(round(hr_est)) - BPM_MIN))
    acf_at_hr = float(spec["acf_grid"][hr_bin])
    prob = spec["prob"]
    mu_p = float(np.dot(BPM_GRID, prob))
    sigma_bpm = math.sqrt(max(0.0, float(np.dot((BPM_GRID - mu_p) ** 2, prob))))
    agree = (
        _clamp(1.0 - abs(hr_est - hr_ibi) / max(hr_est, 1.0) / 0.25, 0.0, 1.0)
        if (math.isfinite(hr_ibi) and hr_est > 0.0)
        else 0.0
    )
    sqi = _clamp(
        0.18 * _clamp((snr_est - 4.0) / 16.0, 0.0, 1.0)
        + 0.24 * _clamp((rsqi - 0.22) / 0.45, 0.0, 1.0)
        + 0.24 * _clamp(acf_at_hr / 0.55, 0.0, 1.0)
        + 0.14 * _clamp((tsqi - 0.50) / 0.45, 0.0, 1.0)
        + 0.12 * _clamp(1.0 - (sigma_bpm - 2.0) / 22.0, 0.0, 1.0)
        + 0.08 * (valid_ibi_frac * agree),
        0.0,
        1.0,
    )

    return {
        "fs_g": fs_g,
        "jitter_ms": best_err * 1000.0,
        "fc_mean": float(np.mean(fcs)) if fcs else 7.475,
        "tones_hz": tones_first,
        "interference_hz": interference_hz,
        "recovered_hz": recovered_hz,
        "evidence": evidence,
        "evidence_start_s": evidence_start_s,
        "evidence_end_s": evidence_end_s,
        "k1_weight": k1_w,
        "m8_ratio": m8_ratio,
        "miss_m8": miss_m8,
        "ac_dc_pct": float(np.std(bp_cln)),
        "hr_est": hr_est,
        "hr_raw": spec["hr_raw"],
        "snr": snr_est,
        "sqi": sqi,
        "tsqi": tsqi,
        "rsqi": rsqi,
        "acf": acf_at_hr,
        "sigma_bpm": sigma_bpm,
        "prob": prob,
        "top_raw": top_raw,
        "top_cln": top_cln,
        "r97": r97,
        "c97": c97,
        "r117": r117,
        "c117": c117,
        "r137": r137,
        "c137": c137,
        "beats": len(t_mids),
        "mean_ibi_ms": mean_ibi,
        "ibi_ms": (good * 1000.0).tolist(),
        "hr_ibi": hr_ibi,
        "rmssd_ms": rmssd,
        "sdnn_ms": sdnn,
        "tg": tg,
        "bp_cln": bp_cln,
        "t_beats": t_peaks,
        "t_mids": t_mids,
        "f": f,
        "pr": pr,
        "pc": pc,
        "bd": bd,
    }


def dealias_stage(t_u: np.ndarray, h0: np.ndarray, h5: np.ndarray, h6: np.ndarray,
                  win_s: float = 12.0, step_s: float = 4.0, lock: phase_lock.Model = None):
    """Return diagnostic values from the Java-equivalent DSP.

    The phase lock decides the rate. If it is locked, its template is already
    divided out of the channels. Without a lock this is the v5 estimator.

    Withhold rates for nonzero interference_hz. Withhold beat and interval
    details for either interference_hz or recovered_hz, both in Hz of spacing.
    """
    y_all = _fuse_normalized_pct(h0, h5, h6)

    # 1. Fit exact ~64.0 ms (15.625 Hz) STK6D2X hardware lattice
    slope, best_err, raw_k = phase_lock.fit_slots(t_u - t_u[0])
    fs_g = 1.0 / slope

    uk_list, y_list = [], []
    prev_k = -1
    for i in range(len(raw_k)):
        ki = int(raw_k[i])
        if ki <= prev_k:
            continue
        uk_list.append(ki)
        y_list.append(float(y_all[i]))
        prev_k = ki
    uk = np.array(uk_list, dtype=int)
    y = np.array(y_list, dtype=float)
    n_grid = int(uk[-1]) + 1
    present = np.zeros(n_grid, dtype=bool)
    present[uk] = True
    miss_m8 = [int(np.sum(~present[r::8])) for r in range(8)]

    locked = lock is not None and lock.removed is not None
    if locked:
        y_cln2, fcs, tones_first = y, [lock.rate_hz], []
        interference_hz, recovered_hz, recovered_candidates = 0.0, lock.rate_hz, []
        k1_w, m8_ratio = 0.0, 0.0
    else:
        y_cln2, fcs, tones_first, interference_hz, recovered_hz, recovered_candidates, k1_w, m8_ratio = (
            _omp_and_mod8_clean(uk, y, fs_g, win_s=win_s, step_s=step_s)
        )
    if lock is not None and lock.unresolved_hz > 0:
        interference_hz = lock.unresolved_hz
    return _finalize_stage_diagnostics(
        uk, n_grid, fs_g, best_err, miss_m8, y, y_cln2, fcs, tones_first,
        k1_w, m8_ratio, interference_hz, recovered_hz,
        recovered_candidates=recovered_candidates,
        hr_est_override=None if lock is None else lock.likeliest_bpm,
        evidence=None if lock is None else lock.lb,
        evidence_start_s=float("nan") if lock is None else lock.evidence_start_s,
        evidence_end_s=float("nan") if lock is None else lock.evidence_end_s,
        check_v5_agreement=not locked,
    )


def _contact_runs(sub: np.ndarray):
    """Yield contiguous accepted updates. Spike removal depends on the replay window."""
    rows = sub[sub[:, 4] == 0]
    active, run = False, []
    for r in rows:
        near = r[14] >= 16 and 0 < r[15] <= 30
        accepted = (r[15] <= 30 and np.isfinite(r[[5, 10, 11]]).all()
                    and r[5] >= (400 if near else 900) and min(r[10], r[11]) > 0)
        # All arrivals can expire contact, but only accepted camera timestamps
        # participate in ContactWindow's monotonicity and gap checks.
        if run and (r[3] - run[-1][3] >= 550 or (accepted and not 0 < r[2] - run[-1][2] <= 550)):
            if active:
                yield np.asarray(run)
            active, run = False, []
        if not accepted:
            if not active:
                run.clear()
            continue
        while not active and run and r[3] - run[0][3] > 350:
            run.pop(0)
        run.append(r)
        active = len(run) >= 3
    if active:
        yield np.asarray(run)


def _without_spikes(run):
    data = np.asarray(run)
    if len(data) < 3:
        return data
    h = data[:, 5].astype(np.float32)
    # At either end compare to the two samples on the available side.
    a = np.r_[h[2], h[:-1]]
    c = np.r_[h[1:], h[-3]]
    keep = (h <= 1.75 * np.maximum(a, c)) & (1.75 * h >= np.minimum(a, c))
    return data[keep]


def _usable_contact(rows):
    return len(rows) >= 55 and rows[-1, 2] - rows[0, 2] >= 3500


def _extract_stages_from_obj(obj: dict):
    """Support both v3/v4 lafRows captures and legacy v2 hrmFrames recordings."""
    meta = obj.get("meta", {})
    out = []
    if "lafRows" in obj:
        rows = np.array(obj.get("lafRows", []), dtype=float)
        if len(rows) < 30:
            return out
        for st in meta.get("stages", []):
            sub = rows[rows[:, 0] == st["idx"]]
            if len(sub) < 30:
                continue
            t_all = (sub[:, 2] - sub[0, 2]) / 1000.0
            cam_fps = (len(t_all) - 1) / t_all[-1] if t_all[-1] > 0 else 0.0
            runs = list(_contact_runs(sub))
            if not runs:
                print(f"  {st['label']}: no confirmed contact")
            for i, run in enumerate(runs, 1):
                label = st["label"] if len(runs) == 1 else f"{st['label']}#{i}"
                raw_run = run
                trimmed = run[(run[:, 2] >= run[0, 2] + 1000) & (run[:, 2] <= run[-1, 2] - 300)]
                uniq = _without_spikes(trimmed)
                if _usable_contact(uniq):
                    run = trimmed
                else:
                    uniq = _without_spikes(run)
                if not _usable_contact(uniq):
                    print(f"  {label}: insufficient contact samples ({len(uniq)})")
                    continue
                t_u = (uniq[:, 2] - uniq[0, 2]) / 1000.0
                out.append({
                    "label": label,
                    "cam_fps": cam_fps,
                    "contact_rows": run,
                    "raw_contact_rows": raw_run,
                    "med_dist": float(np.median(uniq[:, 15])),
                    "t_u": t_u,
                    "h0": uniq[:, 5],
                    "h5": uniq[:, 10],
                    "h6": uniq[:, 11],
                })
    elif "hrmFrames" in obj:
        hf = obj.get("hrmFrames", [])
        ts, h0, h5, h6 = [], [], [], []
        prev = None
        for fr in hf:
            hv = fr.get("v")
            if not hv or len(hv) < 7:
                continue
            key = (hv[0], hv[5], hv[6])
            if key == prev:
                continue
            prev = key
            ts.append(fr["tsMs"])
            h0.append(hv[0])
            h5.append(hv[5])
            h6.append(hv[6])
        if len(ts) >= 50:
            t_u = (np.array(ts, dtype=float) - ts[0]) / 1000.0
            h0, h5, h6 = np.array(h0, float), np.array(h5, float), np.array(h6, float)
            m = (t_u >= 2.0) & (t_u <= t_u[-1] - 0.5)
            if int(np.sum(m)) >= 45:
                t_u, h0, h5, h6 = t_u[m] - t_u[m][0], h0[m], h5[m], h6[m]
            t_span = (hf[-1]["tsMs"] - hf[0]["tsMs"]) / 1000.0 if len(hf) > 1 else 0.0
            cam_fps = (len(hf) - 1) / t_span if t_span > 0 else 0.0
            out.append({
                "label": meta.get("scenario", "hrmFrames"),
                "cam_fps": cam_fps,
                "med_dist": -1.0,
                "t_u": t_u,
                "h0": h0,
                "h5": h5,
                "h6": h6,
            })
    return out


def estimate_contact(t, h0, h5, h6):
    """Java ContactWindow.estimate after spike removal: lock on the history, estimate on its last 12.5 s."""
    lock, used = phase_lock.lock(t, h0)
    if lock.removed is not None:
        scale = np.exp(-lock.removed / 100)
        t, h0, h5, h6 = t[used], h0[used] * scale, h5[used] * scale, h6[used] * scale
    m = t >= t[-1] - phase_lock.WINDOW_S
    return dealias_stage(t[m], h0[m], h5[m], h6[m], lock=lock)


STARTUP_WINDOW_MS = 4000.0
STARTUP_CUT_MS = 3000.0
STARTUP_MIN_BIN = 8
STARTUP_PLATEAU_RATIO = 1.10
STARTUP_STEP_RATIO = 1.20


def _has_startup_step_down(rows: np.ndarray, t0_ms: float = None) -> bool:
    """Detect a clear startup baseline step down between [0,2)s and [2,4)s plateaus."""
    if len(rows) == 0:
        return False
    if t0_ms is None:
        t0_ms = float(rows[0, 2])
    dt = rows[:, 2] - t0_ms
    medians = []
    for b in range(4):
        vals = rows[(dt >= b * 1000.0) & (dt < (b + 1) * 1000.0), 5]
        if len(vals) < STARTUP_MIN_BIN:
            return False
        medians.append(float(np.median(vals)))
    min01, max01 = min(medians[0], medians[1]), max(medians[0], medians[1])
    min23, max23 = min(medians[2], medians[3]), max(medians[2], medians[3])
    if not (math.isfinite(min01) and math.isfinite(max01) and math.isfinite(min23) and math.isfinite(max23)):
        return False
    if min01 <= 0.0 or min23 <= 0.0:
        return False
    return (max01 / min01 <= STARTUP_PLATEAU_RATIO
            and max23 / min23 <= STARTUP_PLATEAU_RATIO
            and min01 >= STARTUP_STEP_RATIO * max23)


class DisplaySmoother:
    """Display-only causal smoother for high-confidence filtered HR estimates."""

    MAX_GAP_S = 1.5
    MAX_STEP_BPM = 3.0
    TAU_S = 2.0

    def __init__(self):
        self.last_evidence_end_s = float("nan")
        self.last_bpm = float("nan")

    def reset(self):
        self.last_evidence_end_s = float("nan")
        self.last_bpm = float("nan")

    def apply(self, evidence_end_s: float, raw_bpm: float, filtered: bool, displayable: bool) -> float:
        if not displayable or not math.isfinite(raw_bpm):
            self.reset()
            return float("nan")
        if not filtered or not math.isfinite(evidence_end_s):
            self.reset()
            return float(raw_bpm)
        if (not math.isfinite(self.last_bpm) or not math.isfinite(self.last_evidence_end_s)
                or evidence_end_s < self.last_evidence_end_s):
            self.last_evidence_end_s = float(evidence_end_s)
            self.last_bpm = float(raw_bpm)
            return float(raw_bpm)
        if evidence_end_s == self.last_evidence_end_s:
            return self.last_bpm
        dt = float(evidence_end_s) - self.last_evidence_end_s
        if dt <= self.MAX_GAP_S and abs(raw_bpm - self.last_bpm) <= self.MAX_STEP_BPM:
            out = self.last_bpm + (1.0 - math.exp(-dt / self.TAU_S)) * (raw_bpm - self.last_bpm)
        else:
            out = float(raw_bpm)
        self.last_evidence_end_s = float(evidence_end_s)
        self.last_bpm = out
        return out


def _tracking_summary(st):
    """Repeat the live display decision every second. Unresolved interference restarts the tracker."""
    rows = st.get("contact_rows")
    if rows is None:    # Legacy hrmFrames lack the staged contact metadata.
        rows = np.zeros((len(st["t_u"]), 19))
        rows[:, 2], rows[:, 5], rows[:, 10], rows[:, 11] = st["t_u"] * 1000, st["h0"], st["h5"], st["h6"]
    summary = {"windows": 0, "flagged": 0, "recovered": 0, "any_filtered": False,
               "shown": [], "best_confidence": 0.0}
    if len(rows) == 0:
        return summary
    has_contact = "contact_rows" in st
    step_rows = st.get("raw_contact_rows", rows)
    step_t0_ms = float(step_rows[0, 2]) if len(step_rows) else 0.0
    startup_decided = not has_contact
    cut_cam_ms = float("-inf")
    times = (rows[:, 2] - rows[0, 2]) / 1000.0
    step_times = (step_rows[:, 2] - rows[0, 2]) / 1000.0
    tracker = phase_lock.PulseTracker()
    smoother = DisplaySmoother()
    for end in np.arange(5.0, times[-1] + 0.01, 1.0):
        if not startup_decided:
            avail_step = step_rows[step_times <= end]
            if len(avail_step) == 0 or float(avail_step[-1, 2]) - step_t0_ms < STARTUP_WINDOW_MS:
                smoother.reset()
                continue
            startup_decided = True
            if _has_startup_step_down(avail_step, step_t0_ms):
                cut_cam_ms = step_t0_ms + STARTUP_CUT_MS
        past = rows[(times >= end - phase_lock.HISTORY_S) & (times <= end) & (rows[:, 2] >= cut_cam_ms)]
        if has_contact:
            past = _without_spikes(past)
        if len(past) < 55 or not _usable_contact(past[past[:, 2] >= past[-1, 2] - 1000 * phase_lock.WINDOW_S]):
            smoother.reset()
            continue
        summary["windows"] += 1
        result = estimate_contact(past[:, 2] / 1000.0, past[:, 5], past[:, 10], past[:, 11])
        if result["interference_hz"] > 0:
            summary["flagged"] += 1
            tracker = phase_lock.PulseTracker()
            smoother.reset()
            continue
        # Count only displayed filtered rates below, but protect intervals
        # even if filtering occurred in a window that failed confidence.
        filtered = result["recovered_hz"] > 0
        summary["any_filtered"] |= filtered
        rate, confidence, _ = tracker.update(result["evidence_start_s"], result["evidence_end_s"],
                                             result["evidence"])
        summary["best_confidence"] = max(summary["best_confidence"], confidence)
        displayable = confidence > phase_lock.SHOW_CONFIDENCE
        shown_rate = smoother.apply(result["evidence_end_s"], rate, filtered, displayable)
        if displayable and math.isfinite(shown_rate):
            summary["recovered"] += filtered
            summary["shown"].append((end, shown_rate))
    return summary


def stage_intervals_eligible(d: dict) -> bool:
    """One gate for interval statistics and beat markers across the entire stage."""
    return (d["hr_shown"] is not None and d["model"] == "none"
            and d["interference_hz"] == 0 and d["recovered_hz"] == 0
            and not d["flagged"] and not d["recovered"] and not d.get("any_filtered", False))


def _stage_blocks(t: np.ndarray):
    """Partition observations into balanced <=30 s owned blocks with non-duplicated boundaries."""
    n = len(t)
    span = float(t[-1] - t[0]) if n > 1 else 0.0
    if span <= phase_lock.HISTORY_S:
        return [(0, n, 0, n)]
    n_blocks = max(2, math.ceil(span / phase_lock.HISTORY_S))
    cuts = t[0] + np.arange(1, n_blocks, dtype=float) * (span / n_blocks)
    bounds = [0, *(int(i) for i in np.searchsorted(t, cuts, side="right")), n]
    blocks = []
    for b in range(n_blocks):
        own_s, own_e = bounds[b], bounds[b + 1]
        if own_s >= own_e:
            continue
        fit_s, fit_e = own_s, own_e
        if fit_e - fit_s < 55 or float(t[fit_e - 1] - t[fit_s]) < phase_lock.LOCK_S:
            while fit_s > 0 and float(t[fit_e - 1] - t[fit_s - 1]) <= phase_lock.HISTORY_S:
                fit_s -= 1
                if fit_e - fit_s >= 55 and float(t[fit_e - 1] - t[fit_s]) >= phase_lock.LOCK_S:
                    break
            while fit_e < n and float(t[fit_e] - t[fit_s]) <= phase_lock.HISTORY_S:
                fit_e += 1
                if fit_e - fit_s >= 55 and float(t[fit_e - 1] - t[fit_s]) >= phase_lock.LOCK_S:
                    break
        blocks.append((own_s, own_e, fit_s, fit_e))
    return blocks


def _whole_stage(st):
    """Waveform and diagnostics of a stage of any length, cleaned in balanced <=30 s blocks."""
    t, h0 = st["t_u"], st["h0"]
    n = len(t)
    blocks = _stage_blocks(t)
    scale = np.ones(n, dtype=float)
    keep = np.zeros(n, dtype=bool)
    block_of = np.full(n, -1, dtype=int)
    block_locks = []
    for b, (own_s, own_e, fit_s, fit_e) in enumerate(blocks):
        lock_b, used_b = phase_lock.lock(t[fit_s:fit_e], h0[fit_s:fit_e])
        block_locks.append(lock_b)
        global_idx = fit_s + used_b
        in_own = (global_idx >= own_s) & (global_idx < own_e)
        owned_idx = global_idx[in_own]
        keep[owned_idx] = True
        block_of[owned_idx] = b
        if lock_b.removed is not None:
            scale[owned_idx] = np.exp(-lock_b.removed[in_own] / 100.0)

    t_k = t[keep]
    b_k = block_of[keep]
    y_raw_all = _fuse_normalized_pct(h0[keep], st["h5"][keep], st["h6"][keep])
    y_cln_all = _fuse_normalized_pct((h0 * scale)[keep], (st["h5"] * scale)[keep], (st["h6"] * scale)[keep])

    slope, best_err, raw_k = phase_lock.fit_slots(t_k - t_k[0])
    fs_g = 1.0 / slope
    dedup = []
    prev_k = -1
    for i in range(len(raw_k)):
        ki = int(raw_k[i])
        if ki <= prev_k:
            continue
        dedup.append(i)
        prev_k = ki
    dedup = np.array(dedup, dtype=int)
    uk = raw_k[dedup].astype(int)
    y_raw = y_raw_all[dedup]
    y_cln_in = y_cln_all[dedup]
    b_obs = b_k[dedup]
    n_grid = int(uk[-1]) + 1
    present = np.zeros(n_grid, dtype=bool)
    present[uk] = True
    miss_m8 = [int(np.sum(~present[r::8])) for r in range(8)]

    y_cln2 = y_cln_in.copy()
    stage_interference_hz = 0.0
    stage_recovered_hz = 0.0
    fcs = []
    tones_first = []
    k1_weights = []
    m8_ratios = []
    for b, lock_b in enumerate(block_locks):
        bm = b_obs == b
        if not np.any(bm):
            continue
        if lock_b.removed is not None:
            block_inter = float(lock_b.unresolved_hz)
            block_rec = 0.0 if block_inter > 0 else float(lock_b.rate_hz)
            if lock_b.rate_hz > 0:
                fcs.append(float(lock_b.rate_hz))
        else:
            seg_clean, seg_fcs, seg_tones, seg_inter, seg_rec, seg_cands, k1_w, m8_r = (
                _omp_and_mod8_clean(uk[bm], y_cln_in[bm], fs_g, win_s=12.0, step_s=4.0)
            )
            y_cln2[bm] = seg_clean
            fcs.extend(seg_fcs)
            if not tones_first and seg_tones:
                tones_first = seg_tones
            k1_weights.append(k1_w)
            m8_ratios.append(m8_r)
            hr_b = lock_b.likeliest_bpm
            if seg_rec and not seg_inter and (
                    not math.isfinite(hr_b) or any(abs(hr_b - bpm) > 4.0 for bpm in seg_cands)):
                seg_inter = seg_rec
            if lock_b.unresolved_hz > 0:
                seg_inter = float(lock_b.unresolved_hz)
            block_inter = float(seg_inter)
            block_rec = 0.0 if block_inter > 0 else float(seg_rec)
        # Never let a later clean or filtered block override an earlier rejected block.
        if block_inter > 0 and stage_interference_hz == 0.0:
            stage_interference_hz = block_inter
        elif block_rec > 0 and stage_recovered_hz == 0.0:
            stage_recovered_hz = block_rec
    if stage_interference_hz > 0:
        stage_recovered_hz = 0.0

    non_none = list(dict.fromkeys(lb.name for lb in block_locks if lb.name != "none"))
    model_name = "+".join(non_none) if non_none else "none"
    single = block_locks[0] if len(block_locks) == 1 else None
    d = _finalize_stage_diagnostics(
        uk, n_grid, fs_g, best_err, miss_m8, y_raw, y_cln2, fcs, tones_first,
        float(np.mean(k1_weights)) if k1_weights else 0.0,
        float(np.mean(m8_ratios)) if m8_ratios else 0.0,
        stage_interference_hz, stage_recovered_hz,
        hr_est_override=None if single is None else single.likeliest_bpm,
        evidence=None if single is None else single.lb,
        evidence_start_s=float("nan") if single is None else single.evidence_start_s,
        evidence_end_s=float("nan") if single is None else single.evidence_end_s,
        check_v5_agreement=False,
    )
    d["model"] = model_name
    return d


def analyze_file(path: str, obj=None, out_dir: str = None, no_plot: bool = False):
    if obj is None:
        with open(path, encoding="utf-8") as f:
            obj = json.load(f)
    meta = obj.get("meta", {})
    n_rows = len(obj.get("lafRows", obj.get("hrmFrames", [])))
    print("=" * 94)
    print(f"FILE: {os.path.basename(path)}  app={meta.get('app')} mode={meta.get('mode', meta.get('scenario'))} rows={n_rows}")

    stages = _extract_stages_from_obj(obj)
    if not stages:
        print("Too few rows or unsupported capture schema.")
        return

    res_list = []
    for st in stages:
        d = _whole_stage(st)
        d["label"] = st["label"]
        d["cam_fps"] = st["cam_fps"]
        d["h0_dc"] = float(np.mean(st["h0"]))
        d["med_dist"] = st["med_dist"]
        d.update(_tracking_summary(st))
        rates = [rate for _, rate in d["shown"]]
        d["hr_shown"] = float(np.median(rates)) if rates else None
        intervals_ok = stage_intervals_eligible(d)
        d["intervals_eligible"] = intervals_ok
        res_list.append(d)

        print(
            f"  {d['label']:<14} cam={d['cam_fps']:4.1f}Hz lat={d['fs_g']:.2f}Hz(jit={d['jitter_ms']:.1f}ms) "
            f"h0={d['h0_dc']:.0f} dist={d['med_dist']:.0f}mm AC/DC={d['ac_dc_pct']:.2f}% "
            f"interference={d['model']}" + (f"({d['fc_mean']:.3f}Hz)" if d["model"] != "none" else "")
        )
        print(f"    1 s steps: shown={len(rates)}/{d['windows']} blocked={d['flagged']} filtered={d['recovered']}"
              + (f" first={d['shown'][0][0]:.0f}s range={min(rates):.1f}..{max(rates):.1f}bpm" if rates else ""))
        if not rates:
            reason = ("unresolved interference" if d["flagged"] * 2 > d["windows"]
                      else f"no confirmed pulse, best confidence {d['best_confidence']:.2f}")
            print(f"    HR and intervals withheld: {reason}.")
            continue
        if intervals_ok:
            print(
                f"    HR(v6)={d['hr_shown']:.1f}bpm | HR(IBI)={d['hr_ibi']:5.1f}bpm | RMSSD={d['rmssd_ms']:5.1f}ms "
                f"SDNN={d['sdnn_ms']:5.1f}ms (beats={d['beats']})"
            )
        elif d["recovered"]:
            print(f"    HR(v6)={d['hr_shown']:.1f}bpm after removing interference. Intervals withheld.")
        else:
            reason = ("unresolved interference" if d["interference_hz"] > 0 or d["flagged"]
                      else "filtered signal")
            print(f"    HR(v6)={d['hr_shown']:.1f}bpm (valid short windows only). Intervals withheld: {reason}.")
        print(
            f"    SQI={d['sqi']*100:4.0f}% (TSQI={d['tsqi']:+.2f} RSQI={d['rsqi']:.2f} ACF={d['acf']:+.2f} "
            f"sig={d['sigma_bpm']:4.1f}b) | c97={d['r97']:4.1f}->{d['c97']:3.1f} "
            f"c117={d['r117']:4.1f}->{d['c117']:3.1f} c137={d['r137']:4.1f}->{d['c137']:3.1f}"
        )

    if no_plot or not res_list:
        return
    try:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt

        fig, axes = plt.subplots(len(res_list), 2, figsize=(14, 3.2 * len(res_list)))
        if len(res_list) == 1:
            axes = np.array([axes])
        for i, d in enumerate(res_list):
            axw, axp = axes[i, 0], axes[i, 1]
            withheld = d["hr_shown"] is None
            intervals_ok = d["intervals_eligible"]
            color = "#b45309" if withheld else "#00c853"
            axw.plot(d["tg"], -d["bp_cln"], color=color, lw=1.2)
            if withheld:
                axw.set_title(f"{d['label']}: HR withheld (model {d['model']})")
            elif not intervals_ok:
                axw.set_title(f"{d['label']}: HR={d['hr_shown']:.1f}bpm, shown {len(d['shown'])}/{d['windows']}, "
                              f"blocked {d['flagged']}, filtered {d['recovered']} (intervals withheld)")
            else:
                bt_y = np.interp(d["t_beats"], d["tg"], -d["bp_cln"])
                axw.plot(d["t_beats"], bt_y, "ro", ms=3.5)
                axw.set_title(
                    f"{d['label']}: HR={d['hr_shown']:.1f}bpm (SQI={d['sqi']*100:.0f}%), "
                    f"IBI={d['hr_ibi']:.1f}bpm, RMSSD={d['rmssd_ms']:.0f}ms, SDNN={d['sdnn_ms']:.0f}ms"
                )
            axw.set_ylabel("AC/DC (%)")
            axw.set_xlabel("Time (s)")
            axw.grid(alpha=0.25)

            f, pr, pc, bd = d["f"], d["pr"], d["pc"], d["bd"]
            mm = (f >= 0.5) & (f <= 3.5)
            axp.plot(f[mm] * 60.0, pr[mm] / (pr[bd].max() + 1e-18), "gray", alpha=0.55, lw=1.0, label="Before")
            axp.plot(f[mm] * 60.0, pc[mm] / (pc[bd].max() + 1e-18), color=color, lw=1.6, label="After")
            if not withheld:
                axp.axvline(d["hr_shown"], color="#1565c0", ls="--", alpha=0.75, lw=1.2, label=f"v6 HR {d['hr_shown']:.1f}")
            axp.axvline(97.3, color="red", ls=":", alpha=0.35)
            axp.axvline(117.2, color="orange", ls=":", alpha=0.35)
            axp.axvline(137.1, color="red", ls=":", alpha=0.35)
            axp.set_xlabel("bpm")
            axp.legend(loc="upper right", fontsize=8)
            axp.grid(alpha=0.25)

        fig.tight_layout()
        base = os.path.splitext(os.path.basename(path))[0] + "_v6.png"
        target_dir = out_dir if out_dir else os.path.dirname(os.path.abspath(path))
        os.makedirs(target_dir, exist_ok=True)
        out_png = os.path.join(target_dir, base)
        fig.savefig(out_png, dpi=110)
        plt.close(fig)
        print(f"plot: {out_png}")
    except ImportError:
        pass


def main():
    ap = argparse.ArgumentParser(description="Analyze Laser AF-HR recordings with the v6 phase lock and beat detection")
    ap.add_argument("files", nargs="*", help="JSON files (defaults to most recently modified lafRows capture in .local_artifact/)")
    ap.add_argument("--out-dir", default=None, help="Directory for output _v6.png plots (default: beside input JSON)")
    ap.add_argument("--no-plot", action="store_true", help="Skip saving PNG plots")
    args = ap.parse_args()
    if not args.files:
        latest = latest_capture(DATA_DIR, "lafRows")
        if latest:
            analyze_file(*latest, out_dir=args.out_dir, no_plot=args.no_plot)
            return
        print("No lafRows captures in", DATA_DIR)
    for p in args.files:
        analyze_file(p, out_dir=args.out_dir, no_plot=args.no_plot)


if __name__ == "__main__":
    main()
