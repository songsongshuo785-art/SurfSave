"""Guard metadata parsed by the existing candidate workflow and the two native build modes."""
import hashlib
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def read(relative):
    return (ROOT / relative).read_text(encoding="utf-8")


class NativeBuildContractTest(unittest.TestCase):
    def test_release_metadata_is_still_readable_by_awk_and_powershell(self):
        gradle = read("app/build.gradle.kts")
        names = re.findall(r'^\s*val baseVersionName = "(\d+\.\d+\.\d+)"$', gradle, re.M)
        codes = re.findall(r'^\s*val baseVersionCode = ([\d_]+)$', gradle, re.M)
        self.assertEqual((1, 1), (len(names), len(codes)))
        self.assertLessEqual(int(codes[0]) + 4, 2_100_000_000)
        self.assertIn('applicationId = "com.surfsave.browser"', gradle)
        for i, abi in enumerate(("armeabi-v7a", "arm64-v8a", "x86", "x86_64"), 1):
            self.assertIn(f'"{abi}" to {i}', gradle)
        self.assertIn('versionCode.set(variantBaseVersionCode + abiCode)', gradle)

    def test_toolchain_matches_ci_and_never_rewrites_source(self):
        script = read("gradle/go-native.gradle.kts")
        app = read("app/build.gradle.kts")
        ci = read(".github/workflows/release-candidate.yml")
        pinned = re.search(r"go-version: '([^']+)'", ci).group(1)
        catalog = read("gradle/libs.versions.toml")
        self.assertIn(f'goVersion = "{pinned}"', catalog)
        self.assertIn(f"go {pinned}\n", read("app/src/main/go/builder/go.mod"))
        self.assertIn('libs.versions.goVersion.get()', app)
        self.assertIn('expectedGo = extra["surfSaveGoVersion"]', script)
        self.assertRegex(catalog, r'xrayRevision = "[0-9a-f]{40}"')
        self.assertIn('"GOTOOLCHAIN" to "local"', script)
        self.assertIn('jniLibs.setSrcDirs(', app)
        for forbidden in ('/usr/bin/go', '/usr/local/go', 'into("src/main/',
                          'restoreTrackedGoLibsAfterExport', '"checkout", "--"'):
            self.assertNotIn(forbidden, app + script)
        self.assertIn('inputs.file(toolReport)', script)

    def test_prebuilts_match_a_single_complete_set(self):
        abi_names = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
        sets = {}
        for line in read("gradle/go-prebuilt.sha256").splitlines():
            if not line or line.startswith("#"):
                continue
            group, abi, digest = line.split()
            hashed = sets.setdefault(group, {})
            self.assertNotIn(abi, hashed)
            self.assertRegex(digest, "^[0-9a-f]{64}$")
            hashed[abi] = digest
        self.assertIn("repository", sets)
        for group in sets.values():
            self.assertEqual(abi_names, set(group))
        jni = ROOT / "app/src/main/jniLibs"
        actual = {abi: hashlib.sha256((jni / abi / "libgojni.so").read_bytes()).hexdigest()
                  for abi in abi_names}
        self.assertIn(actual, sets.values())
        mixed = dict(actual)
        mixed["x86"] = "f" * 64
        self.assertNotIn(mixed, sets.values())

    def test_vendored_xray_is_the_pinned_input(self):
        native = read("gradle/go-native.gradle.kts")
        go = read("app/src/main/go/builder/vendor/github.com/2dust/AndroidLibXrayLite/libv2ray_main.go")
        self.assertIn(f'xrayHash = "{hashlib.sha256(go.encode("utf-8")).hexdigest()}"', native)


if __name__ == "__main__":
    unittest.main()
