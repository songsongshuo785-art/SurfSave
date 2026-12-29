import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// A native bundle is an internal build input. It never participates in release promotion.
val bundleArg = providers.gradleProperty("NATIVE_BUNDLE").orNull
val trustedDigest = providers.gradleProperty("NATIVE_BUNDLE_SHA256").orNull?.lowercase()
val skipGo = extra["surfSaveSkipGo"] as Boolean
val ndkVersion = extra["surfSaveNdkVersion"] as String
val sdk = extra["surfSaveMinSdk"] as String
val goVersion = extra["surfSaveGoVersion"] as String
val xrayRevision = extra["surfSaveXrayRevision"] as String
val rustVersion = Regex("""(?m)^channel\s*=\s*"([0-9.]+)"\s*$""")
    .find(rootProject.file("rust-toolchain.toml").readText(Charsets.UTF_8))!!.groupValues[1]
val execOps = project.serviceOf<ExecOperations>()
val crate = file("src/main/rust/contentblock")
val rules = file("src/main/assets/contentblock")
val engine = "adblock-rust-0.13.3"
val abiMachines = mapOf("arm64-v8a" to (2 to 183), "armeabi-v7a" to (1 to 40),
    "x86" to (1 to 3), "x86_64" to (2 to 62))
val libraries = listOf("libgojni.so", "libsurfsave_content_block.so")
val snapshots = mapOf("full" to "engine-full.dat", "contextFree" to "engine-context-free.dat")
val payload = abiMachines.keys.flatMap { abi -> libraries.map { "jniLibs/$abi/$it" } } +
    (snapshots.values + "engine-manifest.json").map { "assets/contentblock/$it" }
val toolchain = mapOf("go" to goVersion, "rustc" to rustVersion, "cargo" to rustVersion,
    "ndk" to ndkVersion, "minSdk" to sdk, "xray" to xrayRevision, "engine" to engine)
val nativeInputs = listOf(
    "app/src/main/go/builder", "app/src/main/rust/contentblock/src",
    "app/src/main/rust/contentblock/Cargo.lock", "app/src/main/rust/contentblock/Cargo.toml",
    "app/src/main/assets/contentblock", "rust-toolchain.toml",
    "gradle/go-native.gradle.kts", "gradle/rust-contentblock.gradle.kts"
)
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun sha(input: ByteArray) = MessageDigest.getInstance("SHA-256").digest(input).hex()
fun sha(input: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    input.inputStream().buffered().use { stream ->
        val block = ByteArray(64 * 1024)
        while (true) {
            val n = stream.read(block)
            if (n < 0) break
            hash.update(block, 0, n)
        }
    }
    return hash.digest().hex()
}
fun json(input: File) = JsonSlurper().parse(input, "UTF-8") as? Map<*, *>
    ?: error("Expected a JSON object: ${input.name}")

// A UI-only revision can consume the same native inputs, also from a Git-free source archive.
fun nativeFingerprint(): String {
    val root = rootProject.projectDir
    val files = nativeInputs.flatMap { path ->
        val input = root.resolve(path)
        check(input.exists()) { "Missing native input: $path" }
        input.walkTopDown().onEnter {
            check(!Files.isSymbolicLink(it.toPath())) { "Linked native directory: $it" }
            true
        }.filter { it.isFile }.toList()
    }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }
    val normalized = buildString {
        for (f in files) {
            check(!Files.isSymbolicLink(f.toPath())) { "Linked native input: $f" }
            val bytes = f.readBytes()
            val content = if (13.toByte() in bytes && 0.toByte() !in bytes) {
                val text = bytes.toString(Charsets.UTF_8)
                if (text.toByteArray(Charsets.UTF_8).contentEquals(bytes))
                    text.replace("\r\n", "\n").toByteArray(Charsets.UTF_8) else bytes
            } else bytes
            append(sha(content)).append("  ").append(f.relativeTo(root).invariantSeparatorsPath).append('\n')
        }
    }
    return sha(normalized.toByteArray(Charsets.UTF_8))
}

