plugins {
    id("com.android.library")
    kotlin("android")
}
android {
    namespace = "local.yajarvis.kotlin.audio"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig { minSdk = 30 }
}
dependencies {
    implementation(project(":domain"))
}
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

// Fixed reply bank (YJ-162): each build checks the pinned manifest, the exact 164 PCM assets (no missing, changed or
// extra file) and the generated Kotlin registry in :domain, offline, before compilation. voice-bank/NOTICE.md has the
// attribution. The gate never changes an asset.
val verifyReplyBank = tasks.register<Exec>("verifyReplyBank") {
    inputs.files("voice-bank/bank_gate.py", "voice-bank/manifest.json", "voice-bank/NOTICE.md")
    inputs.dir("src/main/assets")
    inputs.file(rootProject.file("domain/src/main/kotlin/ReplyBankRegistry.kt"))
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("voice-bank/bank_gate.py").path, "check", rootProject.projectDir.path)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(verifyReplyBank) }

/** Red/green tests of bank_gate.py with synthetic fixtures in temporary directories. */
val testReplyBankGate = tasks.register<Exec>("testReplyBankGate") {
    inputs.files("voice-bank/bank_gate.py", "voice-bank/test_bank_gate.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("voice-bank/test_bank_gate.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(verifyReplyBank, testReplyBankGate) }
