import argparse
import base64
import glob
import json
import os
import re

import numpy as np
from scipy import signal

if __package__:
    from .capture_files import captures, latest_capture
else:
    from capture_files import captures, latest_capture

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA_DIR = os.path.join(ROOT, ".local_artifact")


def describe_field(idx: int, is_s25: bool) -> str:
    if not is_s25:
        return f"#{idx}"
    cell = idx // 4
    slot = idx % 4
    x = cell % 13
    y = cell // 13
    region = "8x8" if (x < 8 and y < 8) else ("col8-12" if x >= 8 else "row8")
    return f"#{idx:03d}({x:2d},{y})[+{slot}][{region}]"


def bandpass(x: np.ndarray, fs: float, flo: float = 0.7, fhi: float = 3.5) -> np.ndarray:
    fhi = min(fhi, fs * 0.45)
    if len(x) < 18 or flo >= fhi:
        return np.zeros_like(x)
    b, a = signal.butter(3, [flo, fhi], btype="band", fs=fs)
    return signal.filtfilt(b, a, x - np.mean(x))


def spectral_stats(x: np.ndarray, fs: float, flo: float = 0.7, fhi: float = 3.5, f_ref: float = None):
    nperseg = min(len(x), int(fs * 16))
    if nperseg < 16:
        return 0.0, 0.0, 0.0, np.array([0.0]), np.array([0.0])
    f, p = signal.welch(x, fs=fs, nperseg=nperseg, nfft=max(4096, nperseg * 4))
    band = (f >= flo) & (f <= min(fhi, fs * 0.45))
    if not np.any(band):
        return 0.0, 0.0, 0.0, f, p
    pb = p[band]
    fb = f[band]
    med = float(np.median(pb)) + 1e-18
    fpk = float(fb[np.argmax(pb)])
    snr = float(pb.max() / med)
    hr_snr = 0.0
    if f_ref is not None and f_ref > 0:
        near = (f >= max(flo, f_ref - 0.12)) & (f <= min(fhi, f_ref + 0.12))
        if np.any(near):
            hr_snr = float(p[near].max() / med)
    return fpk, snr, hr_snr, f, p


