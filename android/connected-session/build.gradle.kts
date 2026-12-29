// Runtime session orchestration of the connected build (YJ-184, plan YJ-111 C5). Pure JVM: one writer runner for
// every repository and vault mutation, one remote runner for the coordinators, the vault lease adapter of the
// transport, an immutable redacted projection and a typed action facade for the native UI (C8) and the platform
// composition (C7). No Android plugin, no network code of its own, no new external dependency. No app module depends
// on it, so the default (offline) APK never links this code. Every runtime gate stays closed by default.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    // All four appear in the public API of the session (coordinator types, repository, vault, transport lease port).
    api(project(":remote-contract"))
    api(project(":connected-state"))
    api(project(":credential-vault"))
    api(project(":connected-transport"))
    testImplementation("junit:junit:4.13.2")
}
// SessionSourcePolicyTest scans the main sources. Pass the exact directory, so the test never guesses it, and
// declare it as an input, so a source change reruns the test.
tasks.test {
    val sources = project.file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("connectedSessionSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.connectedSessionSources", sources.path)
}
