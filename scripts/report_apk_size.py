"""Report actual compressed APK entry sizes and check that shrink experiments isolate code."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import subprocess
import zlib
from zipfile import ZipFile

ART_PROFILE = "assets/dexopt/baseline.prof"
ART_METADATA = "assets/dexopt/baseline.profm"
ART_FILES = {ART_PROFILE, ART_METADATA}
COMMAND_LINE = {"libffmpeg.so", "libffprobe.so", "libffmpeg.zip.so"}
KIT = {
    f"lib{part}{variant}.so" for part in
    ("avcodec", "avdevice", "avfilter", "avformat", "avutil", "swresample", "swscale")
    for variant in ("", "_neon")
} | {"libffmpegkit.so", "libffmpegkit_abidetect.so", "libffmpegkit_armv7a_neon.so"}
ABI = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
REQUIRED_ASSETS = {
    "assets/adblock_rules_v1.txt", "assets/detection/site_rules.json",
    "assets/contentblock/engine-full.dat", "assets/contentblock/engine-context-free.dat",
    "assets/contentblock/engine-manifest.json", "assets/contentblock/manifest.json",
}


def category(name):
    if name.startswith("lib/"):
        base = name.rsplit("/", 1)[-1]
        if base in COMMAND_LINE:
            return "ytdlpFFmpeg"
        if base in KIT:
            return "ffmpegKit"
        if base == "libc++_shared.so":
            return "sharedCpp"
        return "otherNative"
    if re.fullmatch(r"classes\d*\.dex", name):
        return "dex"
    if name in ART_FILES:
        return "artProfiles"
    if name.startswith("assets/"):
        return "assets"
    if name == "resources.arsc" or name.startswith("res/"):
        return "resources"
    return "otherEntries"


def fingerprint(archive, info):
    with archive.open(info) as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def check_art_profiles(archive):
    """Check AGP profile 010 and metadata 002 against this APK's DEX entries."""
    present = ART_FILES.intersection(archive.namelist())
    if not present:
        return None
    if present != ART_FILES:
        raise ValueError("Missing paired ART profile or metadata")

    def unpack(name, magic, width):
        data = archive.read(name)
        start = len(magic) + width
        if not data.startswith(magic) or len(data) < start + 8:
            raise ValueError(f"Unexpected ART format {name}")
        count = int.from_bytes(data[len(magic):start], "little")
        raw_size, size = struct.unpack_from("<II", data, start)
        raw = zlib.decompress(data[start + 8:])
        if not count or len(raw) != raw_size or len(data) != start + 8 + size:
            raise ValueError(f"Invalid ART profile length {name}")
        return count, io.BytesIO(raw)

    count, profile = unpack(ART_PROFILE, b"pro\0" b"010\0", 1)
    pairs, metadata = unpack(ART_METADATA, b"prm\0" b"002\0", 2)
    if count != pairs:
        raise ValueError("Different ART profile and metadata DEX counts")
    dex_files = {}
    for i in range(count):
        length, _, _, checksum, methods = struct.unpack("<HHIII", profile.read(16))
        name = profile.read(length).decode("utf-8")
        index, key_size = struct.unpack("<HH", metadata.read(4))
        key = metadata.read(key_size).decode("utf-8")
        types, class_count = struct.unpack("<IH", metadata.read(6))
        if (index != i or key != name or not re.fullmatch(r"classes\d*\.dex", name)
                or name in dex_files or name not in archive.namelist()):
            raise ValueError(f"Unexpected profile DEX key {name}")
        if len(metadata.read(2 * class_count)) != 2 * class_count:
            raise ValueError("Truncated ART metadata")
        with archive.open(name) as dex:
            head = dex.read(112)
        if (checksum != archive.getinfo(name).CRC or struct.unpack_from("<I", head, 88)[0] != methods
                or struct.unpack_from("<I", head, 64)[0] != types):
            raise ValueError(f"Stale ART profile for {name}")
        dex_files[name] = {"crc32": checksum, "methods": methods, "types": types}
    if metadata.read(1):
        raise ValueError("Trailing ART metadata")
    return {"dex": dex_files, "sha256": {n: fingerprint(archive, n) for n in sorted(present)}}


