import csv
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "tools/watch_reference.py"


class WatchReferenceTest(unittest.TestCase):
    def test_batch_matching_and_timing(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            phone, watch, output = (folder / name for name in ("phone.json", "watch_123.csv", "runs.csv"))
            point = dict(contact=True, stageIdx=0, startEpochMs=1000, endEpochMs=3000, bpm=75,
                         dispatchEpochMs=3050, dspStartEpochMs=3060, dspEndEpochMs=3140,
                         epochMs=3150, reason="shown")
            second = dict(point, endEpochMs=3400, dispatchEpochMs=3450, dspStartEpochMs=3460,
                          dspEndEpochMs=3560, epochMs=3570)
            phone.write_text(json.dumps({
                "meta": {"app": "laf-hr-only-v4", "startEpochMs": 500,
                         "busyTicks": 3, "expiryCount": 1, "clockDriftMs": 0},
                "liveEstimates": [{"contact": True, "reason": "collecting"},
                                  dict(startEpochMs=1000, endEpochMs=2800, epochMs=2900, contact=True,
                                       bpm=None, reason="warmup", interferenceHz=1.5), point, second],
            }), encoding="utf-8")
            watch.write_text("epoch_ms,bpm,accuracy\n1500,72,3\n2500,73,2\n3500,74,2\n", encoding="utf-8")
            (folder / "diagnostics.json").write_text('{"diagnostics":{}}', encoding="utf-8")
            cmd = [sys.executable, SCRIPT, folder]
            self.assertNotEqual(subprocess.run(cmd, capture_output=True).returncode, 0)
            cmd.extend(["--watch-offset-ms", "-500"])
            subprocess.run([*cmd, "--csv", output], capture_output=True, check=True, cwd=folder)
            with output.open(encoding="utf-8", newline="") as stream:
                [row] = list(csv.DictReader(stream))
            self.assertEqual(row["match"], "matched")
            self.assertEqual(row["watch"], watch.name)
            self.assertEqual(row["paired"], "2")
            self.assertEqual(float(row["maeBpm"]), 2)
            self.assertEqual(row["firstLoggedMs"], "2650")
            self.assertEqual(row["dspMedianMs"], "90.0")
            self.assertEqual(row["dspP95Ms"], "100")
            self.assertEqual(row["gapsOver550"], "1")
            self.assertEqual(row["maxGapOver550Ms"], "20")
            self.assertEqual(row["busyTicks"], "3")
            self.assertEqual(row["expiryCount"], "1")
            self.assertEqual(row["reasons"], "collecting=1 shown=2 warmup=1")
            self.assertEqual(row["blocked"], "0")
            (folder / "watch_other.csv").write_bytes(watch.read_bytes())
            result = subprocess.run(cmd, capture_output=True, text=True, check=True)
            self.assertIn("match=ambiguous", result.stdout)
            self.assertIn("visible=2 paired=0", result.stdout)
            result = subprocess.run([sys.executable, SCRIPT, phone], capture_output=True, text=True, check=True)
            self.assertIn("match=phone_only", result.stdout)
            self.assertIn("dspP95Ms=100", result.stdout)

    def test_offset_filtering_coverage_and_diagnostics(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            phone, watch, output = (folder / name for name in ("phone.json", "watch.csv", "out.csv"))
            window = dict(contact=True, startEpochMs=1000, endEpochMs=3000, bpm=75)
            phone.write_text(json.dumps({
                "meta": {"app": "laf-hr-only-v4", "clockDriftMs": -250},
                "liveEstimates": [window, dict(window, bpm=63, recoveredHz=0.75), dict(window, bpm=None, interferenceHz=0.75),
                                  dict(window, endEpochMs=2999), {"contact": False}],
            }), encoding="utf-8")
            watch.write_text("epoch_ms,bpm,accuracy\n1510,70,3\n1510,99,3\n"
                             "2010,0,3\n2210,100,0\n2310,nan,3\n2510,70,2\n3510,90,1\n",
                             encoding="utf-8")
            cmd = [sys.executable, SCRIPT, phone, watch, "--watch-offset-ms", "-510"]
            result = subprocess.run([*cmd, "--csv", output], capture_output=True, text=True, check=True)
            self.assertIn("WARNING", result.stderr)
            self.assertIn("usable_unique_watch=3/7", result.stdout)
            self.assertIn("ticks=5 contact=4 contact_exits=1", result.stdout)
            self.assertIn("attempted_windows=4 visible=3 paired=2 distinct_watch_events_used=3", result.stdout)
            self.assertIn("watch_supported_windows=3 blocked_interference=1 filtered_visible=1", result.stdout)
            self.assertIn("median(phone-watch)=-1.00 bpm MAE=6.00 bpm within_5_bpm=1/2", result.stdout)
            with output.open(encoding="utf-8", newline="") as stream:
                rows = list(csv.DictReader(stream))
            self.assertEqual([r["status"] for r in rows],
                             ["paired", "paired", "hidden", "insufficient_watch", "no_window"])
            self.assertEqual(rows[3]["watchCount"], "2")
            self.assertEqual(rows[3]["phoneMinusWatchBpm"], "")
            result = subprocess.run([*cmd, "--csv", watch], capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertTrue(watch.read_text().startswith("epoch_ms,bpm,accuracy"))

    def test_late_attempts_reported_and_excluded_even_with_stray_bpm(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            phone, watch, output = (folder / name for name in ("phone.json", "watch.csv", "out.csv"))
            window = dict(contact=True, startEpochMs=1000, endEpochMs=3000, updates=64)
            phone.write_text(json.dumps({
                "meta": {"app": "laf-hr-only-v4", "processing": "v6-phase-lock-2", "clockDriftMs": 10},
                "liveEstimates": [
                    dict(window, bpm=75, sqi=0.8),
                    dict(window, bpm=None, sqi=None, late=True),
                    dict(window, bpm=75, sqi=0.8, recoveredHz=0.75, interferenceHz=0.75, late=True),
                    {"contact": False},
                ],
            }), encoding="utf-8")
            watch.write_text("epoch_ms,bpm,accuracy\n1200,70,3\n2000,70,3\n2800,70,3\n", encoding="utf-8")
            result = subprocess.run(
                [sys.executable, SCRIPT, phone, watch, "--csv", output],
                capture_output=True, text=True, check=True,
            )
            self.assertIn("attempted_windows=3 visible=1 paired=1 distinct_watch_events_used=3", result.stdout)
            self.assertIn("watch_supported_windows=3 blocked_interference=0 filtered_visible=0 late=2", result.stdout)
            with output.open(encoding="utf-8", newline="") as stream:
                rows = list(csv.DictReader(stream))
            self.assertEqual([r["status"] for r in rows], ["paired", "late", "late", "no_window"])
            self.assertEqual([r["late"] for r in rows], ["False", "True", "True", "False"])
            self.assertEqual(rows[1]["phoneMinusWatchBpm"], "")
            self.assertEqual(rows[2]["phoneMinusWatchBpm"], "")

    def test_only_laf_recordings_are_processed(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            output = folder / "runs.csv"
            point = dict(contact=True, startEpochMs=1000, endEpochMs=3000, bpm=75)
            laf = {"v3.json": {"app": "laf-hr-only-v3", "model": "A"},
                   "v4.json": {"app": "laf-hr-only-v4", "model": "B", "processing": "v6-phase-lock-4"}}
            unrelated = {"other.json": {"app": "unrelated", "model": "B"}, "unlabeled.json": {}}
            for name, meta in {**laf, **unrelated}.items():
                (folder / name).write_text(json.dumps({"meta": meta, "liveEstimates": [point]}), encoding="utf-8")
            batch = subprocess.run([sys.executable, SCRIPT, folder, "--csv", output], capture_output=True, text=True)
            self.assertEqual(batch.returncode, 0, batch.stderr)
            with output.open(encoding="utf-8", newline="") as stream:
                rows = [(r["phone"], r["app"], r["model"], r["processing"]) for r in csv.DictReader(stream)]
            self.assertEqual(rows, [("v3.json", "laf-hr-only-v3", "A", ""),
                                    ("v4.json", "laf-hr-only-v4", "B", "v6-phase-lock-4")])
            for name in {**laf, **unrelated}:
                with self.subTest(name):
                    self.assertEqual(name in batch.stderr, name in unrelated)
                    single = subprocess.run([sys.executable, SCRIPT, folder / name], capture_output=True, text=True)
                    self.assertEqual(single.returncode == 0, name in laf)
                    self.assertEqual("not a LAF recording" in single.stderr, name in unrelated)


if __name__ == "__main__":
    unittest.main()
