#!/usr/bin/env python3
"""Run with: python3 android/app/test_classpath_collector.py /absolute/path/to/gradle"""
import pathlib
import subprocess
import sys
import tempfile
import zipfile

source = pathlib.Path(__file__).with_name('build.gradle.kts').read_text()
collector = source[source.index('data class ClasspathInventory('):source.index('\nval verifyClasspathIsolation', source.index('data class ClasspathInventory('))]

# YJ-207 source assertions (no Gradle needed): the real task depends on the producers of the same non-lenient view
# that the inventory reads, so a clean checkout builds the project jars before the check.
task_start = source.index('\nval verifyClasspathIsolation')
task = source[task_start:source.index('\ntasks.named("preBuild") { dependsOn(verifyClasspathIsolation) }', task_start)]
for needle, where, text in [
    ('dependsOn(provider { classpathProducers(configurations.filter { it.name in expected }) })', 'task', task),
    ('configurations.map { classesJarView(it).files.buildDependencies }', 'collector', collector),
    ('classesJarView(configuration).artifacts.artifacts.forEach', 'collector', collector),
    ('isLenient = false', 'collector', collector),
]:
    if text.count(needle) != 1:
        sys.exit(f'build.gradle.kts {where}: expected exactly one "{needle}"')
if 'isLenient = true' in source or 'lenient(true)' in source:
    sys.exit('build.gradle.kts: a lenient classpath view')
print('Classpath source assertions passed')

if len(sys.argv) != 2:
    sys.exit(__doc__)
with tempfile.TemporaryDirectory(prefix='yajarvis-classpath-') as temp:
    root = pathlib.Path(temp)
    (root / 'settings.gradle.kts').write_text('rootProject.name = "fixture"\ninclude(":unexpected")\n')
    (root / 'unexpected').mkdir()
    (root / 'unexpected/build.gradle.kts').write_text('plugins { java }\n')
    for group, name in [('approved', 'module'), ('unapproved', 'module')]:
        directory = root / 'repo' / group / name / '1'
        directory.mkdir(parents=True)
        (directory / f'{name}-1.pom').write_text(f'<project><modelVersion>4.0.0</modelVersion><groupId>{group}</groupId><artifactId>{name}</artifactId><version>1</version></project>')
        with zipfile.ZipFile(directory / f'{name}-1.jar', 'w') as archive:
            archive.writestr('fixture.txt', group)
    for extension in ('jar', 'aar'):
        with zipfile.ZipFile(root / f'local.{extension}', 'w') as archive:
            archive.writestr('fixture.txt', extension)
    script = '''
plugins { java }
repositories { maven { url = uri("repo") } }
dependencies {
    artifactTypes.getByName("jar").attributes.attribute(org.gradle.api.attributes.Attribute.of("artifactType", String::class.java), "android-classes-jar")
    artifactTypes.maybeCreate("aar").attributes.attribute(org.gradle.api.attributes.Attribute.of("artifactType", String::class.java), "android-classes-jar")
}
''' + collector + '''
val cases = mapOf(
    "approved" to "approved:module:1",
    "unapproved" to "unapproved:module:1",
    "unresolved" to "missing:module:1"
)
val configs = cases.mapValues { (_, coordinate) -> configurations.create("fixture_" + coordinate.substringBefore(":")) { dependencies.add(project.dependencies.create(coordinate)) } }.toMutableMap()
configs["jar"] = configurations.create("fixture_jar") { dependencies.add(project.dependencies.create(files("local.jar"))) }
configs["aar"] = configurations.create("fixture_aar") { dependencies.add(project.dependencies.create(files("local.aar"))) }
configs["project"] = configurations.create("fixture_project") { dependencies.add(project.dependencies.project(mapOf("path" to ":unexpected"))) }
// Classify project identity via the resolved component graph; the actual Android classpath
// producer ordering is separately exercised by test_clean_classpath_order.py.
tasks.register("testCollector") {
    doLast {
        fun inventory(name: String) = classpathInventory(configs.getValue(name))
        fun problems(name: String) = classpathProblems(name, inventory(name), emptySet(), setOf("approved:module:1"))
        check(problems("approved").isEmpty())
        check(inventory("approved").modules == setOf("approved:module:1"))
        check(problems("unapproved").any { it.contains("unapproved:module:1") })
        for (name in listOf("jar", "aar")) check(inventory(name).other.isNotEmpty()) { "$name was not classified as other" }
        check(inventory("project").projects.contains(":unexpected"))
        check(problems("project").any { it.contains(":unexpected") })
        val failed = runCatching { inventory("unresolved") }
        check(failed.isFailure || failed.getOrThrow().failures.isNotEmpty()) { "Unresolved dependency was accepted" }
        println("Collector fixtures passed")
    }
}
'''
    (root / 'build.gradle.kts').write_text(script)
    subprocess.run([sys.argv[1], '--offline', '--no-daemon', '-p', str(root), 'testCollector'], check=True)
