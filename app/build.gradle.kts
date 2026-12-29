import com.android.build.api.variant.FilterConfiguration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.allopen)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.coveralls)
    kotlin("kapt")
    id("jacoco")
}

// Keep normal artifacts in app/build. Review/CI callers may opt into an isolated directory
// inside the repository when a previously shared APK is still held open by Windows.
providers.gradleProperty("SURFSAVE_APP_BUILD_DIR").orNull
    ?.trim()
    ?.takeIf(String::isNotEmpty)
    ?.let { configuredPath ->
        val repositoryRoot = rootProject.projectDir.canonicalFile.toPath()
        val allowedRoot = repositoryRoot.resolve("build").normalize()
        val candidate = rootProject.file(configuredPath).canonicalFile.toPath()
        require(candidate.startsWith(allowedRoot) && candidate != allowedRoot) {
            "SURFSAVE_APP_BUILD_DIR must be a child of the repository build directory"
        }
        layout.buildDirectory.set(candidate.toFile())
    }

// =========================================================================
// KOTLIN & DEPENDENCY CONFIGURATIONS
// =========================================================================

configurations.configureEach {
    resolutionStrategy {
        force(libs.kotlin.stdlib)
    }
}

kotlin {
    jvmToolchain(libs.versions.jvmToolchain.get().toInt())
}

allOpen {
    annotation("com.myAllVideoBrowser.OpenForTesting")
}

jacoco {
    version = "0.8.1"
}

// =========================================================================
// BUILD CONFIGURATION VARIABLES
// =========================================================================

val splitApks = System.getenv("SPLITS_INCLUDE")?.toBoolean() ?: true
val skipGoBuild = (project.findProperty("SKIP_GO_BUILD")?.toString()
    ?: System.getenv("SKIP_GO_BUILD"))
    ?.toBoolean() ?: false
val nativeBundle = providers.gradleProperty("NATIVE_BUNDLE").orNull
val bundleSha = providers.gradleProperty("NATIVE_BUNDLE_SHA256").orNull
val useNativeBundle = nativeBundle != null
require(!useNativeBundle || (!nativeBundle.isNullOrBlank() && !skipGoBuild)) {
    "Specify a non-empty NATIVE_BUNDLE without SKIP_GO_BUILD"
}
require(if (useNativeBundle) bundleSha?.matches(Regex("[A-Fa-f0-9]{64}")) == true else bundleSha == null) {
    "NATIVE_BUNDLE and a trusted NATIVE_BUNDLE_SHA256 must be supplied together"
}
val abiFilterList = (project.findProperty("ABI_FILTERS") as? String ?: "").split(';')
// Release version codes share the epoch-second range used by diagnostic builds. Before
// publishing a tag, this value must be greater than every APK distributed so far; ABI
// split offsets 0..4 are added below. v0.8.35 stays above every diagnostic build
// distributed so far (peak 1_792_000_009) and above the release commit timestamp
// that release-candidate.yml compares against.
val baseVersionCode = 1_795_000_000
val baseVersionName = "0.8.35"
val exportStamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
val abiCodes = mapOf(
    "armeabi-v7a" to 1,
    "arm64-v8a" to 2,
    "x86" to 3,
    "x86_64" to 4
)
val androidVersionCodeLimit = 2_100_000_000L
val maxAbiVersionCodeOffset = abiCodes.values.maxOrNull()?.toLong() ?: 0L
val highestReleaseVersionCode = baseVersionCode.toLong() + maxAbiVersionCodeOffset
val diagnosticVersionCodeFloor = highestReleaseVersionCode + 1L
val requestedTestBuildVersionCode = (project.findProperty("TEST_BUILD_CODE")?.toString()
    ?: System.getenv("TEST_BUILD_CODE"))?.toLongOrNull()
    ?: (System.currentTimeMillis() / 1000)
// Diagnostic 默认继续使用秒级时间戳；若当前 Release 使用了领先于时间戳的固定
// versionCode，则至少从全部 Release 分包的最高值之后开始，避免 Android 判定为降级。
val testBuildVersionCodeLong = maxOf(requestedTestBuildVersionCode, diagnosticVersionCodeFloor)
require(highestReleaseVersionCode <= androidVersionCodeLimit) {
    "Release versionCode $highestReleaseVersionCode exceeds Android limit $androidVersionCodeLimit"
}
require(testBuildVersionCodeLong + maxAbiVersionCodeOffset <= androidVersionCodeLimit) {
    "Diagnostic versionCode ${testBuildVersionCodeLong + maxAbiVersionCodeOffset} " +
        "exceeds Android limit $androidVersionCodeLimit"
}
val testBuildVersionCode = testBuildVersionCodeLong.toInt()
val testVersionName = (project.findProperty("TEST_VERSION_NAME")?.toString()
    ?: System.getenv("TEST_VERSION_NAME"))
    ?: baseVersionName

