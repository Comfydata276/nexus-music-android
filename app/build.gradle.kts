import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/**
 * The shared core: the Windows app's own code for what every app on an account must do
 * identically, compiled into a library the app carries (`native/`, docs/DESIGN.md "The
 * shared core"). **Every build of the app builds it first, and none can leave it out**:
 *
 * - `buildCore` runs `native/build`, which compiles the library for the two kinds of device
 *   and for this machine (the unit tests load that one). Gradle runs it again whenever
 *   anything it is made from has changed, and the build fails if it fails.
 * - What it makes is the app's `jniLibs`, and the tests' library path.
 * - `assemble` then opens the APK it made and fails unless the library is in it for both.
 */
/** The app's own version, when a build is not given one (see defaultConfig). */
val APP_VERSION = "0.9.0"

/** The versionCode of a version of three plain numbers (see defaultConfig); anything else is
 *  refused, so a build can never be made that the updater would compare wrongly. */
fun versionCodeOf(version: String): Int {
    val parts = Regex("""^(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$""").matchEntire(version)?.groupValues?.drop(1)?.map(String::toInt)
        ?: throw GradleException("The version is three plain numbers, each below 1000 (0.9.1), not \"$version\": the updater compares versions so, and its versionCode is made from them.")
    val (major, minor, patch) = parts
    // (Android's limit is 2,100,000,000: major 2100 would pass it; below 1000 it never does.)
    return major * 1_000_000 + minor * 1_000 + patch
}

/** The updater (update/) is in the build unless -PnexusUpdater=false (see defaultConfig). */
val updaterOn = providers.gradleProperty("nexusUpdater").map { it != "false" }.orElse(true)

val coreAbis = listOf("arm64-v8a", "x86_64")
val coreOut = layout.buildDirectory.dir("core")
val coreLocal = providers.environmentVariable("NEXUS_CORE_LOCAL").orElse("")
/** Set when rustc goes through the shared compile cache (scripts/dx; empty without it). */
val compileCache = providers.environmentVariable("RUSTC_WRAPPER").orElse("")
val compiledThroughCache = "RUSTC_WRAPPER is set: the shared core of a release build is compiled without the shared compile cache. scripts/dx leaves it off for any release task; or set NEXUS_SCCACHE=0."
val buildCore = tasks.register<Exec>("buildCore") {
    description = "Builds the shared core (native/) for the phone, the emulator and this machine."
    val crate = rootProject.layout.projectDirectory.dir("native")
    inputs.files(crate.file("Cargo.toml"), crate.file("Cargo.lock"), crate.file("build"))
    // (Which Rust it is built with is the image's: a change there builds it again.)
    inputs.file(rootProject.layout.projectDirectory.file("docker/build.Dockerfile"))
    inputs.dir(crate.dir("src"))
    // (Working on the core and the phone at once: the core as it lies, see native/build.)
    inputs.property("local", coreLocal)
    if (coreLocal.get().isNotEmpty()) inputs.dir(coreLocal.get())
    // (Through the shared compile cache or not: native/build keeps the two apart, and a build
    // without it is never the other's, up to date.)
    inputs.property("compileCache", compileCache)
    outputs.dir(coreOut.map { it.dir("jniLibs") })
    outputs.dir(coreOut.map { it.dir("host") })
    commandLine(crate.file("build").asFile.path, coreOut.get().asFile.path)
}

