from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import http.server
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import server
from tools.capture_files import latest_capture


def recording(value):
    return json.dumps({
        "meta": {"app": "laf-hr-only-v4", "scenario": "REC_30s", "afMode": "CONT_VID", "torch": False},
        "lafRows": [[value] * 19],
    }, indent=2).encode()


class ReceiverTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.folder = Path(directory.name) / "captures"
        data = patch.object(server, "DATA", str(self.folder))
        data.start()
        self.addCleanup(data.stop)
        receiver = http.server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        self.addCleanup(receiver.server_close)
        self.address = receiver.server_address
        thread = threading.Thread(target=receiver.serve_forever, args=(0.02,), daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(receiver.shutdown)

    def request(self, body=None, headers=None):
        client = http.client.HTTPConnection(*self.address, timeout=5)
        try:
            if body is None:
                client.request("GET", "/health")
            else:
                client.request("POST", "/upload", body, headers or {})
            response = client.getresponse()
            return response.status, response.headers, response.read()
        finally:
            client.close()

    def test_collision_and_retry(self):
        status, _, body = self.request()
        self.assertEqual((status, body), (200, b"ok\n"))
        bodies = [recording(i) for i in (1, 2, 1, 3)]
        with patch.object(server.time, "strftime", return_value="20261229_000000"):
            with ThreadPoolExecutor(max_workers=4) as pool:
                results = list(pool.map(self.request, bodies))
        self.assertEqual(sum(int(h["X-Lafhr-Duplicate"]) for _, h, _ in results), 1)
        self.assertEqual(len(list(self.folder.iterdir())), 3)
        for payload, (code, headers, msg) in zip(bodies, results):
            self.assertEqual(code, 200)
            self.assertIn(b"lafRows=1", msg)
            self.assertEqual(headers["X-Lafhr-SHA256"], hashlib.sha256(payload).hexdigest())
            self.assertEqual(headers["X-Lafhr-Rows"], "1")
            self.assertEqual((self.folder / headers["X-Lafhr-Filename"]).read_bytes(), payload)
        # A retry after the receipt second must reuse the original bytes and name.
        _, headers, _ = self.request(bodies[0])
        self.assertEqual(headers["X-Lafhr-Filename"], results[0][1]["X-Lafhr-Filename"])
        self.assertEqual(headers["X-Lafhr-Duplicate"], "1")

    def test_legacy_diagnostics_and_complete_recording(self):
        for data, count in [
            ({"frames": [[1, 2]], "hrmFrames": [{"v": [0]}]}, 0),
            ({"samples": [], "debugBlobs": []}, 0),
            ({"meta": {"scenario": "DIAGNOSTIC"}, "diagnostics": {"camera": "0"}}, 0),
            ({"meta": {"app": "laf-hr-only-v4", "mode": "DIAGNOSTIC"}, "diagnostics": {"cameras": []}}, 0),
            ({"meta": {"app": "laf-hr-only-v4", "mode": "REC_30s"}, "diagnostics": {},
              "liveEstimates": [{"bpm": None}], "lafRows": [[1] * 19, [2] * 19]}, 2),
        ]:
            body = json.dumps(data).encode()
            code, headers, _ = self.request(body)
            self.assertEqual(code, 200)
            self.assertEqual(headers["X-Lafhr-Rows"], str(count))
            self.assertEqual((self.folder / headers["X-Lafhr-Filename"]).read_bytes(), body)

    def test_invalid_or_failed_upload_leaves_no_file(self):
        for body in (b"{", b"[]", b"{}", b'{"meta":null,"frames":[]}', b'{"lafRows":[[1]]}',
                     b'{"frames":null}', b'{"frames":[NaN]}', b'{"liveEstimates":[]}', b"\xff",
                     # A diagnostics object alone does not make another recording a LAF diagnostic.
                     b'{"diagnostics":{}}',
                     b'{"meta":{"app":"unrelated","mode":"REC_30s"},"diagnostics":{},"otherRows":[[1]]}',
                     b'{"meta":{"mode":"DIAGNOSTIC"},"diagnostics":{},"liveEstimates":[{"bpm":70}]}'):
            with self.subTest(body):
                self.assertEqual(self.request(body)[0], 400)
        self.assertEqual(self.request(b"", {"Content-Length": "-2"})[0], 400)
        self.assertEqual(self.request(b"", {"Content-Length": str(server.MAX_BYTES + 1)})[0], 413)
        with patch.object(server.os, "fsync", side_effect=OSError("disk full")):
            self.assertEqual(self.request(recording(5))[0], 500)
        self.assertFalse(list(self.folder.iterdir()))

    def test_latest_mixed_filenames_and_independent_working_directory(self):
        self.folder.mkdir()
        for i, (name, body) in enumerate([
            ("lafhr_v4_old.json", recording(0)), ("legacy.json", b'{"samples":[]}'),
            ("lafhr_20261229_new.json", recording(1)), ("unrelated.json", b'{"otherRows":[]}'),
            ("partial.json", b"{"), ("diagnostic.json", b'{"diagnostics":{}}'),
        ]):
            path = self.folder / name
            path.write_bytes(body)
            os.utime(path, (1000 + i, 1000 + i))
        original = Path.cwd()
        try:
            os.chdir(self.folder.parent)
            path, capture = latest_capture(self.folder, "lafRows")
            self.assertEqual(Path(path).name, "lafhr_20261229_new.json")
            self.assertEqual(capture["lafRows"][0][0], 1)
            legacy, _ = latest_capture(self.folder, "frames", "samples")
            self.assertEqual(Path(legacy).name, "legacy.json")
        finally:
            os.chdir(original)
