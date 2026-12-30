"""Run the actual Java contact logic and DSP at 300 ms intervals on saved sessions."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def inputs(path):
    capture = json.loads(path.read_bytes())
    if "lafRows" in capture:
        for stage in capture["meta"]["stages"]:
            rows = [r for r in capture["lafRows"] if r[0] == stage["idx"]]
            if rows:
                yield path.stem + "/" + stage["label"], [
                    (r[2], r[3] - rows[0][3], r[4], r[5], r[10], r[11], r[14], r[15]) for r in rows]
    elif capture.get("hrmFrames"):
        depth = {r["frameIdx"]: r for r in capture["dofFrames"]}
        rows, prev = [], None
        for frame in capture["hrmFrames"]:
            v = frame["v"]
            if len(v) < 7:
                continue
            key = v[0], v[5], v[6]
            d = depth.get(frame["frameIdx"], {})
            rows.append((frame["tsMs"], frame["trelMs"], int(key == prev), *key,
                         d.get("validZones", 0), d.get("medianDistMm", -1)))
            prev = key
        yield path.stem + "/legacy", rows


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("files", type=Path, nargs="*", help="v3/v4 JSON or legacy HRM controls")
    paths = ap.parse_args().files
    src = ROOT / "android/src/kr/kjh/lafhr"
    data = []
    for path in paths:
        for name, rows in inputs(path):
            data.append(name)
            data.extend(",".join(map(str, r)) for r in rows)
            data.append("")
    scratch = ROOT / ".local_artifact"
    scratch.mkdir(exist_ok=True)
    jdk = Path(os.environ["JAVA_HOME"]) / "bin" if "JAVA_HOME" in os.environ else None
    with tempfile.TemporaryDirectory(dir=scratch) as out:
        subprocess.run([jdk / "javac" if jdk else "javac", "-encoding", "UTF-8", "-d", out, src / "SignalProcessor.java",
                        src / "PhaseLock.java", src / "ContactWindow.java", ROOT / "tests/ContactReplay.java"], check=True)
        subprocess.run([jdk / "java" if jdk else "java", "-cp", out, "kr.kjh.lafhr.ContactReplay"],
                       input="".join(s + "\n" for s in data), text=True, check=True)


if __name__ == "__main__":
    main()
