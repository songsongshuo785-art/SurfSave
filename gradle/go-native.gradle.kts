import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

// Applied to :app. Keep the historical task names for local users and CI.
val execOps = project.serviceOf<ExecOperations>()
val prebuilt = extra["surfSaveSkipGo"] as Boolean
val windows = System.getProperty("os.name").startsWith("Windows")
val extraNdkVersion = extra["surfSaveNdkVersion"] as String
val ndkBin = extra["surfSaveNdkBin"] as DirectoryProperty
val offline = gradle.startParameter.isOffline
val inputsDir = file("src/main/go/builder")
val isolated = layout.buildDirectory.dir("generated/go")
val builder = isolated.map { it.dir("work/module") }
val xray = isolated.map { it.dir("work/xray") }
val xrayRepo = "https://github.com/2dust/AndroidLibXrayLite.git"
val xrayCommit = extra["surfSaveXrayRevision"] as String
val xrayHash = "b6a04a3f8393e27a8cdeed879235e79f71bc26cb82e1e598c1facd54b662bb6e"
val expectedGo = extra["surfSaveGoVersion"] as String
val toolReport = isolated.map { it.file("toolchain.txt") }

data class GoTarget(val abi: String, val go: String, val triple: String, val elfClass: Int, val machine: Int)
val targets = listOf(
    GoTarget("arm64-v8a", "arm64", "aarch64-linux-android", 2, 183),
    GoTarget("armeabi-v7a", "arm", "armv7a-linux-androideabi", 1, 40),
    GoTarget("x86_64", "amd64", "x86_64-linux-android", 2, 62),
    GoTarget("x86", "386", "i686-linux-android", 1, 3)
)

fun digest(path: File): String {
    val sha = MessageDigest.getInstance("SHA-256")
    path.inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            sha.update(buffer, 0, read)
        }
    }
    return sha.digest().joinToString("") { "%02x".format(it) }
}

fun checkLibrary(path: File, target: GoTarget) {
    check(path.isFile && path.length() > 65536) { "Missing or truncated Go library: $path" }
    val b = path.inputStream().use { it.readNBytes(20) }
    check(b.size == 20 && b.sliceArray(0..3).contentEquals(byteArrayOf(127, 69, 76, 70)) &&
        b[4].toInt() == target.elfClass && b[5].toInt() == 1 &&
        b[16].toInt() == 3 && b[17].toInt() == 0 &&
        (b[18].toInt() and 255) == target.machine && b[19].toInt() == 0
    ) { "Invalid ELF shared object for ${target.abi}: $path" }
}

val verifyPrebuilt = tasks.register("verifyPrebuiltGoLibraries") {
    group = "verification"
    val pins = rootProject.file("gradle/go-prebuilt.sha256")
    val jni = file("src/main/jniLibs")
    inputs.file(pins)
    inputs.dir(jni)
    doLast {
        val known = pins.readLines(Charsets.UTF_8).filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split(' ') }.groupBy { it[0] }
        val expectedFiles = targets.map { target -> "${target.abi}/libgojni.so" }.toSet()
        val goFiles = jni.walkTopDown().filter { it.isFile && it.name == "libgojni.so" }
            .map { it.relativeTo(jni).invariantSeparatorsPath }.toSet()
        check(goFiles == expectedFiles) { "Expected one prebuilt Go library per ABI, found $goFiles" }
        val actual = targets.associate { target ->
            val lib = jni.resolve("${target.abi}/libgojni.so")
            checkLibrary(lib, target)
            target.abi to digest(lib)
        }
        val source = known.entries.singleOrNull { (_, rows) ->
            rows.size == actual.size && rows.associate { it[1] to it[2] } == actual
        } ?: throw GradleException("Unknown or mixed prebuilt Go libraries. Check gradle/go-prebuilt.sha256 and all four ABIs.")
        logger.lifecycle("Verified complete Go prebuilt set: ${source.key}")
    }
}

// Defer resolution until a source task runs. Skip and bundle builds need no Go installation.
val goBinary by lazy {
    val explicit = providers.gradleProperty("GO_EXECUTABLE").orNull
        ?: providers.environmentVariable("GO_EXECUTABLE").orNull
    val executable = if (explicit != null) {
        check(explicit.isNotBlank()) { "Empty GO_EXECUTABLE" }
        rootProject.file(explicit)
    } else {
        val name = if (windows) "go.exe" else "go"
        System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
            .filter { it.isNotBlank() }.map { File(it.trim('"'), name) }
            .firstOrNull { it.isFile && it.canExecute() }
            ?: throw GradleException("Go not found on PATH. Set GO_EXECUTABLE or use -PSKIP_GO_BUILD=true.")
    }
    check(executable.isFile && executable.canExecute()) { "Invalid GO_EXECUTABLE: $executable" }
    executable.absolutePath
}