// =========================================================================
// ANDROID CONFIGURATION
// =========================================================================

android {
    namespace = "com.myAllVideoBrowser"
    compileSdk = libs.versions.targetSdk.get().toInt()
    testBuildType = "diagnostic"
    ndkVersion = libs.versions.ndk.get()

    // Compile Options
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }

    // Dependencies Info
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    // Packaging Options
    packaging {
        resources {
            excludes += listOf(
                "mozilla/public-suffix-list.txt",
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/NOTICE.txt",
                "META-INF/notice.txt",
                "META-INF/ASL2.0"
            )
        }
        jniLibs {
            useLegacyPackaging = true
            if (useNativeBundle) keepDebugSymbols += "**/libsurfsave_content_block.so"
            keepDebugSymbols += listOf(
                "**/libffmpeg.zip.so",
                "**/libpython.zip.so",
                "**/libffmpeg.so",
                "**/libffprobe.so",
                "**/libgojni.so",
                "**/libpython.so",
                "**/libqjs.so"
            )
        }
    }

    // Signing Configurations
    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "keystore.jks")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    // Default Config
    defaultConfig {
        applicationId = "com.surfsave.browser"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = baseVersionCode
        versionName = baseVersionName
        buildConfigField("String", "MIGRATION_ROLE", "\"new_identity\"")
        buildConfigField("boolean", "MIGRATION_EXPORT_ENABLED", "true")
        buildConfigField("boolean", "MIGRATION_IMPORT_ENABLED", "true")
        buildConfigField("String", "MIGRATION_COMPANION_PACKAGE", "\"com.myAllVideoBrowser\"")

        if (splitApks) {
            splits {
                abi {
                    isEnable = true
                    reset()
                    include("x86", "x86_64", "armeabi-v7a", "arm64-v8a")
                    isUniversalApk = true
                }
            }
        } else {
            ndk {
                abiFilters.addAll(abiFilterList)
            }
        }
    }

    // Build Types
    buildTypes {
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
            enableUnitTestCoverage = false
            enableAndroidTestCoverage = false
            signingConfig?.enableV1Signing = true
            signingConfig?.enableV2Signing = true
        }
        create("diagnostic") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
        }
        release {
            enableUnitTestCoverage = false
            enableAndroidTestCoverage = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Data Binding & Build Features
    dataBinding {
        enable = true
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    // Test Options
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    // Android Components - Version Code Adjustment
    androidComponents {
        onVariants(selector().all()) { variant ->
            variant.outputs.forEach { output ->
                val name = if (splitApks) {
                    output.filters.find {
                        it.filterType == FilterConfiguration.FilterType.ABI
                    }?.identifier
                } else {
                    abiFilterList.getOrNull(0)
                }

                val abiCode = abiCodes[name] ?: 0
                val variantBaseVersionCode = if (variant.buildType == "release") {
                    baseVersionCode
                } else {
                    testBuildVersionCode
                }

                output.versionCode.set(variantBaseVersionCode + abiCode)
                if (variant.buildType != "release") {
                    output.versionName.set(testVersionName)
                }
            }
        }
    }

    // Lint Options
    lint {
        abortOnError = true
        disable += setOf(
            // Version upgrades are handled as explicit migration tasks because several
            // catalog pins are tied to build compatibility or WebView runtime stability.
            "AndroidGradlePluginVersion",
            "GradleDependency",
            "NewerVersionAvailable"
        )
    }

    // Source Sets
    sourceSets {
        getByName("main") {
            // Replace the default source root so a generated library can never shadow a tracked one.
            if (useNativeBundle) {
                val bundle = layout.buildDirectory.dir("generated/native-bundle")
                jniLibs.setSrcDirs(listOf(bundle.map { it.dir("jniLibs") }))
                assets.srcDir(bundle.map { it.dir("assets") })
            } else {
                val goJni = if (skipGoBuild) file("src/main/jniLibs")
                    else layout.buildDirectory.dir("generated/go/jniLibs").get().asFile
                jniLibs.setSrcDirs(listOf(goJni, layout.buildDirectory.dir("generated/contentblock/jniLibs")))
                assets.srcDir(layout.buildDirectory.dir("generated/contentblock/assets"))
            }
        }
    }
}

val verifyDiagnosticVersionCodePolicy = tasks.register("verifyDiagnosticVersionCodePolicy") {
    group = "verification"
    description = "Verifies that every Diagnostic APK can upgrade every current Release split."

    doLast {
        val lowestDiagnosticVersionCode = testBuildVersionCode.toLong()
        val highestDiagnosticVersionCode = lowestDiagnosticVersionCode + maxAbiVersionCodeOffset

        check(lowestDiagnosticVersionCode > highestReleaseVersionCode) {
            "Lowest Diagnostic versionCode $lowestDiagnosticVersionCode must be greater than " +
                "highest Release versionCode $highestReleaseVersionCode"
        }
        check(highestDiagnosticVersionCode <= androidVersionCodeLimit) {
            "Highest Diagnostic versionCode $highestDiagnosticVersionCode exceeds " +
                "Android limit $androidVersionCodeLimit"
        }

        logger.lifecycle(
            "Version code policy verified: releaseMax=$highestReleaseVersionCode " +
                "diagnosticBase=$lowestDiagnosticVersionCode diagnosticMax=$highestDiagnosticVersionCode"
        )
    }
}

tasks.matching { it.name == "preDiagnosticBuild" }.configureEach {
    dependsOn(verifyDiagnosticVersionCodePolicy)
}

tasks.register("exportDiagnosticApks") {
    group = "distribution"
    description = "Exports INTERNAL diagnostic APKs. These are not release-candidate test artifacts."
    if (!useNativeBundle) dependsOn("assembleDiagnostic")

    val exportRoot = layout.buildDirectory.dir("outputs/share-apks")
    outputs.dir(exportRoot)
    outputs.upToDateWhen { false }

    doLast {
        if (skipGoBuild || useNativeBundle) {
            throw GradleException(
                "exportDiagnosticApks requires native source builds. Remove SKIP_GO_BUILD and NATIVE_BUNDLE."
            )
        }

        val exportDir = exportRoot.get().asFile.resolve(exportStamp)
        exportDir.mkdirs()

        val sourceDir = layout.buildDirectory.dir("outputs/apk/diagnostic").get().asFile
        val apkFiles = sourceDir.walkTopDown()
            .filter { file ->
                file.isFile &&
                    file.extension.equals("apk", ignoreCase = true)
            }
            .toList()

        if (apkFiles.isEmpty()) {
            throw GradleException("No diagnostic APKs found in ${sourceDir.absolutePath}")
        }

        apkFiles.forEach { apkFile ->
            val abi = when {
                apkFile.name.contains("arm64-v8a") -> "arm64-v8a"
                apkFile.name.contains("armeabi-v7a") -> "armeabi-v7a"
                apkFile.name.contains("x86_64") -> "x86_64"
                apkFile.name.contains("x86") -> "x86"
                apkFile.name.contains("universal") -> "universal"
                else -> "unknown"
            }
            val shortAbi = when (abi) {
                "arm64-v8a" -> "arm64"
                "armeabi-v7a" -> "armv7"
                else -> abi
            }
            val exportName = "SurfSave-$testVersionName-$shortAbi-INTERNAL-DIAGNOSTIC.apk"
            val requiredEntries = when (abi) {
                "universal" -> abiCodes.keys.flatMap {
                    listOf(
                        "lib/$it/libgojni.so",
                        "lib/$it/libsurfsave_content_block.so"
                    )
                }
                "unknown" -> emptyList()
                else -> listOf(
                    "lib/$abi/libgojni.so",
                    "lib/$abi/libsurfsave_content_block.so"
                )
            }

            if (requiredEntries.isEmpty()) {
                throw GradleException("Cannot determine APK ABI for ${apkFile.name}")
            }

            ZipFile(apkFile).use { apkZip ->
                val missingEntries = requiredEntries.filter { apkZip.getEntry(it) == null }
                if (missingEntries.isNotEmpty()) {
                    throw GradleException(
                        "${apkFile.name} is missing required native library entries: ${missingEntries.joinToString()}"
                    )
                }
            }

            apkFile.copyTo(exportDir.resolve(exportName), overwrite = true)
        }

        logger.lifecycle("Exported INTERNAL diagnostic APKs to: ${exportDir.absolutePath}")
        logger.lifecycle("Do not use these APKs for release acceptance or user distribution.")
        logger.lifecycle("Use scripts/Build-ReleaseCandidate.ps1 to obtain the signed user-test APK.")
        logger.lifecycle("Diagnostic versionName=$testVersionName baseVersionCode=$testBuildVersionCode")
    }
}

tasks.matching {
    it.name.contains("Diagnostic", ignoreCase = true) &&
        (
            it.name.startsWith("process") ||
                it.name.startsWith("package")
            )
}.configureEach {
    inputs.property("phoneTestBuildStamp", exportStamp)
    inputs.property("phoneTestBuildVersionCode", testBuildVersionCode)
}

// =========================================================================
// DEPENDENCIES
// =========================================================================

dependencies {
    println("\n📦 Resolving Dependencies...")

    // Core Android Libraries
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.constraintlayout)
    implementation(libs.recyclerview)
    implementation(libs.swiperefreshlayout)
    implementation(libs.webkit)
    implementation(libs.coreKtx)
    implementation(libs.coreSplashscreen)
    implementation(libs.legacySupportV4)

    // Kotlin
    implementation(libs.kotlin.stdlib)

    // Coroutines & Work Manager
    implementation(libs.workRuntimeKtx)
    implementation(libs.workRxjava3)
    implementation(libs.workMultiprocess)
    implementation(libs.fragmentKtx)
    implementation(libs.concurrentFuturesKtx)

    // Lifecycle Components
    implementation(libs.lifecycleExtensions)
    implementation(libs.lifecycleCommonJava8)
    implementation(libs.lifecycleLivedata)
    implementation(libs.lifecycleViewmodel)

    // Room Database
    implementation(libs.roomRuntime)
    implementation(libs.roomKtx)
    implementation(libs.roomRxjava3)
    implementation(libs.roomGuava)
    ksp(libs.roomCompiler)

    // Dagger 2 - Dependency Injection
    implementation(libs.daggerRuntime)
    implementation(libs.daggerAndroid)
    implementation(libs.daggerAndroidSupport)
    ksp(libs.daggerCompiler)
    ksp(libs.daggerAndroidProcessor)

    // Network - OkHttp & Retrofit
    implementation(libs.okHttpRuntime)
    implementation(libs.okHttpLogging)
    implementation(libs.retrofitRuntime)
    implementation(libs.retrofitGson)
    implementation(libs.retrofitRxjava3)
    implementation(libs.persistentCookieJar)

    // RxJava 3
    implementation(libs.rxjava3)
    implementation(libs.rxandroid3)

    // Media & Video Processing
    implementation(libs.youtubedl)
    implementation(libs.youtubedl.ffmpeg)
    implementation(libs.ffmpegKit)
    implementation(libs.media3Exoplayer)
    implementation(libs.media3ExoplayerDash)
    implementation(libs.media3ExoplayerHls)
    implementation(libs.media3ExoplayerRtsp)
    implementation(libs.media3Ui)
    implementation(libs.media3Extractor)
    implementation(libs.media3Database)
    implementation(libs.media3Decoder)
    implementation(libs.media3Datasource)
    implementation(libs.media3Common)
    implementation(libs.media3DatasourceOkhttp)

    // Image Loading
    implementation(libs.glideRuntime)

    // Utilities
    implementation(libs.kotlinxSerializationJson)
    implementation(libs.kotlinxSerializationCore)
    implementation(libs.mlkitTranslate)
    implementation(libs.mlkitLanguageId)
    implementation(libs.jsoup)
    implementation(libs.timeago)

    // Desugar for Java 8+ APIs
    coreLibraryDesugaring(libs.desugarJdk)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockitoCore)
    testImplementation(libs.mockitoKotlin)
    testImplementation(libs.okHttpMockWebServer)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.testRunner)
    androidTestImplementation(libs.mockitoAndroid)
    androidTestImplementation(libs.espressoCore)
    androidTestImplementation(libs.espressoIntents)

    println("✓ Dependencies resolved\n")
}

