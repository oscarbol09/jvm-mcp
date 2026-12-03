"""Run the release workflow's actual artifact-generation step in disposable fixtures.

Requires Bash and GNU sed, as on the workflow's Ubuntu runner.
"""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
ARCHIVES = (
    "jvm-mcp-macos-aarch64.tar.gz",
    "jvm-mcp-macos-amd64.tar.gz",
    "jvm-mcp-linux-amd64.tar.gz",
    "jvm-mcp-linux-aarch64.tar.gz",
    "jvm-mcp-windows-amd64.zip",
)


def generation_script():
    workflow = (ROOT / ".github/workflows/release.yml").read_text()
    step = workflow.split("      - name: Calculate Checksums, Homebrew Formula & Scoop Manifest\n", 1)[1]
    block = step.split("        run: |\n", 1)[1].split("\n      - name:", 1)[0]
    return "\n".join(line[10:] if line.startswith("          ") else line for line in block.splitlines())


class ReleaseManifestTest(unittest.TestCase):
    def generate(self, missing=None):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        directory = Path(temporary.name)
        for name in ("homebrew", "scoop", "artifacts"):
            (directory / name).mkdir()
        shutil.copyfile(ROOT / "homebrew/jvm-mcp.rb", directory / "homebrew/jvm-mcp.rb")
        shutil.copyfile(ROOT / "scoop/jvm-mcp.json", directory / "scoop/jvm-mcp.json")
        for archive in ARCHIVES:
            if archive != missing:
                (directory / "artifacts" / archive).write_bytes(archive.encode())
        result = subprocess.run(
            ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", generation_script()],
            cwd=directory,
            env={**os.environ, "INPUT_TAG": "v9.8.7", "GITHUB_REF_NAME": "unused-fallback"},
            capture_output=True,
            text=True,
            timeout=15,
        )
        return result, directory

    def test_each_missing_homebrew_archive_refuses_publication(self):
        for archive in ARCHIVES[:4]:
            with self.subTest(missing=archive):
                result, _ = self.generate(archive)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("Homebrew formula still contains", result.stderr)

    def test_complete_artifacts_preserve_version_checksums_and_scoop_url(self):
        result, directory = self.generate()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        formula = (directory / "artifacts/jvm-mcp.rb").read_text()
        self.assertIn('version "9.8.7"', formula)
        # The template's explanatory comment deliberately contains REPLACE_WITH_*.
        for archive in ARCHIVES[:4]:
            self.assertIn('sha256 "' + hashlib.sha256(archive.encode()).hexdigest() + '"', formula)
        manifest = json.loads((directory / "artifacts/jvm-mcp.json").read_text())
        self.assertEqual(manifest["version"], "9.8.7")
        self.assertIn("/releases/download/v9.8.7/", manifest["architecture"]["64bit"]["url"])
        self.assertEqual(manifest["architecture"]["64bit"]["hash"], hashlib.sha256(ARCHIVES[4].encode()).hexdigest())
        self.assertIn("/v$version/", manifest["autoupdate"]["architecture"]["64bit"]["url"])

    def test_missing_windows_archive_retains_checksum_refusal(self):
        result, _ = self.generate(ARCHIVES[4])
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("jvm-mcp-*.zip", result.stderr)


if __name__ == "__main__":
    unittest.main()