android {
    namespace = "org.medianexus.music"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "org.medianexus.music"
        minSdk = 31
        targetSdk = 37
        // Three plain numbers, as Windows' versions (P41): a build is given its own from the
        // command line (-PversionName=0.9.1; scripts/release-beta does), else the app's own.
        // **versionCode is computed from it**, never kept apart: major x 1,000,000 + minor x
        // 1,000 + patch, so it rises whenever the version does (0.9.0 is 9000, above every
        // build before the updater; 0.8.0-test10 was 25). The updater checks a downloaded
        // APK's code against the same sum of the version it was offered as.
        val version = providers.gradleProperty("versionName").orNull ?: APP_VERSION
        versionName = version
        versionCode = versionCodeOf(version)
        // The app carries a library of its own, compiled for these two kinds of processor
        // and no other (see "The shared core", below): an arm64 phone, and the x86_64
        // emulators. Naming them here leaves every other kind out of the APK altogether,
        // so that a 32-bit phone is told the app is not for it when it tries to install,
        // instead of installing an app that cannot load its library.
        //
        // The x86_64 library is in the release APK too, though no phone uses it (751 KB of
        // it, uncompressed): so that the build that ships is the very build that was car
        // checked and measured on the emulators, not one made differently for release.
        ndk {
            abiFilters += coreAbis
        }
    }

    signingConfigs {
        val handed = file("/signing/signing.properties")
        if (handed.isFile) {
            val props = Properties().apply { handed.inputStream().use { load(it) } }
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    val live = providers.gradleProperty("nexusLive").map { it == "true" }.orElse(true)
    defaultConfig.buildConfigField("boolean", "NEXUS_LIVE", live.get().toString())
    // One-host linking (design D2 5.6): off unless -PnexusOneHost=true; off is test7 exactly.
    val oneHost = providers.gradleProperty("nexusOneHost").map { it == "true" }.orElse(false)
    defaultConfig.buildConfigField("boolean", "NEXUS_ONE_HOST", oneHost.get().toString())
    // Joining a Jam (JAM-P2): held shut, off unless -PnexusJamGuest=true, until all of it is
    // accepted. scripts/release-beta knows no way to turn it on.
    val jamGuest = providers.gradleProperty("nexusJamGuest").map { it == "true" }.orElse(false)
    defaultConfig.buildConfigField("boolean", "NEXUS_JAM_GUEST", jamGuest.get().toString())
    defaultConfig.manifestPlaceholders["jamGuest"] = jamGuest.get().toString()
    // The app's own updater (P41, update/): ON unless -PnexusUpdater=false, which leaves it
    // out altogether, its two permissions and its receiver with it (src/updater/, added to
    // the manifest only when on): a copy for the Play Store, which allows no app that updates
    // itself, is built so.
    defaultConfig.buildConfigField("boolean", "NEXUS_UPDATER", updaterOn.get().toString())
    // A beta (a GitHub pre-release, scripts/release-beta) is built with -PnexusChannel=beta:
    // its updater starts on the Beta channel, as otherwise it could never be updated.
    val channel = providers.gradleProperty("nexusChannel").orElse("stable").get()
    if (channel != "stable" && channel != "beta") throw GradleException("nexusChannel is stable or beta, not $channel.")
    defaultConfig.buildConfigField("boolean", "NEXUS_PRERELEASE", (channel == "beta").toString())

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // The project's own key when it has been handed to the build (scripts/dx does so
            // only when asked, with NEXUS_SIGN=1); the debug key otherwise, so that anyone
            // can build and the test rig can install over its own builds. A phone only takes
            // an update signed with the key the installed app was signed with.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        // The walk kit's car record build (K1): -PnexusMinifiedDebug=true gives the debug type
        // the release's R8 renaming and shrinking and takes its debuggable flag off, so the
        // car record is read as a release writes it, while the debug sources (the rig's car
        // stand-in) are kept. Only the debug type changes: the release type, and so every
        // published build, is the same with or without it.
        if (providers.gradleProperty("nexusMinifiedDebug").orNull == "true") {
            debug {
                isMinifyEnabled = true
                isShrinkResources = true
                isDebuggable = false
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // The JVM tests cover code that doesn't touch Android; this keeps a stray call into
        // the framework (a log line, say) from failing them.
        unitTests.isReturnDefaultValues = true
        // The tests that are about Media3's own behaviour (its cache, its media sources, its
        // player) run its real classes on Robolectric's copy of Android, with the app's
        // manifest and resources.
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        abortOnError = true
        checkDependencies = false
    }
}

// A build against a core that isn't the pinned commit is for working on the two at once: it
// is never the one that ships. Refused before anything of a release is put together,
// whichever task was asked for (an APK, a bundle, or only the packaging of one).
val refuseLocalCoreInARelease = tasks.register("refuseLocalCoreInARelease") {
    val local = coreLocal
    val cached = compileCache
    val cachedSaid = compiledThroughCache
    doLast {
        if (local.get().isNotEmpty()) throw GradleException("NEXUS_CORE_LOCAL is set: a release build is made from the core at its pinned commit, never from a copy as it lies. Unset it.")
        // What ships is compiled without the shared compile cache (PL1).
        if (cached.get().isNotEmpty()) throw GradleException(cachedSaid)
    }
}
buildCore.configure { mustRunAfter(refuseLocalCoreInARelease) }

// The shared core, into every build (see buildCore, above).
android.sourceSets.getByName("main").jniLibs.directories.add(coreOut.get().dir("jniLibs").asFile.path)
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) dependsOn(buildCore)
    if (Regex("(merge|strip|package|bundle|sign|assemble)[A-Za-z]*Release[A-Za-z]*").matches(name)) dependsOn(refuseLocalCoreInARelease)
}
// The JVM tests' network guard (P41; src/testGuard): no test may reach the network, GitHub
// above all (a test run once spent the owner's GitHub allowance). A resolver of the JVM's own
// refuses every name but localhost before any connection, and writes each attempt down; the test
// task fails at its end, naming what tried. On the unit tests' classpath only, never in the app.
val netGuardClasses = layout.buildDirectory.dir("netguard/classes")
val compileNetGuard = tasks.register<JavaCompile>("compileNetGuard") {
    source = fileTree("src/testGuard/java")
    destinationDirectory.set(netGuardClasses)
    classpath = files()
    options.release.set(21)
}
// Robolectric's Android, fetched by Gradle with the build's other dependencies and handed to
// the tests on disk (Robolectric offline): the test JVM itself reaches no network at all. (It
// used to fetch these two jars from Maven Central on every run.)
// (One configuration each: they are versions of one module, which one configuration would
// resolve to the highest alone.)
val robolectricAndroidVersions = listOf("12-robolectric-7732740-i7", "15-robolectric-14663667-2-i7", "17-robolectric-16653203-i7")
val robolectricJarFiles = files(robolectricAndroidVersions.map { version ->
    configurations.create("robolectricAndroid${version.substringBefore('-')}") { isTransitive = false }.also { config ->
        dependencies.add(config.name, "org.robolectric:android-all-instrumented:$version")
    }.incoming.artifactView {}.files
})
val robolectricJars = tasks.register<Copy>("robolectricJars") {
    from(robolectricJarFiles)
    into(layout.buildDirectory.dir("robolectric-jars"))
}

