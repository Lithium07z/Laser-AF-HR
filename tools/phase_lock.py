"""Phase-locked model of the periodic light interference and pulse evidence (v6).

100*ln(h0) = gain*template(phase) + slow drift + pulse + noise. The phase clock
has one step per 64 ms slot and one step per 8-slot sensor cycle. The template
is a stored shape, a smooth free curve if no stored shape fits, or absent.
Every heart rate is scored by its Bayes factor with template, clock and drift
marginalized, so energy that the interference can explain is not evidence. A
line that remains above the pulse band marks the window as unresolved.

Numerical counterpart of android/src/kr/kjh/lafhr/PhaseLock.java, which holds
the stored templates for both implementations.

Run as a script to refit a stored template from saved recordings.
"""
import argparse
from contextlib import redirect_stdout
from functools import cached_property
from io import StringIO
import json
import math
from pathlib import Path
import re

import numpy as np

JAVA = Path(__file__).resolve().parents[1] / "android/src/kr/kjh/lafhr/PhaseLock.java"
TEMPLATES = {name: np.array(values.split(","), dtype=float) / 100 for name, values in
             re.findall(r"TEMPLATE_(\w) = \{([^}]*)\}", JAVA.read_text(encoding="utf-8"))}

BPM = np.arange(42, 199, dtype=float)
HISTORY_S = 30.0
WINDOW_S = 12.5
PIECE_S = 6.25
SHOW_CONFIDENCE = 0.80
AMPLITUDES = (0.3, 0.6, 1.2, 2.4)       # prior sd of the pulse fundamental, percent
GAIN_SD = 0.3                           # spread of the interference strength around the stored template
FREE_BINS = 80
FREE_SMOOTHNESS = (0.01, 0.1, 0.7)
CYCLE_PHASE = np.array([0.78, 0.86])    # search range, SM-S928N recordings span 0.803 to 0.835
SLOT_LAG = 2.9115                       # 8*slot phase - cycle phase, set by the stretched eighth slot
STEPS = 8                               # Gauss-Newton updates per fit
STORED_MARGIN = 10.0                    # nats by which a stored template must beat a free one
LOCK_S = 8.0                            # shortest history on which a fitted template is trusted
FREE_RIPPLE = 0.15                      # largest share of sample-to-sample energy a free template may leave
LEFTOVER = 6.0                          # log Bayes factor of an unexplained line that blocks the rate
OUTSIDE = np.arange(216, 469, 3.0)      # 3.6 to 7.8 Hz, above the pulse band
RATE_PRIOR = np.exp(-0.5 * (np.log(BPM / 80) / 0.35) ** 2)
RATE_PRIOR /= RATE_PRIOR.sum()
LOG_PRIOR = np.log(RATE_PRIOR)


def fit_slots(t_rel):
    """Fit the 64 ms sensor lattice. Return seconds per slot, rms error (s) and slot numbers."""
    def fit(step):
        k = np.floor(t_rel / step + 0.5)    # Java Math.round semantics on non-negative values
        n, sk, st = len(k), k.sum(), t_rel.sum()
        den = n * (k @ k) - sk * sk
        if abs(den) < 1e-12:
            return step, 0.0, 1e9
        slope = (n * (k @ t_rel) - sk * st) / den
        ic = (st - slope * sk) / n
        err = t_rel - (slope * k + ic)
        return slope, ic, math.sqrt(err @ err / n)

    best = min((fit(step) for step in np.linspace(0.063, 0.065, 201)), key=lambda f: f[2])
    slope, ic, _ = fit(best[0])
    if not 0.055 <= slope <= 0.075:
        slope = 0.064
    k = np.floor((t_rel - ic) / slope + 0.5).astype(int)
    return slope, best[2], k - k.min()


def _drift(t):
    """Cosine basis below 0.45 Hz and its prior precision."""
    length = max(1.0, 1.3 * (t[-1] - t[0]))
    j = np.arange(int(0.9 * length) + 1)
    sd = 3 / np.sqrt(1 + (j / (0.24 * length)) ** 2) / math.sqrt(max(1, 0.24 * length))
    sd[0] = 30
    return np.cos(np.pi / length * np.outer(t - t[0], j)), sd ** -2.0


