plugins {
    id("com.android.application") version "8.7.2" apply false
    id("com.android.library") version "8.7.2" apply false
    kotlin("android") version "2.1.21" apply false
    kotlin("jvm") version "2.1.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21" apply false
}

/**
 * The Vosk Java binding is compiled from the pinned source archive (speech/INTEGRATION.md).
 * This check fails when a resolved classpath of an Android module holds a Maven Vosk module.
 */
fun mavenVosk(modules: Collection<String>) =
    modules.filter { it.startsWith("com.alphacephei:") || it.split(':').getOrNull(1).orEmpty().contains("vosk") }

subprojects {
    val project = this
    listOf("com.android.application", "com.android.library").forEach { id ->
        pluginManager.withPlugin(id) {
            val verify = tasks.register("verifyNoMavenVosk") {
                val graphs = project.configurations.matching { it.name.endsWith("RuntimeClasspath") || it.name.endsWith("CompileClasspath") }
                    .map { c -> c.name to c.incoming.resolutionResult.rootComponent }
                doLast {
                    // Red/green fixture of the rule itself.
                    check(mavenVosk(listOf("com.alphacephei:vosk-android:0.3.75", "org.example:vosk-model:1")).size == 2)
                    check(mavenVosk(listOf("net.java.dev.jna:jna:5.18.1")).isEmpty())
                    if (graphs.isEmpty()) throw GradleException("No classpath to check in ${project.path}")
                    for ((name, root) in graphs) {
                        val seen = mutableSetOf<String>()
                        fun walk(c: org.gradle.api.artifacts.result.ResolvedComponentResult) {
                            for (d in c.dependencies) {
                                if (d !is org.gradle.api.artifacts.result.ResolvedDependencyResult) continue
                                val v = d.selected.moduleVersion ?: continue
                                if (seen.add("${v.group}:${v.name}:${v.version}")) walk(d.selected)
                            }
                        }
                        walk(root.get())
                        val bad = mavenVosk(seen)
                        if (bad.isNotEmpty()) throw GradleException("Maven Vosk in ${project.path} $name: $bad")
                    }
                    logger.lifecycle("verifyNoMavenVosk ${project.path}: ${graphs.size} classpaths, no Maven Vosk")
                }
            }
            tasks.named("check") { dependsOn(verify) }
        }
    }
}
