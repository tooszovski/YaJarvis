plugins { kotlin("jvm") }
kotlin { jvmToolchain(21) }
tasks.withType<JavaCompile>().configureEach { options.release = 17 }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
dependencies {
    implementation(project(":domain"))
    testImplementation("junit:junit:4.13.2")
}
val core = rootProject.file("core")
val buildNative by tasks.registering(Exec::class) {
    description = "Builds the Rust clarification core for host JNI tests and Android arm64-v8a."
    inputs.files(fileTree(core) {
        include("src/**", "Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "bridge.c", "build-native")
    })
    // A toolchain change must rebuild the library.
    val toolchain = listOf("RUSTC", "CC", "JAVA_HOME", "ANDROID_HOME", "ANDROID_NDK_HOME", "PATH")
    inputs.property("toolchain", toolchain.associateWith { System.getenv(it).orEmpty() })
    outputs.file(core.resolve("target/release/" + System.mapLibraryName("local_command")))
    outputs.file(core.resolve("target/jni/arm64-v8a/liblocal_command.so"))
    commandLine(core.resolve("build-native").absolutePath)
}
tasks.named<Delete>("clean") { delete(core.resolve("target")) }
tasks.test {
    dependsOn(buildNative)
    exclude("**/MissingLibraryTest.class")
    systemProperty("java.library.path", core.resolve("target/release").absolutePath)
}
val missingLibraryTest by tasks.registering(Test::class) {
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("**/MissingLibraryTest.class")
    systemProperty("java.library.path", layout.buildDirectory.dir("empty").get().asFile.absolutePath)
}
tasks.check { dependsOn(missingLibraryTest) }