// =========================================================================
// KSP CONFIGURATION
// =========================================================================

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.expandProjection", "true")
}

// KSP drops a generated .java when its annotated type moves. If the same project cache
// has served multiple output roots, Gradle can lose ownership of the old javac output.
// A changed source set must invalidate javac, even if only the package changed.
tasks.withType<JavaCompile>().configureEach {
    val buildRoot = layout.buildDirectory
    val kspSources = providers.provider {
        val root = buildRoot.dir("generated/ksp").get().asFile
        source.files.asSequence()
            .filter { it.extension == "java" && it.startsWith(root) }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
            .toList()
    }
    inputs.property("kspJavaSourcePaths", kspSources)
    doFirst {
        val current = kspSources.get().map { it.substringAfter("/java/").removeSuffix(".java") }.toSet()
        val classes = destinationDirectory.get().asFile.canonicalFile
        if (current.isEmpty() || !classes.isDirectory) return@doFirst
        val intermediates = buildRoot.dir("intermediates/javac").get().asFile.canonicalFile
        check(classes.startsWith(intermediates) && classes != intermediates) {
            "Unexpected Java compile output: $classes"
        }
        // A full recompile alone leaves files Gradle considers unowned. Only retire
        // Dagger-generated classes whose corresponding source is no longer present.
        val byType = classes.walkTopDown().filter { it.isFile && it.extension == "class" }
            .groupBy { it.relativeTo(classes).invariantSeparatorsPath.removeSuffix(".class").substringBefore('$') }
        for ((type, outputs) in byType) {
            if (type in current) continue
            val outer = outputs.firstOrNull { '$' !in it.name } ?: continue
            if ("Ldagger/internal/DaggerGenerated;" !in outer.readBytes().toString(Charsets.UTF_8)) continue
            logger.lifecycle("Retiring obsolete Dagger output: $type")
            outputs.forEach { output ->
                check(output.canonicalFile.startsWith(classes) && output.delete()) {
                    "Could not retire obsolete Dagger output: $output"
                }
            }
        }
    }
}

