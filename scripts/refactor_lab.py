"""Create a disposable, Git-free application build for the module and size experiments."""
import argparse
import hashlib
import json
import re
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SOURCE = "src/main/java/com/myAllVideoBrowser/"
INPUTS = (
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "rust-toolchain.toml",
    "gradle/*.gradle.kts", "gradle/go-prebuilt.sha256", "gradle/libs.versions.toml",
    "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "app/build.gradle.kts", "app/proguard-rules.pro", "app/schemas",
    "app/src/main/AndroidManifest.xml", "app/src/main/assets", "app/src/main/res",
    "app/src/main/java", "app/src/main/go/builder", "app/src/main/rust/contentblock/src",
    "app/src/main/rust/contentblock/Cargo.lock", "app/src/main/rust/contentblock/Cargo.toml",
    "app/src/debug/java", "app/src/test/java", "app/src/androidTest/java",
)
MODULES = {
    "core/model": (
        "data/local/model/BrowserSessionTab.kt", "data/local/model/Proxy.kt",
        "data/local/model/LocalVideo.kt", "data/local/model/SavedPlaybackPosition.kt",
        "data/local/model/Suggestion.kt", "util/DisplayNameFormatter.kt",
    ),
    "core/storage": ("util/FileUtil.kt", "util/storage/DownloadStorage.kt"),
    "feature/contentblock": (
        "contentblock/ContentBlockModels.kt", "contentblock/ContentBlockEngine.kt",
        "contentblock/BrowserResourceTypeResolver.kt", "contentblock/nativebridge/AdblockRustNative.kt",
        "contentblock/nativebridge/AdblockRustEngine.kt",
    ),
    "feature/downloader": (
        "util/downloaders/DownloadRetryPolicy.kt", "util/MediaCodecClassifier.kt",
        "util/downloaders/super_x_downloader/control/FileBasedDownloadController.kt",
        "util/downloaders/youtubedl_downloader/YoutubeDlStopReason.kt",
        "util/downloaders/generic_downloader/models/Video.java",
        "util/downloaders/generic_downloader/models/VideoTaskItem.java",
        "util/downloaders/generic_downloader/models/VideoTaskState.java",
    ),
}


def git(*args):
    return subprocess.check_output(
        ["git", "--no-optional-locks", *args], cwd=ROOT, encoding="utf-8",
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    ).strip()


def destination(name):
    path = ROOT / "tmp" / name
    if (not name or Path(name).anchor or ".." in Path(name).parts or path != path.resolve() or
            not path.resolve().is_relative_to(ROOT / "tmp") or path == ROOT / "tmp"):
        raise ValueError("The new lab must be a child of this project's tmp/ directory")
    if path.exists() or path.is_symlink():
        raise FileExistsError(path)
    return path


def module_name(folder):
    return ":" + folder.replace("/", ":")


def library(folder):
    plugins, dependencies = "", ""
    if folder == "feature/contentblock":
        plugins = "    alias(libs.plugins.kotlin.serialization)\n"
        dependencies = "    implementation(libs.kotlinxSerializationJson)\n"
    if folder == "feature/downloader":
        # VideoTaskItem uses the AndroidX NonNull annotation already on the app classpath.
        dependencies = '    compileOnly("androidx.annotation:annotation:1.9.1")\n'
    return f'''plugins {{
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
{plugins}}}

kotlin {{ jvmToolchain(libs.versions.jvmToolchain.get().toInt()) }}

android {{
    namespace = "com.myAllVideoBrowser.lab.{folder.replace('/', '.')}"
    compileSdk = libs.versions.targetSdk.get().toInt()
    defaultConfig {{ minSdk = libs.versions.minSdk.get().toInt() }}
}}

dependencies {{
{dependencies}}}
'''


def split_once(text, needle):
    if text.count(needle) != 1:
        raise ValueError(f"Unexpected source shape at {needle}")
    return text.split(needle)


def partition(source, raw, module):
    """Keep app-only internals in :app without relaxing Kotlin visibility."""
    app = f"app/{SOURCE}{source}"
    target = f"{module}/{SOURCE}{source}"
    if source == "util/FileUtil.kt":
        head, tail = split_once(raw, "object FileNameCleaner {")
        return {
            app: head.replace("import java.util.Arrays\n", "").rstrip() + "\n",
            target.replace("FileUtil.kt", "FileNameCleaner.kt"):
                "package com.myAllVideoBrowser.util\n\nimport java.util.Arrays\n\n"
                "object FileNameCleaner {" + tail,
        }
    if source == "util/storage/DownloadStorage.kt":
        head, tail = split_once(raw, "internal interface DownloadStorage {")
        return {
            app: "package com.myAllVideoBrowser.util.storage\n\ninternal interface DownloadStorage {" + tail,
            target.replace("DownloadStorage.kt", "StorageSelection.kt"): head.rstrip() + "\n",
        }
    if source == "contentblock/ContentBlockModels.kt":
        head, tail = split_once(raw, "internal fun String.isHttpOrHttpsUrl()")
        return {
            app.replace("Models.kt", "Urls.kt"): "package com.myAllVideoBrowser.contentblock\n\n"
                "internal fun String.isHttpOrHttpsUrl()" + tail,
            target: head.rstrip() + "\n",
        }
    return {target: raw}


def write(root, name, data):
    path = root / name
    if not path.resolve().is_relative_to(root) or path != path.resolve():
        raise ValueError(name)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("xb") as stream:
        stream.write(data if isinstance(data, bytes) else data.encode("utf-8"))