fun validateRules(files: Map<String, File>) {
    val source = rules.resolve("manifest.json")
    val meta = json(source)
    val built = json(files.getValue("assets/contentblock/engine-manifest.json"))
    check(listOf(meta, built).all { it["schemaVersion"] == 1 && it["engineVersion"] == engine }) {
        "Wrong snapshot schema or engine"
    }
    check(built["sourceManifestSha256"] == sha(source).uppercase()) { "Wrong rules manifest" }
    val sources = meta["sources"] as List<*>
    val ids = listOf("easylist", "easyprivacy", "surfsave")
    check(sources.size == ids.size) { "Unexpected rule sources" }
    val ordered = ids.mapIndexed { i, id ->
        val row = sources[i] as Map<*, *>
        val src = rules.resolve("$id.txt")
        val digest = sha(src).uppercase()
        check(row["id"] == id && row["asset"] == "contentblock/$id.txt" &&
            row["sha256"] == digest && row["bytes"].toString() == src.length().toString()) {
            "Rule source mismatch: $id"
        }
        "$id:$digest"
    }.joinToString(",")
    val key = sha("schema=1\nengine=$engine\nsources=$ordered".toByteArray(Charsets.UTF_8)).uppercase()
    check(built["cacheKey"] == key) { "Rule cache key mismatch" }
    snapshots.forEach { (mode, name) ->
        val entry = built[mode] as Map<*, *>
        val file = files.getValue("assets/contentblock/$name")
        check(entry["asset"] == "contentblock/$name" &&
            entry["bytes"].toString() == file.length().toString() &&
            entry["sha256"] == sha(file).uppercase()) { "Snapshot mismatch: $name" }
    }
}

fun verifyPayload(files: Map<String, File>): Map<String, Map<String, Any>> {
    val info = files.mapValues { (name, file) ->
        check(file.isFile && !Files.isSymbolicLink(file.toPath()) &&
            file.length() in entryRange(name)) { "Invalid native payload: $name" }
        if (name.endsWith(".so")) {
            val (bits, machine) = abiMachines.getValue(name.split('/')[1])
            val b = file.inputStream().use { it.readNBytes(20) }
            check(b.size == 20 && b.sliceArray(0..3).contentEquals(byteArrayOf(127, 69, 76, 70)) &&
                b[4].toInt() == bits && b[5].toInt() == 1 && b[6].toInt() == 1 &&
                b[16].toInt() == 3 && b[17].toInt() == 0 &&
                (b[18].toInt() and 255) == machine && b[19].toInt() == 0) { "ELF ABI mismatch: $name" }
        }
        mapOf("bytes" to file.length(), "sha256" to sha(file))
    }
    validateRules(files)
    return info
}

fun entryRange(name: String): LongRange = when {
    name.endsWith(".json") -> 1L..65536L
    name.endsWith("libgojni.so") -> 65536L..(64L shl 20)
    else -> 65536L..(32L shl 20)
}

fun verifyBundle(zip: File, digest: String, dir: File) {
    check(zip.isFile && sha(zip) == digest) { "Native bundle SHA-256 mismatch" }
    val allowed = payload + "manifest.json"
    ZipFile(zip, Charsets.UTF_8).use { archive ->
        check(archive.size() == allowed.size &&
            archive.entries().asSequence().map { it.name }.toSet() == allowed.toSet()) {
            "Unexpected, missing or duplicate native bundle entries"
        }
        // Only literal names from the allowlist are used as paths, never names supplied by the ZIP.
        for (name in allowed) {
            val entry = archive.getEntry(name)
            check(!entry.isDirectory && entry.size in entryRange(name)) { "Invalid entry size: $name" }
            val target = dir.resolve(name)
            target.parentFile.mkdirs()
            archive.getInputStream(entry).use { input ->
                target.outputStream().buffered().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var bytes = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        bytes += n
                        check(bytes <= entry.size) { "Invalid expanded size: $name" }
                        output.write(buf, 0, n)
                    }
                    check(bytes == entry.size) { "Truncated entry: $name" }
                }
            }
        }
    }
    val manifest = json(dir.resolve("manifest.json"))
    check(manifest["schemaVersion"] == 1 &&
        manifest["sourceRevision"].toString().matches(Regex("[0-9a-f]{40}")) &&
        manifest["inputsSha256"] == nativeFingerprint()) { "Incompatible native source revision or inputs" }
    check(manifest["toolchain"] == toolchain) { "Native toolchain mismatch" }
    val inventory = manifest["files"] as Map<*, *>
    check(inventory.keys == payload.toSet()) { "Incorrect native bundle inventory" }
    val info = verifyPayload(payload.associateWith { dir.resolve(it) })
    info.forEach { (name, actual) ->
        val expected = inventory[name] as Map<*, *>
        check(expected["bytes"].toString() == actual["bytes"].toString() &&
            expected["sha256"] == actual["sha256"]) { "Payload hash or size mismatch: $name" }
    }
    logger.lifecycle("Verified native bundle $digest from ${manifest["sourceRevision"]}")
}

fun capture(vararg argv: String): String {
    val result = ByteArrayOutputStream()
    execOps.exec {
        workingDir(rootProject.projectDir)
        commandLine(*argv)
        standardOutput = result
    }
    return result.toString(Charsets.UTF_8).trim()
}