def _curve(values, phase):
    n = len(values)
    p = phase % 1 * n
    a = p.astype(int) % n
    f = p - np.floor(p)
    return values[a] * (1 - f) + values[(a + 1) % n] * f


def _bins(phase, n):
    p = phase % 1 * n
    a = p.astype(int) % n
    f = p - np.floor(p)
    rows = np.zeros((len(p), n))
    rows[np.arange(len(p)), a] = 1 - f
    rows[np.arange(len(p)), (a + 1) % n] += f
    return rows


def _noise(r2, slope, depth):
    """Variance per sample: white part, clock jitter on steep edges, extra scatter in dips."""
    best = None
    for a in (0, 0.0015, 0.003, 0.006, 0.012):
        for b in (0, 0.04, 0.08, 0.16):
            w = 1 + (a * slope) ** 2 + (b * depth) ** 2
            q = r2 / w
            # Robust Huber-capped scale before scoring so isolated outliers cannot inflate flat samples.
            s0 = max(0.04, float(np.median(q)) / 0.4549364)
            for _ in range(3):
                s0 = max(0.04, float(np.mean(np.minimum(q, 12.25 * s0))))
            v = np.maximum(s0 * w, r2 / 12.25)
            cost = float(np.sum(np.log(v) + r2 / v))
            if best is None or cost < best[0]:
                best = cost, v
    return best[1]


class _Fit:
    """Gaussian linear model y = A*c + noise with prior precision P."""

    def __init__(self, y, A, P, v, mean=None):
        self.A, self.v = A, v
        self.W = A / v[:, None]
        N = A.T @ self.W + P
        self.G = np.linalg.inv(N)
        self.c = self.G @ (self.W.T @ y + (0 if mean is None else P @ mean))
        self.r = y - A @ self.c
        self.logdet = np.linalg.slogdet(N)[1]

    def r2(self):
        lev = np.einsum("ij,ij->i", self.A @ self.G, self.A) / self.v
        return self.r ** 2 / (1 - np.clip(lev, 0, 0.8))


class Model:
    """One fitted interference model. Pulse terms are scored on what it leaves unexplained."""

    rate_hz = 0.0                # repetition rate seen in the samples, zero for "none"
    unresolved_hz = 0.0          # frequency of a line that no model explains
    evidence_start_s = math.nan  # first retained original timestamp (s) in the evidence window
    evidence_end_s = math.nan    # last retained original timestamp (s) in the evidence window

    def __init__(self, name, fit, y, log_prior, t, removed=None, slot_phase=0.0):
        self.name, self.fit, self.t = name, fit, t
        self.removed, self.slot_phase = removed, slot_phase     # periodic part in percent, None for "none"
        self.ry = y / fit.v - fit.W @ (fit.G @ (fit.W.T @ y))
        self.s0 = max(1e-12, float(y @ self.ry))
        n = len(y)
        # Marginal likelihood without a pulse, at the best noise scale.
        self.ml = log_prior - 0.5 * (n * math.log(self.s0 / n) + n + np.log(fit.v).sum() + fit.logdet)

    @cached_property
    def lb(self):
        return self.evidence(self.t > self.t[-1] - WINDOW_S)

    @cached_property
    def likeliest_bpm(self):
        return BPM[np.argmax(LOG_PRIOR + self.lb)]

    @property
    def total(self):
        return self.ml + np.logaddexp.reduce(LOG_PRIOR + self.lb)

    def _pulse_terms(self, m, rates, harmonics):
        """Per rate: harmonics, their information with the other terms marginalized, and their score."""
        ph = 2 * np.pi / 60 * rates[:, None, None] * self.t[m][:, None] * np.arange(1, harmonics + 1)
        H = np.concatenate([np.cos(ph), np.sin(ph)], 2)
        if harmonics == 2:                  # second harmonic only inside the pulse band
            H[np.ix_(rates > 101, range(m.sum()), (1, 3))] = 0
        WH = self.fit.W[m].T @ H
        Q = H.swapaxes(1, 2) @ (H / self.fit.v[m][:, None]) - WH.swapaxes(1, 2) @ (self.fit.G @ WH)
        return H, Q, self.ry[m] @ H

    def evidence(self, m, rates=BPM, floor_scale=True):
        """Log Bayes factor of a pulse at each rate inside the samples m."""
        _, Q, u = self._pulse_terms(m, rates, 2)
        # Do not let a weakly penalized free template scale pulse noise below the calibrated fit.v.
        scale = max(self.s0, float(len(self.t))) if floor_scale else self.s0
        lb = []
        for a in AMPLITUDES:
            p = np.array([a, a / 2, a, a / 2]) ** -2.0
            M = Q + np.diag(p)
            gain = np.sum(u * np.linalg.solve(M, u[..., None])[..., 0], 1)
            lb.append(-0.5 * len(self.t) * np.log(np.maximum(1e-6, 1 - gain / scale))
                      + 0.5 * np.log(p).sum() - 0.5 * np.linalg.slogdet(M)[1])
        return np.logaddexp.reduce(lb) - math.log(len(AMPLITUDES))

    def pulse(self):
        """Pulse waveform where it is detectable, fitted in short pieces to follow the rate."""
        out = np.zeros(len(self.t))
        for end in np.arange(self.t[-1], self.t[0], -PIECE_S):
            m = (self.t <= end) & (self.t > end - PIECE_S)
            if not np.any(m):
                continue
            lb = self.evidence(m)
            i = np.argmax(LOG_PRIOR + lb)
            if lb[i] > 3:
                H, Q, u = (x[0] for x in self._pulse_terms(m, BPM[i:i + 1], 6))
                weight = np.tile(np.arange(1, 7) / AMPLITUDES[-1], 2)       # harmonic j has prior sd 2.4/j
                out[m] = H @ np.linalg.solve(Q + np.diag(weight ** 2), u)
        return out

    def leftover(self):
        """Strongest line above the pulse band that is no harmonic of the best rate: evidence, Hz."""
        lb = self.evidence(self.t > self.t[-1] - WINDOW_S, OUTSIDE, floor_scale=False)
        rate = self.likeliest_bpm
        # A line more than one frequency bin of the window from every harmonic is separable from them.
        lb[np.abs(OUTSIDE - rate * np.round(OUTSIDE / rate)) < 60 / WINDOW_S] = -np.inf
        return lb.max(), OUTSIDE[lb.argmax()] / 60


