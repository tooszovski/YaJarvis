// Pure JVM credential vault of the connected build (YJ-172, C3 of YJ-111): durable floor, envelope, RAM-only stages
// and the value-if-generation lease, over two ports (atomic records, slot cipher). No Android plugin, no network,
// no platform key store, no new dependency. The Android adapters are in :credential-vault-android. No app module
// depends on either module, so the default (offline) APK never links this code.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    // Both appear in the public API of the vault (CredentialSlot, CredentialStore, StageId).
    api(project(":remote-contract"))
    api(project(":connected-state"))
    testImplementation("junit:junit:4.13.2")
}
// VaultSourcePolicyTest scans the main sources. Pass the exact directory, so the test never guesses it, and declare
// it as an input, so a source change reruns the test.
tasks.test {
    val sources = project.file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("credentialVaultSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.credentialVaultSources", sources.path)
}
