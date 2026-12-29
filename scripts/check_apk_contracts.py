"""Check DEX declarations required by SurfSave JNI, WebView, Worker and persistence contracts.

This checks declarations in local Android build outputs. Runtime behavior needs separate testing.
Only a small subset of the standard little-endian DEX layout is needed.
"""
import argparse
import json
from pathlib import Path
import re
import struct
from zipfile import ZipFile

ROOT = "com.myAllVideoBrowser."
JNI = {
    ROOT + "v2ray.V2Ray": {
        "XrayRun": "(Ljava/lang/String;)J",
        "XrayStop": "()J",
        "XrayIsRunning": "()J",
        "XrayMeasure": "(Ljava/lang/String;Ljava/lang/String;)J",
    },
    ROOT + "contentblock.nativebridge.AdblockRustNative": {
        "nativeVersion": "()Ljava/lang/String;",
        "nativeCreate": "([Ljava/lang/String;Z)J",
        "nativeCreateFromSerialized": "([B)J",
        "nativeEvaluate": "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
        "nativeCosmeticResources": "(JLjava/lang/String;)Ljava/lang/String;",
        "nativeHiddenSelectors": "(J[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/String;",
        "nativeSerialize": "(J)[B",
        "nativeStats": "(J)Ljava/lang/String;",
        "nativeDestroy": "(J)V",
    },
}
KIT = "com.antonkarpenko.ffmpegkit.FFmpegKitConfig"
CALLBACKS = {KIT: {"log": "(JI[B)V", "statistics": "(JIFFJDDD)V", "safOpen": "(I)I", "safClose": "(I)I"}}
BRIDGES = {
    ROOT + "ui.main.home.browser.webTab.BrowserBridgeController$Receiver": {
        "postMessage": "(ILjava/lang/String;Ljava/lang/String;)V",
        "onMediaEvent": "(Ljava/lang/String;)V",
        "onContentChanged": "()V",
    },
    ROOT + "contentblock.web.ContentBlockJavaScriptBridge": {
        "protocolVersion": "()I",
        "bootstrap": "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
        "dynamic": "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
    },
    ROOT + "util.site_adapters.FilterPanelStateBridge": {"setFilterPanelOpen": "(Z)V"},
}
WORKERS = {
    ROOT + name: {"<init>": "(Landroid/content/Context;Landroidx/work/WorkerParameters;)V"}
    for name in (
        "contentblock.ContentBlockUpdateWorker",
        "util.downloaders.custom_downloader.CustomRegularDownloaderWorker",
        "util.downloaders.super_x_downloader.SuperXDownloaderWorker",
        "util.downloaders.youtubedl_downloader.YoutubeDlDownloaderWorker",
    )
}
DATABASE = ROOT + "data.local.room.AppDatabase"
ROOM = {DATABASE + "_Impl": {"<init>": "()V"}}
ABI_DETECT = "com.antonkarpenko.ffmpegkit.AbiDetect"
ENUMS = {
    ROOT + "data.local.model.ProxyType": {"SOCKS5", "HTTP"},
    ROOT + "migration.MigrationStage": {"NOT_STARTED", "EXPORT_READY", "IMPORTED"},
    ROOT + "migration.MigrationImportState": {"PREPARED", "COMMITTING", "COMMITTED"},
}
SIGNATURE = "Ldalvik/annotation/Signature;"
SERIALIZED_NAME = "Lcom/google/gson/annotations/SerializedName;"
TYPE_TOKEN = "Lcom/google/gson/reflect/TypeToken;"
JS = "Landroid/webkit/JavascriptInterface;"
DTO = {ROOT + "data.local.room.entity." + name for name in (
    "VideoInfo", "VideFormatEntityList", "VideoFormatEntity", "DownloadRequestData", "ProgressInfo",
    "BrowserFileDownload", "HistoryItem", "PageInfo", "SupportedPage",
)}
DTO.update(ROOT + "migration." + name for name in (
    "MigrationManifest", "MigrationPayloadDescriptor", "PreferenceEntry", "BrowserSessionSnapshot",
    "MigrationReport", "MigrationPackageInfo", "MigrationImportJournalRecord", "MigrationRollbackData", "MigrationRollbackIntegrity",
))
DTO.update(ROOT + name for name in (
    "data.local.model.BrowserSessionTab", "data.local.model.Proxy", "data.local.GeneratedProxyCreds",
    "util.CookieProfileStore$CookieProfile", "util.CookieProfileStore$CookieProfileBackup",
    "util.CookieProfileStore$StoreSnapshot",
    "util.downloaders.custom_downloader.CustomFileDownloader$RangeLayout",
    "util.downloaders.custom_downloader.CustomFileDownloader$RangeLayoutChunk",
    "ui.main.home.browser.detectedVideos.SiteDetectionRules$RuleSet",
    "ui.main.home.browser.detectedVideos.SiteDetectionRules$Rule",
))
SESSION_TAB = ROOT + "data.local.model.BrowserSessionTab"
LEGACY_SESSION_TAB = ROOT + "util.SharedPrefHelper$BrowserSessionTab"
REQUIRED = set(JNI) | set(CALLBACKS) | set(BRIDGES) | set(WORKERS) | DTO | set(ENUMS) | set(ROOM) | {DATABASE, ABI_DETECT}