def inspect(apk):
    sizes = {}
    payload = {}
    libraries = {}
    with ZipFile(apk) as archive:
        files = archive.infolist()
        if len(files) != len({i.filename for i in files}):
            raise ValueError("Duplicate APK entries")
        profiles = check_art_profiles(archive)
        for info in files:
            name = info.filename
            group = category(name)
            sizes[group] = sizes.get(group, 0) + info.compress_size
            if name.startswith(("lib/", "assets/")) and name not in ART_FILES and not info.is_dir():
                payload[name] = fingerprint(archive, info)
            if name.startswith("lib/") and not info.is_dir():
                _, abi, lib = name.split("/")
                libraries.setdefault(abi, {})[lib] = info.compress_size
    if not sizes.get("dex") or not libraries or not set(libraries).issubset(ABI):
        raise ValueError(f"Missing DEX or unrecognized ABI in {apk}")
    if missing := sorted(REQUIRED_ASSETS - payload.keys()):
        raise ValueError(f"Missing APK assets {missing}")
    for abi, entries in libraries.items():
        required = {"libgojni.so", "libsurfsave_content_block.so", "libc++_shared.so"} | COMMAND_LINE
        required |= {n for n in KIT if abi == "armeabi-v7a" or "_neon" not in n}
        if missing := sorted(required - entries.keys()):
            raise ValueError(f"{apk.name}/{abi} missing libraries {missing}")
    size = apk.stat().st_size
    sizes["container"] = size - sum(sizes.values())
    return {
        "apk": apk.name,
        "bytes": size,
        "compressedBytes": sizes,
        "bothFFmpegBytes": sizes["ytdlpFFmpeg"] + sizes["ffmpegKit"],
        "libraryBytesByAbi": libraries,
        "protectedSha256": payload,
        "artProfiles": profiles,
    }


def check_aar(report, aar, groups):
    """Confirm attribution by uncompressed bytes, including alternate ARMv7 NEON libraries."""
    expected = {key: value for key, value in report["protectedSha256"].items() if category(key) in groups}
    actual = {}
    with ZipFile(aar) as archive:
        for info in archive.infolist():
            if info.is_dir() or not info.filename.startswith("jni/"):
                continue
            name = "lib/" + info.filename.removeprefix("jni/")
            if name.split("/")[1] not in report["libraryBytesByAbi"]:
                continue
            if name in actual:
                raise ValueError(f"Duplicate library in {aar.name}: {name}")
            actual[name] = fingerprint(archive, info)
    if not expected or actual != expected:
        raise ValueError(f"APK and {aar.name} have different native libraries")
    return {"aar": aar.name, "verifiedEntries": len(expected)}


def library_links(apk, report, readelf):
    """List the direct FFmpeg dependencies of the two entry points using the local NDK."""
    result = {}
    with ZipFile(apk) as archive:
        for abi, libraries in sorted(report["libraryBytesByAbi"].items()):
            directory = "lib/" + abi + "/"
            with ZipFile(io.BytesIO(archive.read(directory + "libffmpeg.zip.so"))) as packed:
                cli_libs = {i.filename.rsplit("/", 1)[-1] for i in packed.infolist() if not i.is_dir()}
            links = {}
            names = ["libffmpeg.so", "libffprobe.so", "libffmpegkit.so"]
            if abi == "armeabi-v7a":
                names.append("libffmpegkit_armv7a_neon.so")
            for name in names:
                output = subprocess.check_output(
                    [str(readelf), "-d", "-"], input=archive.read(directory + name),
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                ).decode("utf-8")
                needed = re.findall(r"\(NEEDED\)\s+Shared library: \[([^\]]+)\]", output)
                media = {lib for lib in needed if lib.startswith(("libav", "libpostproc", "libsw"))}
                provided = cli_libs if name in COMMAND_LINE else libraries.keys()
                if not media or not media.issubset(provided):
                    raise ValueError(f"Unresolved FFmpeg dependencies in {abi}/{name}: {sorted(media - provided)}")
                links[name] = sorted(media)
            result[abi] = links
    return result


CRITICAL_XML = {
    "layout/activity_main", "layout/activity_player", "layout/activity_splash", "layout/fragment_browser",
    "layout/fragment_detected_videos_tab", "layout/fragment_web_tab", "layout/fragment_progress",
    "layout/fragment_settings", "layout/fragment_player", "layout/fragment_migration_center",
    "layout/surf_player_controller", "xml/provider_paths", "xml/backup_rules", "xml/data_extraction_rules",
}


