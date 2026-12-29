"""The profiling harness must never rewrite project inputs or benchmark skipped edits."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import benchmark_modules as bench
import refactor_lab as lab


class RefactorLabTest(unittest.TestCase):
    def test_destination_rejects_parent_absolute_and_existing_paths(self):
        for name in ("", "../app", str(lab.ROOT / "app"), "x/../../app", "../SurfSave-archives"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                lab.destination(name)

    def test_build_inputs_exclude_local_state_keystore_and_tracked_prebuilts(self):
        self.assertIn("app/src/main/go/builder", lab.INPUTS)
        self.assertIn("app/src/main/assets", lab.INPUTS)
        for name in lab.INPUTS:
            self.assertNotIn("jniLibs", name)
            self.assertNotIn("local.properties", name)
            self.assertNotIn("keystore", name)
            self.assertNotIn(name, ("app", "app/src", "app/src/main", "build", ".git"))

    def test_real_partitions_account_for_every_declaration_and_keep_internal_boundaries(self):
        for module, sources in lab.MODULES.items():
            self.assertTrue(sources)
            for source in sources:
                text = (lab.ROOT / "app" / lab.SOURCE / source).read_text(encoding="utf-8")
                files = lab.partition(source, text, module)
                self.assertTrue(any(f.startswith(module + "/") for f in files))
                combined = "".join(files.values())
                for line in text.splitlines():
                    if line.strip() and not line.startswith(("package ", "import ")):
                        self.assertIn(line, combined)
                self.assertEqual(text.count("internal "), combined.count("internal "))

    def test_body_edits_apply_once_to_the_current_source(self):
        for name, (rel, before, after) in bench.EDITS.items():
            code = (lab.ROOT / "app" / lab.SOURCE / rel).read_text(encoding="utf-8")
            with self.subTest(name=name):
                self.assertEqual(1, code.count(before))
                self.assertNotEqual(before, after)
                self.assertNotIn(after, code)
        with self.assertRaises(ValueError):
            lab.split_once("a a", "a")

    def test_rejects_incomplete_or_skipped_measurements(self):
        rows = [
            {"case": case, "modules": count, "round": i, "tasks": {},
             "seconds": 1 + i, "configuration": 0.5, "class": str(i)}
            for case in ("configuration", "noop", *bench.EDITS)
            for count in (1, 5) for i in range(2)
        ]
        self.assertEqual(1.5, bench.summarize(rows, 2)["storage"][5]["median"])
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            bench.summarize(rows[:-1], 2)
        rows[-1]["class"] = rows[-2]["class"]
        with self.assertRaisesRegex(ValueError, "alternating bytecode"):
            bench.summarize(rows, 2)

    def test_storage_control_uses_identical_code_in_app_and_library(self):
        source = "util/FileUtil.kt"
        text = (lab.ROOT / "app" / lab.SOURCE / source).read_text(encoding="utf-8")
        app = lab.partition(source, text, "app")
        lib = lab.partition(source, text, "core/storage")
        cleaner = lab.SOURCE + "util/FileNameCleaner.kt"
        self.assertEqual(lib["core/storage/" + cleaner], app["app/" + cleaner])
        self.assertEqual(lib["app/" + lab.SOURCE + source], app["app/" + lab.SOURCE + source])
        with self.assertRaises(ValueError):
            lab.create("ignored", grouped=True, split_cleaner=True)

    def test_checks_balanced_order_and_executed_target_for_split_control(self):
        storage = ":core:storage:compileDebugKotlin"
        rows = [
            {"case": case, "round": index, "modules": count,
             "tasks": {bench.COMPILE: "", storage: ""}}
            for case, index in (("first", 0), ("storage", 0), ("storage", 1))
            for count in ((1, 5) if not index else (5, 1))
        ]
        bench.check_measurements(rows, 2, ("storage",))
        with self.assertRaisesRegex(ValueError, "unbalanced"):
            bench.check_measurements(rows[:-2] + rows[-2:][::-1], 2, ("storage",))
        rows[-2]["tasks"][storage] = "UP-TO-DATE"
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            bench.check_measurements(rows, 2, ("storage",))