// =========================================================================
// COVERALLS CONFIGURATION
// =========================================================================

tasks.named("coveralls") {
    dependsOn("check")
    onlyIf { System.getenv("COVERALLS_REPO_TOKEN") != null }
}

// =========================================================================
// NDK PATH DETECTION & VALIDATION
// =========================================================================

fun findNdkPath(): String {
    val envVar = System.getenv("ANDROID_NDK_HOME") ?: System.getenv("ANDROID_NDK_ROOT")
    if (!envVar.isNullOrEmpty()) {
        println("✓ Found NDK path in environment variable: $envVar")
        return envVar
    }

    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        val properties = Properties()
        localPropertiesFile.inputStream().use { properties.load(it) }
        val sdkDir = properties.getProperty("sdk.dir")
        if (sdkDir != null) {
            val sideBySideNdk = file("${sdkDir}/ndk/${libs.versions.ndk.get()}")
            if (sideBySideNdk.exists()) {
                println("Found NDK path from sdk.dir and ndkVersion: ${sideBySideNdk.absolutePath}")
                return sideBySideNdk.absolutePath
            }
        }

        val propVar = properties.getProperty("ndk.dir")
        if (propVar != null) {
            println("✓ Found NDK path in local.properties: $propVar")
            return propVar
        }
    }

    throw GradleException(
        "✗ NDK path not found. Please define one of:\n" +
        "  1. Environment: ANDROID_NDK_HOME or ANDROID_NDK_ROOT\n" +
        "  2. Property: ndk.dir in local.properties"
    )
}