SERIALIZERS = {ROOT + "contentblock." + n + "$$serializer" for n in (
    "BundledEngineManifest", "BundledEnginePayload", "FilterManifest", "FilterSourceManifest",
    "FilterSubscriptionRepository$CurrentPointer", "FilterSubscriptionRepository$StoredGeneration",
    "FilterSubscriptionRepository$StoredSource", "nativebridge.NativeCosmeticResources",
    "nativebridge.NativeProceduralCosmeticAction", "nativebridge.NativeProceduralCosmeticOperator",
    "nativebridge.NativeProceduralCosmeticRule", "web.ContentBlockJavaScriptBridge$BootstrapPayload",
    "web.ContentBlockJavaScriptBridge$TrustedAction", "web.SafeProceduralAction",
    "web.SafeProceduralOperator", "web.SafeProceduralRule", "web.SafeStyleDeclaration",
)}
SERIALIZERS.add(ROOT + "data.repository.PlaybackPositionStore$PersistedPosition$$serializer")


def serializer_names(mapping):
    # Only translate generated serializers. Reflection/JNI classes must retain original names.
    names = {name: name for name in SERIALIZERS}
    if mapping:
        with mapping.open(encoding="utf-8") as lines:
            for line in lines:
                if not line.startswith(ROOT) or " -> " not in line or not line.rstrip().endswith(":"):
                    continue
                original, runtime = line.rstrip()[:-1].split(" -> ", 1)
                if original in names:
                    names[original] = runtime
    if len(set(names.values())) != len(names):
        raise ValueError("Multiple serializers mapped to the same runtime class")
    return set(names.values())


