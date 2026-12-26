#!/usr/bin/env python3
"""Run release-metadata.py against small sample projects."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("release-metadata.py")
SECTION = "- First\n- Second\n\n### Added\n- Detail"


def run(section, version="1.2.3"):
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        (root / "app").mkdir()
        (root / "app/build.gradle.kts").write_text(f'    versionName = "{version}"\n', encoding="utf-8")
        (root / "CHANGELOG.md").write_text(
            f"# Changelog\n\n## [{version}]\n\n{section}\n\n## [1.0.0]\n\n- Older\n", encoding="utf-8")
        return subprocess.run([sys.executable, "-I", str(SCRIPT), f"v{version}"], cwd=root,
                              capture_output=True, encoding="utf-8")


class ReleasePageTest(unittest.TestCase):
    def page(self, section, version="1.2.3"):
        result = run(section, version)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def rejected(self, section):
        result = run(section)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        return result.stderr

    def test_page_layout(self):
        url = "https://github.com/briqt/moke-terminal/releases/download/v1.2.3/moke-terminal-v1.2.3.apk"
        self.assertEqual(self.page(SECTION), (
            "- First\n- Second\n\n"
            f"| 平台 / Platform | 下载 / Download |\n|---|---|\n| Android 11 及以上 / Android 11+ | [点击下载 / Download APK]({url}) |\n\n"
            f"<details><summary>完整更新说明 / Full release notes</summary>\n\n{SECTION}\n\n</details>\n"))

    def test_no_highlights(self):
        self.assertIn("found 0", self.rejected("### Added\n- Detail"))

    def test_four_highlights(self):
        self.assertIn("found 4", self.rejected("- A\n- B\n- C\n- D\n\n### Added\n- Detail"))

    def test_anything_but_highlights_before_the_first_heading(self):
        for line in ("Summary.", "- - -", "* B", "  continued"):
            with self.subTest(line=line):
                stderr = self.rejected(f"- A\n{line}\n\n### Added\n- Detail")
                self.assertIn(f"found: {line!r}", stderr)

    def test_prerelease_tag(self):
        page = self.page(SECTION, "1.2.3-rc.4")
        self.assertIn("/download/v1.2.3-rc.4/moke-terminal-v1.2.3-rc.4.apk)", page)

    def test_markup_is_kept_verbatim(self):
        section = "- Sizes < 1 MB\n\n### Added\n\n| a | b |\n|---|---|\n| `<name>` | x < y |"
        page = self.page(section)
        self.assertTrue(page.startswith("- Sizes < 1 MB\n\n"))
        self.assertTrue(page.endswith(f"</summary>\n\n{section}\n\n</details>\n"))


if __name__ == "__main__":
    unittest.main()
