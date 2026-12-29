"""Paired Android Kotlin build measurements in two newly created, isolated projects."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import time

import refactor_lab as lab

COMPILE = ":app:compileDiagnosticKotlin"
# Each change modifies a real method body. All variants retain identical behavior and public API.
EDITS = {
    "app": (
        "ui/main/settings/SettingsCatalog.kt", "val query = text.trim().lowercase(locale)",
        "val trimmed = text.trim()\n        val query = trimmed.lowercase(locale)",
    ),
    "model": (
        "data/local/model/Proxy.kt", "result = 31 * result + port.hashCode()",
        "val portHash = port.hashCode()\n        result = 31 * result + portHash",
    ),
    "storage": (
        "util/FileUtil.kt", "return finalName.substring(0, MAX_FILE_NAME_LENGTH)",
        "val limit = MAX_FILE_NAME_LENGTH\n            return finalName.substring(0, limit)",
    ),
    "contentblock": (
        "contentblock/BrowserResourceTypeResolver.kt", "return headers.entries.firstOrNull",
        "val entries = headers.entries\n        return entries.firstOrNull",
    ),
    "downloader": (
        "util/downloaders/DownloadRetryPolicy.kt", "is DownloadHttpException -> return current.code in transientHttpCodes",
        "is DownloadHttpException -> {\n                    val status = current.code\n"
        "                    return status in transientHttpCodes\n                }",
    ),
}


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def targets(root, case, grouped, split_cleaner=False):
    source, before, after = EDITS[case]
    owner = next((m for m, files in lab.MODULES.items() if grouped and source in files), "app")
    variant = "diagnostic" if owner == "app" else "debug"
    unit = "util/FileNameCleaner.kt" if case == "storage" else source
    src = root / owner / lab.SOURCE / (unit if grouped or split_cleaner else source)
    cls = root / owner / "build/tmp/kotlin-classes" / variant / "com/myAllVideoBrowser" / Path(unit).with_suffix(".class")
    if src != src.resolve() or not src.is_file() or not cls.is_file():
        raise ValueError(f"Missing source or class at {src}, {cls}")
    original = src.read_bytes()
    newline = "\r\n" if b"\r\n" in original else "\n"
    updated = after.replace("\n", newline).join(lab.split_once(original.decode("utf-8"), before))
    return src, cls, original, updated.encode("utf-8")


@contextmanager
def edited(src, original, replacement):
    if src != src.resolve() or src.read_bytes() != original:
        raise ValueError(f"Unexpected source edit: {src}")
    src.write_bytes(replacement)
    try:
        yield
    finally:
        if src != src.resolve() or src.read_bytes() != replacement:
            raise ValueError(f"Concurrent edit in lab, preserving {src}")
        src.write_bytes(original)


def measure(base, bundle, digest, rounds, single_use=False, storage_control=False):
    if rounds < 2 or rounds % 2:
        raise ValueError("Use an even number of rounds for balanced order")
    if sha(bundle) != digest:
        raise ValueError("Unexpected native bundle hash")
    root = lab.destination(base)
    root.mkdir(parents=True, exist_ok=False)
    (root / "s").mkdir()
    projects = [lab.create(f"{base}/0", split_cleaner=storage_control), lab.create(f"{base}/1", True)]
    cases = ("storage",) if storage_control else ("configuration", "noop", *EDITS)
    if storage_control:
        cleaner = lab.SOURCE + "util/FileNameCleaner.kt"
        if sha(projects[0] / "app" / cleaner) != sha(projects[1] / "core/storage" / cleaner):
            raise ValueError("The two FileNameCleaner inputs differ")
    inputs = [json.loads((p / "experiment.json").read_text(encoding="utf-8")) for p in projects]
    if (inputs[0]["sha256"], inputs[0]["revision"]) != (inputs[1]["sha256"], inputs[1]["revision"]):
        raise ValueError("Build inputs changed between copies")
    metadata = {"source": inputs[0], "native": digest, "rounds": rounds, "singleUse": single_use,
                "storageControl": storage_control}
    lab.write(root, "inputs.json", json.dumps(metadata, indent=2) + "\n")
    env = os.environ.copy()
    for key in ("KEYSTORE_PATH", "KEYSTORE_PASSWORD", "KEY_PASSWORD", "KEY_ALIAS", "SKIP_GO_BUILD",
                "SPLITS_INCLUDE", "TEST_VERSION_NAME"):
        env.pop(key, None)
    env["JAVA_TOOL_OPTIONS"] = (
        f'-Dfile.encoding=UTF-8 -Djava.awt.headless=true "-Djdk.net.unixdomain.tmpdir={root / "s"}"'
    )
    java = Path(env["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
    args = [
        str(java), "-classpath", "gradle/wrapper/gradle-wrapper.jar",
        "org.gradle.wrapper.GradleWrapperMain", "--console=plain", "--max-workers=2",
        "--offline", "--no-build-cache", "--profile", "-PTEST_BUILD_CODE=1798550000",
        f"-PNATIVE_BUNDLE={bundle.resolve()}", f"-PNATIVE_BUNDLE_SHA256={digest}",
    ]
    if single_use:
        # AGP can hold a library classes.jar open across invocations on Windows.
        # This is a different timing cohort. Never mix it with warm-daemon results.
        args.extend(["--no-daemon", "-Pkotlin.compiler.execution.strategy=in-process"])
    results = []

    def sample(project, case, index, cls=None):
        label = f"{case}-{index}-{project.name}"
        task = "help" if case == "configuration" else COMPILE
        log = root / (label + ".log")
        with log.open("xb") as stream:
            start = time.monotonic()
            run = subprocess.run(
                [*args, "--project-cache-dir", str(project / "cache"), task],
                cwd=project, stdout=stream, stderr=subprocess.STDOUT, env=env,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            elapsed = round(time.monotonic() - start, 3)
        if run.returncode:
            raise RuntimeError(f"Build failed, see {log}")
        output = log.read_text(encoding="utf-8", errors="replace")
        tasks = dict(re.findall(r"(?m)^> Task (:\S+)(?: ([A-Z-]+))?$", output))
        if task == COMPILE and COMPILE not in tasks:
            raise ValueError(f"No compile task in {log}")
        profile = max((project / "build/reports/profile").glob("profile-*.html"))
        text = profile.read_text(encoding="utf-8")
        config = re.search(r'Configuring Projects</td>\s*<td[^>]*>(?:(\d+)m)?([0-9.]+)s</td>', text)
        if not config:
            raise ValueError(f"Missing configuration duration in {profile}")
        row = {
            "case": case, "round": index, "modules": 5 if project == projects[1] else 1,
            "seconds": elapsed, "configuration": int(config[1] or 0) * 60 + float(config[2]), "tasks": tasks,
            "class": sha(cls) if cls else None, "profile": profile.name,
        }
        with (root / "samples.jsonl").open("a", encoding="utf-8") as record:
            record.write(json.dumps(row) + "\n")
        results.append(row)
        print(label, elapsed, "s", tasks.get(COMPILE, "configuration") or "executed", flush=True)

    for project in projects:
        sample(project, "first", 0)
    for case in cases:
        for index in range(rounds):
            for project in (projects if index % 2 == 0 else reversed(projects)):
                if case not in EDITS:
                    sample(project, case, index)
                    continue
                src, cls, original, replacement = targets(
                    project, case, project == projects[1], storage_control
                )
                # Pair toggles so the compiler sees exactly one changed file in either direction.
                if index % 2 == 0:
                    with edited(src, original, replacement):
                        sample(project, case, index, cls)
                else:
                    sample(project, case, index, cls)
    check_measurements(results, rounds, cases)
    summary = summarize(results, rounds, cases)
    lab.write(root, "summary.json", json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary, indent=2))


def check_measurements(rows, rounds, cases):
    expected = [("first", 0, 1), ("first", 0, 5)]
    for case in cases:
        for index in range(rounds):
            expected.extend((case, index, count) for count in ((1, 5) if index % 2 == 0 else (5, 1)))
    if [(r["case"], r["round"], r["modules"]) for r in rows] != expected:
        raise ValueError("Incomplete or unbalanced sample order")
    for row in rows:
        case, tasks = row["case"], row["tasks"]
        if case == "configuration":
            continue
        target = COMPILE
        if case in EDITS and row["modules"] == 5:
            source = EDITS[case][0]
            for owner, sources in lab.MODULES.items():
                if source in sources:
                    target = lab.module_name(owner) + ":compileDebugKotlin"
                    break
        if tasks.get(target) != ("UP-TO-DATE" if case == "noop" else ""):
            raise ValueError(f"Unexpected {target} state for {case}")


def summarize(rows, rounds, cases=("configuration", "noop", *EDITS)):
    summary = {}
    for case in cases:
        for modules in (1, 5):
            items = [r for r in rows if r["case"] == case and r["modules"] == modules]
            if [r["round"] for r in items] != list(range(rounds)):
                raise ValueError(f"Incomplete {case} samples")
            if case in EDITS:
                hashes = {r["class"] for r in items}
                if len(hashes) != 2 or None in hashes or any(
                        a["class"] == b["class"] for a, b in zip(items, items[1:])):
                    raise ValueError(f"Expected alternating bytecode for {modules}/{case}")
            field = "configuration" if case == "configuration" else "seconds"
            summary.setdefault(case, {})[modules] = {
                "median": round(statistics.median(r[field] for r in items), 4),
                "samples": [r[field] for r in items],
                "appCompilations": sum(r["tasks"].get(COMPILE) == "" for r in items),
            }
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name", help="new directory under tmp/")
    parser.add_argument("bundle", type=Path)
    parser.add_argument("sha256")
    parser.add_argument("--rounds", type=int, default=4)
    parser.add_argument("--single-use", action="store_true",
                        help="Use fresh Gradle processes on hosts with persistent JAR locks")
    parser.add_argument("--storage-control", action="store_true",
                        help="Compare only FileNameCleaner after separating its file on both sides")
    args = parser.parse_args()
    measure(args.name, args.bundle, args.sha256, args.rounds, args.single_use, args.storage_control)
