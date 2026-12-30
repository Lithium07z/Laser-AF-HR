"""Inspect phone timing and compare displayed BPM with watch medians over inclusive windows."""
import argparse
from bisect import bisect_left, bisect_right
from collections import Counter
import csv
import json
import math
from pathlib import Path
from statistics import mean, median
import sys

if __package__:
    from .capture_files import captures
else:
    from capture_files import captures


MIN_EVENTS = 3
EXPIRY_MS = 550
VISIBLE = ("paired", "insufficient_watch")
PHONE_FIELDS = ("epochMs", "stageIdx", "contact", "startEpochMs", "endEpochMs", "updates",
                "bpm", "sqi", "interferenceHz", "recoveredHz", "late", "reason", "confidence", "gridRmsMs",
                "dispatchEpochMs", "dspStartEpochMs", "dspEndEpochMs")
FIELDS = PHONE_FIELDS + ("watchCount", "watchMedianBpm", "phoneMinusWatchBpm", "status")


def read_watch(path, offset_ms):
    events = {}
    count = 0
    with path.open(encoding="utf-8-sig", newline="") as stream:
        rows = csv.DictReader(stream)
        if not {"epoch_ms", "bpm", "accuracy"}.issubset(rows.fieldnames or ()):
            raise ValueError("expected watch CSV columns epoch_ms,bpm,accuracy")
        for row in rows:
            count += 1
            bpm = float(row["bpm"])
            if math.isfinite(bpm) and bpm > 0 and int(row["accuracy"]) > 0:
                # Keep the first usable observation per timestamp, including flat HR runs.
                events.setdefault(int(row["epoch_ms"]) + offset_ms, bpm)
    return events, count


def compare(estimates, events):
    rows, used = [], set()
    timestamps = sorted(events)
    for point in estimates:
        row = dict.fromkeys(FIELDS)
        row.update((field, point.get(field)) for field in PHONE_FIELDS)
        is_late = bool(point.get("late"))
        row["late"] = is_late
        rows.append(row)
        start, end = row["startEpochMs"], row["endEpochMs"]
        if start is None or end is None:
            row["status"] = "no_window"
            continue
        if end < start:
            raise ValueError("phone window ends before it starts")
        times = timestamps[bisect_left(timestamps, start):bisect_right(timestamps, end)]
        row["watchCount"] = len(times)
        if len(times) >= MIN_EVENTS:
            row["watchMedianBpm"] = median(events[t] for t in times)
        bpm = row["bpm"]
        if is_late:
            row["status"] = "late"
        elif not point["contact"] or bpm is None or not math.isfinite(bpm) or bpm <= 0:
            row["status"] = "hidden"
        elif len(times) < MIN_EVENTS:
            row["status"] = "insufficient_watch"
        else:
            row["status"] = "paired"
            row["phoneMinusWatchBpm"] = bpm - row["watchMedianBpm"]
            used.update(times)
    return rows, len(used)