class Dex:
    def __init__(self, data, serialized_name=SERIALIZED_NAME):
        self.data = data
        self.serialized_name = serialized_name
        if len(data) < 112 or not re.match(rb"dex\n0(?:35|37|38|39|40)\x00", data) or self.u4(32) != len(data):
            raise ValueError("Expected standard Android DEX 035..040")
        if self.u4(40) != 0x12345678:
            raise ValueError("Only little-endian DEX is supported")
        self.strings = self.u4(60)
        self.types = self.u4(68)
        self.protos = self.u4(76)
        self.fields = self.u4(84)
        self.methods = self.u4(92)
        self.count = self.u4(96)
        self.classes = self.u4(100)

    def u4(self, offset):
        return struct.unpack_from("<I", self.data, offset)[0]

    def leb(self, pos):
        value = 0
        for shift in range(0, 35, 7):
            byte = self.data[pos]
            value |= (byte & 127) << shift
            pos += 1
            if byte < 128:
                return value, pos
        raise ValueError("Invalid DEX ULEB128")

    def string(self, index):
        _, start = self.leb(self.u4(self.strings + 4 * index))
        end = self.data.index(0, start)
        # All required descriptors and member names are ASCII.
        return self.data[start:end].decode("utf-8", errors="replace")

    def descriptor(self, index):
        return self.string(self.u4(self.types + 4 * index))

    def signature(self, proto):
        at = self.protos + 12 * proto
        ret = self.descriptor(self.u4(at + 4))
        types = self.u4(at + 8)
        params = ""
        if types:
            for i in range(self.u4(types)):
                params += self.descriptor(struct.unpack_from("<H", self.data, types + 4 + i * 2)[0])
        return f"({params}){ret}"

    def annotations(self, group):
        if not group:
            return
        for j in range(self.u4(group)):
            annotation = self.u4(group + 4 + 4 * j)
            type_id, pos = self.leb(annotation + 1)
            yield self.data[annotation], self.descriptor(type_id), pos

    def string_value(self, pos):
        tag = self.data[pos]
        pos += 1
        kind, width = tag & 0x1f, (tag >> 5) + 1
        if kind == 0x17 and width <= 4:  # VALUE_STRING
            end = pos + width
            return self.string(int.from_bytes(self.data[pos:end], "little")), end
        if kind == 0x1c and width == 1:  # VALUE_ARRAY
            count, pos = self.leb(pos)
            values = []
            for _ in range(count):
                value, pos = self.string_value(pos)
                values.append(value)
            return tuple(values), pos
        raise ValueError("Expected a DEX annotation containing strings")

    def values(self, pos):
        n, pos = self.leb(pos)
        values = {}
        for _ in range(n):
            key, pos = self.leb(pos)
            value, pos = self.string_value(pos)
            values[self.string(key)] = value
        return values

    def metadata(self, group):
        signature, serialized = None, None
        for visibility, kind, pos in self.annotations(group):
            if visibility == 2 and kind == SIGNATURE:
                signature = "".join(self.values(pos)["value"])
            elif visibility == 1 and kind == self.serialized_name:
                names = self.values(pos)
                serialized = names["value"], tuple(names.get("alternate", ()))
        return signature, serialized

    def annotated_members(self, offset):
        if not offset:
            return set(), {}
        pos = offset + 16
        fields = {}
        for _ in range(self.u4(offset + 4)):
            field_id, group = struct.unpack_from("<II", self.data, pos)
            fields[field_id] = self.metadata(group)
            pos += 8
        marked = set()
        for _ in range(self.u4(offset + 8)):
            mid, group = struct.unpack_from("<II", self.data, pos)
            if any(v == 1 and t == JS for v, t, _ in self.annotations(group)):
                marked.add(mid)
            pos += 8
        return marked, fields

    def members(self, pos, annotations):
        methods, fields = {}, {}
        if not pos:
            return methods, fields
        js, metadata = self.annotated_members(annotations)
        counts = []
        for _ in range(4):
            count, pos = self.leb(pos)
            counts.append(count)
        for section, count in enumerate(counts):
            index = 0
            for _ in range(count):
                delta, pos = self.leb(pos)
                access, pos = self.leb(pos)
                index += delta
                if section < 2:
                    if (section == 1 and not access & 0x1080) or access & 0x4000:  # fields or enum constants
                        _, field_type, name_id = struct.unpack_from("<HHI", self.data, self.fields + 8 * index)
                        fields[self.string(name_id)] = (self.descriptor(field_type), *metadata.get(index, (None, None)))
                else:
                    _, pos = self.leb(pos)
                    _, proto, name_id = struct.unpack_from("<HHI", self.data, self.methods + 8 * index)
                    key = self.string(name_id) + self.signature(proto)
                    methods[key] = (access, index in js)
        return methods, fields

    def selected(self, tokens, serializers, extra=()):
        for i in range(self.count):
            at = self.classes + 32 * i
            name = self.descriptor(self.u4(at))[1:-1].replace("/", ".")
            parent = self.u4(at + 8)
            if name.startswith(ROOT) and parent != 0xffffffff and self.descriptor(parent) == TYPE_TOKEN:
                annotations = self.u4(at + 20)
                decl = self.metadata(self.u4(annotations))[0] if annotations else None
                tokens.append(decl)
            if name in serializers:
                serializers.remove(name)
            if name in REQUIRED or name in extra:
                yield name, self.members(self.u4(at + 24), self.u4(at + 20))


def abi_set(apk):
    with ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise ValueError(f"Duplicate entries in {apk.name}")
        abis = {name.split("/")[1] for name in names if re.fullmatch(r"lib/[^/]+/[^/]+\.so", name)}
    if not abis:
        raise ValueError(f"No native ABI in {apk.name}")
    return abis


def read_apk(apk, mapping=None, extra=(), serialized_name=SERIALIZED_NAME):
    classes, tokens = {}, []
    serializers = serializer_names(mapping)
    total = 0
    with ZipFile(apk) as archive:
        for info in archive.infolist():
            if not re.fullmatch(r"classes\d*\.dex", info.filename):
                continue
            dex = Dex(archive.read(info), serialized_name)
            total += dex.count
            for name, members in dex.selected(tokens, serializers, extra):
                if name in classes:
                    raise ValueError(f"Duplicate class definition: {name}")
                classes[name] = members
    if not total:
        raise ValueError("No DEX class definitions")
    return total, classes, tokens, serializers


