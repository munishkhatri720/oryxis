import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The ABIs to build the Rust engine for: every phone is arm64, and
// x86_64 is the emulator's. `-Poryxis.abis=arm64-v8a` builds one.
val abis = providers.gradleProperty("oryxis.abis").getOrElse("arm64-v8a,x86_64").split(",")
val workspace: File = rootDir.parentFile
val ndk = "28.2.13676358"

// The device tests run on the debug build. `-Poryxis.testBuildType=release`
// runs them on the minified one, the only proof that its keep rules hold.
val testedBuild = providers.gradleProperty("oryxis.testBuildType").getOrElse("debug")

// What signs a release comes from the environment or `~/.gradle/gradle.properties`,
// never from here. Without it the release is built unsigned.
fun secret(name: String): String? =
    providers.environmentVariable(name).orElse(providers.gradleProperty(name)).orNull?.takeIf { it.isNotEmpty() }
val keystore = secret("ORYXIS_KEYSTORE")

android {
    namespace = "dev.oryxisandroid"
    compileSdk = 36
    ndkVersion = ndk

    defaultConfig {
        applicationId = "dev.oryxisandroid"
        minSdk = 29
        targetSdk = 36
        versionCode = 17
        versionName = "0.10.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += abis }
    }

    testBuildType = testedBuild

    signingConfigs {
        if (keystore != null) {
            create("release") {
                fun needed(name: String) = secret(name) ?: error("ORYXIS_KEYSTORE is set, so $name must be too")
                storeFile = file(keystore)
                storePassword = needed("ORYXIS_KEYSTORE_PASSWORD")
                keyAlias = needed("ORYXIS_KEY_ALIAS")
                // keytool gives the key the keystore's password unless told otherwise.
                keyPassword = secret("ORYXIS_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
            if (testedBuild == "release") {
                // A device installs nothing unsigned.
                signingConfig = signingConfigs.getByName("debug")
                proguardFile("proguard-tested.pro")
                testProguardFile("proguard-androidTest.pro")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    testOptions.unitTests.isIncludeAndroidResources = true

    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("rust/jniLibs"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("rust/assets"))
    sourceSets["main"].kotlin.srcDir(layout.buildDirectory.dir("rust/kotlin"))
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

// Cargo decides what is stale, so both tasks always run it.
val cargoBuild by tasks.registering(Exec::class) {
    description = "Builds the Rust engine for Android."
    workingDir = workspace
    val sdk = androidComponents.sdkComponents.sdkDirectory
    val out = layout.buildDirectory.dir("rust/jniLibs")
    doFirst { environment("ANDROID_NDK_HOME", sdk.get().dir("ndk/$ndk").asFile.path) }
    // The bindings are read off the library's symbols, which the release
    // profile strips; the Android plugin strips the packaged copy.
    environment("CARGO_PROFILE_RELEASE_STRIP", "debuginfo")
    commandLine(
        buildList {
            addAll(listOf("cargo", "ndk", "--platform", "29"))
            abis.forEach { addAll(listOf("-t", it)) }
            addAll(listOf("-o", out.get().asFile.path, "build", "--release", "--locked", "-p", "oryxis-mobile"))
        },
    )
}

val uniffiBindings by tasks.registering(Exec::class) {
    description = "Writes the Kotlin side of the engine's interface."
    dependsOn(cargoBuild)
    workingDir = workspace
    commandLine(
        "cargo", "run", "--locked", "-p", "oryxis-mobile", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
        "generate", "--no-format", "--language", "kotlin",
        "--out-dir", layout.buildDirectory.dir("rust/kotlin").get().asFile.path,
        layout.buildDirectory.file("rust/jniLibs/${abis.first()}/liboryxis_mobile.so").get().asFile.path,
    )
}

// The desktop's icons of systems. Each file names its licence, where it asks for that.
val brandIcons by tasks.registering(Copy::class) {
    from(workspace.resolve("resources/icons/brand"))
    into(layout.buildDirectory.dir("rust/assets/brand"))
}

// The desktop's own terminal font, with its licence.
val terminalFont by tasks.registering(Copy::class) {
    from(workspace.resolve("resources/fonts")) { include("SauceCodeProNerdFont-Regular.ttf", "OFL.txt") }
    into(layout.buildDirectory.dir("rust/assets"))
}

tasks.named("preBuild") { dependsOn(cargoBuild, uniffiBindings, terminalFont, brandIcons) }

// The local tests run the real engine, built for this computer.
val hostLibrary by tasks.registering(Exec::class) {
    workingDir = workspace
    // With the services the tests back up to.
    commandLine("cargo", "build", "--locked", "-p", "oryxis-mobile", "--lib", "--example", "play_github", "--example", "play_service")
}

tasks.withType<Test>().configureEach {
    // Where only the log is left of a run, it says what failed.
    testLogging.exceptionFormat = TestExceptionFormat.FULL
    // The classes share nothing: each starts servers of its own.
    maxParallelForks = 2
    // A test on another Android version loads the engine's bindings again, and
    // its callbacks then go there: what follows in that process waits forever.
    setForkEvery(1)
    dependsOn(hostLibrary)
    // Or a changed engine would be reported with the last results.
    inputs.file(workspace.resolve("target/debug/liboryxis_mobile.so"))
    // Android's object cleaner, as Robolectric runs it, reaches into the JDK.
    jvmArgs("--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED")
    systemProperty("jna.library.path", workspace.resolve("target/debug").path)
    systemProperty("play_github", workspace.resolve("target/debug/examples/play_github").path)
    systemProperty("play_service", workspace.resolve("target/debug/examples/play_service").path)
    systemProperty("docker", workspace.resolve("crates/oryxis-mobile/tests/docker.sh").path)
    environment("ORYXIS_TEST_GITHUB", "http://127.0.0.1:47853")
    environment("ORYXIS_TEST_DROPBOX", "http://127.0.0.1:47854")
    environment("ORYXIS_TEST_CLOUDFLARED", "http://127.0.0.1:47855")
    environment("ORYXIS_TEST_TAILSCALE", "http://127.0.0.1:47856")
    systemProperty("screens", layout.buildDirectory.dir("screens").get().asFile.path)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.1")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation(platform("androidx.compose:compose-bom:2025.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testRuntimeOnly("net.java.dev.jna:jna:5.19.1@jar")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