def _none(y, D, pd, t):
    log_prior = 0.5 * np.log(pd).sum()
    v = np.full(len(y), 4.0)
    for _ in range(4):
        v = np.full(len(y), max(0.04, np.mean(_Fit(y, D, np.diag(pd), v).r2())))
    first = Model("none", _Fit(y, D, np.diag(pd), v), y, log_prior, t)
    # The drift fit counts a strong pulse as noise. Repeat with the noise left beside the best rate.
    v = np.maximum(0.04, v * math.exp(-2 * max(0, first.lb.max()) / len(y)))
    return Model("none", _Fit(y, D, np.diag(pd), v), y, log_prior, t)


def _clocks(y, D, pd, cyc, pos):
    """Detrended signal, candidate clocks, harmonics and phase-folded energy of the signal at each clock."""
    r = y - D @ np.linalg.solve(D.T @ D + np.diag(pd), D.T @ y)
    step = 0.04 / max(4, cyc[-1] - cyc[0])
    size = math.ceil((CYCLE_PHASE[1] - CYCLE_PHASE[0]) / step)
    q = CYCLE_PHASE[0] + np.arange(size, dtype=float) * step
    phases = np.outer(q, cyc) + np.outer((q + SLOT_LAG) / 8, pos)
    first = np.exp(2j * np.pi * phases)
    h, power = np.empty((24, len(q)), complex), first
    for i in range(24):
        h[i] = power @ r
        power = power * first
    energy = np.zeros(len(q))
    for i, p in enumerate(phases):
        p = (p % 1 * 40).astype(int)
        energy[i] = np.sum(np.bincount(p, r, 40) ** 2 / np.maximum(1, np.bincount(p, minlength=40)))
    return r, q, h, energy


def _ripple(y, k):
    """Energy of the second difference of neighboring slots. A pulse has little, the interference most."""
    d = y[2:] - 2 * y[1:-1] + y[:-2]
    return np.sum(d[k[2:] - k[:-2] == 2] ** 2)