def compare(classes, tokens, reference=None, reference_tokens=None):
    issues = []
    for name in sorted(REQUIRED - classes.keys()):
        issues.append("missing class " + name)
    for group, required in ((JNI, 0x100), (CALLBACKS, 0x8), (BRIDGES, 1), (WORKERS, 1), (ROOM, 1)):
        for name, members in group.items():
            if name not in classes:
                continue
            for method, signature in members.items():
                key = method + signature
                flags, js = classes[name][0].get(key, (0, False))
                if flags & required != required:
                    issues.append(f"missing or invalid method {name}.{key}")
                elif group is BRIDGES and not js:
                    issues.append(f"missing runtime JavascriptInterface {name}.{key}")
                elif group is JNI and bool(flags & 8) != name.endswith(".V2Ray"):
                    issues.append(f"unexpected native dispatch {name}.{key}")
    for name in sorted(ENUMS.keys() & classes.keys()):
        for missing in sorted(ENUMS[name] - classes[name][1].keys()):
            issues.append(f"missing enum constant {name}.{missing}")
    if not tokens or not all(tokens):
        issues.append("missing Gson TypeToken signatures")
    elif reference_tokens is not None and sorted(tokens) != sorted(reference_tokens):
        issues.append("changed Gson TypeToken signatures")
    if reference is not None:
        for name in (KIT, ABI_DETECT):
            if name not in classes:
                continue
            for method, (access, _) in reference[name][0].items():
                if access & 0x100 and classes[name][0].get(method, (0,))[0] & 0x108 != access & 0x108:
                    issues.append(f"changed FFmpegKit native method {name}.{method}")
    for name in sorted(DTO & classes.keys()):
        fields = classes[name][1]
        if not fields:
            issues.append("no persistent fields " + name)
        if reference is not None:
            old = reference[name][1]
            for field in sorted(fields.keys() | old.keys()):
                if fields.get(field) != old.get(field):
                    issues.append(f"changed field or metadata {name}.{field}")
    return issues


def mapped_names(mapping):
    """Collect class and field names for diagnostics without relaxing the strict gate."""
    watched = REQUIRED | {"com.google.gson.annotations.SerializedName"}
    renamed, fields = {}, {}
    current = None
    with mapping.open(encoding="utf-8") as lines:
        for line in lines:
            if line.startswith("#"):
                continue
            if not line.startswith(" "):
                current = None
                if line.rstrip().endswith(":") and " -> " in line:
                    original, runtime = line.rstrip()[:-1].split(" -> ", 1)
                    if original in watched:
                        renamed[original] = runtime
                        current = original
            elif current in DTO and "(" not in line and " -> " in line:
                source, runtime = line.strip().split(" -> ", 1)
                fields[current, source.split()[-1]] = runtime
    annotation = renamed.pop("com.google.gson.annotations.SerializedName", None)
    return renamed, fields, "L" + annotation.replace(".", "/") + ";" if annotation else SERIALIZED_NAME


def mapping_impact(classes, reference, names, fields):
    """Separate a Java rename from a changed Gson key or a missing JS callback."""
    renamed, changed_keys, absent, bridges = [], [], [], []
    for name in sorted(DTO):
        runtime = names.get(name, name)
        target = classes.get(runtime, ({}, {}))[1]
        for field, (_, _, old_alias) in reference[name][1].items():
            mapped = fields.get((name, field), field)
            key = name + "." + field
            if mapped not in target:
                absent.append(key)
                continue
            if mapped != field:
                renamed.append(key)
            new_alias = target[mapped][2]
            if (old_alias or (field, ())) != (new_alias or (mapped, ())):
                changed_keys.append(key)
    for name, methods in BRIDGES.items():
        target = classes.get(names.get(name, name), ({}, {}))[0]
        for method, descriptor in methods.items():
            flags, js = target.get(method + descriptor, (0, False))
            if not flags & 1 or not js:
                bridges.append(name + "." + method)
    return {"renamedClasses": sum(n != t for n, t in names.items()), "renamedFields": len(renamed),
            "changedJsonKeys": changed_keys, "unresolvedFields": absent, "invalidBridgeMethods": bridges}