def summary(meta, rows, used):
    """Count decisions separately from timer gaps. Missing timing fields stay unknown."""
    exits = sum(a["stageIdx"] == b["stageIdx"] and a["contact"] and not b["contact"]
                for a, b in zip(rows, rows[1:]))
    windows = sum(r["status"] != "no_window" for r in rows)
    visible = [r for r in rows if r["status"] in VISIBLE]
    errors = [r["phoneMinusWatchBpm"] for r in rows if r["status"] == "paired"]
    first = visible[0]["epochMs"] if visible else None
    start = meta.get("startEpochMs")
    reasons = Counter(r["reason"] for r in rows if r["reason"])
    blocked = sum(r["status"] != "late" and (r["reason"] == "interference" if r["reason"]
                  else (r["interferenceHz"] or 0) > 0) for r in rows)
    stats = dict(model=meta.get("model"), app=meta.get("app"), processing=meta.get("processing"),
                 mode=meta.get("mode"), clockDriftMs=meta.get("clockDriftMs"),
                 ticks=len(rows), contactExits=exits, attempted=windows, visible=len(visible),
                 visiblePercent=round(100 * len(visible) / windows, 2) if windows else None,
                 firstLoggedMs=first - start if first is not None and start is not None else None,
                 busyTicks=meta.get("busyTicks"), expiryCount=meta.get("expiryCount"),
                 late=sum(r["status"] == "late" for r in rows), blocked=blocked,
                 reasons=" ".join(f"{k}={n}" for k, n in sorted(reasons.items())),
                 paired=len(errors), distinctWatchEventsUsed=used,
                 maeBpm=round(mean(map(abs, errors)), 3) if errors else None)
    for label, begin, end in [
        ("arrivalToUi", "endEpochMs", "epochMs"),
        ("arrivalToDispatch", "endEpochMs", "dispatchEpochMs"),
        ("queue", "dispatchEpochMs", "dspStartEpochMs"),
        ("dsp", "dspStartEpochMs", "dspEndEpochMs"),
        ("uiWait", "dspEndEpochMs", "epochMs"),
    ]:
        times = sorted(r[end] - r[begin] for r in rows if r[begin] is not None and r[end] is not None)
        stats[label + "N"] = len(times)
        stats[label + "MedianMs"] = median(times) if times else None
        stats[label + "P95Ms"] = times[math.ceil(0.95 * len(times)) - 1] if times else None
    # A deadline between consecutive visible results is a potential gap, not a UI observation.
    margins = [b["epochMs"] - a["endEpochMs"] - EXPIRY_MS for a, b in zip(rows, rows[1:])
               if a["stageIdx"] == b["stageIdx"] and b["epochMs"] is not None
               and a["status"] in VISIBLE and b["status"] in VISIBLE]
    stats["adjacentVisible"] = len(margins)
    stats["gapsOver550"] = sum(delta > 0 for delta in margins)
    stats["maxGapOver550Ms"] = max([0] + margins)
    return stats


def report(rows, stats):
    windows = stats["attempted"]
    pairs = [r for r in rows if r["status"] == "paired"]
    print(f"ticks={len(rows)} contact={sum(r['contact'] for r in rows)} contact_exits={stats['contactExits']}")
    print(f"attempted_windows={windows} visible={stats['visible']} paired={len(pairs)} "
          f"distinct_watch_events_used={stats['distinctWatchEventsUsed']}")
    support = [r["watchMedianBpm"] for r in rows if r["watchMedianBpm"] is not None]
    print(f"watch_supported_windows={len(support)} "
          f"blocked_interference={stats['blocked']} "
          f"filtered_visible={sum((r['recoveredHz'] or 0) > 0 and r['status'] in VISIBLE for r in rows)} "
          f"late={stats['late']}")
    print(" ".join(f"{k}={v}" for k, v in stats.items()
                   if v is not None and (k.endswith("Ms") or k in (
                       "visiblePercent", "busyTicks", "expiryCount", "adjacentVisible", "gapsOver550"))))
    if stats["reasons"]:
        print(f"reasons {stats['reasons']}")
    if support:
        print(f"watch_window_medians_range={min(support):.1f}..{max(support):.1f} bpm")
    if not pairs:
        print("No paired windows. Error metrics unavailable.")
        return
    errors = [r["phoneMinusWatchBpm"] for r in pairs]
    within = sum(abs(e) <= 5 for e in errors)
    counts = [r["watchCount"] for r in pairs]
    print(f"paired/attempted={len(pairs)/windows:.1%} watch_events_per_pair={min(counts)}..{max(counts)}")
    print(f"median(phone-watch)={median(errors):+.2f} bpm MAE={mean(map(abs, errors)):.2f} bpm "
          f"within_5_bpm={within}/{len(pairs)} ({within/len(pairs):.1%})")
    print("Overlapping windows can reuse watch events. Watch processing delay is unknown.")