def _periodic(name, y, D, pd, cyc, pos, t, start, template=None, smooth=0.0):
    """Gauss-Newton fit of clock, gain or free template, and drift. start = offset, cycle phase."""
    half = max(1, (cyc[-1] - cyc[0]) / 2)
    z = (cyc - cyc.mean()) / half
    clock = np.stack([pos - 3.0, z, z * z - 1 / 3], 1)
    sd = np.array([0.004, 0.0012 * half, 0.05])
    phase0 = start[0] + start[1] * cyc + (start[1] + SLOT_LAG) / 8 * pos
    known = template is not None
    if known:
        clock, sd = np.column_stack([np.ones(len(y)), clock]), np.r_[0.3, sd]
        shape, gain, head = template, 1.0, 1
        prior = np.diag(np.r_[GAIN_SD ** -2.0, sd ** -2.0, pd])
        log_prior = 0.5 * np.log(np.diag(prior)).sum()
    else:
        shape, gain, head = np.zeros(FREE_BINS), 1.0, FREE_BINS
        eye = np.eye(head)
        bend = 2 * eye - np.roll(eye, 1, 0) - np.roll(eye, -1, 0)
        prior = np.zeros((head + 3 + len(pd),) * 2)
        prior[:head, :head] = smooth * bend @ bend + 1e-3 * eye
        prior[range(head, len(prior)), range(head, len(prior))] = np.r_[sd ** -2.0, pd]
        log_prior = 0.5 * np.linalg.slogdet(prior)[1]
    u, v = np.zeros(len(sd)), np.full(len(y), 2.25)
    for step in range(STEPS + 1):
        phase = phase0 + clock @ u
        edge = (np.roll(shape, -1) - np.roll(shape, 1)) * len(shape) / 2
        slope = _curve(edge, phase)
        front = _curve(shape, phase)[:, None] if known else _bins(phase, head)
        A = np.column_stack([front, gain * slope[:, None] * clock, D])
        mean = np.r_[np.full(1, 1.0) if known else np.zeros(head), -u, np.zeros(len(pd))]
        fit = _Fit(y, A, prior, v, mean)
        if step == STEPS:
            break
        if known:
            gain = fit.c[0]
        else:
            shape = fit.c[:head]
        if known or step:
            u = u + np.clip(fit.c[head:head + len(sd)], -0.02, 0.02)
        level = _curve(shape, phase)
        edge = (np.roll(shape, -1) - np.roll(shape, 1)) * len(shape) / 2
        v = _noise(fit.r2(), np.abs(_curve(edge, phase)), shape.max() - level)
    removed = front @ fit.c[:head]
    # A known template enters the evidence through its prior mean, a free one through its covariance.
    model = Model(name, fit, y - front[:, 0] if known else y, log_prior - 0.5 * np.sum((u / sd) ** 2), t,
                  removed - removed.mean(), ((start[1] + SLOT_LAG) / 8 + u[-3]) % 1)
    model.phase, model.shape = phase, shape
    return model