val goEnv = mapOf("GOWORK" to "off", "GOTOOLCHAIN" to "local", "GOFLAGS" to "")
fun goOutput(vararg args: String): String {
    val out = ByteArrayOutputStream()
    execOps.exec {
        workingDir(projectDir)
        commandLine(goBinary, *args)
        environment(goEnv)
        standardOutput = out
    }
    return out.toString(Charsets.UTF_8.name()).trim()
}

val verifyTool = tasks.register("verifyGoToolchain") {
    group = "verification"
    outputs.file(toolReport)
    outputs.upToDateWhen { false }
    onlyIf { !prebuilt }
    doLast {
        val actual = goOutput("env", "GOVERSION")
        fun parseVersion(value: String): List<Int> =
            Regex("""go(\d+)\.(\d+)\.(\d+)""").matchEntire(value)?.groupValues?.drop(1)?.map(String::toInt)
                ?: error("Unexpected Go toolchain: $value")
        val version = parseVersion(actual)
        val minimum = parseVersion(expectedGo)
        val delta = version.zip(minimum).firstOrNull { (a, b) -> a != b }
        check(delta == null || delta.first > delta.second) {
            "$expectedGo or later is required, got $actual"
        }
        if (actual != expectedGo) logger.warn("Development Go: $actual. Release requires $expectedGo.")
        logger.lifecycle("Go toolchain $actual at $goBinary (GOTOOLCHAIN=local)")
        toolReport.get().asFile.writeText("$actual\n$goBinary\n$xrayCommit\n", Charsets.UTF_8)
    }
}

val releasePolicy = tasks.register("verifyReleaseGoToolchain") {
    group = "verification"
    if (!prebuilt) dependsOn(verifyTool)
    doLast {
        check(!prebuilt) { "Release requires Go source builds; SKIP_GO_BUILD is not allowed." }
        val actual = toolReport.get().asFile.readLines(Charsets.UTF_8).first()
        check(actual == expectedGo) { "Release requires $expectedGo, found $actual at $goBinary" }
    }
}
tasks.matching { it.name in setOf("preReleaseBuild", "mergeReleaseJniLibFolders") }
    .configureEach { dependsOn(releasePolicy) }

fun gitAt(dir: File, vararg args: String): String {
    val out = ByteArrayOutputStream()
    execOps.exec {
        workingDir(dir)
        commandLine("git", *args)
        environment("GIT_TERMINAL_PROMPT", "0")
        standardOutput = out
    }
    return out.toString(Charsets.UTF_8.name()).trim()
}

val cloneXray = tasks.register("cloneV2raySource") {
    group = "Go Setup"
    dependsOn(verifyTool)
    mustRunAfter(releasePolicy)
    onlyIf { !prebuilt && !offline }
    doLast {
        val dir = xray.get().asFile
        if (!dir.resolve(".git").isDirectory) {
            check(!dir.exists() || dir.listFiles()?.isEmpty() == true) {
                "Unrecognized Xray checkout in $dir. Inspect it or use another build directory."
            }
            dir.mkdirs()
            gitAt(dir, "init", "--quiet")
            gitAt(dir, "config", "core.autocrlf", "false")
            gitAt(dir, "remote", "add", "origin", xrayRepo)
        }
        check(gitAt(dir, "remote", "get-url", "origin") == xrayRepo) { "Unexpected Xray remote in $dir" }
        check(gitAt(dir, "status", "--porcelain").isEmpty()) { "Modified Xray source in $dir" }
        if (gitAt(dir, "rev-list", "--all", "--max-count=1").isEmpty() ||
            gitAt(dir, "rev-parse", "HEAD") != xrayCommit) {
            gitAt(dir, "fetch", "--depth=1", "origin", xrayCommit)
            gitAt(dir, "switch", "--detach", xrayCommit)
        }
        check(gitAt(dir, "rev-parse", "HEAD") == xrayCommit) { "Incorrect Xray revision in $dir" }
    }
}

