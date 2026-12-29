// Android adapters of the credential vault (YJ-172): app-private no-backup records with an atomic, durable replace,
// and one non-exportable AES-256-GCM key of the platform key store for each slot. Platform APIs only, no new
// dependency, no permission, no network. No app module depends on this module: it is source for the future connected
// variant (C7). Instrumented proof on API 30 (YJ-111 T3, gate G3) is still open; this module has host tests of its
// source rules only.
plugins {
    id("com.android.library")
    kotlin("android")
}
android {
    namespace = "local.yajarvis.credential.vault.platform"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig { minSdk = 30 }
}
dependencies {
    // Both appear in the public API of this module (CredentialVault, MonotonicClock), so a consumer (C7) needs them
    // on its compile classpath (YJ-180 L7).
    api(project(":credential-vault"))
    api(project(":remote-contract"))
    testImplementation("junit:junit:4.13.2")
}
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
// AndroidVaultSourcePolicyTest reads the main sources and the manifest. Pass the exact directory and declare it as
// an input, so a source change reruns the unit tests.
tasks.withType<Test>().configureEach {
    val main = project.file("src/main")
    inputs.dir(main).withPropertyName("credentialVaultAndroidMain").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.credentialVaultAndroidMain", main.path)
}