// (On the test JVM's boot class path: the JVM finds resolvers there, not in the class loader
// Gradle runs the tests in.)
val netGuardJar = tasks.register<Jar>("netGuardJar") {
    from(compileNetGuard)
    from("src/testGuard/resources")
    destinationDirectory.set(layout.buildDirectory.dir("netguard"))
    archiveFileName.set("netguard.jar")
}
tasks.withType<Test>().configureEach {
    // Test classes run side by side in this many test processes (PL1): most of the suite's time
    // is tests waiting, not working, and this machine has 12 processors. Measured on afc8ae44
    // with the switch on: 1 process 13 to 15 min, 2 8m35s, 3 9m46s, 4 7m24s, all 2,230 tests
    // passed, the container's peak 4.4 GiB at most. -PnexusTestForks=1 runs them one after another.
    maxParallelForks = providers.gradleProperty("nexusTestForks").map { it.toInt() }.orElse(4).get()
    val clocks = providers.gradleProperty("nexusTestClocks").orElse("fast").get()
    require(clocks == "fast" || clocks == "original") { "-PnexusTestClocks must be fast or original" }
    systemProperty("nexus.test.clocks", clocks)
    doFirst { logger.lifecycle("Nexus test clocks = $clocks") }
    // The tests' own files on a RAM disk, where the container has one (scripts/dx makes it when
    // NEXUS_TEST_TMP_SIZE is set; the gate sets it): everything Robolectric and TemporaryFolder
    // write goes under java.io.tmpdir. On the machine's shared disk every file the app syncs
    // waits for whatever else the machine is writing, and a step of NeverWaitsTest that does
    // 100 ms of work took over a second, 0 ms of it waiting for a processor, the threads it
    // waited on all in fsync (PL4). About 240 MB at most for the whole suite.
    providers.environmentVariable("NEXUS_TEST_TMP").orNull?.let { systemProperty("java.io.tmpdir", it) }
    dependsOn(netGuardJar, robolectricJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-jars").get().asFile.path)
    val guardJar = layout.buildDirectory.file("netguard/netguard.jar").get().asFile
    jvmArgs("-Xbootclasspath/a:${guardJar.path}")
    val guardLog = layout.buildDirectory.file("netguard/$name.log").get().asFile
    systemProperty("nexus.netguard.log", guardLog.path)
    // The app booted by a JVM test makes no updater (update/Updates.kt): it would ask GitHub.
    systemProperty("nexus.updater.off", "1")
    doFirst { guardLog.parentFile.mkdirs(); guardLog.delete() }
    doLast {
        if (guardLog.isFile && guardLog.length() > 0) {
            val tried = guardLog.readLines()
            throw GradleException("${tried.size} attempt(s) to reach the network from the JVM tests, refused (app/src/testGuard):\n" + tried.groupingBy { it }.eachCount().entries.joinToString("\n") { "${it.value} x ${it.key}" })
        }
    }
    // The release build's unit tests are the ones about the release build alone
    // (src/testRelease/): `:app:testReleaseUnitTest` runs exactly them (the gate's and
    // scripts/release-beta's proof that a release build can point its updater nowhere but GitHub).
    // And that joining a Jam is held shut in it (NEXUS_JAM_GUEST).
    if (name == "testReleaseUnitTest") {
        filter.includeTestsMatching("org.medianexus.music.update.ReleaseChecksGitHubTest")
        filter.includeTestsMatching("org.medianexus.music.jam.ReleaseHasNoJamTest")
    }
    dependsOn(buildCore)
    // The library the tests load is what they test: a change to it (native/src, or the
    // commit of the Windows repository it is pinned to) runs them again. Handed over only
    // as a path, it was no input of theirs, and after such a change Gradle said the tests
    // were up to date, or took their last results from its cache.
    inputs.dir(coreOut.map { it.dir("host") }).withPropertyName("sharedCoreForThisMachine").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("java.library.path", coreOut.get().dir("host").asFile.path)
    // The JVM has no Android Keystore: the app's own graph, made by Robolectric, seals with a box
    // that needs none (a debug build only: `App.boxForTheJvm`).
    systemProperty("nexus.unsealed", "1")
}
androidComponents {
    // The release build's own unit tests exist (src/testRelease/: that a release build's updater
    // can be pointed nowhere but GitHub), run by name: `:app:testReleaseUnitTest --tests ...`.
    beforeVariants(selector().withBuildType("release")) { builder ->
        builder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
    onVariants { variant ->
        val named = variant.name.replaceFirstChar { it.uppercase() }
        // The updater's permissions and receiver (src/updater/AndroidManifest.xml) are in the
        // manifest only when the updater is in the build; and every build checks its merged
        // manifest says so, either way (a Play Store copy must have neither permission).
        val updater = updaterOn.get()
        if (updater) variant.sources.manifests.addStaticManifestFile(layout.projectDirectory.file("src/updater/AndroidManifest.xml").asFile.path)
        val merged = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.MERGED_MANIFEST)
        val variantName = variant.name
        val switchChecked = tasks.register("check${named}UpdaterSwitch") {
            description = "Fails unless the merged manifest has the updater's permissions exactly when the updater is in the build."
            inputs.file(merged)
            inputs.property("updater", updater)
            doLast {
                val text = merged.get().asFile.readText()
                for (permission in listOf("android.permission.REQUEST_INSTALL_PACKAGES", "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION")) {
                    val has = text.contains("\"$permission\"")
                    if (has != updater) throw GradleException(if (updater) "The updater is on but the manifest lacks $permission." else "The updater is switched out (-PnexusUpdater=false) but the manifest still has $permission.")
                }
                println("$variantName: updater ${if (updater) "ON, its two permissions in the manifest" else "OUT, neither of its permissions in the manifest"}")
            }
        }
        tasks.configureEach { if (name == "assemble$named") dependsOn(switchChecked) }
        // And in a shrunk build, the code: the installer's session is in the dex exactly when the
        // updater is in the build (review of P41, LATER 10: a Play Store copy has none of it).
        if (variant.buildType == "release") {
            val apkDir = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)
            val dexChecked = tasks.register("check${named}UpdaterCode") {
                description = "Fails unless the APK's dex uses PackageInstaller sessions exactly when the updater is in the build."
                inputs.dir(apkDir)
                inputs.property("updater", updater)
                doLast {
                    val needle = "Landroid/content/pm/PackageInstaller\$Session;".toByteArray()
                    for (apk in apkDir.get().asFile.listFiles { f -> f.extension == "apk" }.orEmpty()) {
                        val found = ZipFile(apk).use { zip ->
                            zip.entries().asSequence().filter { it.name.matches(Regex("classes\\d*\\.dex")) }.any { entry ->
                                val bytes = zip.getInputStream(entry).readBytes()
                                (0..bytes.size - needle.size).any { i -> needle.indices.all { bytes[i + it] == needle[it] } }
                            }
                        }
                        if (found != updater) throw GradleException("${apk.name}: PackageInstaller\$Session is ${if (found) "in" else "not in"} the dex, but the updater is ${if (updater) "in" else "out of"} the build.")
                        println("$variantName: PackageInstaller\$Session ${if (found) "in" else "nowhere in"} the dex (updater ${if (updater) "ON" else "OUT"})")
                    }
                }
            }
            tasks.configureEach {
                if (name == "assemble$named") dependsOn(dexChecked)
                // (An APK packaged by its own task, without assemble, is checked after it.)
                if (name == "package$named") finalizedBy(dexChecked)
            }
            // The same of the bundle (review of P41, round 2, M7): every release artifact.
            val bundleFile = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.BUNDLE)
            val bundleChecked = tasks.register("check${named}UpdaterCodeInBundle") {
                description = "Fails unless the bundle's dex uses PackageInstaller sessions exactly when the updater is in the build."
                inputs.file(bundleFile)
                inputs.property("updater", updater)
                doLast {
                    val needle = "Landroid/content/pm/PackageInstaller\$Session;".toByteArray()
                    val bundle = bundleFile.get().asFile
                    val found = ZipFile(bundle).use { zip ->
                        zip.entries().asSequence().filter { it.name.matches(Regex("[^/]+/dex/classes\\d*\\.dex")) }.any { entry ->
                            val bytes = zip.getInputStream(entry).readBytes()
                            (0..bytes.size - needle.size).any { i -> needle.indices.all { bytes[i + it] == needle[it] } }
                        }
                    }
                    if (found != updater) throw GradleException("${bundle.name}: PackageInstaller\$Session is ${if (found) "in" else "not in"} the dex, but the updater is ${if (updater) "in" else "out of"} the build.")
                    println("$variantName bundle: PackageInstaller\$Session ${if (found) "in" else "nowhere in"} the dex (updater ${if (updater) "ON" else "OUT"})")
                }
            }
            tasks.configureEach { if (name == "bundle$named") dependsOn(bundleChecked) }
        }
        val apks = variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK)
        val abis = coreAbis
        val release = variant.buildType == "release"
        val local = coreLocal
        val cached = compileCache
        val cachedSaid = compiledThroughCache
        val carries = tasks.register("check${named}CarriesCore") {
            description = "Fails unless the APK just built has the shared core in it."
            inputs.dir(apks)
            doLast {
                // A build against a core that isn't the pinned commit is for working on
                // the two at once: it is never the one that ships.
                if (release && local.get().isNotEmpty()) throw GradleException("NEXUS_CORE_LOCAL is set: a release build is made from the core at its pinned commit, never from a copy as it lies. Unset it.")
                if (release && cached.get().isNotEmpty()) throw GradleException(cachedSaid)
                val built = apks.get().asFile.listFiles { file -> file.extension == "apk" }.orEmpty()
                if (built.isEmpty()) throw GradleException("No APK was built in ${apks.get().asFile}.")
                for (apk in built) {
                    ZipFile(apk).use { zip ->
                        for (abi in abis) {
                            val entry = zip.getEntry("lib/$abi/libnexus_core_android.so")
                            if (entry == null || entry.size < 100_000) {
                                throw GradleException("${apk.name} does not carry the shared core for $abi. It must: the app cannot run without it. (native/build makes it; see app/build.gradle.kts.)")
                            }
                        }
                        val others = zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") }.map { it.split('/')[1] }.toSet() - abis.toSet()
                        if (others.isNotEmpty()) throw GradleException("${apk.name} holds libraries for $others, where the shared core is not built: such a device would install an app it cannot run.")
                    }
                }
            }
        }
        tasks.configureEach { if (name == "assemble$named") dependsOn(carries) }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)
    // Already brought in by the two above; named because the app uses them directly (the
    // player's data sources, and the kept songs' index).
    implementation(libs.media3.common)
    implementation(libs.media3.datasource)
    implementation(libs.media3.database)
    implementation(libs.okhttp)
    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.guava)
    implementation(libs.coil.compose)
    // The app's own back stack: Navigation 3 draws it and runs predictive back.
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.coroutines.test)
    // Test only, never in the app: Android itself on the JVM, and Media3's own test kit (a
    // clock the player can be run against, stand-in decoders), so that what Media3 really
    // does with our data source and queue is what is tested, not a guess at it.
    testImplementation(libs.robolectric)
    testImplementation(libs.media3.test.utils)
    testImplementation(libs.media3.test.utils.robolectric)
}