def peak_xcorr(ref: np.ndarray, cand: np.ndarray, max_lag: int):
    n = min(len(ref), len(cand))
    if n < 20:
        return 0.0, 0
    r0 = ref[:n] - np.mean(ref[:n])
    c0 = cand[:n] - np.mean(cand[:n])
    best_r = 0.0
    best_lag = 0
    lim = min(max_lag, n // 4)
    for lag in range(-lim, lim + 1):
        if lag >= 0:
            a, b = r0[: n - lag], c0[lag:]
        else:
            a, b = r0[-lag:], c0[: n + lag]
        den = float(np.sqrt(np.dot(a, a) * np.dot(b, b)))
        if den <= 1e-12:
            continue
        r = float(np.dot(a, b) / den)
        if abs(r) > abs(best_r):
            best_r = r
            best_lag = lag
    return best_r, best_lag


def pick_stable_window(tu: np.ndarray, bp: np.ndarray, fs: float, win_s: float = 12.0):
    """Find the sliding window with highest cardiac SNR (avoids early finger-settling spikes)."""
    w = int(win_s * fs)
    if len(tu) <= w + int(fs):
        return 0, len(tu)
    step = int(fs)
    best_score = -1.0
    best_span = (0, len(tu))
    for i in range(0, len(tu) - w + 1, step):
        seg = bp[i : i + w]
        _, snr, _, _, _ = spectral_stats(seg, fs)
        # Penalize huge transient spikes (high kurtosis / crest factor)
        crest = float(np.max(np.abs(seg)) / (np.std(seg) + 1e-9))
        score = snr / max(1.0, crest / 2.5)
        if score > best_score:
            best_score = score
            best_span = (i, i + w)
    return best_span


def extract_camera_ppg(frames: np.ndarray, fs: float = 60.0, skip_s: float = 1.0):
    t = frames[:, 1] / 1000.0
    t = t - t[0]
    dt = np.diff(t)
    fps = 1.0 / np.median(dt) if len(dt) else 0.0
    jitter_ms = dt.std() * 1000.0 if len(dt) else 0.0

    t0 = min(skip_s, max(0.0, t[-1] * 0.05))
    tu = np.arange(t0, t[-1], 1.0 / fs)
    ch_res = {}
    for name, col in (("R", 2), ("G", 3), ("B", 4), ("Y", 5)):
        raw = np.interp(tu, t, frames[:, col])
        bp = bandpass(raw, fs, 0.7, 3.5)
        fpk, snr, _, f, p = spectral_stats(bp, fs)
        i0, i1 = pick_stable_window(tu, bp, fs, win_s=12.0)
        fpk_s, snr_s, _, _, _ = spectral_stats(bp[i0:i1], fs)
        dc = float(np.mean(raw))
        ac_rms = float(np.std(bp[i0:i1]))
        ac_dc = (ac_rms / abs(dc) * 100.0) if abs(dc) > 1e-6 else 0.0
        peaks, _ = signal.find_peaks(
            -bp[i0:i1], distance=int(fs * 60 / 200), prominence=max(ac_rms * 0.6, 1e-9)
        )
        ibi = np.diff(tu[i0:i1][peaks])
        ibi = ibi[(ibi > 0.3) & (ibi < 1.5)]
        hr_ibi = 60.0 / float(ibi.mean()) if len(ibi) else float("nan")
        rmssd = float(np.sqrt(np.mean(np.diff(ibi) ** 2)) * 1000.0) if len(ibi) > 2 else float("nan")
        ch_res[name] = {
            "raw": raw,
            "bp": bp,
            "dc": dc,
            "ac_rms": ac_rms,
            "ac_dc_pct": ac_dc,
            "fpk_hz": fpk,
            "hr_fft": fpk * 60.0,
            "snr": snr,
            "stable_span": (i0, i1),
            "stable_t": (float(tu[i0]), float(tu[i1 - 1])),
            "stable_fpk_hz": fpk_s,
            "stable_hr_fft": fpk_s * 60.0,
            "stable_snr": snr_s,
            "peaks": len(peaks),
            "hr_ibi": hr_ibi,
            "rmssd_ms": rmssd,
            "psd_f": f,
            "psd_p": p,
        }
    return t, fps, jitter_ms, tu, ch_res


def analyze_hrm(hrm_frames, t0_cam_s: float, tu: np.ndarray, ref_bp: np.ndarray, stable_span, f_hr: float, fs: float):
    if not hrm_frames or len(hrm_frames) < 15:
        return None
    t_all = np.array([h["tsMs"] / 1000.0 - t0_cam_s for h in hrm_frames], dtype=float)
    mat = np.array([h["v"] for h in hrm_frames], dtype=float)
    dups = np.array([h.get("dup", 0) for h in hrm_frames], dtype=int)
    uniq_mask = dups == 0
    t_u = t_all[uniq_mask]
    mat_u = mat[uniq_mask]
    dt_u = np.diff(t_u)
    hrm_hz = 1.0 / float(np.median(dt_u)) if len(dt_u) else 0.0

    i0, i1 = stable_span
    tu_s = tu[i0:i1]
    ref_s = ref_bp[i0:i1]
    max_lag = int(round(fs * 0.5))

    channels = []
    for c in range(mat.shape[1]):
        col = mat[:, c]
        dc = float(np.mean(col))
        ptp = float(np.ptp(col))
        if ptp <= 1e-9:
            channels.append({"ch": c, "const": True, "dc": dc, "min": float(col.min()), "max": float(col.max())})
            continue
        uni_full = np.interp(tu, t_all, col)
        bp_full = bandpass(uni_full, fs, 0.7, 3.5)
        fpk_f, snr_f, hr_snr_f, psd_f, psd_p = spectral_stats(bp_full, fs, f_ref=f_hr)

        bp_s = bp_full[i0:i1]
        fpk_s, snr_s, hr_snr_s, _, _ = spectral_stats(bp_s, fs, f_ref=f_hr)
        corr_s, lag_s = peak_xcorr(ref_s, bp_s, max_lag)
        ac_dc = float(np.std(bp_s) / abs(dc) * 100.0) if abs(dc) > 1e-6 else 0.0
        channels.append(
            {
                "ch": c,
                "const": False,
                "dc": dc,
                "min": float(col.min()),
                "max": float(col.max()),
                "ac_dc_pct": ac_dc,
                "hr_full": fpk_f * 60.0,
                "snr_full": snr_f,
                "hr_stable": fpk_s * 60.0,
                "snr_stable": snr_s,
                "hr_snr_stable": hr_snr_s,
                "corr_stable": corr_s,
                "lag_ms": lag_s * 1000.0 / fs,
                "uni_full": uni_full,
                "bp_full": bp_full,
                "psd_f": psd_f,
                "psd_p": psd_p,
            }
        )
    return {
        "total": len(hrm_frames),
        "unique": int(np.sum(uniq_mask)),
        "hrm_hz": hrm_hz,
        "channels": channels,
    }


def analyze_debug_blobs(blobs, t0_cam_s: float, tu: np.ndarray, ref_bp: np.ndarray, f_hr: float, fs: float):
    if not blobs:
        return None
    out = {}
    for key_b64, label in (("app4_b64", "imageDebugInfoApp4"), ("afCtrl_b64", "AFFrameControl")):
        rows = [(b["tsMs"] / 1000.0 - t0_cam_s, base64.b64decode(b[key_b64])) for b in blobs if key_b64 in b]
        if not rows:
            continue
        L = len(rows[0][1])
        rows = [(t, d) for t, d in rows if len(d) == L]
        t_b = np.array([r[0] for r in rows], dtype=float)
        raw_u8 = np.frombuffer(b"".join(r[1] for r in rows), dtype=np.uint8).reshape(len(rows), L)

        # 1. Extract printable ASCII tags in first & middle frame
        sample_bytes = bytes(raw_u8[len(rows) // 2])
        tags = [(m.start(), m.group(0).decode("ascii")) for m in re.finditer(rb"[A-Za-z_][A-Za-z0-9_.-]{3,31}", sample_bytes)]

        # 2. Check changing bytes & scan 16-bit/32-bit/float32 fields for cardiac signal
        nz_bytes = int(np.sum(np.any(raw_u8 != 0, axis=0)))
        var_bytes = int(np.sum(np.ptp(raw_u8, axis=0) > 0))

        t_lo = max(tu[0], t_b[0])
        t_hi = min(tu[-1], t_b[-1])
        mask = (tu >= t_lo) & (tu <= t_hi)
        tu_ov = tu[mask]
        ref_ov = ref_bp[mask]

        hits = []
        if len(rows) >= 45 and len(tu_ov) >= int(fs * 4):
            max_lag = int(round(fs * 0.4))
            # Scan aligned uint16, int16, uint32, float32
            for dtype, step, dname in (
                (np.dtype("<u2"), 2, "u16"),
                (np.dtype("<i2"), 2, "i16"),
                (np.dtype("<u4"), 4, "u32"),
                (np.dtype("<f4"), 4, "f32"),
            ):
                n_el = L // step
                arr = np.frombuffer(raw_u8[:, : n_el * step].tobytes(), dtype=dtype).reshape(len(rows), n_el)
                for idx in range(n_el):
                    col = arr[:, idx].astype(np.float64)
                    if not np.all(np.isfinite(col)):
                        continue
                    ptp = np.ptp(col)
                    if ptp <= 0 or ptp > 1e12:
                        continue
                    # Skip monotonic counters/timestamps
                    if np.all(np.diff(col) >= 0) or np.all(np.diff(col) <= 0):
                        continue
                    uni = np.interp(tu_ov, t_b, col)
                    bp = bandpass(uni, fs, 0.7, 3.5)
                    std = float(np.std(bp))
                    if std <= 1e-12:
                        continue
                    fpk, snr, hr_snr, _, _ = spectral_stats(bp, fs, f_ref=f_hr)
                    if snr < 6.0 and hr_snr < 5.0:
                        continue
                    corr, lag = peak_xcorr(ref_ov, bp, max_lag)
                    if abs(corr) >= 0.40 or (snr >= 12.0 and abs(fpk - f_hr) <= 0.12):
                        dc = float(np.mean(col))
                        hits.append(
                            {
                                "off": idx * step,
                                "dtype": dname,
                                "corr": corr,
                                "lag_ms": lag * 1000.0 / fs,
                                "bpm": fpk * 60.0,
                                "snr": snr,
                                "hr_snr": hr_snr,
                                "dc": dc,
                                "min": float(col.min()),
                                "max": float(col.max()),
                            }
                        )
            hits.sort(key=lambda h: (abs(h["corr"]), h["hr_snr"], h["snr"]), reverse=True)
            # Deduplicate same byte offset across u16/i16/u32
            seen = set()
            uniq_hits = []
            for h in hits:
                if h["off"] in seen:
                    continue
                seen.add(h["off"])
                uniq_hits.append(h)
            hits = uniq_hits[:15]

        # Also look for any contiguous run of >=64 non-zero varying u16/i32 (e.g., 8x8 VL53L8 map!)
        runs64 = []
        u16 = np.frombuffer(raw_u8[:, : (L // 2) * 2].tobytes(), dtype="<u2").reshape(len(rows), L // 2)
        var16 = np.ptp(u16, axis=0) > 0
        run_start = None
        for i, v in enumerate(var16):
            if v and run_start is None:
                run_start = i
            elif not v and run_start is not None:
                if i - run_start >= 32:
                    runs64.append((run_start * 2, i * 2, i - run_start))
                run_start = None
        if run_start is not None and len(var16) - run_start >= 32:
            runs64.append((run_start * 2, len(var16) * 2, len(var16) - run_start))

        out[label] = {
            "n_frames": len(rows),
            "size_bytes": L,
            "nz_bytes": nz_bytes,
            "var_bytes": var_bytes,
            "tags": tags[:40],
            "var_u16_runs": runs64,
            "cardiac_hits": hits,
        }
    return out


def build_dof_variants(dof_frames):
    valid = [d for d in dof_frames if d.get("data")]
    if not valid:
        return None, None, []
    lens = {}
    for d in valid:
        L = len(d["data"])
        lens[L] = lens.get(L, 0) + 1
    best_len = max(lens, key=lens.get)
    valid = [d for d in valid if len(d["data"]) == best_len]
    t_dof = np.array([d["tsMs"] / 1000.0 for d in valid], dtype=float)
    mat = np.array([d["data"] for d in valid], dtype=np.int64)
    return t_dof, mat, valid


def scan_dof_fields(t_dof_rel, mat, tu, ref_bp, stable_span, f_hr, fs, dof_hz, is_s25):
    i0, i1 = stable_span
    tu_s = tu[i0:i1]
    ref_s = ref_bp[i0:i1]
    f_hi = min(3.5, max(1.2, dof_hz * 0.45)) if dof_hz > 2.5 else 3.5
    max_lag = int(round(fs * 0.5))

    t_lo = max(tu_s[0], t_dof_rel[0])
    t_hi = min(tu_s[-1], t_dof_rel[-1])
    mask = (tu_s >= t_lo) & (tu_s <= t_hi)
    tu_ov = tu_s[mask]
    ref_ov = ref_s[mask]
    if len(tu_ov) < int(fs * 4):
        return [], tu_ov, ref_ov, f_hi

    results = []
    for k in range(mat.shape[1]):
        col = mat[:, k]
        reps = [("i32", col.astype(float))]
        u32 = col & 0xFFFFFFFF
        lo16 = (u32 & 0xFFFF).astype(float)
        hi16 = ((u32 >> 16) & 0xFFFF).astype(float)
        if np.any(hi16 != hi16[0]) or np.any(hi16 != 0):
            if np.any(lo16 != lo16[0]):
                reps.append(("lo16", lo16))
            if np.any(hi16 != hi16[0]):
                reps.append(("hi16", hi16))

        for rep_name, arr in reps:
            if np.ptp(arr) == 0:
                continue
            uni = np.interp(tu_ov, t_dof_rel, arr)
            bp = bandpass(uni, fs, 0.7, f_hi)
            if np.std(bp) <= 1e-12:
                continue
            fpk, snr, hr_snr, psd_f, psd_p = spectral_stats(bp, fs, 0.7, f_hi, f_ref=f_hr)
            corr, lag = peak_xcorr(ref_ov, bp, max_lag)
            dc = float(np.mean(uni))
            ac_rms = float(np.std(bp))
            ac_dc = (ac_rms / abs(dc) * 100.0) if abs(dc) > 1e-6 else 0.0
            hr_match = abs(fpk - f_hr) <= 0.10
            results.append(
                {
                    "field": k,
                    "label": describe_field(k, is_s25),
                    "rep": rep_name,
                    "dc": dc,
                    "min": float(arr.min()),
                    "max": float(arr.max()),
                    "ac_rms": ac_rms,
                    "ac_dc_pct": ac_dc,
                    "fpk_hz": fpk,
                    "hr_bpm": fpk * 60.0,
                    "snr": snr,
                    "hr_snr": hr_snr,
                    "hr_match": hr_match,
                    "corr": corr,
                    "abs_corr": abs(corr),
                    "lag_ms": lag * 1000.0 / fs,
                    "raw_uni": uni,
                    "bp": bp,
                    "psd_f": psd_f,
                    "psd_p": psd_p,
                }
            )
    results.sort(key=lambda r: (r["abs_corr"] * (1.25 if r["hr_match"] else 1.0), r["hr_snr"]), reverse=True)
    return results, tu_ov, ref_ov, f_hi


def compute_spo2_windows(tu_ov, red_raw, red_bp, ir_raw, ir_bp, fs: float, win_s: float = 8.0, step_s: float = 2.0):
    def ratio_of(r_raw, r_bp, i_raw, i_bp):
        r_dc = float(np.mean(r_raw))
        i_dc = float(np.mean(i_raw))
        if abs(r_dc) < 1e-6 or abs(i_dc) < 1e-6:
            return float("nan"), float("nan")
        r_acdc = float(np.std(r_bp)) / abs(r_dc)
        i_acdc = float(np.std(i_bp)) / abs(i_dc)
        if i_acdc < 1e-9:
            return float("nan"), float("nan")
        rr = r_acdc / i_acdc
        return rr, 110.0 - 25.0 * rr

    overall_r, overall_spo2 = ratio_of(red_raw, red_bp, ir_raw, ir_bp)
    w_n = int(win_s * fs)
    s_n = int(step_s * fs)
    win_t, win_r, win_spo2 = [], [], []
    for i in range(0, max(1, len(tu_ov) - w_n + 1), max(1, s_n)):
        j = i + w_n
        if j > len(tu_ov):
            break
        rr, sp = ratio_of(red_raw[i:j], red_bp[i:j], ir_raw[i:j], ir_bp[i:j])
        if np.isfinite(rr):
            win_t.append(float(tu_ov[(i + j) // 2]))
            win_r.append(rr)
            win_spo2.append(sp)
    return overall_r, overall_spo2, np.array(win_t), np.array(win_r), np.array(win_spo2)


def save_plots(path, tu, ch_res, hrm_res, dof_results, tu_ov):
    try:
        import matplotlib

        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except ImportError:
        return

    best_hrm = None
    if hrm_res:
        var_chs = [c for c in hrm_res["channels"] if not c["const"]]
        if var_chs:
            best_hrm = max(var_chs, key=lambda c: max(c["snr_stable"], abs(c["corr_stable"]) * 10))

    n_rows = 2 + (1 if best_hrm else 0)
    fig, axes = plt.subplots(n_rows, 1, figsize=(13, 3.3 * n_rows))
    row = 0

    # 1. Camera R + Best HRM + Best DOF (time domain)
    ax = axes[row]
    row += 1
    r_bp = ch_res["R"]["bp"]
    ax.plot(tu, -r_bp / (np.std(r_bp) + 1e-12), color="#ff4444", lw=1.0,
            label=f"Cam R (stable {ch_res['R']['stable_hr_fft']:.1f}bpm, SNR={ch_res['R']['stable_snr']:.1f})")
    if best_hrm:
        hb = best_hrm["bp_full"]
        sign = 1.0 if best_hrm["corr_stable"] >= 0 else -1.0
        ax.plot(tu, -sign * hb / (np.std(hb) + 1e-12), color="#4caf50", lw=1.0, alpha=0.85,
                label=f"HRM[{best_hrm['ch']}] ({best_hrm['hr_stable']:.1f}bpm, SNR={best_hrm['snr_stable']:.1f}, r={best_hrm['corr_stable']:+.2f})")
    if dof_results:
        top = dof_results[0]
        sign = 1.0 if top["corr"] >= 0 else -1.0
        ax.plot(tu_ov, -sign * top["bp"] / (np.std(top["bp"]) + 1e-12), color="#00bcd4", lw=0.8, alpha=0.8,
                label=f"DOF {top['label']} (r={top['corr']:+.2f})")
    st0, st1 = ch_res["R"]["stable_t"]
    ax.axvspan(st0, st1, color="#ffff00", alpha=0.07, label="stable window")
    ax.set_ylabel("z-score")
    ax.set_xlabel("Time (s)")
    ax.legend(loc="upper right", fontsize=8.5)
    ax.grid(alpha=0.25)

    # 2. Welch PSD
    ax = axes[row]
    row += 1
    f_r, p_r = ch_res["R"]["psd_f"], ch_res["R"]["psd_p"]
    m_r = (f_r >= 0.4) & (f_r <= 4.0)
    ax.plot(f_r[m_r] * 60.0, p_r[m_r] / (p_r[m_r].max() + 1e-18), color="#ff4444", label="Cam R PSD")
    if best_hrm:
        f_h, p_h = best_hrm["psd_f"], best_hrm["psd_p"]
        m_h = (f_h >= 0.4) & (f_h <= 4.0)
        ax.plot(f_h[m_h] * 60.0, p_h[m_h] / (p_h[m_h].max() + 1e-18), color="#4caf50", label=f"HRM[{best_hrm['ch']}] PSD")
    if dof_results:
        top = dof_results[0]
        f_d, p_d = top["psd_f"], top["psd_p"]
        m_d = (f_d >= 0.4) & (f_d <= 4.0)
        ax.plot(f_d[m_d] * 60.0, p_d[m_d] / (p_d[m_d].max() + 1e-18), color="#00bcd4", label="Top DOF PSD")
    ax.set_xlabel("Frequency (bpm)")
    ax.set_ylabel("Normalized PSD")
    ax.legend(loc="upper right", fontsize=8.5)
    ax.grid(alpha=0.25)

    # 3. Raw HRM time series
    if best_hrm:
        ax = axes[row]
        ax.plot(tu, best_hrm["uni_full"], color="#4caf50", lw=1.0)
        ax.set_ylabel(f"HRM[{best_hrm['ch']}] raw")
        ax.set_xlabel("Time (s)")
        ax.set_title(f"STK6D2X Rear ALS HRM[{best_hrm['ch']}] raw counts (AC/DC={best_hrm['ac_dc_pct']:.3f}%)")
        ax.grid(alpha=0.25)

    fig.tight_layout()
    out_png = os.path.splitext(path)[0] + ".png"
    fig.savefig(out_png, dpi=100)
    plt.close(fig)
    print(f"plot: {out_png}")


def analyze_file(path: str, obj=None):
    if obj is None:
        with open(path, encoding="utf-8") as f:
            obj = json.load(f)
    meta = obj.get("meta", {})
    frames = np.array(obj.get("frames", obj.get("samples", [])), dtype=float)
    dofs = obj.get("dofFrames", [])
    hrms = obj.get("hrmFrames", [])
    blobs = obj.get("debugBlobs", [])

    print("=" * 78)
    print(f"FILE: {os.path.basename(path)}")
    print(
        f"model={meta.get('model')} cam={meta.get('cameraId')} size={meta.get('size')} "
        f"scen={meta.get('scenario')} af={meta.get('afMode')} ae={meta.get('aeMode')} "
        f"LED_req={meta.get('torchRequested', meta.get('torch'))} torch={meta.get('torch')} lock={meta.get('lockInfo')}"
    )

    if len(frames) < 10:
        print("Not enough frames for signal analysis.")
        return

    fs = 60.0
    t_cam, fps, jitter_ms, tu, ch_res = extract_camera_ppg(frames, fs=fs)
    t0_cam_s = frames[0, 1] / 1000.0
    st_t = ch_res["R"]["stable_t"]
    print(f"CAMERA: frames={len(frames)} dur={t_cam[-1]:.1f}s fps={fps:.1f} jitter={jitter_ms:.1f}ms stable=[{st_t[0]:.1f}..{st_t[1]:.1f}s]")
    for ch in ("R", "G", "B", "Y"):
        c = ch_res[ch]
        print(
            f"  {ch}: DC={c['dc']:6.2f} AC/DC={c['ac_dc_pct']:6.3f}% "
            f"full={c['hr_fft']:5.1f}bpm(SNR={c['snr']:5.1f}) "
            f"stable={c['stable_hr_fft']:5.1f}bpm(SNR={c['stable_snr']:5.1f}) "
            f"IBI={c['hr_ibi']:5.1f}bpm RMSSD={c['rmssd_ms']:5.1f}ms"
        )

    # Pick reference channel with strongest stable SNR (important when LED=OFF where B/R may capture 940nm!)
    best_cam_ch = max(("R", "G", "B"), key=lambda k: ch_res[k]["stable_snr"])
    f_hr = ch_res[best_cam_ch]["stable_fpk_hz"]
    stable_span = ch_res[best_cam_ch]["stable_span"]
    ref_bp = ch_res[best_cam_ch]["bp"]

    # 2. HRM (STK6D2X Rear ALS)
    hrm_res = analyze_hrm(hrms, t0_cam_s, tu, ref_bp, stable_span, f_hr, fs)
    if hrm_res:
        print(f"HRM (STK6D2X Rear ALS): frames={hrm_res['total']} unique={hrm_res['unique']} HRMHz={hrm_res['hrm_hz']:.2f}")
        for c in hrm_res["channels"]:
            if c["const"]:
                print(f"  hrm[{c['ch']}]: CONST={c['dc']:.1f}")
            else:
                print(
                    f"  hrm[{c['ch']}]: DC={c['dc']:10.1f} range=[{c['min']:.0f},{c['max']:.0f}] "
                    f"AC/DC={c['ac_dc_pct']:6.3f}% full={c['hr_full']:5.1f}bpm(SNR={c['snr_full']:5.1f}) "
                    f"stable={c['hr_stable']:5.1f}bpm(SNR={c['snr_stable']:5.1f}) "
                    f"rCam={c['corr_stable']:+.3f} lag={c['lag_ms']:+.0f}ms"
                )
        # Check SpO2 R_ratio if an HRM channel shows strong pulse
        var_chs = [c for c in hrm_res["channels"] if not c["const"]]
        if var_chs:
            top_h = max(var_chs, key=lambda c: c["snr_stable"])
            if top_h["snr_stable"] >= 6.0 and abs(top_h["corr_stable"]) >= 0.45 and ch_res["R"]["stable_snr"] >= 6.0:
                i0, i1 = stable_span
                rr, sp, wt, wr, _ = compute_spo2_windows(
                    tu[i0:i1], ch_res["R"]["raw"][i0:i1], ch_res["R"]["bp"][i0:i1],
                    top_h["uni_full"][i0:i1], top_h["bp_full"][i0:i1], fs, win_s=6.0, step_s=1.0
                )
                print(f"  HRM[{top_h['ch']}] vs Cam R: R_ratio={rr:.4f} (uncalibrated SpO2 ref={sp:.1f}%)")
    else:
        print("HRM (STK6D2X): NO DATA")

    # 3. LAF / DOF
    dof_info_meta = meta.get("dofKeyInfo", {})
    is_s25 = bool(dof_info_meta.get("isS25Format"))
    t_dof, mat, valid_dofs = build_dof_variants(dofs)
    dof_results, tu_ov = [], tu
    if t_dof is not None and len(t_dof) >= 2:
        t_dof_rel = t_dof - t0_cam_s
        dt_dof = np.diff(t_dof_rel)
        dof_hz = 1.0 / float(np.median(dt_dof)) if len(dt_dof) else 0.0
        dup_count = int(np.sum(frames[:, 11] == 1)) if frames.shape[1] > 11 else 0
        print(
            f"LAF/DOF: key={dof_info_meta.get('dataKey')} s25_fmt={is_s25} info={valid_dofs[0].get('info')} "
            f"unique={len(valid_dofs)} dup={dup_count} DOFHz={dof_hz:.2f}"
        )
        if is_s25:
            zones = [d.get("validZones", 0) for d in valid_dofs]
            meds = [d.get("medianDistMm", -1) for d in valid_dofs if d.get("medianDistMm", -1) > 0]
            med_str = f"{np.median(meds):.0f}mm" if meds else "n/a"
            slot_nz = [int(np.sum(np.any(mat[:, s::4] != 0, axis=0))) for s in range(4)]
            print(f"  8x8 valid={np.median(zones):.0f}/64 med_dist={med_str} nonzero_cells_per_slot(+0..+3)={slot_nz}")
        dof_results, tu_ov, _, f_hi = scan_dof_fields(
            t_dof_rel, mat, tu, ref_bp, stable_span, f_hr, fs, dof_hz, is_s25
        )
        if dof_results:
            print(f"  Top 5 DOF fields (stable window, ref={best_cam_ch} {f_hr*60:.1f}bpm):")
            for r in dof_results[:5]:
                print(
                    f"    {r['label']:<24} {r['rep']:<4} r={r['corr']:+.3f} lag={r['lag_ms']:+4.0f}ms "
                    f"bpm={r['hr_bpm']:5.1f} SNR={r['snr']:5.1f} DC={r['dc']:7.1f} [{r['min']:.0f},{r['max']:.0f}]"
                )
    else:
        print("LAF/DOF: NO DATA")

    # 4. Binary Debug Blobs (APP4 6224B + AFFrameControl 648B)
    blob_res = analyze_debug_blobs(blobs, t0_cam_s, tu, ref_bp, f_hr, fs)
    if blob_res:
        for label, info in blob_res.items():
            print(
                f"BLOB {label}: frames={info['n_frames']} size={info['size_bytes']}B "
                f"nonzero={info['nz_bytes']}B varying={info['var_bytes']}B"
            )
            if info["tags"]:
                tag_str = ", ".join(f"@{o}:{s}" for o, s in info["tags"][:20])
                print(f"  ASCII tags: {tag_str}")
            if info["var_u16_runs"]:
                print(f"  Contiguous varying u16 blocks (>=32 els): {info['var_u16_runs']}")
            if info["cardiac_hits"]:
                print(f"  Top cardiac-band offsets (ref={f_hr*60:.1f}bpm):")
                for h in info["cardiac_hits"][:8]:
                    print(
                        f"    @{h['off']:4d} ({h['dtype']}): r={h['corr']:+.3f} lag={h['lag_ms']:+4.0f}ms "
                        f"bpm={h['bpm']:5.1f} SNR={h['snr']:5.1f} HR_SNR={h['hr_snr']:5.1f} "
                        f"DC={h['dc']:.1f} [{h['min']:.1f},{h['max']:.1f}]"
                    )
            else:
                print("  No cardiac-band offsets found.")

    save_plots(path, tu, ch_res, hrm_res, dof_results, tu_ov)


def summarize_all(paths):
    print(f"{'file':<46} {'scen':<8} {'AF':<7} {'LED':<3} {'fps':>4} {'DOFHz':>5} {'HRMHz':>5} {'R_bpm':>5} {'HRM_bpm':>7}")
    for p, obj in captures(paths, "frames", "samples"):
        m = obj.get("meta", {})
        frames = np.array(obj.get("frames", obj.get("samples", [])), dtype=float)
        dofs = obj.get("dofFrames", [])
        hrms = obj.get("hrmFrames", [])
        fps = r_bpm = dof_hz = hrm_hz = h_bpm = 0.0
        if len(frames) > 10:
            _, fps, _, tu, ch = extract_camera_ppg(frames)
            r_bpm = ch["R"]["stable_hr_fft"]
            t0 = frames[0, 1] / 1000.0
            if hrms:
                hr = analyze_hrm(hrms, t0, tu, ch["R"]["bp"], ch["R"]["stable_span"], ch["R"]["stable_fpk_hz"], 60.0)
                if hr:
                    hrm_hz = hr["hrm_hz"]
                    vc = [c for c in hr["channels"] if not c["const"]]
                    if vc:
                        h_bpm = max(vc, key=lambda c: c["snr_stable"])["hr_stable"]
        t_dof, _, _ = build_dof_variants(dofs)
        if t_dof is not None and len(t_dof) >= 2:
            dof_hz = 1.0 / np.median(np.diff(t_dof))
        led = "ON" if m.get("torchRequested", m.get("torch", True)) else "OFF"
        print(
            f"{os.path.basename(p):<46} {m.get('scenario','-'):<8} {m.get('afMode','-'):<7} "
            f"{led:<3} {fps:4.1f} {dof_hz:5.1f} {hrm_hz:5.1f} {r_bpm:5.1f} {h_bpm:7.1f}"
        )


def main():
    ap = argparse.ArgumentParser(description="Analyze Laser AF-HR Camera2 + ToF + HRM + APP4 recordings")
    ap.add_argument("files", nargs="*", help="JSON files (defaults to most recently modified camera capture in .local_artifact/)")
    ap.add_argument("--compare", action="store_true", help="Summarize camera captures in .local_artifact/")
    args = ap.parse_args()

    if args.compare:
        paths = sorted(glob.glob(os.path.join(DATA_DIR, "*.json")))
        if not paths:
            print("No files in", DATA_DIR)
            return
        summarize_all(paths)
        return

    if not args.files:
        latest = latest_capture(DATA_DIR, "frames", "samples")
        if latest:
            analyze_file(*latest)
            return
        print("No camera captures in", DATA_DIR)
    for p in args.files:
        analyze_file(p)


if __name__ == "__main__":
    main()
