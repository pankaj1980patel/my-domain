import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.mozilla.rust-android-gradle.rust-android")
}

android {
    namespace = "com.mydomain.android"
    compileSdk = 35
    ndkVersion = "30.0.14904198"

    defaultConfig {
        applicationId = "com.mydomain.android"
        minSdk = 24
        // Deliberately old (decided 2026-11-03): apps targeting 28 may still
        // switch Wi-Fi (blocked from target 29) and Bluetooth (blocked from
        // target 33) themselves, as Termux:API does. compileSdk stays new,
        // so newer APIs are still called (behind version checks). The cost:
        // no Play Store, which requires a recent target. See Sdk.kt.
        targetSdk = 28
        versionCode = 2
        versionName = "0.2.0"

        // Firebase ids for FCM, read from the gitignored
        // google-services-android.json (see Fcm.kt). Empty = FCM off.
        val fcm = firebaseIds(applicationId ?: "")
        buildConfigField("String", "FCM_APP_ID", "\"${fcm["app_id"]}\"")
        buildConfigField("String", "FCM_API_KEY", "\"${fcm["api_key"]}\"")
        buildConfigField("String", "FCM_PROJECT_ID", "\"${fcm["project_id"]}\"")
        buildConfigField("String", "FCM_SENDER_ID", "\"${fcm["sender_id"]}\"")
        buildConfigField("int", "TARGET_SDK", "$targetSdk")
    }

    // Release signing: the keystore and its password come from the
    // environment (MD_RELEASE_KEYSTORE, MD_RELEASE_KEYSTORE_PASSWORD,
    // MD_RELEASE_KEY_ALIAS), never from the repo. Without them a release
    // build is left unsigned. See docs/RELEASING.md.
    val releaseKeystore = System.getenv("MD_RELEASE_KEYSTORE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("MD_RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MD_RELEASE_KEY_ALIAS") ?: "my-domain"
                keyPassword = System.getenv("MD_RELEASE_KEYSTORE_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    // Two builds of the same app (same id, same signature):
    //  - sideload: the APK on GitHub Releases. Leaves out notification
    //    access and the Accessibility "phone helper", which Google Play
    //    Protect's enhanced fraud protection blocks outright in apps
    //    installed from a browser, chat app or file manager.
    //  - full: everything (src/full/AndroidManifest.xml), installed with
    //    adb or from a store. The default for local builds.
    // BuildConfig.SENSITIVE_SERVICES tells the code which (Flavor.kt).
    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            isDefault = true
            buildConfigField("boolean", "SENSITIVE_SERVICES", "true")
        }
        create("sideload") {
            dimension = "distribution"
            buildConfigField("boolean", "SENSITIVE_SERVICES", "false")
        }
    }

    buildTypes {
        release {
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
            // -Pmd.debugSigned=true: an optimized build for our own test
            // devices (the TV) signed with the local debug key, so it
            // installs over a debug build and keeps its data; never shipped.
            else if (project.findProperty("md.debugSigned") == "true") signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        // targetSdk 28 is on purpose (see defaultConfig).
        disable += setOf("ExpiredTargetSdkVersion", "OldTargetApi")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Kotlin bindings for the Rust core, generated from the compiled library
    // by `generateUniffiBindings` below.
    sourceSets {
        getByName("main").java.srcDir("build/generated/uniffi/kotlin")
        // The Help screen's topics, copied from the repo's docs/help by
        // `copyHelp` below (assets/help/*.md).
        getByName("main").assets.srcDir("build/generated/helpAssets")
    }
}

/**
 * Firebase ids from `google-services-android.json` (repo `apps/android/`, or
 * `app/google-services.json`). Prefers the client registered for this
 * package, else the first one: we initialise Firebase in code, so the
 * package name needn't match the way the google-services plugin demands.
 */
fun firebaseIds(pkg: String): Map<String, String> {
    val empty = mapOf("app_id" to "", "api_key" to "", "project_id" to "", "sender_id" to "")
    val file = listOf(rootProject.file("google-services-android.json"), file("google-services.json"))
        .firstOrNull { it.exists() } ?: return empty
    @Suppress("UNCHECKED_CAST")
    val root = JsonSlurper().parse(file) as Map<String, Any?>
    val info = root["project_info"] as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    val clients = root["client"] as List<Map<String, Any?>>
    fun pkgOf(c: Map<String, Any?>) =
        ((c["client_info"] as Map<*, *>)["android_client_info"] as Map<*, *>)["package_name"]
    val client = clients.firstOrNull { pkgOf(it) == pkg } ?: clients.firstOrNull() ?: return empty
    @Suppress("UNCHECKED_CAST")
    val keys = client["api_key"] as List<Map<String, Any?>>
    return mapOf(
        "app_id" to ((client["client_info"] as Map<*, *>)["mobilesdk_app_id"] as String),
        "api_key" to (keys.firstOrNull()?.get("current_key") as String? ?: ""),
        "project_id" to (info["project_id"] as String),
        "sender_id" to (info["project_number"] as String),
    )
}

// Locate the Rust toolchain. Android Studio's Gradle daemon often doesn't
// inherit your shell PATH (esp. when launched from the macOS Dock), so point
// at the rustup shims directly. Honors CARGO_HOME, else defaults to ~/.cargo.
// Override per-machine with -Prust.cargoBin=/path/to/cargo/bin if needed.
val cargoBin: String =
    (project.findProperty("rust.cargoBin") as String?)
        ?: System.getenv("CARGO_HOME")?.let { "$it/bin" }
        ?: "${System.getProperty("user.home")}/.cargo/bin"

// Build the Rust crate (../rust) into per-ABI .so files and bundle them.
cargo {
    module = "../rust"
    libname = "mydomain_net"
    // rust-android-gradle target names -> Android ABIs:
    //   arm64 -> arm64-v8a, x86_64 -> x86_64, arm -> armeabi-v7a, x86 -> x86
    // Override for quick device builds: -Prust.targets=arm64
    targets = (project.findProperty("rust.targets") as String?)?.split(",")
        ?: listOf("arm64", "x86_64", "arm", "x86")
    profile = "release"
    cargoCommand = "$cargoBin/cargo"
    rustcCommand = "$cargoBin/rustc"
    // The plugin's generated linker-wrapper.sh invokes `python`; modern macOS
    // only ships `python3`, so point it there (override with -Prust.python=...).
    pythonCommand = (project.findProperty("rust.python") as String?) ?: "python3"
    // The crate is a member of the repo-root Cargo workspace, so Cargo writes to
    // <repo>/target, not ../rust/target. rootDir = apps/android.
    targetDirectory = "${rootDir}/../../target"
    // libopus (mdcore's Opus audio, crate opusic-sys) is built from source by
    // cmake with the NDK's own toolchain file, which it finds through
    // ANDROID_NDK_HOME; ANDROID_PLATFORM is the oldest Android it targets.
    // Checked by building opusic-sys for all four ABIs with these two set.
    exec = { spec, _ ->
        spec.environment("ANDROID_NDK_HOME", android.ndkDirectory.absolutePath)
        spec.environment("ANDROID_PLATFORM", "android-${android.defaultConfig.minSdk}")
    }
}

// Make sure the Rust libs are built before Gradle packages the JNI libs, and
// never trust the merge's up-to-date check: on 2026-11-02 we found every APK
// for a day had shipped a stale (pre-QUIC) libmydomain_net.so because
// mergeDebugJniLibFolders kept reporting UP-TO-DATE. Re-merging is a cheap copy.
// Task names carry the flavor (mergeSideloadReleaseJniLibFolders, ...).
tasks.whenTaskAdded {
    if (name.matches(Regex("merge\\w*(Debug|Release)JniLibFolders"))) {
        dependsOn("cargoBuild")
        outputs.upToDateWhen { false }
    }
    if (name.matches(Regex("compile\\w*(Debug|Release)Kotlin"))) {
        dependsOn("generateUniffiBindings")
    }
    // Anything that reads the assets (merge, lint) after the help copy.
    if (name.endsWith("Assets") || name.startsWith("lint")) {
        dependsOn("copyHelp")
    }
}

// Help topics: one source for both apps, the repo's docs/help (Markdown
// with front matter; see core/HelpMarkdown.kt). Copied into the generated
// assets folder above on every build, so the phone and the desktop show the
// same text and nothing is copied by hand.
val copyHelp = tasks.register<Sync>("copyHelp") {
    from(rootProject.file("../../docs/help")) { include("*.md") }
    into(layout.buildDirectory.dir("generated/helpAssets/help"))
}
tasks.named("preBuild") { dependsOn(copyHelp) }

// Generate the Kotlin API (package com.mydomain.android.ffi) from the built
// arm64 library with UniFFI's library mode: the bindings always match the
// Rust that ships. See ADR-0003.
tasks.register<Exec>("generateUniffiBindings") {
    dependsOn("cargoBuild")
    val lib = "${rootDir}/../../target/aarch64-linux-android/release/libmydomain_net.so"
    val out = layout.buildDirectory.dir("generated/uniffi/kotlin").get().asFile
    workingDir = file("../rust")
    commandLine(
        "$cargoBin/cargo", "run", "-q", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", lib, "--language", "kotlin", "--out-dir", out.path,
    )
    inputs.file(lib)
    outputs.dir(out)
    // JNA lists a Structure's fields by reflection several times for every
    // one it makes, and each audio frame's callback makes several (the
    // buffers and the call status): ask once per class. A copy each time,
    // as JNA sorts the list it's handed.
    doLast {
        val kt = out.resolve("com/mydomain/android/ffi/mydomain_net.kt")
        var text = kt.readText()
        for (header in listOf("\nopen class RustBuffer : Structure() {\n", "\ninternal open class UniffiRustCallStatus : Structure() {\n")) {
            check(header in text) { "UniFFI's bindings changed: no '${header.trim()}'" }
            text = text.replace(
                header,
                header + "    override fun getFieldList(): MutableList<java.lang.reflect.Field> =\n" +
                    "        ArrayList(uniffiFields.getOrPut(javaClass) { super.getFieldList() })\n",
            )
        }
        kt.writeText(text + "\nprivate val uniffiFields = java.util.concurrent.ConcurrentHashMap<Class<*>, MutableList<java.lang.reflect.Field>>()\n")
    }
}


dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    // Material XML theme used by the activity (Theme.Material3.*).
    implementation("com.google.android.material:material:1.12.0")

    // UniFFI's generated Kotlin calls the Rust core through JNA.
    implementation("net.java.dev.jna:jna:5.14.0@aar")

    // FCM: signals wake this device without a server-held connection.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")

    // QR codes read from the camera on the sign-in screen (QrScanActivity):
    // ZXing's decoder only, pure Java, no Google Play services.
    implementation("com.google.zxing:core:3.5.3")

    // Shizuku (ADR-0006): radios switched with ADB-shell rights, no root.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Installs the baseline profile (src/main/baseline-prof.txt) at first run.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    testImplementation("junit:junit:4.13.2")
}
