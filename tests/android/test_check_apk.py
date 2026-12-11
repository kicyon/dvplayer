"""Exercise the APK gate with real ZIP fixtures and deterministic SDK tool replies."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).resolve().parents[2] / "scripts/android/check-apk.sh"
ALIGNED = "  LOAD 0x000000 0x000000 0x000000 0x000100 0x000100 R E 0x4000\n"


class CheckApkTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="dvplayer-apk-gate-")
        self.root = Path(self.temp.name)
        self.sdk = self.root / "sdk with spaces"
        self.ndk = self.root / "ndk with spaces"
        self.scratch = self.root / "scratch"
        self.scratch.mkdir()
        self.zipalign = self.sdk / "build-tools/36.1.0/zipalign"
        self.readelf = self.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
        self.make_tool(self.zipalign,
                       'echo "Verification fixture"\nexit "${DV_APK_TEST_ZIP_STATUS:-0}"\n')
        self.make_tool(self.readelf,
                       'cat "$DV_APK_TEST_HEADERS"\nexit "${DV_APK_TEST_ELF_STATUS:-0}"\n')
        self.headers = self.root / "headers.txt"
        self.headers.write_text(ALIGNED)
        self.apk = self.root / "app with spaces.apk"
        self.env = dict(os.environ, ANDROID_HOME=str(self.sdk), ANDROID_NDK_HOME=str(self.ndk),
                        TMPDIR=str(self.scratch), DV_APK_TEST_HEADERS=str(self.headers))
        self.archive([("lib/arm64-v8a/libfixture.so", zipfile.ZIP_STORED)])

    def tearDown(self):
        self.temp.cleanup()

    def make_tool(self, path, body):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("#!/bin/sh\n" + body)
        path.chmod(0o755)

    def archive(self, entries):
        with zipfile.ZipFile(self.apk, "w") as apk:
            for path, compression in entries:
                apk.writestr(path, b"fixture bytes validated by the fake SDK tool", compress_type=compression)

    def run_check(self):
        return subprocess.run(["bash", str(SCRIPT), str(self.apk)], env=self.env,
                              capture_output=True, text=True, timeout=10)

    def assert_rejected(self):
        result = self.run_check()
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        return result

    def test_stored_aligned_native_libraries_pass(self):
        self.archive([("lib/arm64-v8a/libfirst.so", zipfile.ZIP_STORED),
                      ("lib/x86_64/libsecond.so", zipfile.ZIP_STORED)])
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual([], list(self.scratch.iterdir()))

    def test_zipalign_failure_cannot_be_hidden(self):
        self.env["DV_APK_TEST_ZIP_STATUS"] = "23"
        self.assert_rejected()

    def test_missing_readelf_is_not_success(self):
        self.readelf.unlink()
        self.assert_rejected()

    def test_readelf_failure_is_not_success_and_cleans_up(self):
        self.env["DV_APK_TEST_ELF_STATUS"] = "7"
        self.assert_rejected()
        self.assertEqual([], list(self.scratch.iterdir()))

    def test_no_load_segments_is_not_aligned(self):
        self.headers.write_text("There are no program headers in this file.\n")
        self.assert_rejected()

    def test_four_kib_load_segment_fails(self):
        self.headers.write_text(ALIGNED.replace("0x4000", "0x1000"))
        self.assert_rejected()

    def test_v7a_four_kib_load_segment_passes(self):
        # 32-bit ARM devices always use 4KB pages: armeabi-v7a only needs
        # 0x1000, the same floor build-mpv.sh verify() checks.
        self.headers.write_text(ALIGNED.replace("0x4000", "0x1000"))
        self.archive([("lib/armeabi-v7a/libv7a.so", zipfile.ZIP_STORED)])
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_v7a_still_rejects_non_power_of_two(self):
        self.headers.write_text(ALIGNED.replace("0x4000", "0x6000"))
        self.archive([("lib/armeabi-v7a/libv7a.so", zipfile.ZIP_STORED)])
        self.assert_rejected()

    def test_malformed_load_alignment_fails(self):
        self.headers.write_text(ALIGNED.replace("0x4000", "invalid"))
        self.assert_rejected()

    def test_non_power_of_two_alignment_fails(self):
        self.headers.write_text(ALIGNED.replace("0x4000", "0x6000"))
        self.assert_rejected()

    def test_compressed_native_library_fails(self):
        self.archive([("lib/arm64-v8a/libfixture.so", zipfile.ZIP_DEFLATED)])
        self.assert_rejected()

    def test_archive_without_native_libraries_fails(self):
        self.archive([("lib/arm64-v8a/readme.txt", zipfile.ZIP_STORED)])
        self.assert_rejected()

    def test_unsafe_native_path_fails(self):
        self.archive([("lib/../escaped.so", zipfile.ZIP_STORED)])
        self.assert_rejected()


if __name__ == "__main__":
    unittest.main()