def choose_watch(estimates, watches):
    # Match solely on timestamp support. Do not optimize error or splice overlapping watches.
    matches = []
    for name, (events, _) in watches.items():
        times = sorted(events)
        if any(bisect_right(times, p["endEpochMs"]) - bisect_left(times, p["startEpochMs"]) >= MIN_EVENTS
               for p in estimates if p.get("startEpochMs") is not None and p.get("endEpochMs") is not None):
            matches.append(name)
    if len(matches) > 1:
        return None, "ambiguous"
    return (matches[0], "matched") if matches else (None, "unmatched")


def is_laf(capture):
    """Other recordings can carry liveEstimates. Every LAF build so far has an app name in laf-hr-*."""
    meta = capture.get("meta")
    return isinstance(meta, dict) and str(meta.get("app")).startswith("laf-hr-")


def inspect_capture(phone, capture, watches, offset, batch):
    meta = capture["meta"]
    estimates = capture["liveEstimates"]
    if batch:
        watch, match = choose_watch(estimates, watches)
    else:
        watch = next(iter(watches), None)
        match = "explicit" if watch else "phone_only"
    events, count = watches.get(watch, ({}, 0))
    rows, used = compare(estimates, events)
    drift = meta.get("clockDriftMs")
    print(f"phone={phone.name} watch={watch} match={match}")
    print(f"app={meta['app']} processing={meta.get('processing')} clockDriftMs={drift}")
    if drift is None or abs(drift) > 100:
        print("WARNING: phone clock drift unknown or exceeds 100 ms. Check alignment.", file=sys.stderr)
    if watch:
        print(f"watch_offset_ms={offset:+d} usable_unique_watch={len(events)}/{count}")
    stats = dict(phone=phone.name, watch=watch, match=match, watchOffsetMs=offset if watch else None)
    stats.update(summary(meta, rows, used))
    report(rows, stats)
    return stats, rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phone", type=Path, help="phone JSON, or folder of JSON and watch_*.csv files")
    parser.add_argument("watch", nargs="?", type=Path, help="watch event CSV, omit for phone-only timing")
    parser.add_argument("--watch-offset-ms", type=int,
                        help="milliseconds added to each watch timestamp (required for folder matching)")
    parser.add_argument("--csv", type=Path, help="new CSV of ticks, or per-run summaries for a folder")
    args = parser.parse_args()
    try:
        offset = args.watch_offset_ms or 0
        if args.phone.is_dir():
            if args.watch:
                parser.error("For folder matching put watch_*.csv in the phone folder.")
            watch_paths = sorted(args.phone.glob("watch_*.csv"))
            if watch_paths and args.watch_offset_ms is None:
                parser.error("Folder matching requires --watch-offset-ms.")
            watches = {p.name: read_watch(p, offset) for p in watch_paths}
            rows = []
            for name, capture in captures(sorted(args.phone.glob("*.json")), "liveEstimates"):
                if not is_laf(capture):
                    print(f"Skipping {name} (not a LAF recording)", file=sys.stderr)
                    continue
                stats, _ = inspect_capture(Path(name), capture, watches, offset, True)
                rows.append(stats)
            if not rows:
                raise ValueError("No LAF recordings with liveEstimates")
            fields = list(rows[0])
        else:
            capture = json.loads(args.phone.read_bytes())
            if "liveEstimates" not in capture:
                raise ValueError("phone capture lacks liveEstimates")
            if not is_laf(capture):
                raise ValueError("phone file is not a LAF recording")
            watches = {args.watch.name: read_watch(args.watch, offset)} if args.watch else {}
            _, rows = inspect_capture(args.phone, capture, watches, offset, False)
            fields = FIELDS
        if args.csv:
            with args.csv.open("x", encoding="utf-8", newline="") as stream:
                writer = csv.DictWriter(stream, fields)
                writer.writeheader()
                writer.writerows(rows)
    except (OSError, ValueError, KeyError, TypeError, csv.Error) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
