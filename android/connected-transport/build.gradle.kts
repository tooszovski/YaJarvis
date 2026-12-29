// Bounded TLS transport of the connected build (YJ-173, plan YJ-111 C4/D1). Pure JVM, Android API 30 compatible:
// javax.net.ssl and java.net only, no HTTP client, no new dependency. No app module depends on it, so the offline APK
// never links this code. The real platform channel (PlatformTls.kt) is source only: no test calls it. The T2 loopback
// test (LoopbackTlsTest) opens 127.0.0.1 connections only, through a test-only adapter, with keytool PKI from java.home.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    implementation(project(":remote-contract"))
    testImplementation("junit:junit:4.13.2")
}
// SourcePolicyTest scans the main sources for network tokens outside PlatformTls.kt, custom trust, logging and
// test-double code. Pass the exact directory and declare it as an input, so a source change reruns the test.
tasks.test {
    val sources = project.file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("connectedTransportSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.connectedTransportSources", sources.path)
}