def resource_contract(dump, manifest, files):
    """Resolve app resource references by name. Numeric IDs may differ between builds."""
    table = {}
    current = None
    xml_paths = {}
    for line in dump.splitlines():
        header = re.match(r"\s*resource (0x7f[0-9a-f]{6}) (\S+/\S+)", line)
        if header:
            resource_id, current = header.groups()
            if resource_id in table:
                raise ValueError(f"Duplicate resource ID {resource_id}")
            table[resource_id] = current
        elif current in CRITICAL_XML:
            path = re.search(r"\(file\) (\S+) type=XML", line)
            if path:
                xml_paths.setdefault(current, []).append(path[1])
    if missing := sorted(CRITICAL_XML - xml_paths.keys()):
        raise ValueError(f"Missing compiled resource definitions: {missing}")
    for paths in xml_paths.values():
        for path in paths:
            if not files.get(path):
                raise ValueError(f"Missing packaged XML: {path}")

    def resolve(match):
        key = match.group(1)
        if key not in table:
            raise ValueError(f"Missing manifest reference: {key}")
        return "@" + table[key]

    normalized = re.sub(r"@(0x7f[0-9a-f]{6})", resolve, manifest)
    normalized = re.sub(r" \(line=\d+\)", "", normalized)
    if "E: manifest" not in normalized or 'package="com.surfsave.browser"' not in normalized:
        raise ValueError("Unexpected Android manifest")
    return {"entries": len(table), "xmlNames": sorted(xml_paths),
            "normalizedManifestSha256": hashlib.sha256(normalized.encode("utf-8")).hexdigest()}


def resources(apk, aapt2):
    def dump(*args):
        return subprocess.check_output(
            [str(aapt2), "dump", *args], encoding="utf-8", errors="strict",
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )

    with ZipFile(apk) as archive:
        files = {i.filename: i.file_size for i in archive.infolist()}
    return resource_contract(dump("resources", apk), dump("xmltree", apk, "--file", "AndroidManifest.xml"), files)


def compare(reference, candidate):
    if bool(reference.get("artProfiles")) != bool(candidate.get("artProfiles")):
        raise ValueError("Changed presence of generated ART profiles")
    if "resources" in reference:
        for key in ("normalizedManifestSha256", "xmlNames"):
            if reference["resources"][key] != candidate["resources"][key]:
                raise ValueError(f"{candidate['apk']} changed {key}")
    keys = ("protectedSha256", "libraryBytesByAbi")
    for key in keys:
        if reference[key] != candidate[key]:
            raise ValueError(f"{candidate['apk']} changed {key}")
    return {
        "apkSavings": reference["bytes"] - candidate["bytes"],
        "entrySavings": {
            group: reference["compressedBytes"].get(group, 0) - candidate["compressedBytes"].get(group, 0)
            for group in sorted(reference["compressedBytes"].keys() | candidate["compressedBytes"].keys())
        },
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, nargs="+")
    parser.add_argument("--reference", type=Path, help="one APK of the same ABI without shrinking")
    parser.add_argument("--cli-aar", type=Path, help="optional local yt-dlp FFmpeg AAR")
    parser.add_argument("--kit-aar", type=Path, help="optional local FFmpegKit AAR including libc++")
    parser.add_argument("--readelf", type=Path, help="optional path to the local NDK llvm-readelf")
    parser.add_argument("--aapt2", type=Path, help="compare compiled manifest and check critical layouts and XML")
    args = parser.parse_args()
    base = inspect(args.reference) if args.reference else None
    if base and args.aapt2:
        base["resources"] = resources(args.reference, args.aapt2)
    reports = []
    for file in args.apk:
        info = inspect(file)
        if args.aapt2:
            info["resources"] = resources(file, args.aapt2)
        if args.readelf:
            info["ffmpegLinksByAbi"] = library_links(file, info, args.readelf)
        if args.cli_aar:
            info["cliSource"] = check_aar(info, args.cli_aar, {"ytdlpFFmpeg"})
        if args.kit_aar:
            info["kitSource"] = check_aar(info, args.kit_aar, {"ffmpegKit", "sharedCpp"})
        if base:
            info.update(compare(base, info))
        reports.append(info)
    print(json.dumps(reports, indent=2, sort_keys=True))
