// Pure JVM contracts of the remote features (YJ-052 scenarios, YJ-057 external AI text ask).
// No Android plugin, no HTTP client, no JSON library: each new dependency is a separate review gate.
// The parent adds ":remote-contract" to settings.gradle.kts; this module does not change any existing file.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies { testImplementation("junit:junit:4.13.2") }
// SourcePolicyTest scans the main sources for network, logging and test-double code. Pass the exact directory,
// so the test never guesses it, and declare it as an input, so a source change reruns the test.
tasks.test {
    val sources = project.file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("remoteContractSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.remoteContractSources", sources.path)
}
