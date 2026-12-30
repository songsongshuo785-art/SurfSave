"""Read-only checks for the SurfSave Git index and visible untracked files."""
import hashlib
import subprocess
import sys
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[1]
ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
GO_LIBS = {abi: f"app/src/main/jniLibs/{abi}/libgojni.so" for abi in ABIS}
LOCAL = ("app/app/", "app/build/", "build/", "tmp/", "surfsave-archives/",
         "app/src/main/rust/contentblock/target/", ".gradle/", ".kotlin/", ".idea/")
GENERATED = (".apk", ".aab", ".ap_", ".apks", ".so", ".pyc", ".pyo", ".bak",
             ".orig", ".tmp", ".log", ".zip", ".7z", ".aar", ".jar")
PRIVATE = (".jks", ".keystore", ".p12", ".pfx", ".pem", ".key")


def path_problem(name):
    if name in GO_LIBS.values() or name == "gradle/wrapper/gradle-wrapper.jar":
        return None
    path = PurePosixPath(name.lower())
    if (path.name in {"local.properties", "key.properties", "google-services.json", ".env"}
            or path.name.endswith(PRIVATE)):
        return "local configuration or signing material"
    if (path.as_posix() + "/").startswith(LOCAL) or "__pycache__" in path.parts:
        return "local output or nested module"
    if path.name.endswith(GENERATED):
        return "generated file, backup or unapproved binary"
    return None


def git(*args):
    return subprocess.check_output(["git", "--no-optional-locks", *args], cwd=ROOT)


def check_prebuilts(tracked, read_blob):
    # A restored working file can hide a different binary already staged for commit.
    pins = {}
    for row in read_blob("gradle/go-prebuilt.sha256").decode("utf-8").splitlines():
        parts = row.split()
        if parts[:1] == ["repository"]:
            if len(parts) != 3:
                return ["invalid repository pin"]
            _, abi, value = parts
            if abi in pins:
                return [f"duplicate repository pin for {abi}"]
            pins[abi] = value
    if set(pins) != set(ABIS):
        return ["expected repository pins for all four ABIs"]
    issues = []
    for abi, name in GO_LIBS.items():
        if name not in tracked:
            issues.append(f"missing from Git index: {name}")
        elif hashlib.sha256(read_blob(name)).hexdigest() != pins[abi]:
            issues.append(f"index differs from repository pin: {name}")
    return issues


def list_paths(*args):
    return set(git("ls-files", "-z", *args).decode("utf-8").split("\0")) - {""}


def main():
    tracked = list_paths("--cached")
    visible = list_paths("--others", "--exclude-standard")
    issues = []
    for name in sorted(tracked | visible):
        problem = path_problem(name)
        if problem:
            issues.append(f"{problem}: {name}")
    # Nested app/build output is normally invisible to git status.
    nested = ROOT / "app/app"
    if nested.exists() or nested.is_symlink():
        issues.append("unexpected app/app on disk, check the output path before cleanup")
    if "gradle/go-prebuilt.sha256" not in tracked:
        issues.append("missing Go library pins from Git index")
    else:
        issues.extend(check_prebuilts(tracked, lambda name: git("cat-file", "blob", ":" + name)))
    for issue in issues:
        print(issue, file=sys.stderr)
    if issues:
        return 1
    print(f"Checked {len(tracked)} indexed paths, {len(visible)} visible untracked files "
          "and all four indexed Go libraries.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
