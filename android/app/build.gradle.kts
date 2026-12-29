plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/**
 * YJ-181 / C6: the build selection, fixed for one Gradle invocation.
 *
 * - Absent: the offline build. Its variants, tasks, application ID, manifest and APK path
 *   (`:app:assembleCatalog`, app/build/outputs/apk/catalog/app-catalog.apk) are the same as before; the offline
 *   implementation of the remote seam comes from src/offline.
 * - Exactly `true` (`-Pyajarvis.connected=true`): only the opt-in flavor `connected`, with src/connected (the closed
 *   seam stub and the manifest overlay that adds exactly INTERNET and usesCleartextTraffic="false"). Its catalog APK
 *   is app/build/outputs/apk/connected/catalog/app-connected-catalog.apk. only connectedCatalog exists.
 * - Any other value stops the build, so a typing error never gives the other variant.
 * The repository gradle.properties never sets it (app/panel_gate.py). No runtime code reads this value.
 */
val connectedBuild: Boolean = when (val value = providers.gradleProperty("yajarvis.connected").orNull) {
    null -> false
    "true" -> true
    else -> throw GradleException("yajarvis.connected must be absent or exactly 'true', is '$value'")
}

android {
    namespace = "local.yajarvis.kotlin.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        ndk { abiFilters += "arm64-v8a" }
        minSdk = 30
        applicationId = "local.yajarvis.kotlin"
        targetSdk = 35
        versionCode = 6
        versionName = "0.6"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(rootProject.file("core/target/jni"))
    packaging {
        jniLibs.keepDebugSymbols += "**/liblocal_command.so"
        // JNA ships these ABIs, but no API 30+ device runs them. This is not a target ABI choice.
        jniLibs.excludes += listOf("lib/armeabi/**", "lib/mips/**", "lib/mips64/**")
    }
    buildTypes {
        create("catalog") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    if (connectedBuild) {
        // One dimension with one flavor: the connected invocation builds no offline variant, so the two APKs never
        // share a variant name, a task or an output path. Version 6 / 0.6 comes from defaultConfig.
        flavorDimensions += "network"
        productFlavors {
            create("connected") {
                dimension = "network"
                applicationIdSuffix = ".connected"
            }
        }
    } else {
        // The Kotlin plugin compiles the .kt files of each java source directory; javac ignores them.
        sourceSets["main"].java.srcDir("src/offline/kotlin")
    }
}
val enabledVariants = mutableSetOf<String>()
fun variantProblems(found: Set<String>, connected: Boolean): Boolean =
    found != if (connected) setOf("connectedCatalog") else setOf("debug", "release", "catalog")
androidComponents {
    beforeVariants { variant ->
        if (connectedBuild && variant.buildType != "catalog") variant.enable = false
    }
    onVariants { variant -> enabledVariants.add(variant.name) }
}
val verifyAllowedVariants = tasks.register("verifyAllowedVariants") {
    doLast {
        check(!variantProblems(setOf("connectedCatalog"), true))
        check(variantProblems(setOf("connectedCatalog", "connectedDebug"), true))
        check(variantProblems(setOf("connectedCatalog", "connectedRelease"), true))
        check(variantProblems(setOf("connectedCatalog", "hiddenCatalog"), true))
        check(variantProblems(emptySet(), true))
        check(!variantProblems(setOf("debug", "release", "catalog"), false))
        check(!variantProblems(enabledVariants, connectedBuild)) { "Unexpected app variants: $enabledVariants" }
    }
}
tasks.named("preBuild") { dependsOn(verifyAllowedVariants) }
tasks.named("check") { dependsOn(verifyAllowedVariants) }

dependencies {
    implementation(project(":domain"))
    implementation(project(":audio"))
    implementation(project(":native-integration"))
    implementation(project(":panel"))
    // Read-only offline status of the remote features (YJ-094). Pure JVM contracts: the app creates no coordinator,
    // no transport and no credential store, and adds no permission.
    implementation(project(":remote-contract"))
    // Offline Vosk. Any app build needs the pinned model archive (speech/INTEGRATION.md).
    implementation(project(":speech"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.compose.ui:ui:1.7.8")
    if (connectedBuild) {
        "connectedImplementation"(project(":connected-session"))
        "connectedImplementation"(project(":credential-vault-android"))
    }
}
tasks.named("preBuild") { dependsOn(":native-integration:buildNative") }

/*
 * YJ-181 / C6: the exact project modules on the APK classpaths of each build. The offline set is the set of the
 * dependencies block above; the connected set adds nothing in C6. Each build checks the resolved runtime and compile
 * classpaths of its variants before compilation; an unresolved dependency also fails.
 */
val offlineProjects = setOf(":audio", ":domain", ":native-integration", ":panel", ":remote-contract", ":speech")
val connectedProjects = offlineProjects + setOf(":connected-session", ":connected-state", ":connected-transport", ":credential-vault", ":credential-vault-android")

data class ClasspathInventory(
    val projects: Set<String>, val modules: Set<String>, val other: Set<String>, val failures: Set<String>
)

/** The checked view of one classpath: its android-classes-jar artifacts, not lenient, so a missing artifact fails. */
fun classesJarView(configuration: org.gradle.api.artifacts.Configuration): org.gradle.api.artifacts.ArtifactView =
    configuration.incoming.artifactView {
        attributes.attribute(org.gradle.api.attributes.Attribute.of("artifactType", String::class.java), "android-classes-jar")
        isLenient = false
    }

fun classpathProblems(name: String, found: ClasspathInventory, projects: Set<String>, modules: Set<String>): List<String> =
    (found.projects - projects).sorted().map { "$name has unapproved project $it" } +
    (projects - found.projects).sorted().map { "$name lacks project $it" } +
    (found.modules - modules).sorted().map { "$name has unapproved module $it" } +
    found.other.sorted().map { "$name has unapproved artifact or component $it" } +
    found.failures.sorted().map { "$name has resolution failure $it" }

fun classpathInventory(configuration: org.gradle.api.artifacts.Configuration): ClasspathInventory {
    val projects = mutableSetOf<String>()
    val modules = mutableSetOf<String>()
    val other = mutableSetOf<String>()
    val failures = mutableSetOf<String>()
    val seen = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
    fun record(id: org.gradle.api.artifacts.component.ComponentIdentifier) {
        when (id) {
            is org.gradle.api.artifacts.component.ProjectComponentIdentifier -> projects += id.projectPath
            is org.gradle.api.artifacts.component.ModuleComponentIdentifier -> modules += "${id.group}:${id.module}:${id.version}"
            else -> other += id.displayName
        }
    }
    fun walk(component: org.gradle.api.artifacts.result.ResolvedComponentResult) {
        for (dependency in component.dependencies) {
            if (dependency !is org.gradle.api.artifacts.result.ResolvedDependencyResult) {
                failures += dependency.requested.displayName
                continue
            }
            val selected = dependency.selected
            if (!seen.add(selected.id)) continue
            record(selected.id)
            walk(selected)
        }
    }
    walk(configuration.incoming.resolutionResult.rootComponent.get())
    classesJarView(configuration).artifacts.artifacts.forEach { record(it.id.componentIdentifier) }
    return ClasspathInventory(projects, modules, other, failures)
}

/**
 * YJ-207: the producers of the checked artifacts. The files of the same non-lenient view carry the build dependencies
 * of each project artifact (the jar task of a JVM module, the bundle task of an Android library) and of its artifact
 * transforms. verifyClasspathIsolation depends on them, so a clean checkout builds those jars before the check reads
 * them. Nothing here relaxes the view or the allowlists.
 */
fun classpathProducers(
    configurations: Iterable<org.gradle.api.artifacts.Configuration>
): List<org.gradle.api.tasks.TaskDependency> = configurations.map { classesJarView(it).files.buildDependencies }

val verifyClasspathIsolation = tasks.register("verifyClasspathIsolation") {
    val expected = if (connectedBuild) setOf("connectedCatalogCompileClasspath", "connectedCatalogRuntimeClasspath")
        else setOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath", "catalogCompileClasspath", "catalogRuntimeClasspath")
    val allowed = if (connectedBuild) connectedProjects else offlineProjects
    // YJ-207: Gradle reads this provider when it builds the task graph, after AGP made the variant classpaths. The
    // producer tasks live in the library projects only, so app preBuild (which depends on this task) is no cycle.
    // A missing classpath still fails in doLast.
    dependsOn(provider { classpathProducers(configurations.filter { it.name in expected }) })
    doLast {
        val approvedModules = file("approved-classpath-modules.txt").readLines().filter { it.isNotBlank() }.toSet()
        check(approvedModules.isNotEmpty())
        val found = configurations.filter { it.name in expected }.associateBy { it.name }
        check(found.keys == expected) { "Missing app classpaths: ${expected - found.keys}" }
        val problems = found.flatMap { (name, configuration) ->
            classpathProblems(name, classpathInventory(configuration), allowed, approvedModules)
        }
        if (problems.isNotEmpty()) throw GradleException("App classpath isolation:\n  " + problems.joinToString("\n  "))
        logger.lifecycle("verifyClasspathIsolation ${if (connectedBuild) "connected" else "offline"}: ${found.size} classpaths")
    }
}
tasks.named("preBuild") { dependsOn(verifyClasspathIsolation) }
tasks.named("check") { dependsOn(verifyClasspathIsolation) }
kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

// Supplemental third-party notices (libffi in JNA, OpenBLAS file headers, model Apache-2.0 text,
// GCC runtime texts for JNA, LLVM libunwind license, Kaldi basic-filebuf.h libc++ comment). Each
// build checks their pinned bytes; speech/NOTICES.md has the inventory.
val verifyThirdPartyNotices = tasks.register<Exec>("verifyThirdPartyNotices") {
    inputs.files("third_party_notices.py", "third-party-notices.json")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("third_party_notices.py").path, "check-assets",
        file("src/main/assets").path, file("third-party-notices.json").path)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(verifyThirdPartyNotices) }

/** Red/green tests of third_party_notices.py with synthetic fixtures in temporary directories. */
val testThirdPartyNotices = tasks.register<Exec>("testThirdPartyNotices") {
    inputs.files("third_party_notices.py", "test_third_party_notices.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_third_party_notices.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testThirdPartyNotices) }

// Panel page identity and source isolation (YJ-097): the three page files with their literal pins, equal to the
// PanelAssetsTest pins, and a token scan of the main Kotlin sources and source manifests (panel_gate.py has the
// rules). Each build runs it offline before compilation. A token scan is a gate, not a proof.
val verifyPanelIsolation = tasks.register<Exec>("verifyPanelIsolation") {
    inputs.files("panel_gate.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("panel_gate.py").path, "check-source", rootProject.projectDir.path)
    outputs.upToDateWhen { false }
}
tasks.named("preBuild") { dependsOn(verifyPanelIsolation) }

/** Red/green tests of panel_gate.py with synthetic source trees and APK zips in temporary directories. */
val testPanelGate = tasks.register<Exec>("testPanelGate") {
    inputs.files("panel_gate.py", "test_panel_gate.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_panel_gate.py").path)
    outputs.upToDateWhen { false }
}
val testConnectedCleanupPolicy = tasks.register<Exec>("testConnectedCleanupPolicy") {
    inputs.files("test_connected_cleanup_policy.py", "src/connected/kotlin/ConnectedRemoteFeatures.kt")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_connected_cleanup_policy.py").path)
    outputs.upToDateWhen { false }
}
val testConnectedPagePolicy = tasks.register<Exec>("testConnectedPagePolicy") {
    inputs.files("panel_gate.py", "test_connected_session_page_policy.py", "src/connected/kotlin/ConnectedSessionPage.kt")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_connected_session_page_policy.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(verifyPanelIsolation, testPanelGate, testConnectedCleanupPolicy, testConnectedPagePolicy) }

// Final package verification is also run by verify-apk against the real catalog artifact.
val testReplyBankApkGate = tasks.register<Exec>("testReplyBankApkGate") {
    inputs.files("reply_bank_apk.py", "test_reply_bank_apk.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_reply_bank_apk.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testReplyBankApkGate) }
