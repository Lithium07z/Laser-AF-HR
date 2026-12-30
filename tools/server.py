import hashlib
import http.server
import json
import math
import os
from pathlib import Path
import re
import tempfile
import threading
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA = os.path.join(ROOT, ".local_artifact")
MAX_BYTES = 32 * 1024 * 1024
CAPTURE_FIELDS = ("frames", "samples", "lafRows", "dofFrames", "hrmFrames", "debugBlobs")
SAVE_LOCK = threading.Lock()


def sanitize(s: str) -> str:
    return re.sub(r"[^A-Za-z0-9_-]+", "_", str(s or "")).strip("_")[:24] or "run"


def reject_constant(value):
    raise ValueError(f"Invalid JSON number {value}")


def parse_capture(body):
    obj = json.loads(body.decode("utf-8-sig"), parse_constant=reject_constant)
    if not isinstance(obj, dict) or not isinstance(obj.get("meta", {}), dict):
        raise ValueError("Expected a capture object with valid metadata")
    meta = obj.get("meta", {})
    fields = [key for key in CAPTURE_FIELDS if key in obj]
    # Any recording can embed diagnostics. A standalone file is marked and has no estimates.
    if not fields and not (isinstance(obj.get("diagnostics"), dict) and "liveEstimates" not in obj
                           and "DIAGNOSTIC" in (meta.get("mode"), meta.get("scenario"))):
        raise ValueError("No capture or diagnostics")
    for key in fields + ["liveEstimates"]:
        if key in obj and not isinstance(obj[key], list):
            raise ValueError(f"Expected an array for {key}")
    if "diagnostics" in obj and not isinstance(obj["diagnostics"], dict):
        raise ValueError("Expected a diagnostics object")
    for row in obj.get("lafRows", []):
        if (not isinstance(row, list) or len(row) != 19
                or any(type(x) not in (int, float) or not math.isfinite(x) for x in row)):
            raise ValueError("Expected 19 numeric fields per lafRows entry")
    if any(not isinstance(point, dict) for point in obj.get("liveEstimates", [])):
        raise ValueError("Expected liveEstimates objects")
    return obj


def save_capture(body, meta):
    """Return the name, digest and duplicate flag. Publish only complete files."""
    digest = hashlib.sha256(body).hexdigest()
    scen = sanitize(meta.get("scenario"))
    af = sanitize(meta.get("afMode"))
    led = "LEDON" if meta.get("torchRequested", meta.get("torch", True)) else "LEDOFF"
    tags = f"{scen}_{af}_{led}"
    folder = Path(DATA)
    folder.mkdir(parents=True, exist_ok=True)
    # Look up previous receipts on disk so retries work even after a restart.
    with SAVE_LOCK:
        for previous in folder.glob(f"lafhr_*_{tags}*.json"):
            if (re.fullmatch(r"lafhr_[A-Za-z0-9_-]+\.json", previous.name)
                    and previous.is_file() and previous.stat().st_size == len(body)
                    and previous.read_bytes() == body):
                return previous.name, digest, True
        stem = f"lafhr_{time.strftime('%Y%m%d_%H%M%S')}_{tags}"
        tmp = tempfile.NamedTemporaryFile(dir=folder, suffix=".part", delete=False)
        try:
            with tmp:
                tmp.write(body)
                tmp.flush()
                os.fsync(tmp.fileno())
            if Path(tmp.name).read_bytes() != body:
                raise OSError("Capture verification failed")
            suffix = 0
            while True:
                path = folder / (stem + (f"_{suffix:03d}" if suffix else "") + ".json")
                try:
                    # Neither operation replaces an existing destination.
                    if os.name == "nt":
                        os.rename(tmp.name, path)
                    else:
                        os.link(tmp.name, path)
                    return path.name, digest, False
                except FileExistsError:
                    suffix += 1
        finally:
            try:
                os.unlink(tmp.name)
            except FileNotFoundError:
                pass


class Handler(http.server.BaseHTTPRequestHandler):
    timeout = 15

    def do_GET(self):
        if self.path == "/health":
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"ok\n")
            return
        self.send_error(404)

    def do_POST(self):
        if self.path != "/upload":
            self.send_error(404)
            return
        lengths = self.headers.get_all("Content-Length", [])
        if not lengths:
            self.send_error(411)
            return
        if (len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,16}", lengths[0])
                or "Transfer-Encoding" in self.headers):
            self.send_error(400, "Invalid body length")
            return
        length = int(lengths[0])
        if length > MAX_BYTES:
            self.send_error(413)
            return
        try:
            body = self.rfile.read(length)
            if len(body) != length:
                raise ValueError("Truncated upload")
            obj = parse_capture(body)
        except TimeoutError:
            self.send_error(408)
            return
        except (ValueError, OverflowError, RecursionError):
            self.send_error(400, "Invalid capture")
            return
        meta = obj.get("meta", {})
        try:
            name, digest, duplicate = save_capture(body, meta)
        except OSError:
            self.send_error(500, "Unable to save capture")
            return
        led = "LEDON" if meta.get("torchRequested", meta.get("torch", True)) else "LEDOFF"
        n_frames = len(obj.get("frames", obj.get("samples", [])))
        n_laf = len(obj.get("lafRows", []))
        n_dof = len(obj.get("dofFrames", []))
        n_hrm = len(obj.get("hrmFrames", []))
        n_blobs = len(obj.get("debugBlobs", []))
        msg = (
            f"saved {name} ({len(body)//1024} KB, lafRows={n_laf}, frames={n_frames}, "
            f"dof={n_dof}, hrm={n_hrm}, blobs={n_blobs}, led={led})"
        )
        print(msg, flush=True)
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("X-Lafhr-SHA256", digest)
        self.send_header("X-Lafhr-Rows", str(n_laf))
        self.send_header("X-Lafhr-Filename", name)
        self.send_header("X-Lafhr-Duplicate", str(int(duplicate)))
        self.end_headers()
        self.wfile.write(msg.encode("utf-8"))

    def log_message(self, fmt, *args):
        pass


if __name__ == "__main__":
    os.makedirs(DATA, exist_ok=True)
    print(f"Laser AF-HR server listening on 127.0.0.1:8000 -> {DATA}", flush=True)
    http.server.ThreadingHTTPServer(("127.0.0.1", 8000), Handler).serve_forever()
