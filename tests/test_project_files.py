"""Check translated text without Android tools or a phone."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "android/res"


def text_resources(folder):
    """Names, array lengths and format arguments of every translated text."""
    found = {}
    for item in ET.parse(RES / folder / "strings.xml").getroot():
        texts = [entry.text for entry in item] if item.tag == "string-array" else [item.text]
        found[item.tag, item.get("name")] = [
            sorted(re.findall(r"%(?:\d+\$)?[\d.]*[a-zA-Z%]", text or "")) for text in texts]
    return found


class ProjectFilesTest(unittest.TestCase):
    def test_translations(self):
        base = text_resources("values")
        for locale in ("ko", "ja", "b+zh+Hans", "b+zh+Hant"):
            with self.subTest(locale):
                self.assertEqual(text_resources("values-" + locale), base)
        source = "".join(p.read_text(encoding="utf-8") for p in (ROOT / "android/src").rglob("*.java"))
        used = set(re.findall(r"R\.(?:string|array)\.(\w+)", source))
        self.assertEqual({name for _, name in base}, used)


if __name__ == "__main__":
    unittest.main()
