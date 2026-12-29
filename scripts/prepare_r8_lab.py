"""Generate a Diagnostic-only shrink experiment. All changes are confined to a new lab."""
import argparse
import hashlib
import json
from pathlib import Path
import refactor_lab as lab


def patch(app_text, rules=False, resources=False, *, non_debuggable=False, baseline=False):
    if baseline and (rules or resources):
        raise ValueError("Cannot apply shrinking rules or shrink resources to the baseline")
    start = '        create("diagnostic") {\n'
    stop = '        release {\n'
    head, tail = lab.split_once(app_text, start)
    diagnostic, release = lab.split_once(tail, stop)
    release_rules = (
        '            proguardFiles(\n'
        '                getDefaultProguardFile("proguard-android.txt"),\n'
        '                "proguard-rules.pro"\n'
        '            )\n'
    )
    release_block = release.split('\n        }', 1)[0] + '\n'
    if release_block.count(release_rules) != 1 or release_block.count("proguardFiles") != 1:
        raise ValueError("Review the current Release ProGuard rules before experimenting")
    fallback = '            matchingFallbacks += listOf("debug")\n'
    before, after = lab.split_once(diagnostic, fallback)
    if before.strip() != 'initWith(getByName("debug"))' or after.strip() != '}':
        raise ValueError("Review the changed Diagnostic build type before patching")
    options = ['            isDebuggable = false'] if non_debuggable else []
    if baseline:
        return head + start + before + fallback + "".join(line + "\n" for line in options) + after + stop + release
    options += [
        '            isMinifyEnabled = true',
        '            isShrinkResources = ' + ("true" if resources else "false"),
        '            proguardFiles(',
        '                getDefaultProguardFile("proguard-android.txt"),',
        '                "proguard-rules.pro"' + (',' if rules else ''),
    ]
    if rules:
        options.append('                "diagnostic-compatibility.pro"')
    options += ['            )', '']
    return head + start + before + fallback + "\n".join(options) + after + stop + release


def prepare(name, rules=False, resources=False, *, non_debuggable=False, baseline=False):
    root = lab.create(name)
    app = root / "app/build.gradle.kts"
    original = app.read_text(encoding="utf-8")
    patched = patch(original, rules, resources, non_debuggable=non_debuggable, baseline=baseline)
    config = {"rules": rules, "resources": resources, "minify": not baseline,
              "debuggable": not non_debuggable,
              "original": hashlib.sha256(original.encode("utf-8")).hexdigest(),
              "patched": hashlib.sha256(patched.encode("utf-8")).hexdigest()}
    if rules:
        source = Path(__file__).resolve().with_name("r8") / "diagnostic-compatibility.pro"
        if source != source.resolve() or not source.is_file():
            raise ValueError("The compatibility rules must be a local file")
        data = source.read_text(encoding="utf-8")
        lab.write(root, "app/diagnostic-compatibility.pro", data)
        config["rulesSha256"] = hashlib.sha256(data.encode("utf-8")).hexdigest()
    if app != app.resolve() or app.read_text(encoding="utf-8") != original:
        raise ValueError("The Diagnostic lab changed while preparing its build type")
    app.write_text(patched, encoding="utf-8", newline="\n")
    lab.write(root, "shrink.json", json.dumps(config, indent=2) + "\n")
    return root


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name", help="new directory under tmp/")
    parser.add_argument("--rules", action="store_true", help="enable tested experiment-only compatibility rules")
    parser.add_argument("--resources", action="store_true", help="also test resource shrinking")
    parser.add_argument("--non-debuggable", action="store_true", help="allow obfuscation only in the isolated lab")
    parser.add_argument("--baseline", action="store_true", help="matching unshrunk control variant")
    args = parser.parse_args()
    if args.baseline and (args.rules or args.resources):
        parser.error("A baseline may only change the lab's debuggable flag")
    print(prepare(args.name, args.rules, args.resources,
                  non_debuggable=args.non_debuggable, baseline=args.baseline))