def lock(t, h0, templates=None, free=True):
    """Fit one trailing history (seconds, counts). Return the Model and the index of each used sample."""
    t = np.asarray(t, dtype=float)
    h0 = np.asarray(h0, dtype=float)
    slot_s, _, k = fit_slots(t - t[0])
    keep = np.r_[True, k[1:] > np.maximum.accumulate(k)[:-1]]
    used = np.flatnonzero(keep)
    k = k[keep]
    y = 100 * np.log(np.maximum(1e-6, h0[keep]))
    y = y - np.median(y)
    gap = np.bincount(np.setdiff1d(np.arange(k[-1] + 1), k) % 8, minlength=8).argmax()
    cyc, pos = (k - gap - 1) // 8, (k - gap - 1) % 8
    ts = k * slot_s
    ev_idx = np.flatnonzero(ts > ts[-1] - WINDOW_S)
    ev_start_s = float(t[used[ev_idx[0]]])
    ev_end_s = float(t[used[ev_idx[-1]]])
    D, pd = _drift(ts)
    r, q, h, energy = _clocks(y, D, pd, cyc, pos)

    def periodic(signal, name, *how):
        return _periodic(name, signal, D, pd, cyc, pos, ts, *how)

    options = {}
    offsets = np.arange(128) / 128
    for name, template in (TEMPLATES if templates is None else templates).items():
        coef = (np.fft.rfft(template) / len(template))[1:25]
        match = np.real((coef * np.exp(2j * np.pi * np.outer(offsets, np.arange(1, 25)))) @ h)
        i, j = np.unravel_index(match.argmax(), match.shape)
        options[name] = (offsets[i], q[j]), template
    best = max([_none(y, D, pd, ts), *(periodic(y, name, *how) for name, how in options.items())],
               key=lambda m: m.total)

    if not free:
        best.evidence_start_s = ev_start_s
        best.evidence_end_s = ev_end_s
        return best, used

    # A free template can also imitate a pulse. Choose on a copy without the detectable pulse.
    rest = y - best.pulse()
    start = 0.0, q[energy.argmax()]
    rivals = [("free", start, None, smooth) for smooth in FREE_SMOOTHNESS]
    if best.name != "none":
        rivals.append((best.name, *options[best.name]))
    choice, top = None, _none(rest, D, pd, ts).ml
    base_ripple = _ripple(rest, k)
    for rival in rivals:
        model = periodic(rest, *rival)
        score = model.ml - (0 if rival[0] == "free" else STORED_MARGIN)
        left = 1.0 if base_ripple <= 1e-12 else _ripple(rest - model.removed, k) / base_ripple
        if score > top and left < 0.5:
            choice, top, ripple = rival, score, left
    if choice is None:
        best = best if best.name == "none" else _none(y, D, pd, ts)
    elif choice[0] != best.name:
        best = periodic(y, *choice)
    best.rate_hz = best.slot_phase / slot_s
    line, hz = best.leftover()
    if line > LEFTOVER:
        best.unresolved_hz = hz
    elif best.name == "none":
        # The second harmonic of the clock aliases to 39 to 46 bpm. Only its phase jump per cycle tells it from a pulse.
        if np.abs(h[1]).max() > np.abs(np.exp(2j * np.pi / 60 * np.outer(BPM, ts)) @ r).max():
            best.unresolved_hz = 2 * (q[np.abs(h[1]).argmax()] + SLOT_LAG) / 8 / slot_s
    elif ts[-1] < LOCK_S or (best.name == "free" and ripple > FREE_RIPPLE):
        # On a short history a slightly wrong template or clock leaves a periodic residual that aliases
        # into the pulse band. Lock only on LOCK_S or more.
        best.unresolved_hz = best.rate_hz
    best.evidence_start_s = ev_start_s
    best.evidence_end_s = ev_end_s
    return best, used


class PulseTracker:
    """Forward HMM over 157 rates and one 'no detectable pulse' state.

    The prior for a window is the latest posterior ending strictly before the
    current window's first retained evidence sample, so overlapping windows
    never count a sample twice. Laplace steps in log rate follow the BeliefPPG
    transition prior.
    """

    ABSENT = 0.3
    PRUNE_MARGIN_S = 2.0
    MAX_HISTORY = 320

    def __init__(self):
        self.past = []

    def reset(self):
        self.past.clear()

    def update(self, start_s, end_s, lb):
        """Return rate, posterior mass within 5 bpm of it, and posterior sd (bpm)."""
        start_s = float(start_s)
        end_s = float(end_s)
        valid_span = math.isfinite(start_s) and math.isfinite(end_s) and end_s >= start_s
        if not valid_span:
            self.past.clear()
        elif self.past:
            last_start, last_end, _ = self.past[-1]
            if (end_s < last_end or start_s < last_start - self.PRUNE_MARGIN_S
                    or start_s - last_end > HISTORY_S):
                self.past.clear()

        used = None
        if valid_span:
            for entry in self.past:
                if entry[1] < start_s:
                    used = entry
                else:
                    break

        prior = np.r_[RATE_PRIOR * (1 - self.ABSENT), self.ABSENT]
        if used is not None:
            dt, old = end_s - used[1], used[2]
            move = np.exp(-np.abs(np.log(BPM[:, None] / BPM)) / (0.012 * math.sqrt(dt))) + 1e-5
            lose, gain = min(0.5, 0.01 * dt), min(0.5, 0.02 * dt)
            prior = np.r_[(1 - lose) * (move / move.sum(0)) @ old[:-1] + gain * old[-1] * RATE_PRIOR,
                          lose * old[:-1].sum() + (1 - gain) * old[-1]]
        log_p = np.log(prior) + np.r_[lb, 0]
        p = np.exp(log_p - log_p.max())
        p /= p.sum()
        if valid_span:
            if self.past and self.past[-1][1] == end_s:
                self.past.pop()
            self.past.append((start_s, end_s, p))
            keep_from = start_s - self.PRUNE_MARGIN_S
            while len(self.past) >= 2 and self.past[1][1] < keep_from:
                self.past.pop(0)
            if len(self.past) > self.MAX_HISTORY:
                del self.past[:-self.MAX_HISTORY]

        near = np.abs(BPM - BPM[p[:-1].argmax()]) <= 5
        mass = float(p[:-1][near].sum())
        rate = float(p[:-1][near] @ BPM[near] / mass)
        return rate, mass, math.sqrt(max(0.0, float(p[:-1][near] @ (BPM[near] - rate) ** 2 / mass)))