def previous_storage(classes, tokens):
    """Only the retired JVM name of the session tab changes. JSON field names stay exact."""
    classes = dict(classes)
    if SESSION_TAB in classes and LEGACY_SESSION_TAB in classes:
        raise ValueError("Ambiguous previous browser session DTO")
    if LEGACY_SESSION_TAB in classes:
        classes[SESSION_TAB] = classes.pop(LEGACY_SESSION_TAB)
        before = "L" + LEGACY_SESSION_TAB.replace(".", "/") + ";"
        after = "L" + SESSION_TAB.replace(".", "/") + ";"

        def normalize(descriptor):
            return descriptor.replace(before, after) if descriptor else descriptor

        for name in DTO & classes.keys():
            methods, fields = classes[name]
            classes[name] = methods, {
                key: (normalize(kind), normalize(signature), aliases)
                for key, (kind, signature, aliases) in fields.items()
            }
        tokens = [normalize(token) for token in tokens]
    return classes, tokens


def compare_previous(classes, tokens, previous, previous_tokens):
    # Old builds have a different browser bridge. Only compare persisted APIs across releases.
    previous, previous_tokens = previous_storage(previous, previous_tokens)
    issues = []
    for name in sorted(DTO | set(ENUMS) | set(WORKERS) | set(ROOM) | {DATABASE}):
        if name not in previous or name not in classes:
            issues.append("missing persistent class " + name)
            continue
        if name in WORKERS or name in ROOM:
            for member, signature in (WORKERS.get(name) or ROOM[name]).items():
                for table in (previous, classes):
                    if not table[name][0].get(member + signature, (0,))[0] & 1:
                        issues.append("changed public constructor " + name)
                        break
        if name in DTO or name in ENUMS:
            old, new = previous[name][1], classes[name][1]
            if not old:
                issues.append("empty previous schema " + name)
            for field in sorted(old.keys() | new.keys()):
                if old.get(field) != new.get(field):
                    issues.append(f"changed previous field or metadata {name}.{field}")
    if (not previous_tokens or not all(previous_tokens) or not all(tokens)
            or sorted(previous_tokens) != sorted(tokens)):
        issues.append("changed previous Gson TypeToken signatures")
    return issues


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--reference", type=Path, help="same source and ABI without R8")
    parser.add_argument("--mapping", type=Path, help="R8 serializer names and a separate diagnostic for renamed members")
    parser.add_argument("--previous", type=Path, help="earlier unshrunk APK of this ABI, persistent APIs only")
    args = parser.parse_args()
    reference = reference_tokens = None
    if args.reference:
        if abi_set(args.apk) != abi_set(args.reference):
            parser.error("The candidate and reference must contain the same ABI set")
        _, reference, reference_tokens, missing = read_apk(args.reference)
        problems = compare(reference, reference_tokens)
        if problems or missing:
            parser.error(f"Invalid reference: {problems}, missing serializers {sorted(missing)}")
    impact = None
    if args.mapping and reference is not None:
        names, fields, annotation = mapped_names(args.mapping)
        count, classes, tokens, missing = read_apk(args.apk, args.mapping, set(names.values()), annotation)
        impact = mapping_impact(classes, reference, names, fields)
    else:
        count, classes, tokens, missing = read_apk(args.apk, args.mapping)
    issues = compare(classes, tokens, reference, reference_tokens)
    issues.extend("missing generated serializer " + name for name in sorted(missing))
    strict_issues = len(issues)
    previous_issues = []
    if args.previous:
        if abi_set(args.apk) != abi_set(args.previous):
            parser.error("The previous and current APKs must contain the same ABI set")
        _, old, old_tokens, _ = read_apk(args.previous, extra={LEGACY_SESSION_TAB})
        previous_issues = compare_previous(classes, tokens, old, old_tokens)
        issues.extend(previous_issues)
    print(json.dumps({
        "previous": args.previous.name if args.previous else None, "previousIssues": len(previous_issues),
        "strictIssues": strict_issues, "mappingDiagnostics": impact,
        "apk": args.apk.name, "classes": count, "expectedContracts": len(REQUIRED),
        "expectedSerializers": len(SERIALIZERS), "missingSerializers": len(missing),
        "dtoClasses": len(DTO), "dtoFields": sum(len(classes[k][1]) for k in DTO & classes.keys()),
        "fieldSignatures": sum(bool(m[1]) for k in DTO & classes.keys() for m in classes[k][1].values()),
        "serializedNames": sum(bool(m[2]) for k in DTO & classes.keys() for m in classes[k][1].values()),
        "typeTokens": len(tokens), "comparedFields": reference is not None, "issues": issues,
    }, indent=2))
    return 1 if issues else 0


if __name__ == "__main__":
    raise SystemExit(main())
