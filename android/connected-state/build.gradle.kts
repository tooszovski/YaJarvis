// Pure JVM state writer of the connected build (YJ-101, integrated by YJ-127). Source only: no Android plugin, no
// network, no credential value, no persistence, no new dependency. Registered in settings.gradle.kts. No app module
// depends on it, so the default (offline) APK never links this code.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    implementation(project(":remote-contract"))
    testImplementation("junit:junit:4.13.2")
}
// SourcePolicyTest scans the main sources for network, logging, platform storage and test-double code. Pass the exact
// directory, so the test never guesses it, and declare it as an input, so a source change reruns the test.
tasks.test {
    val sources = project.file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("connectedStateSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.connectedStateSources", sources.path)
}
