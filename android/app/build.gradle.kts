plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "local.yajarvis.kotlin.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        ndk { abiFilters += "arm64-v8a" }
        minSdk = 30
        applicationId = "local.yajarvis.kotlin"
        targetSdk = 35
        versionCode = 6
        versionName = "0.6"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(rootProject.file("core/target/jni"))
    packaging {
        jniLibs.keepDebugSymbols += "**/liblocal_command.so"
        // JNA ships these ABIs, but no API 30+ device runs them. This is not a target ABI choice.
        jniLibs.excludes += listOf("lib/armeabi/**", "lib/mips/**", "lib/mips64/**")
    }
    buildTypes {
        create("catalog") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}
dependencies {
    implementation(project(":domain"))
    implementation(project(":audio"))
    implementation(project(":native-integration"))
    implementation(project(":panel"))
    // Read-only offline status of the remote features (YJ-094). Pure JVM contracts: the app creates no coordinator,
    // no transport and no credential store, and adds no permission.
    implementation(project(":remote-contract"))
    // Offline Vosk. Any app build needs the pinned model archive (speech/INTEGRATION.md).
    implementation(project(":speech"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.ui:ui:1.7.8")
}
tasks.named("preBuild") { dependsOn(":native-integration:buildNative") }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

// Supplemental third-party notices (libffi in JNA, OpenBLAS file headers, model Apache-2.0 text,
// GCC runtime texts for JNA, LLVM libunwind license, Kaldi basic-filebuf.h libc++ comment). Each
// build checks their pinned bytes; speech/NOTICES.md has the inventory.
val verifyThirdPartyNotices = tasks.register<Exec>("verifyThirdPartyNotices") {
    inputs.files("third_party_notices.py", "third-party-notices.json")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("third_party_notices.py").path, "check-assets",
        file("src/main/assets").path, file("third-party-notices.json").path)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(verifyThirdPartyNotices) }

/** Red/green tests of third_party_notices.py with synthetic fixtures in temporary directories. */
val testThirdPartyNotices = tasks.register<Exec>("testThirdPartyNotices") {
    inputs.files("third_party_notices.py", "test_third_party_notices.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_third_party_notices.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testThirdPartyNotices) }

// Panel page identity and source isolation (YJ-097): the three page files with their literal pins, equal to the
// PanelAssetsTest pins, and a token scan of the main Kotlin sources and source manifests (panel_gate.py has the
// rules). Each build runs it offline before compilation. A token scan is a gate, not a proof.
val verifyPanelIsolation = tasks.register<Exec>("verifyPanelIsolation") {
    inputs.files("panel_gate.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("panel_gate.py").path, "check-source", rootProject.projectDir.path)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(verifyPanelIsolation) }

/** Red/green tests of panel_gate.py with synthetic source trees and APK zips in temporary directories. */
val testPanelGate = tasks.register<Exec>("testPanelGate") {
    inputs.files("panel_gate.py", "test_panel_gate.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_panel_gate.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(verifyPanelIsolation, testPanelGate) }

// Final package verification is also run by verify-apk against the real catalog artifact.
val testReplyBankApkGate = tasks.register<Exec>("testReplyBankApkGate") {
    inputs.files("reply_bank_apk.py", "test_reply_bank_apk.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_reply_bank_apk.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testReplyBankApkGate) }
