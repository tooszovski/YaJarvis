// Pure JVM core of the local settings panel (YJ-053 slice A, YJ-063): wire format, routes and the static page.
// No Android, no network and no new dependency. The app adapter (future LocalPanel.kt) serves it to an in-app
// WebView through request interception and a WebMessagePort.
plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    implementation(project(":domain"))
    testImplementation("junit:junit:4.13.2")
}
// PanelSourcePolicyTest reads the main Kotlin sources of this module. Declare them as inputs, so a source-only
// change reruns :panel:test, and pass the exact path, so the test never guesses a directory.
tasks.test {
    val sources = file("src/main/kotlin")
    inputs.dir(sources).withPropertyName("panelSources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("yajarvis.panelSources", sources.path)
}
