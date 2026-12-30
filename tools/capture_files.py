"""Discover local captures across HTTP and ADB filename conventions."""
import json
from pathlib import Path
import sys


def captures(paths, *fields):
    for path in paths:
        try:
            obj = json.loads(Path(path).read_bytes())
        except (OSError, ValueError, RecursionError) as exc:
            print(f"Skipping {path} ({exc})", file=sys.stderr)
            continue
        if (isinstance(obj, dict) and isinstance(obj.get("meta", {}), dict)
                and any(isinstance(obj.get(key), list) for key in fields)):
            yield str(path), obj


def latest_capture(directory, *fields):
    # Mixed ADB and HTTP filename prefixes do not sort chronologically.
    paths = sorted(Path(directory).glob("*.json"),
                   key=lambda p: (p.stat().st_mtime_ns, p.name), reverse=True)
    return next(captures(paths, *fields), None)
