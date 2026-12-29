"""Check UI dependency direction and reject additions to the legacy reactive stack."""
import argparse
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
MAIN = ROOT / "app/src/main"
PACKAGE = PurePosixPath("com/myAllVideoBrowser")
UI = re.compile(r"\bcom\s*\.\s*myAllVideoBrowser\s*\.\s*`?ui\b`?")
LEGACY = re.compile(
    r"\bio\s*\.\s*reactivex\b|\bObservableField\b|"
    r"\b(?:Observable|Single|Maybe|Flowable|Completable|PublishSubject|BehaviorSubject)\s*[<.]"
)
BINDING = re.compile(r"@=?\{")


# An incremental build can retain a removed Dagger factory even when all imports are clean.
MOVED_TYPES = (
    "ui/main/player/SavedPlaybackPosition",
    "ui/main/proxies/ProxiesViewModel$SecureDnsProvider",
    "ui/main/home/browser/detectedVideos/MediaUrlIdentity",
    "ui/main/home/browser/BrowserMediaClassifier",
    "ui/main/home/browser/BrowserContentDisposition",
    "ui/main/home/browser/BrowserRequestSource",
    "ui/main/home/browser/ContentType",
    "ui/main/home/browser/BrowserAdFilter",
    "ui/main/home/browser/BrowserAdFilterRuleProvider",
    "ui/main/home/browser/BrowserAdFilterRuleProvider_Factory",
    "util/SharedPrefHelper$BrowserSessionTab",
    "util/DnsStampHelper",
)


def retired_descriptors(data):
    return {name for name in MOVED_TYPES if f"L{PACKAGE}/{name};".encode("utf-8") in data}


def diagnostic_issues(apk):
    issues = []
    with ZipFile(apk) as archive:
        dex = [name for name in archive.namelist() if re.fullmatch(r"classes\d*\.dex", name)]
        if not dex:
            return [f"{apk}: no DEX files"]
        for entry in dex:
            for name in sorted(retired_descriptors(archive.read(entry))):
                issues.append(f"{apk}:{entry}: obsolete type {name}")
    return issues


def composition_or_ui(relative):
    path = PurePosixPath(relative)
    if not path.parts or path.parts[0] not in ("java", "kotlin"):
        return False
    name = PurePosixPath(*path.parts[1:])
    return (PACKAGE / "ui" in name.parents or PACKAGE / "di" in name.parents or
            name == PACKAGE / "util/fragment/FragmentFactory.kt")


def dependency_issues(relative, source):
    if composition_or_ui(relative):
        return []
    return [f"{relative}:{source.count(chr(10), 0, match.start()) + 1}: UI reference outside UI/DI"
            for match in UI.finditer(source)]


def all_dependencies(root=MAIN):
    issues = []
    for folder in ("java", "kotlin"):
        for file in sorted((root / folder).rglob("*")):
            if file.suffix in (".kt", ".java") and file.is_file():
                issues.extend(dependency_issues(
                    file.relative_to(root).as_posix(), file.read_text(encoding="utf-8")
                ))
    return issues


def stack_issue(path, line):
    if path.endswith(".xml") and BINDING.search(line):
        return "new DataBinding expression"
    if path.endswith((".kt", ".java")) and LEGACY.search(line):
        return "new RxJava or ObservableField use"
    return None


def git(*args):
    return subprocess.check_output(
        ["git", "-c", "core.quotepath=false", *args], cwd=ROOT, encoding="utf-8"
    )


def changed_lines(base):
    # Compare the entire working tree (including staged files) with the requested commit.
    revision = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").strip()
    diff = git("diff", "--no-ext-diff", "--no-textconv", "--find-renames", "--unified=0",
               revision, "--", "app/src/main/java", "app/src/main/kotlin", "app/src/main/res")
    path = None
    for line in diff.splitlines():
        if line.startswith("diff --git "):
            path = None
        elif line.startswith("+++ b/"):
            path = line[6:].rstrip()
        elif path and line.startswith("@@ "):
            number = int(line.split()[2].split(",")[0])
        elif path and line.startswith("+"):
            yield path, number, line[1:]
            number += 1
    for path in git("ls-files", "--others", "--exclude-standard", "-z", "--", "app/src/main/java",
                    "app/src/main/kotlin", "app/src/main/res").split("\0"):
        if path.endswith((".kt", ".java", ".xml")):
            for number, line in enumerate((ROOT / path).read_text(encoding="utf-8").splitlines(), 1):
                yield path, number, line


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="also check added source/layout lines against this Git commit")
    parser.add_argument("--diagnostic-apk", type=Path, action="append", default=[],
                        help="also check a Diagnostic APK for stale pre-refactor type descriptors")
    args = parser.parse_args()
    issues = all_dependencies()
    if args.base:
        for path, number, line in changed_lines(args.base):
            message = stack_issue(path, line)
            if message:
                issues.append(f"{path}:{number}: {message}")
    for apk in args.diagnostic_apk:
        issues.extend(diagnostic_issues(apk))
    if issues:
        print("\n".join(issues), file=sys.stderr)
        return 1
    print("UI boundary OK" + (f", legacy stack additions checked since {args.base}" if args.base else ""))
    if args.diagnostic_apk:
        print(f"Verified {len(args.diagnostic_apk)} Diagnostic APK(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
