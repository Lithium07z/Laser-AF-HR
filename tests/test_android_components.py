"""Run dependency-free Java checks without building an APK or contacting a phone."""
import http.server
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from tools import server

SRC = ROOT / "android/src/kr/kjh/lafhr"


class UntrustedReceiver(http.server.BaseHTTPRequestHandler):
    """Accept a body, then acknowledge other bytes or point to the real receiver."""
    target = ""

    def do_POST(self):
        self.rfile.read(int(self.headers["Content-Length"]))
        redirect = self.path == "/redirect"
        self.send_response(307 if redirect else 200)
        if redirect:
            self.send_header("Location", self.target)
        self.send_header("X-Lafhr-Filename", "other.json")
        self.send_header("X-Lafhr-Rows", "1")
        self.send_header("X-Lafhr-SHA256", "0" * 64)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *_):
        pass


class CaptureModesTest(unittest.TestCase):
    def test_one_label_per_mode(self):
        """The saved mode index selects both the recorded identifier and its localized label."""
        source = (SRC / "MainActivity.java").read_text(encoding="utf-8")
        modes = re.findall(r'"(\w+)"', re.search(r"\bMODES = \{(.*?)\};", source).group(1))
        self.assertEqual(modes, ["LIVE", "REC_30s", "REC_60s", "SWEEP_FPS", "SWEEP_AF"])
        self.assertEqual(modes[int(re.search(r"\bint modeIdx = (\d+);", source).group(1))], "REC_30s")
        labels = {path.parent.name: len(ET.parse(path).find("string-array[@name='capture_modes']"))
                  for path in (ROOT / "android/res").glob("values*/strings.xml")}
        self.assertEqual(set(labels.values()), {len(modes)}, labels)


class AndroidComponentsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        search = os.environ.get("PATH", "")
        if os.environ.get("JAVA_HOME"):
            search = str(Path(os.environ["JAVA_HOME"]) / "bin") + os.pathsep + search
        javac = shutil.which("javac", path=search)
        cls.java = shutil.which("java", path=search)
        if not javac or not cls.java:
            raise unittest.SkipTest("Java component checks require a JDK")
        scratch = ROOT / ".local_artifact"
        scratch.mkdir(exist_ok=True)
        tmp = tempfile.TemporaryDirectory(dir=scratch)
        cls.addClassCleanup(tmp.cleanup)
        cls.classes = tmp.name
        subprocess.run([
            javac, "--release", "11", "-encoding", "UTF-8", "-d", cls.classes,
            SRC / "CameraPlan.java", SRC / "CaptureTransfer.java",
            ROOT / "tests/CameraPlanTest.java", ROOT / "tests/TransferTest.java",
        ], check=True)

    def run_java(self, name, *args):
        subprocess.run([self.java, "-cp", self.classes, "kr.kjh.lafhr." + name, *args], check=True, timeout=60)

    def receiver(self, handler):
        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.addCleanup(httpd.server_close)
        thread = threading.Thread(target=httpd.serve_forever, args=(0.02,), daemon=True)
        thread.start()
        self.addCleanup(thread.join)
        self.addCleanup(httpd.shutdown)
        return "http://127.0.0.1:%d" % httpd.server_port

    def test_camera_plan(self):
        self.run_java("CameraPlanTest")

    def test_save_upload_and_retry(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        captures, phone = Path(directory.name, "captures"), Path(directory.name, "phone")
        phone.mkdir()
        with socket.socket() as unused:
            unused.bind(("127.0.0.1", 0))
            closed = "http://127.0.0.1:%d/upload" % unused.getsockname()[1]
        with patch.object(server, "DATA", str(captures)):
            upload = self.receiver(server.Handler) + "/upload"
            with patch.object(UntrustedReceiver, "target", upload):
                untrusted = self.receiver(UntrustedReceiver)
                self.run_java("TransferTest", upload, untrusted + "/upload", untrusted + "/redirect", closed, str(phone))
        # The PC holds exactly the two recordings saved on the phone, without a copy per retry.
        self.assertEqual(sorted(p.read_bytes() for p in captures.iterdir()),
                         sorted(p.read_bytes() for p in phone.iterdir()))


if __name__ == "__main__":
    unittest.main()
