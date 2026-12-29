// Pure JVM core of the LAN settings panel (YJ-122): pairing, sessions, request rules and shared admission.
// No listener, no TLS implementation, no network, no Android plugin and no new dependency. The app does not
// depend on this module yet: the platform adapter, TLS and trust provisioning are separate gates (RELEASE-GATES.md).
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    implementation(project(":domain"))
    implementation(project(":panel"))
    testImplementation("junit:junit:4.13.2")
}
// LanSourcePolicyTest reads the main Kotlin sources of this module. Declare them as inputs, so a source-only
// change reruns :lan-panel:test, and pass the exact path, so the test never guesses a directory.
tasks.test {
    val sources = file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("lanPanelSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.lanPanelSources", sources.path)
}