def source_inventory():
    """Count direct imports and classify actual edits by the current (pre-split) file names."""
    paths = {
        "core/model": "data/local/model",
        "core/storage": "util/storage",
        "feature/contentblock": "contentblock",
        "feature/downloader": "util/downloaders",
    }
    owners = {p: mod for mod, files in MODULES.items() for p in files}
    sources = {}
    groups = {}
    partial = set()
    prefix = "app/" + SOURCE
    if git("status", "--porcelain", "--untracked-files=all", "--", prefix):
        raise ValueError("Use committed production sources for inventory")
    for p in sorted((ROOT / prefix).rglob("*")):
        if p.suffix not in {".kt", ".java"} or not p.is_file():
            continue
        name = p.relative_to(ROOT / prefix).as_posix()
        sources[name] = p.read_text(encoding="utf-8-sig")
    for module, directory in paths.items():
        files = [s for name, s in sources.items() if name.startswith(directory + "/")]
        other = {
            match for s in files for match in re.findall(
                r"(?m)^\s*import\s+com\.myAllVideoBrowser\.([\w*.]+)", s)
            if not match.startswith(directory.replace("/", ".") + ".")
        }
        candidate = []
        for source in MODULES[module]:
            split = partition(source, sources[source], module)
            if len(split) > 1:
                partial.add(source)
            candidate.extend(code for path, code in split.items() if path.startswith(module + "/"))
        groups[module] = {
            "originalFiles": len(files), "originalLines": sum(len(s.splitlines()) for s in files),
            "importsOutsideDirectory": sorted(other),
            "libraryFiles": len(candidate), "libraryLines": sum(len(s.splitlines()) for s in candidate),
        }
    history = []
    changes = git("log", "--no-merges", "--format=@@%H", "--name-only", "--diff-filter=ACDMR",
                  "HEAD", "--", prefix)
    for record in changes.split("@@")[1:]:
        names = {f.removeprefix(prefix) for f in record.splitlines()
                 if f.startswith(prefix) and f.endswith((".kt", ".java"))}
        if not names:
            continue
        grouped = names.intersection(owners)
        if not grouped:
            kind = "app"
        elif names - grouped:
            kind = "mixed"
        elif names.intersection(partial):
            kind = "requires-review"
        else:
            kind = "library-only"
        history.append({"commit": record[:12], "kind": kind})
    return {
        "revision": git("rev-parse", "HEAD"), "totalFiles": len(sources),
        "totalLines": sum(len(s.splitlines()) for s in sources.values()),
        "groups": groups, "history": history,
    }


def create(name, grouped=False, *, split_cleaner=False):
    if grouped and split_cleaner:
        raise ValueError("The five-module variant already separates FileNameCleaner")
    root = destination(name)
    if git("status", "--porcelain", "--untracked-files=all", "--", *INPUTS):
        raise ValueError("Commit or review changes to build inputs before sampling")
    inputs = sorted(git("ls-files", "-z", "--", *INPUTS).rstrip("\0").split("\0"))
    owners = {
        f"app/{SOURCE}{source}": module
        for module, sources in MODULES.items() for source in sources
    } if grouped else {}
    missing = set(owners) - set(inputs)
    if missing:
        raise ValueError(f"Missing module inputs: {sorted(missing)}")
    root.mkdir(parents=True, exist_ok=False)
    fingerprint = hashlib.sha256()
    for name in inputs:
        path = ROOT / name
        if (path != path.resolve() or not path.resolve().is_relative_to(ROOT) or
                path.suffix.lower() in {".so", ".keystore", ".jks", ".apk", ".p12", ".pem", ".key"}):
            raise ValueError(f"Unexpected build input: {name}")
        data = path.read_bytes()
        fingerprint.update(name.encode("utf-8") + b"\0" + hashlib.sha256(data).digest())
        if split_cleaner and name == f"app/{SOURCE}util/FileUtil.kt":
            code = data.decode("utf-8-sig").replace("\r\n", "\n")
            for item, content in partition("util/FileUtil.kt", code, "app").items():
                write(root, item, content)
            continue
        if name in owners:
            source = name.removeprefix("app/" + SOURCE)
            for item, code in partition(source, data.decode("utf-8-sig").replace("\r\n", "\n"), owners[name]).items():
                write(root, item, code)
            continue
        if grouped and name == "settings.gradle.kts":
            data = data.decode("utf-8") + "\n" + "".join(
                f'include("{module_name(m)}")\n' for m in MODULES
            )
        elif grouped and name == "app/build.gradle.kts":
            head, tail = split_once(data.decode("utf-8"), "dependencies {")
            projects = "".join(f'\n    implementation(project("{module_name(m)}"))' for m in MODULES)
            data = head + "dependencies {" + projects + tail
        write(root, name, data)
    if grouped:
        for directory in MODULES:
            write(root, directory + "/build.gradle.kts", library(directory))
            write(root, directory + "/src/main/AndroidManifest.xml", "<manifest />\n")
    evidence = {
        "revision": git("rev-parse", "HEAD"), "inputs": len(inputs), "splitCleaner": split_cleaner,
        "sha256": fingerprint.hexdigest(), "modules": MODULES if grouped else {},
    }
    write(root, "experiment.json", json.dumps(evidence, indent=2) + "\n")
    return root


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name", nargs="?", help="new directory under tmp/")
    parser.add_argument("--inventory", action="store_true", help="print dependency and change counts only")
    parser.add_argument("--grouped", action="store_true", help="build the five-module candidate")
    args = parser.parse_args()
    if args.inventory:
        print(json.dumps(source_inventory(), indent=2))
    elif args.name:
        print(create(args.name, args.grouped))
    else:
        parser.error("supply --inventory or an experiment name")