val vendor = tasks.register("vendorGoDependencies") {
    group = "Go Setup"
    dependsOn(cloneXray)
    onlyIf { !prebuilt }
    inputs.dir(inputsDir)
    inputs.file(toolReport)
    inputs.property("offline", offline)
    inputs.property("xrayCommit", xrayCommit)
    inputs.property("xrayHash", xrayHash)
    outputs.dir(builder)
    doLast {
        val work = builder.get().asFile
        project.sync {
            from(inputsDir)
            if (!offline) exclude("vendor/**")
            into(work)
        }
        if (!offline) {
            val proxy = providers.gradleProperty("GO_PROXY").orNull ?: System.getenv("GO_PROXY")
                ?: System.getenv("GOPROXY") ?: "https://goproxy.cn,https://proxy.golang.org,direct"
            fun runGo(vararg args: String) {
                execOps.exec {
                    workingDir(work)
                    commandLine(goBinary, *args)
                    environment(goEnv)
                    environment("GOPROXY", proxy)
                }
            }
            runGo("mod", "edit", "-replace=github.com/2dust/AndroidLibXrayLite=../xray")
            runGo("mod", "tidy")
            runGo("mod", "vendor")
        }
        // Both modes use the same replacement path. Refuse unreviewed changes from go mod tidy.
        for (name in listOf("go.mod", "go.sum", "vendor/modules.txt")) {
            val expected = inputsDir.resolve(name).readText(Charsets.UTF_8)
                .replace("\r\n", "\n").replace("../../../../../build/v2ray/src", "../xray")
            val output = work.resolve(name)
            if (offline) output.writeText(expected, Charsets.UTF_8)
            check(output.readText(Charsets.UTF_8).replace("\r\n", "\n") == expected) {
                "Generated $name differs from pinned Go dependencies. Review the module and vendor together."
            }
        }
        val source = work.resolve("vendor/github.com/2dust/AndroidLibXrayLite/libv2ray_main.go")
        // The tracked Windows vendor snapshot uses CRLF, upstream Git uses LF.
        // Normalize the isolated copy only, then compare to the pinned upstream blob.
        val text = source.readText(Charsets.UTF_8)
        if ("\r\n" in text) source.writeText(text.replace("\r\n", "\n"), Charsets.UTF_8)
        check(digest(source) == xrayHash) { "Xray vendor does not match $xrayCommit" }
    }
}

val prepare = tasks.register("prepareGoBuild") {
    group = "Go Setup"
    dependsOn(vendor)
    onlyIf { !prebuilt }
}
val copyAll = tasks.register("copyAllGoSharedLibs") {
    group = "Go Build"
    onlyIf { !prebuilt }
}

targets.forEach { target ->
    val result = isolated.map { it.file("obj/${target.abi}/libgojni.so") }
    val compile = tasks.register("buildGoSharedLib_${target.abi}") {
        group = "Go Build"
        dependsOn(prepare)
        onlyIf { !prebuilt }
        inputs.dir(builder)
        inputs.file(toolReport)
        inputs.property("target", target.triple)
        inputs.property("ndk", extraNdkVersion)
        inputs.property("ndkBin", ndkBin.map { it.asFile.absolutePath })
        outputs.file(result)
        doLast {
            val tools = ndkBin.get().asFile
            val compiler = tools.resolve(if (windows) "clang.exe" else "clang")
            check(compiler.isFile) { "Missing NDK compiler: $compiler" }
            val file = result.get().asFile
            file.parentFile.mkdirs()
            execOps.exec {
                workingDir(builder.get().asFile)
                environment(goEnv)
                environment("CGO_ENABLED", "1")
                environment("GOOS", "android")
                environment("GOARCH", target.go)
                environment("CC", "\"${compiler.invariantSeparatorsPath}\" --target=${target.triple}21")
                environment("CGO_LDFLAGS", "-llog -Wl,-z,max-page-size=16384")
                commandLine(goBinary, "build", "-mod=vendor", "-buildvcs=false",
                    "-buildmode=c-shared", "-trimpath", "-ldflags", "-s -w -buildid=",
                    "-o", file.absolutePath, ".")
            }
            checkLibrary(file, target)
            val actual = toolReport.get().asFile.readLines(Charsets.UTF_8).first()
            check(goOutput("version", "-m", file.absolutePath).lineSequence().first().endsWith(": $actual")) {
                "Embedded Go version mismatch for ${target.abi}"
            }
            logger.lifecycle("Go ${target.abi} $actual sha256=${digest(file)}")
        }
    }
    val stage = tasks.register<Sync>("copyGoSharedLib_${target.abi}") {
        group = "Go Build"
        dependsOn(compile)
        onlyIf { !prebuilt }
        from(result)
        into(isolated.map { it.dir("jniLibs/${target.abi}") })
    }
    copyAll.configure { dependsOn(stage) }
}
tasks.register("buildAllGoLibraries") {
    group = "Go Build"
    dependsOn(if (prebuilt) verifyPrebuilt else copyAll)
}
tasks.matching { it.name == "preBuild" || it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(if (prebuilt) verifyPrebuilt else copyAll) }
