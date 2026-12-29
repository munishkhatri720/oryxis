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

android {
    namespace = "dev.oryxisandroid"
    compileSdk = 36
    ndkVersion = ndk

    defaultConfig {
        applicationId = "dev.oryxisandroid"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += abis }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("rust/jniLibs"))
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

tasks.named("preBuild") { dependsOn(cargoBuild, uniffiBindings) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
