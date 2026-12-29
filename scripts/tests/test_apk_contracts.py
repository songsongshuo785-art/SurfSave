"""Exercise package comparisons and the bounds of the Diagnostic-only lab."""
import copy
import io
import struct
import sys
import zlib
import tempfile
import unittest
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_apk_contracts as dex
import prepare_r8_lab as shrink
import refactor_lab as lab
import report_apk_size as size


class R8ExperimentTest(unittest.TestCase):
    def test_patch_keeps_debug_release_and_export_code_byte_for_byte(self):
        original = (lab.ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        start = '        create("diagnostic") {'
        end = "        release {"
        for rules, resources in ((False, False), (True, False), (True, True)):
            result = shrink.patch(original, rules, resources)
            self.assertEqual(original.split(start)[0], result.split(start)[0])
            self.assertEqual(original.split(end)[1], result.split(end)[1])
            block = result.split(start)[1].split(end)[0]
            self.assertIn("isMinifyEnabled = true", block)
            self.assertEqual(resources, "isShrinkResources = true" in block)
            self.assertEqual(rules, "diagnostic-compatibility.pro" in block)
        with self.assertRaises(ValueError):
            shrink.patch(original.replace(start, start + "\n            isMinifyEnabled = true"))
        with self.assertRaisesRegex(ValueError, "Release"):
            shrink.patch(original.replace("proguard-android.txt", "changed.pro"))
        with self.assertRaises(ValueError):
            shrink.patch(original + "\n" + start + "\n")

    def test_rejects_unknown_dex_version_and_malformed_annotation(self):
        with self.assertRaises(ValueError):
            dex.Dex(b"dex\n999\x00")
        entry = object.__new__(dex.Dex)
        entry.data = b"\x80\x80\x80\x80\x80"
        with self.assertRaisesRegex(ValueError, "ULEB"):
            entry.leb(0)
        entry.data = b"\x04"
        with self.assertRaisesRegex(ValueError, "strings"):
            entry.string_value(0)

    @staticmethod
    def contracts():
        classes = {name: ({}, {}) for name in dex.REQUIRED}
        for group, access in ((dex.BRIDGES, 1), (dex.JNI, 256), (dex.WORKERS, 1),
                              (dex.ROOM, 1), (dex.CALLBACKS, 8)):
            for name, members in group.items():
                for method, descriptor in members.items():
                    flags = access | (8 if name.endswith(".V2Ray") else 0)
                    classes[name][0][method + descriptor] = (flags, group is dex.BRIDGES)
        for name in dex.DTO:
            classes[name][1]["formats"] = ("Ljava/util/List;", "listSignature", ("formats", ("old",)))
        for name, keys in dex.ENUMS.items():
            classes[name][1].update({key: ("enum", None, None) for key in keys})
        return classes

    def test_rejects_lost_jni_dispatch_bridge_annotation_and_worker_constructor(self):
        classes = self.contracts()
        self.assertFalse(dex.compare(classes, ["signature"]))
        for group, flags, label in ((dex.JNI, 0x100, "dispatch"), (dex.BRIDGES, 1, "JavascriptInterface"),
                                    (dex.WORKERS, 0, "method"), (dex.CALLBACKS, 0, "method"),
                                    (dex.ROOM, 0, "method")):
            broken = copy.deepcopy(classes)
            name = next(iter(group))
            members = broken[name][0]
            members[next(iter(members))] = (flags, False)
            with self.subTest(name=name):
                self.assertIn(label, str(dex.compare(broken, ["signature"])))

    def test_missing_enum_generic_or_serialized_alias_fails_comparison(self):
        reference = self.contracts()
        changed = copy.deepcopy(reference)
        table = changed[next(iter(dex.DTO))][1]
        for entry in [("Ljava/util/List;", None, ("formats", ("old",))),
                      ("Ljava/util/List;", "listSignature", ("formats", ()))]:
            table["formats"] = entry
            self.assertIn("changed field", str(dex.compare(changed, ["a"], reference, ["a"])))
        changed[next(iter(dex.ENUMS))][1].clear()
        issues = str(dex.compare(changed, ["b"], reference, ["a"]))
        self.assertIn("enum constant", issues)
        self.assertIn("TypeToken", issues)

    def test_native_and_rule_changes_fail_even_at_equal_size(self):
        before = {"apk": "base.apk", "bytes": 120, "compressedBytes": {"dex": 60, "assets": 60},
                  "libraryBytesByAbi": {"arm64-v8a": {}}, "protectedSha256": {"rule": "original"}}
        after = copy.deepcopy(before)
        after["bytes"] -= 10
        after["compressedBytes"]["dex"] -= 10
        self.assertEqual(10, size.compare(before, after)["apkSavings"])
        after["protectedSha256"]["rule"] = "changed"
        with self.assertRaisesRegex(ValueError, "protectedSha256"):
            size.compare(before, after)

    def test_package_totals_count_neon_and_container_overhead_once(self):
        temp = lab.ROOT / "tmp"
        temp.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=temp) as directory:
            path = Path(directory) / "test.apk"
            libraries = size.KIT | size.COMMAND_LINE | {
                "libgojni.so", "libsurfsave_content_block.so", "libc++_shared.so"
            }
            with ZipFile(path, "x", compression=ZIP_DEFLATED) as archive:
                for entry in size.REQUIRED_ASSETS | {"classes.dex", "classes2.dex", "res/layout/a.xml"}:
                    archive.writestr(entry, b"size accounting")
                for lib in libraries:
                    archive.writestr("lib/armeabi-v7a/" + lib, lib.encode("utf-8"))
            report = size.inspect(path)
            groups = report["compressedBytes"]
            self.assertEqual(path.stat().st_size, sum(groups.values()))
            self.assertGreater(groups["container"], 0)
            self.assertEqual(groups["ffmpegKit"] + groups["ytdlpFFmpeg"], report["bothFFmpegBytes"])
            self.assertEqual("ffmpegKit", size.category("lib/armeabi-v7a/libavcodec_neon.so"))
            self.assertEqual("sharedCpp", size.category("lib/armeabi-v7a/libc++_shared.so"))
            with ZipFile(path, "a") as archive:
                archive.writestr("lib/unsupported-abi/libgojni.so", b"other")
            with self.assertRaisesRegex(ValueError, "unrecognized ABI"):
                size.inspect(path)

    def test_abi_fingerprint_and_serializer_collisions(self):
        temp = lab.ROOT / "tmp"
        temp.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=temp) as directory:
            apk = Path(directory) / "example.apk"
            with ZipFile(apk, "x") as archive:
                archive.writestr("lib/arm64-v8a/libgojni.so", b"arm64")
                archive.writestr("lib/x86/libgojni.so", b"x86")
            self.assertEqual({"x86", "arm64-v8a"}, dex.abi_set(apk))
            mapping = Path(directory) / "mapping.txt"
            first, second = sorted(dex.SERIALIZERS)[:2]
            mapping.write_text(f"{first} -> x.y:\n{second} -> x.y:\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Multiple serializers"):
                dex.serializer_names(mapping)

    def test_previous_session_type_can_move_without_aliasing_json_keys(self):
        current = self.contracts()
        old = copy.deepcopy(current)
        old[dex.LEGACY_SESSION_TAB] = old.pop(dex.SESSION_TAB)
        legacy = "L" + dex.LEGACY_SESSION_TAB.replace(".", "/") + ";"
        present = "L" + dex.SESSION_TAB.replace(".", "/") + ";"
        snapshot = dex.ROOT + "migration.BrowserSessionSnapshot"
        current[snapshot][1]["tabs"] = ("Ljava/util/List;", f"Ljava/util/List<{present}>;", None)
        old[snapshot][1]["tabs"] = ("Ljava/util/List;", f"Ljava/util/List<{legacy}>;", None)
        self.assertFalse(dex.compare_previous(current, [present], old, [legacy]))
        current[snapshot][1]["tabs"] = ("Ljava/util/List;", f"Ljava/util/List<{present}>;", ("renamed", ()))
        self.assertIn("metadata", str(dex.compare_previous(current, [present], old, [legacy])))
        old[dex.SESSION_TAB] = old[dex.LEGACY_SESSION_TAB]
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            dex.compare_previous(current, [present], old, [legacy])

    def test_non_debuggable_baseline_changes_only_one_line_and_never_release(self):
        original = (lab.ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        marker = "            isDebuggable = false\n"
        self.assertEqual(original, shrink.patch(original, baseline=True))
        control = shrink.patch(original, baseline=True, non_debuggable=True)
        self.assertEqual(1, control.count(marker))
        self.assertEqual(original, control.replace(marker, ""))
        target = shrink.patch(original, rules=True, resources=True, non_debuggable=True)
        self.assertEqual(target.replace(marker, ""), shrink.patch(original, rules=True, resources=True))
        for value in (target, control):
            self.assertEqual(value.split("        release {\n")[1], original.split("        release {\n")[1])
        for flags in ({"resources": True}, {"rules": True}):
            with self.assertRaisesRegex(ValueError, "baseline"):
                shrink.patch(original, baseline=True, **flags)

    def test_compiled_resources_resolve_references_and_reject_missing_xml(self):
        def resource_dump(offset):
            return "\n".join(
                f"    resource 0x7f{i:06x} {name}\n      () (file) res/{name}.xml type=XML"
                for i, name in enumerate(sorted(size.CRITICAL_XML), offset)
            )

        files = {f"res/{name}.xml": 120 for name in size.CRITICAL_XML}
        manifest = ' E: manifest (line=2)\n A: package="com.surfsave.browser"\n A: label=@0x7f000000'
        first = size.resource_contract(resource_dump(0), manifest, files)
        shifted = size.resource_contract(resource_dump(1), manifest.replace("000000", "000001"), files)
        self.assertEqual(first, shifted)
        with self.assertRaisesRegex(ValueError, "manifest reference"):
            size.resource_contract(resource_dump(1), manifest, files)
        with self.assertRaisesRegex(ValueError, "packaged XML"):
            size.resource_contract(resource_dump(0), manifest, {})
        with self.assertRaisesRegex(ValueError, "definitions"):
            size.resource_contract("", manifest, files)
        with self.assertRaisesRegex(ValueError, "normalizedManifest"):
            changed = size.resource_contract(resource_dump(0), manifest + "\n E: service", files)
            size.compare({"resources": first}, {"resources": changed, "apk": "candidate.apk"})

    def test_profile_requires_matching_dex_crc_method_and_type_counts(self):
        def encoded(magic, raw):
            body = zlib.compress(raw)
            return magic + struct.pack("<II", len(raw), len(body)) + body

        def verify(crc=0, methods=1, types=2, paired=True):
            name = b"classes.dex"
            header = bytearray(112)
            struct.pack_into("<I", header, 64, 2)
            struct.pack_into("<I", header, 88, 1)
            checksum = zlib.crc32(header) ^ crc
            profile = struct.pack("<HHIII", len(name), 0, 0, checksum, methods) + name
            metadata = struct.pack("<HH", 0, len(name)) + name + struct.pack("<IH", types, 0)
            temp = io.BytesIO()
            with ZipFile(temp, "w") as archive:
                archive.writestr("classes.dex", header)
                archive.writestr(size.ART_PROFILE, encoded(b"pro\0" b"010\0\x01", profile))
                if paired:
                    archive.writestr(size.ART_METADATA, encoded(b"prm\0" b"002\0\x01\0", metadata))
            with ZipFile(temp) as archive:
                return size.check_art_profiles(archive)

        self.assertIn("classes.dex", verify()["dex"])
        for args in ({"crc": 1}, {"methods": 2}, {"types": 1}, {"paired": False}):
            with self.subTest(args=args), self.assertRaises(ValueError):
                verify(**args)
        self.assertEqual("assets", size.category("assets/dexopt/other"))
        self.assertEqual("artProfiles", size.category(size.ART_PROFILE))

    def test_mapped_fields_keep_explicit_gson_names_but_not_implicit_ones(self):
        baseline = self.contracts()
        observed = copy.deepcopy(baseline)
        entity = dex.ROOT + "data.local.room.entity.VideoInfo"
        baseline[entity][1]["id"] = ("Ljava/lang/String;", None, None)
        observed["a.b"] = ({}, {"x": baseline[entity][1]["id"], "y": baseline[entity][1]["formats"]})
        del observed[entity]
        temp = lab.ROOT / "tmp"
        temp.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=temp) as folder:
            path = Path(folder) / "mapping.txt"
            path.write_text(
                f"{entity} -> a.b:\n    java.lang.String id -> x\n    java.util.List formats -> y\n"
                "com.google.gson.annotations.SerializedName -> q.r:\n", encoding="utf-8")
            names, fields, annotation = dex.mapped_names(path)
            self.assertEqual("Lq/r;", annotation)
        impact = dex.mapping_impact(observed, baseline, names, fields)
        self.assertEqual([entity + ".id"], impact["changedJsonKeys"])
        self.assertEqual(2, impact["renamedFields"])
        self.assertEqual([], impact["unresolvedFields"])
        self.assertEqual([], impact["invalidBridgeMethods"])
        self.assertIn("missing class " + entity, dex.compare(observed, ["signature"]))