fun validateNdkPath(ndkPath: String): String {
    val prebuiltToolchainsDir = file("${ndkPath}/toolchains/llvm/prebuilt")

    if (!prebuiltToolchainsDir.exists()) {
        throw GradleException(
            "✗ NDK toolchains prebuilt directory not found at: ${prebuiltToolchainsDir}\n" +
            "  Verify your NDK installation and configuration."
        )
    }

    val prebuiltChildren = prebuiltToolchainsDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
    if (prebuiltChildren.isEmpty()) {
        throw GradleException("✗ No prebuilt toolchain directory found under ${prebuiltToolchainsDir}")
    }

    val ndkPrebuiltFolder = (prebuiltChildren.find { it.name.contains("darwin") } ?: prebuiltChildren[0]).name
    println("✓ Using NDK prebuilt folder: $ndkPrebuiltFolder")
    return ndkPrebuiltFolder
}

extra["surfSaveSkipGo"] = skipGoBuild
extra["surfSaveGoVersion"] = "go" + libs.versions.goVersion.get()
extra["surfSaveXrayRevision"] = libs.versions.xrayRevision.get()
extra["surfSaveNdkVersion"] = libs.versions.ndk.get()
val nativeToolchainBin = objects.directoryProperty().apply {
    set(layout.dir(providers.provider {
        val ndk = findNdkPath()
        val revision = Properties().apply {
            File("$ndk/source.properties").reader(Charsets.UTF_8).use { load(it) }
        }.getProperty("Pkg.Revision")
        check(revision == libs.versions.ndk.get()) { "Expected NDK ${libs.versions.ndk.get()}, found $revision" }
        File("$ndk/toolchains/llvm/prebuilt/${validateNdkPath(ndk)}/bin")
    }))
    finalizeValueOnRead()
}
extra["surfSaveNdkBin"] = nativeToolchainBin
extra["surfSaveMinSdk"] = libs.versions.minSdk.get()
if (!useNativeBundle) {
    apply(from = rootProject.file("gradle/go-native.gradle.kts"))
    apply(from = rootProject.file("gradle/rust-contentblock.gradle.kts"))
}
apply(from = rootProject.file("gradle/native-bundle.gradle.kts"))
