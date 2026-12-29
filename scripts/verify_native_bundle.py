"""Exercise Gradle's real offline bundle gate with a trusted local export (no source changes)."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
GRADLE = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
BUNDLE_TASK = ":app:verifyNativeBundle"
GO = "jniLibs/arm64-v8a/libgojni.so"
ENGINE = "assets/contentblock/engine-manifest.json"


def digest(path):
    with path.open("rb") as stream:
        value = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
        return value.hexdigest()


def invoke(bundle, sha, expected, extra=(), task=BUNDLE_TASK):
    args = [str(GRADLE), "--console=plain", "--offline", "--max-workers=2",
            "--project-cache-dir", ".gradle/native-contract-test",
            "-PSURFSAVE_APP_BUILD_DIR=build/native-contract-test",
            f"-PNATIVE_BUNDLE={bundle}", f"-PNATIVE_BUNDLE_SHA256={sha}",
            "-PGO_EXECUTABLE=not-installed", "-PCARGO_EXECUTABLE=not-installed", *extra, task]
    result = subprocess.run(args, cwd=ROOT, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
                            env={**os.environ, "CARGO_NET_OFFLINE": "true"}, timeout=420)
    if (result.returncode == 0) != (expected is None) or (expected and expected not in result.stdout):
        raise AssertionError(f"Unexpected Gradle result for {expected}\n{result.stdout[-1900:]}")
    if any(f"> Task :app:{prefix}" in result.stdout for prefix in
           ("buildGoSharedLib", "buildRustContentBlock", "compileContentBlockRules", "cloneV2raySource")):
        raise AssertionError("Offline mode must never compile native sources")
    print("PASS", expected or "valid bundle", flush=True)


def mutate(src, dest, case):
    with ZipFile(src) as bundle, ZipFile(dest, "w") as modified:
        manifest = json.loads(bundle.read("manifest.json").decode("utf-8"))
        for name in bundle.namelist():
            if name == "manifest.json" or (name == GO and case == "missing"):
                continue
            value = bundle.read(name)
            if name == GO and case == "abi":
                value = bundle.read("jniLibs/x86/libgojni.so")
            if name == GO and case == "hash":
                value = value[:-1] + bytes([value[-1] ^ 0x01])
            if name == ENGINE and case in ("cache", "engine", "source", "snapshot"):
                meta = json.loads(value.decode("utf-8"))
                if case == "snapshot":
                    meta["full"]["sha256"] = "0" * 64
                else:
                    key = {"cache": "cacheKey", "engine": "engineVersion", "source": "sourceManifestSha256"}
                    meta[key[case]] = "invalid"
                value = json.dumps(meta).encode("utf-8")
            if name in (GO, ENGINE) and case != "hash":
                manifest["files"][name] = {"sha256": hashlib.sha256(value).hexdigest(), "bytes": len(value)}
            modified.writestr(name, value)
        if case == "extra":
            modified.writestr("../outside.json", b"{}")
        if case == "duplicate":
            import warnings
            with warnings.catch_warnings():
                warnings.filterwarnings("ignore", "Duplicate name")
                modified.writestr(ENGINE, b"{}")
        if case == "inputs":
            manifest["inputsSha256"] = "0" * 64
        if case == "toolchain":
            manifest["toolchain"]["go"] = "go0.0.0"
        if case == "inventory":
            del manifest["files"][GO]
        modified.writestr("manifest.json", json.dumps(manifest).encode("utf-8"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("sha256", help="trusted SHA-256 of the original export")
    args = parser.parse_args()
    src = args.bundle.resolve(strict=True)
    sha = args.sha256.lower()
    if digest(src) != sha:
        parser.error("Original export does not match the trusted digest")
    invoke(src, sha, None)
    invoke(src, "0" * 64, "Native bundle SHA-256 mismatch")
    invoke(src, "bad", "must be supplied together")
    invoke(src, sha, "without SKIP_GO_BUILD", ["-PSKIP_GO_BUILD=true"])
    invoke(src, sha, "Release requires native source builds", task=":app:preReleaseBuild")
    invoke(src, sha, "Native export requires full source builds", task=":app:exportNativeBundle")
    invoke(src, sha, "exportDiagnosticApks requires native source builds", task=":app:exportDiagnosticApks")
    with tempfile.TemporaryDirectory(dir=ROOT / "build", prefix="bundle-check-") as tmp:
        copy = Path(tmp) / "malformed.zip"
        for fault, expected in [
            ("missing", "Unexpected, missing or duplicate"),
            ("extra", "Unexpected, missing or duplicate"),
            ("duplicate", "Unexpected, missing or duplicate"),
            ("abi", "ELF ABI mismatch"), ("inputs", "Incompatible native source"),
            ("toolchain", "Native toolchain mismatch"), ("inventory", "Incorrect native bundle inventory"),
            ("hash", "Payload hash or size mismatch"), ("engine", "Wrong snapshot schema or engine"),
            ("source", "Wrong rules manifest"), ("cache", "Rule cache key mismatch"),
            ("snapshot", "Snapshot mismatch"),
        ]:
            mutate(src, copy, fault)
            print("Checking", fault, flush=True)
            invoke(copy, digest(copy), expected)


if __name__ == "__main__":
    main()