def _validate_history(t, h0, label):
    t = np.asarray(t, dtype=float)
    h0 = np.asarray(h0, dtype=float)
    if t.ndim != 1 or h0.ndim != 1 or len(t) != len(h0):
        raise ValueError(f"{label}: invalid time/h0 array shapes")
    if len(t) < 55:
        raise ValueError(f"{label}: too few samples ({len(t)}; need at least 55)")
    if not (np.all(np.isfinite(t)) and np.all(np.isfinite(h0))):
        raise ValueError(f"{label}: non-finite time or h0 values")
    if np.any(np.diff(t) < 0):
        raise ValueError(f"{label}: timestamps must be non-decreasing")
    span = float(t[-1] - t[0])
    if span < LOCK_S:
        raise ValueError(f"{label}: history too short ({span:.2f} s; need at least {LOCK_S:.1f} s)")
    if float(np.max(h0)) <= 0.0 or float(np.ptp(h0)) <= 0.0:
        raise ValueError(f"{label}: saturated or constant h0 signal")
    _, _, slots = fit_slots(t - t[0])
    if np.unique(slots).size < 55:
        raise ValueError(f"{label}: too few distinct samples on the fitted grid")
    return t, h0


def refit(histories, rounds=8, labels=None):
    """Average the interference waveform of several histories. Each keeps its own clock, gain and drift."""
    if not histories:
        raise ValueError("no usable histories provided for refit")
    if rounds < 1:
        raise ValueError(f"rounds must be at least 1 (got {rounds})")
    if labels is not None and len(labels) != len(histories):
        raise ValueError("labels length must match histories length")
    names = list(labels) if labels is not None else [f"history {i}" for i in range(len(histories))]
    checked = [_validate_history(t, h0, name) for (t, h0), name in zip(histories, names)]

    first, _ = lock(*checked[0])
    if first.removed is None or not hasattr(first, "shape"):
        raise ValueError(f"{names[0]}: did not lock to periodic interference (saturated or unlocked record)")
    if first.unresolved_hz > 0:
        raise ValueError(
            f"{names[0]}: unresolved interference at {first.unresolved_hz:.3f} Hz; cannot initialize template"
        )
    shape = np.asarray(first.shape, dtype=float)
    if shape.ndim != 1 or len(shape) == 0 or not np.all(np.isfinite(shape)) or float(np.std(shape)) < 1e-6:
        raise ValueError(f"{names[0]}: initial template shape is degenerate")

    n = 160
    template = _curve(shape, np.arange(n) / n)
    eye = np.eye(n)
    bend = 2 * eye - np.roll(eye, 1, 0) - np.roll(eye, -1, 0)
    models = []
    for rnd in range(rounds):
        template -= template.mean()
        N, b = 0.16 * bend @ bend + 1e-4 * eye, np.zeros(n)
        models = []
        for (t, h0), name in zip(checked, names):
            model = lock(t, h0, {"stored": template}, free=False)[0]
            if model.name != "stored" or model.removed is None or not hasattr(model, "phase"):
                raise ValueError(
                    f"refit round {rnd + 1}: {name} failed to lock to template (incompatible or unlocked record)"
                )
            gain = float(model.fit.c[0])
            if not math.isfinite(gain) or gain <= 0.0:
                raise ValueError(f"refit round {rnd + 1}: {name} has invalid template gain ({gain})")
            models.append(model)
            rows = gain * _bins(model.phase, n)
            N += rows.T @ (rows / model.fit.v[:, None])
            b += rows.T @ ((model.fit.r + gain * _curve(template, model.phase)) / model.fit.v)
        try:
            template = np.linalg.solve(N, b)
        except np.linalg.LinAlgError as exc:
            raise ValueError(f"refit round {rnd + 1}: singular linear system ({exc})") from exc
        if not np.all(np.isfinite(template)) or float(np.std(template)) < 1e-6:
            raise ValueError(f"refit round {rnd + 1}: template collapsed or became non-finite")
    return template - template.mean(), models