val bundleOutput = layout.buildDirectory.dir("outputs/native-bundle")
tasks.register("exportNativeBundle") {
    group = "distribution"
    description = "Builds the pinned offline Go, Rust and rules bundle for internal development."
    if (bundleArg == null && !skipGo) {
        dependsOn("verifyReleaseGoToolchain", "buildAllGoLibraries", "verifyRustContentBlock")
    }
    outputs.dir(bundleOutput)
    outputs.upToDateWhen { false }
    doLast {
        check(bundleArg == null && !skipGo) { "Native export requires full source builds" }
        val status = capture("git", "status", "--porcelain", "--untracked-files=all", "--",
            *nativeInputs.toTypedArray(), "app/build.gradle.kts", "gradle/native-bundle.gradle.kts",
            "gradle/libs.versions.toml")
        check(status.isEmpty()) { "Commit native inputs before exporting a bundle:\n$status" }
        val revision = capture("git", "rev-parse", "HEAD")
        val cargo = project.extra["surfSaveCargo"] as String
        val rustc = System.getenv("RUSTC") ?: "rustc"
        check(capture(cargo, "--version").split(' ').getOrNull(1) == rustVersion &&
            capture(rustc, "--version").split(' ').getOrNull(1) == rustVersion) {
            "Native export requires Cargo and rustc $rustVersion"
        }
        val generated = layout.buildDirectory.dir("generated").get().asFile
        val tools = (project.extra["surfSaveNdkBin"] as DirectoryProperty).get().asFile
        val strip = tools.resolve(if (System.getProperty("os.name").startsWith("Windows"))
            "llvm-strip.exe" else "llvm-strip")
        val files = payload.associateWith { name ->
            if (name.endsWith("libgojni.so")) generated.resolve("go/$name")
            else {
                val input = generated.resolve("contentblock/$name")
                if (!name.endsWith(".so")) input else {
                    // Match AGP's strip step so an offline machine can package the same bytes.
                    val output = temporaryDir.resolve(name)
                    output.parentFile.mkdirs()
                    execOps.exec { commandLine(strip, "--strip-unneeded", "-o", output, input) }
                    output
                }
            }
        }
        val manifest = linkedMapOf("schemaVersion" to 1, "sourceRevision" to revision,
            "inputsSha256" to nativeFingerprint(), "toolchain" to toolchain, "files" to verifyPayload(files))
        val metadata = temporaryDir.resolve("manifest.json")
        metadata.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)) + "\n", Charsets.UTF_8)
        val archive = temporaryDir.resolve("native-bundle.zip")
        ZipOutputStream(archive.outputStream().buffered(), Charsets.UTF_8).use { out ->
            for ((name, input) in files + ("manifest.json" to metadata)) {
                out.putNextEntry(ZipEntry(name).apply { time = 0L })
                input.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        val hash = sha(archive)
        val destination = bundleOutput.get().asFile.resolve("surfsave-native-${revision.take(12)}.zip")
        archive.copyTo(destination, overwrite = true)
        destination.resolveSibling("${destination.name}.sha256")
            .writeText("$hash  ${destination.name}\n", Charsets.UTF_8)
        logger.lifecycle("Native bundle: $destination\nSHA-256: $hash")
    }
}

if (bundleArg != null) {
    val input = rootProject.file(requireNotNull(bundleArg))
    val bundled = layout.buildDirectory.dir("generated/native-bundle")
    val prepare = tasks.register("verifyNativeBundle") {
        group = "verification"
        inputs.file(input)
        inputs.property("sha256", trustedDigest!!)
        outputs.dir(bundled)
        // Always recheck the archive, current native inputs and staged outputs.
        outputs.upToDateWhen { false }
        doLast {
            val staging = Files.createTempDirectory(temporaryDir.toPath(), "checked-").toFile()
            try {
                val archive = input.copyTo(staging.resolve("checked.zip"))
                val files = staging.resolve("payload")
                verifyBundle(archive, requireNotNull(trustedDigest), files)
                project.sync {
                    from(files)
                    include(payload)
                    into(bundled)
                }
            } finally {
                project.delete(staging)
            }
        }
    }
    tasks.matching {
        it.name == "preBuild" || it.name.endsWith("JniLibFolders") ||
            (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
            it.name.contains("lint", ignoreCase = true)
    }.configureEach { dependsOn(prepare) }
    val reject = tasks.register("rejectReleaseNativeBundle") {
        doLast { error("Release requires native source builds. Remove NATIVE_BUNDLE.") }
    }
    tasks.matching { it.name in setOf("preReleaseBuild", "mergeReleaseJniLibFolders") }
        .configureEach { dependsOn(reject) }
    prepare.configure { mustRunAfter(reject) }
}
