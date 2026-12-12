"""Use local fixtures only. No credentials, real downloads or package installs."""
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


@unittest.skipIf(os.geteuid() == 0, "Online installer requires a desktop user")
class OnlineInstallerTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="online install ")
        self.addCleanup(work.cleanup)
        self.home = Path(work.name)
        self.tmp = self.home / "temp"
        self.tmp.mkdir()
        self.src = self.home / "fixture"
        for item in ("bootstrap.sh", "uninstall.py", "packaging/dependencies.sh", "Cargo.lock",
                     "companion/cpyshare-companion.apk"):
            path = self.src / item
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("fixture")
        (self.src / "install.sh").write_text(
            'printf "%s\\n" "$@" > "$HOME/installed"\nexit "${RESULT:-0}"\n')
        with tarfile.open(self.home / "archive", "w:gz") as archive:
            archive.add(self.src, arcname="example-cpyshare-control-abc123")
        self.stub("git", 'cp -R "$HOME/fixture" "${!#}"')
        self.stub("gh", 'cat "$HOME/archive"')
        self.stub("curl", '''
            while (($#)); do
                if [[ $1 == --output ]]; then
                    cp "$HOME/archive" "$2"
                    exit "${DOWNLOAD_RESULT:-0}"
                fi
                shift
            done
            exit 1
        ''')

    def stub(self, name, script):
        path = self.home / name
        path.write_text('#!/bin/bash\nset -eu\necho "$@" > "$HOME/call"\n' + script)
        path.chmod(0o700)

    def invoke(self, *args, **env):
        result = subprocess.run(
            ["bash", str(ROOT / "install-online.sh"), *args], cwd=self.home,
            env=dict(os.environ, HOME=str(self.home), TMPDIR=str(self.tmp),
                     PATH=f"{self.home}:{os.environ['PATH']}", **env),
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(list(self.tmp.iterdir()), [])
        return result

    def test_all_methods_fetch_master_and_forward_options(self):
        for method, expected in {
            "--git": "--branch master -- https://github.com/example/project.git",
            "--ssh": "--branch master -- git@github.com:example/project.git",
            "--gh": "api --hostname github.com repos/example/project/tarball/master",
            "--curl": "https://api.github.com/repos/example/project/tarball/master",
        }.items():
            with self.subTest(method=method):
                result = self.invoke("example/project", method, "--check", "--with-audio-share")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(expected, (self.home / "call").read_text())
                installed = self.home / "installed"
                self.assertEqual(installed.read_text().splitlines(), ["--check", "--with-audio-share"])
                installed.unlink()

    def test_rejects_bad_sources_and_flags_before_download(self):
        for args in [(), ("../project",), ("https://example.org/a",), ("owner/repo", "--bad")]:
            self.assertEqual(self.invoke(*args).returncode, 2)
        self.assertFalse((self.home / "call").exists())

    def test_failed_or_incomplete_download_never_executes(self):
        self.assertNotEqual(self.invoke("example/project", "--curl", DOWNLOAD_RESULT="22").returncode, 0)
        (self.home / "archive").write_text("truncated")
        self.assertNotEqual(self.invoke("example/project", "--gh").returncode, 0)
        (self.src / "Cargo.lock").unlink()
        self.assertNotEqual(self.invoke("example/project").returncode, 0)
        self.assertFalse((self.home / "installed").exists())

    def test_installer_exit_status_survives_cleanup(self):
        self.assertEqual(self.invoke("example/project", RESULT="7").returncode, 7)
