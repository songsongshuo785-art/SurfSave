"""Protect legitimate Android source sets and catch accidental release inputs."""
import hashlib
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_repository as check


class RepositoryTest(unittest.TestCase):
    def test_generated_paths_are_rejected_even_when_force_added(self):
        for name in ("app/app/src/Model.kt", "app/build/generated/BuildConfig.java",
                     "build/report.json", "tmp/run/README.md", "SurfSave-archives/new/a.txt",
                     "app/src/main/rust/contentblock/target/debug/run", "scripts/__pycache__/a",
                     "old/app.APK", "old/bundle.aab", "old/src.zip", "assets/extra.so",
                     "app/src/main/jniLibs/other/libgojni.so", "copy/gradle-wrapper.jar"):
            with self.subTest(name=name):
                self.assertIsNotNone(check.path_problem(name))

    def test_signing_material_and_machine_configuration_are_local(self):
        for name in ("signing/release.JKS", "app/debug.keystore", "secrets/key.p12",
                     "private.pem", "local.properties", "key.properties", "app/google-services.json"):
            with self.subTest(name=name):
                self.assertIsNotNone(check.path_problem(name))

    def test_matching_package_names_and_build_inputs_are_allowed(self):
        for name in ("app/src/main/java/com/example/app/Model.kt",
                     "app/src/test/java/com/example/app/ModelTest.kt",
                     "app/schemas/com.example.AppDatabase/5.json",
                     "app/src/main/go/builder/vendor/example.org/build/data.go",
                     "app/src/main/res/values-night/colors.xml", "gradle/wrapper/gradle-wrapper.jar",
                     "scripts/Build-ReleaseCandidate.ps1", *check.GO_LIBS.values()):
            with self.subTest(name=name):
                self.assertIsNone(check.path_problem(name))

    def test_only_complete_repository_group_is_accepted_in_index(self):
        blobs = {path: abi.encode("utf-8") for abi, path in check.GO_LIBS.items()}
        pins = "gradle/go-prebuilt.sha256"
        blobs[pins] = "".join(
            f"repository {abi} {hashlib.sha256(blobs[path]).hexdigest()}\n"
            for abi, path in check.GO_LIBS.items()
        ).encode("utf-8")
        self.assertEqual([], check.check_prebuilts(blobs, blobs.__getitem__))
        name = check.GO_LIBS["x86"]
        blobs[name] = b"development"
        blobs[pins] += f"r0-development x86 {hashlib.sha256(blobs[name]).hexdigest()}\n".encode("utf-8")
        self.assertIn(name, check.check_prebuilts(blobs, blobs.__getitem__)[0])
        del blobs[name]
        self.assertIn(name, check.check_prebuilts(blobs, blobs.__getitem__)[0])


if __name__ == "__main__":
    unittest.main()