def _parse_input_spec(spec):
    raw = str(spec)
    pos = raw.lower().rfind(".json:")
    if pos >= 0:
        index_str = raw[pos + 6:]
        if not index_str:
            raise ValueError(f"{raw}: missing stage index after '.json:'")
        try:
            stage_idx = int(index_str)
        except ValueError as exc:
            raise ValueError(f"{raw}: invalid stage index '{index_str}' (expected integer)") from exc
        return Path(raw[:pos + 5]), stage_idx
    return Path(raw), None


def main(argv=None):
    ap = argparse.ArgumentParser(description="Refit a stored template from recordings with one interference waveform.")
    ap.add_argument("files", type=Path, nargs="+", help="JSON recordings, 'file.json:N' selects stage N")
    ap.add_argument("--name", default="C", help="letter of the printed Java array")
    args = ap.parse_args(argv)
    try:
        try:
            from analyze_laf import _extract_stages_from_obj
        except ImportError:
            from tools.analyze_laf import _extract_stages_from_obj
        histories, labels = [], []
        for spec in args.files:
            path, stage_idx = _parse_input_spec(spec)
            if not path.is_file():
                raise ValueError(f"input file not found: {path}")
            try:
                obj = json.loads(path.read_bytes())
            except json.JSONDecodeError as exc:
                raise ValueError(f"{path.name}: invalid JSON ({exc.msg})") from exc
            if not isinstance(obj, dict):
                raise ValueError(f"{path.name}: expected a JSON recording object")
            try:
                with redirect_stdout(StringIO()):
                    stages = _extract_stages_from_obj(obj)
            except (AttributeError, IndexError, KeyError, TypeError, ValueError) as exc:
                raise ValueError(f"{path.name}: invalid recording structure ({exc})") from exc
            if not stages:
                raise ValueError(f"{path.name}: no usable contact stages found (missing or too short)")
            if stage_idx is not None:
                if stage_idx < 0 or stage_idx >= len(stages):
                    avail = ", ".join(f"{i}:{s['label']}" for i, s in enumerate(stages))
                    raise ValueError(f"{path.name}: unknown stage {stage_idx} (available: {avail})")
                selected = [stages[stage_idx]]
            else:
                selected = stages
            added = 0
            for stage in selected:
                t = stage["t_u"]
                if len(t) < 55 or float(t[-1] - t[0]) < 9.9:
                    continue
                for end in np.arange(t[-1], 9.9, -HISTORY_S):
                    m = (t <= end) & (t > end - HISTORY_S)
                    if int(np.sum(m)) < 55 or float(t[m][-1] - t[m][0]) < LOCK_S:
                        continue
                    histories.append((t[m], stage["h0"][m]))
                    labels.append(f"{path.name} {stage['label']} {t[m][0]:.0f}-{end:.0f}s")
                    added += 1
            if added == 0:
                longest = max(float(s["t_u"][-1] - s["t_u"][0]) for s in selected)
                raise ValueError(
                    f"{path.name}: recording too short for refit (longest selected stage {longest:.1f} s; need >= 10 s)"
                )
        template, models = refit(histories, labels=labels)
    except (OSError, ValueError, KeyError, TypeError) as exc:
        ap.error(str(exc))

    for label, model in zip(labels, models):
        print(f"{label}: gain {model.fit.c[0]:.2f}, residual sd {np.std(model.fit.r):.2f}%")
    for name, stored in TEMPLATES.items():
        shifts = [np.corrcoef(np.roll(stored, i), template)[0, 1] for i in range(len(stored))]
        print(f"best correlation with template {name}: {max(shifts):.3f}")
    values = ", ".join(str(round(100 * x)) for x in template)
    print(f"static final short[] TEMPLATE_{args.name} = {{{values}}};")


if __name__ == "__main__":
    main()
