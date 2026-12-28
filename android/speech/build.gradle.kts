import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "local.yajarvis.kotlin.speech"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        minSdk = 30
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    api(project(":domain"))
    // The Java boundary is staged from the pinned source archive.
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    testImplementation("junit:junit:4.13.2")
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

/**
 * Verifies the pinned model archive against the lock and extracts it into [out]. Never downloads.
 * On any failure [out] is left empty and a GradleException names the reason.
 */
object VoskModelStaging {
    fun stage(zip: File, lock: File, out: File) {
        out.deleteRecursively()
        out.mkdirs()
        try {
            extract(zip, lock, out)
        } catch (e: Throwable) {
            out.deleteRecursively()
            out.mkdirs()
            throw e
        }
    }

    private fun fail(message: String): Nothing = throw GradleException("Vosk model staging: $message")

    private fun safe(path: String) =
        Regex("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*").matches(path) &&
            path.split('/').none { it == "." || it == ".." }

    private fun hex(digest: MessageDigest) = digest.digest().joinToString("") { "%02x".format(it) }

    private fun extract(zip: File, lock: File, out: File) {
        val lines = lock.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.firstOrNull() != "vosk-model 1") fail("unsupported lock format")
        val head = lines.getOrNull(1)?.split(" ") ?: fail("missing archive line")
        if (head.size != 4 || head[0] != "archive" || !head[3].endsWith("/")) fail("invalid archive line")
        val (_, archiveSha, archiveSize, root) = head
        val expected = LinkedHashMap<String, Pair<String, Long>>()
        for (line in lines.drop(2)) {
            val p = line.split(" ")
            if (p.size != 4 || p[0] != "file" || !safe(p[3])) fail("invalid lock line")
            val size = p[2].toLongOrNull()?.takeIf { it >= 0 } ?: fail("invalid lock line")
            if (expected.put(p[3], p[1] to size) != null) fail("duplicate lock path")
        }
        if (expected.isEmpty()) fail("lock lists no files")

        if (!zip.isFile) fail("archive missing")
        if (zip.length() != archiveSize.toLongOrNull()) fail("archive size ${zip.length()} != $archiveSize")
        val digest = MessageDigest.getInstance("SHA-256")
        zip.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        val actual = hex(digest)
        if (actual != archiveSha) fail("archive SHA-256 $actual != $archiveSha")

        val modelDir = File(out, "vosk/model")
        val seen = HashSet<String>()
        ZipFile(zip).use { z ->
            var entries = 0
            for (entry in z.entries()) {
                if (++entries > expected.size + 64) fail("too many archive entries")
                val name = entry.name
                if (!name.startsWith(root)) fail("entry outside $root")
                val rel = name.removePrefix(root)
                if (entry.isDirectory) {
                    if (rel.isNotEmpty() && !safe(rel.removeSuffix("/"))) fail("unsafe directory entry")
                    continue
                }
                if (!safe(rel)) fail("unsafe entry path")
                val (sha, size) = expected[rel] ?: fail("unexpected entry $rel")
                if (!seen.add(rel)) fail("duplicate entry $rel")
                val target = File(modelDir, rel)
                target.parentFile.mkdirs()
                val fileDigest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                z.getInputStream(entry).use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > size) fail("entry $rel is larger than pinned")
                            fileDigest.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                        }
                    }
                }
                if (total != size || hex(fileDigest) != sha) fail("entry $rel does not match pinned hash")
            }
        }
        val missing = expected.keys - seen
        if (missing.isNotEmpty()) fail("incomplete archive, missing $missing")
        File(out, "vosk/manifest.txt").writeText(lines.joinToString("\n", postfix = "\n"))
    }
}

abstract class StageVoskModel : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val lock: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() = VoskModelStaging.stage(archive.get().asFile, lock.get().asFile, outputDir.get().asFile)
}

/**
 * Deterministic fixtures for [VoskModelStaging]. Each archive is written byte for byte with fixed
 * timestamps and STORED entries, so the same input gives the same SHA-256 on every run.
 * No fixture is committed and nothing is downloaded.
 */
abstract class TestStageVoskModel : DefaultTask() {
    @get:OutputDirectory
    abstract val workDir: DirectoryProperty

    private class Case(val name: String, val reason: String?, val entries: List<Pair<String, ByteArray>>,
                       val lock: (sha: String, size: Long) -> String)

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Minimal ZIP writer: STORED entries, DOS date 1980-01-01, no extra fields. Permits duplicate names. */
    private fun rawZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val body = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        fun le(out: ByteArrayOutputStream, value: Long, bytes: Int) {
            for (i in 0 until bytes) out.write(((value shr (8 * i)) and 0xff).toInt())
        }
        for ((name, data) in entries) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(data) }.value
            val offset = body.size().toLong()
            le(body, 0x04034b50, 4); le(body, 20, 2); le(body, 0, 2); le(body, 0, 2)
            le(body, 0, 2); le(body, 0x21, 2); le(body, crc, 4)
            le(body, data.size.toLong(), 4); le(body, data.size.toLong(), 4)
            le(body, nameBytes.size.toLong(), 2); le(body, 0, 2)
            body.write(nameBytes); body.write(data)
            le(central, 0x02014b50, 4); le(central, 20, 2); le(central, 20, 2); le(central, 0, 2); le(central, 0, 2)
            le(central, 0, 2); le(central, 0x21, 2); le(central, crc, 4)
            le(central, data.size.toLong(), 4); le(central, data.size.toLong(), 4)
            le(central, nameBytes.size.toLong(), 2); le(central, 0, 2); le(central, 0, 2)
            le(central, 0, 2); le(central, 0, 2); le(central, 0, 4); le(central, offset, 4)
            central.write(nameBytes)
        }
        val cdOffset = body.size().toLong()
        val cd = central.toByteArray()
        body.write(cd)
        le(body, 0x06054b50, 4); le(body, 0, 2); le(body, 0, 2)
        le(body, entries.size.toLong(), 2); le(body, entries.size.toLong(), 2)
        le(body, cd.size.toLong(), 4); le(body, cdOffset, 4); le(body, 0, 2)
        return body.toByteArray()
    }

    @TaskAction
    fun run() {
        val readme = "fixture readme\n".toByteArray()
        val mdl = ByteArray(70_000) { (it * 31).toByte() }
        val pinned = "file ${sha(readme)} ${readme.size} README\nfile ${sha(mdl)} ${mdl.size} am/final.mdl\n"
        fun lockOf(extra: String = "", files: String = pinned) = { s: String, n: Long ->
            "# fixture\nvosk-model 1\narchive $s $n m/\n$files$extra"
        }
        val good = listOf("m/" to ByteArray(0), "m/README" to readme, "m/am/" to ByteArray(0), "m/am/final.mdl" to mdl)
        val cases = listOf(
            Case("valid", null, good, lockOf()),
            Case("missing", "archive missing", good, lockOf()),
            Case("size", "archive size", good) { s, n -> lockOf()(s, n + 1) },
            Case("hash", "archive SHA-256", good) { _, n -> lockOf()("0".repeat(64), n) },
            Case("lockpath", "invalid lock line", good, lockOf(extra = "file ${"0".repeat(64)} 1 ../x\n")),
            Case("dotdot", "unsafe entry path", good + ("m/am/../x" to readme), lockOf()),
            Case("outside", "entry outside m/", good + ("other/README" to readme), lockOf()),
            Case("unsafedir", "unsafe directory entry", good + ("m/a b/" to ByteArray(0)), lockOf()),
            Case("incomplete", "incomplete archive", good.filter { it.first != "m/am/final.mdl" }, lockOf()),
            Case("tampered", "README does not match pinned hash",
                good.map { if (it.first == "m/README") it.first to "fixture README\n".toByteArray() else it }, lockOf()),
            Case("extra", "unexpected entry extra", good + ("m/extra" to readme), lockOf()),
            Case("duplicate", "duplicate entry README", good + ("m/README" to readme), lockOf()),
            Case("larger", "README is larger than pinned",
                good.map { if (it.first == "m/README") it.first to (readme + 'x'.code.toByte()) else it }, lockOf()),
            Case("toomany", "too many archive entries", good + (1..70).map { "m/d$it/" to ByteArray(0) }, lockOf())
        )
        val root = workDir.get().asFile
        root.deleteRecursively()
        val problems = mutableListOf<String>()
        for (case in cases) {
            val dir = File(root, case.name).apply { mkdirs() }
            val zipBytes = rawZip(case.entries)
            val zip = File(dir, "model.zip")
            if (case.name != "missing") zip.writeBytes(zipBytes)
            val lock = File(dir, "model.lock").apply { writeText(case.lock(sha(zipBytes), zipBytes.size.toLong())) }
            val out = File(dir, "out")
            val error = try {
                VoskModelStaging.stage(zip, lock, out)
                null
            } catch (e: GradleException) {
                e.message
            }
            if (case.reason == null) {
                val model = File(out, "vosk/model")
                if (error != null) problems += "${case.name}: unexpected failure $error"
                else if (!File(model, "README").readBytes().contentEquals(readme) ||
                    !File(model, "am/final.mdl").readBytes().contentEquals(mdl) ||
                    File(out, "vosk/manifest.txt").readText() != lock.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
                        .joinToString("\n", postfix = "\n")
                ) problems += "${case.name}: staged output differs"
            } else {
                if (error == null || !error.contains(case.reason)) problems += "${case.name}: expected '${case.reason}', got '$error'"
                if (out.walk().any { it.isFile }) problems += "${case.name}: output not empty after failure"
            }
        }
        // Determinism: the same fixture gives the same bytes.
        if (!rawZip(good).contentEquals(rawZip(good))) problems += "fixture archive is not deterministic"
        if (problems.isNotEmpty()) throw GradleException("stageVoskModel fixtures failed:\n" + problems.joinToString("\n"))
        logger.lifecycle("stageVoskModel fixtures: ${cases.size} cases passed")
    }
}

/**
 * Runs speech/stage_vosk.py (`python3 -I`, standard library only). The script validates both output
 * layouts before removing only known generated files, and clears partial generated output on failure.
 */
abstract class VoskStageTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val script: RegularFileProperty

    /** Absent when -Pyajarvis.voskSource is not set; the action then fails with the property name. */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceArchive: RegularFileProperty

    protected fun required(value: String?, property: String): String =
        value?.takeIf { it.isNotBlank() } ?: throw GradleException("Vosk staging: pass -P$property (speech/INTEGRATION.md)")

    protected fun stage(vararg args: String) {
        execOperations.exec { commandLine(listOf("python3", "-I", script.get().asFile.path) + args) }
    }
}

/** Stages the Java binding and COPYING from the pinned vosk-api source archive. */
abstract class StageVoskSource : VoskStageTask() {
    @get:OutputDirectory abstract val javaDir: DirectoryProperty
    @get:OutputDirectory abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun run() {
        val archive = required(sourceArchive.orNull?.asFile?.path, "yajarvis.voskSource")
        stage("source", archive, javaDir.get().asFile.path, assetsDir.get().asFile.path)
    }
}

/**
 * Stages the own-source arm64-v8a libvosk.so and its notices. Both SHA-256 values come from the
 * parent independently of the receipt and must equal the reviewed lock in stage_vosk.py.
 * Any missing or other input fails the task, so no APK or AAR is built.
 */
abstract class StageVoskNative : VoskStageTask() {
    @get:Optional @get:Input abstract val receipt: Property<String>
    @get:Optional @get:Input abstract val receiptSha256: Property<String>
    @get:Optional @get:Input abstract val librarySha256: Property<String>
    @get:OutputDirectory abstract val jniDir: DirectoryProperty
    @get:OutputDirectory abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun run() {
        val archive = required(sourceArchive.orNull?.asFile?.path, "yajarvis.voskSource")
        stage(
            "native", archive,
            required(receipt.orNull, "yajarvis.voskReceipt"),
            required(receiptSha256.orNull, "yajarvis.voskReceiptSha256"),
            required(librarySha256.orNull, "yajarvis.voskNativeSha256"),
            jniDir.get().asFile.path, assetsDir.get().asFile.path
        )
    }
}

val voskSource = layout.file(providers.gradleProperty("yajarvis.voskSource").map { File(it) })

val stageVoskModel = tasks.register<StageVoskModel>("stageVoskModel") {
    val default = rootProject.file("../.local/models/vosk-model-small-ru-0.22.zip").path
    archive.set(layout.file(providers.gradleProperty("yajarvis.voskModel").orElse(default).map { File(it) }))
    lock.set(layout.projectDirectory.file("model/vosk-model-small-ru-0.22.lock"))
    outputDir.set(layout.buildDirectory.dir("generated/vosk-assets"))
}

val stageVoskSource = tasks.register<StageVoskSource>("stageVoskSource") {
    script.set(layout.projectDirectory.file("stage_vosk.py"))
    sourceArchive.set(voskSource)
    javaDir.set(layout.buildDirectory.dir("generated/vosk-source/java"))
    assetsDir.set(layout.buildDirectory.dir("generated/vosk-source/assets"))
}

val stageVoskNative = tasks.register<StageVoskNative>("stageVoskNative") {
    script.set(layout.projectDirectory.file("stage_vosk.py"))
    sourceArchive.set(voskSource)
    receipt.set(providers.gradleProperty("yajarvis.voskReceipt"))
    receiptSha256.set(providers.gradleProperty("yajarvis.voskReceiptSha256"))
    librarySha256.set(providers.gradleProperty("yajarvis.voskNativeSha256"))
    jniDir.set(layout.buildDirectory.dir("generated/vosk-native/jni"))
    assetsDir.set(layout.buildDirectory.dir("generated/vosk-native/assets"))
    // The bundle behind the receipt is not a declared input: validate it on every run.
    outputs.upToDateWhen { false }
}

// Java sources feed every compilation, also the host unit tests. Only packaging consumes the
// native outputs, so host tests run without libvosk.so and any AAR or APK fails without it.
androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(stageVoskModel, StageVoskModel::outputDir)
        variant.sources.java?.addGeneratedSourceDirectory(stageVoskSource, StageVoskSource::javaDir)
        variant.sources.assets?.addGeneratedSourceDirectory(stageVoskSource, StageVoskSource::assetsDir)
        variant.sources.jniLibs?.addGeneratedSourceDirectory(stageVoskNative, StageVoskNative::jniDir)
        variant.sources.assets?.addGeneratedSourceDirectory(stageVoskNative, StageVoskNative::assetsDir)
    }
}

val testStageVoskModel = tasks.register<TestStageVoskModel>("testStageVoskModel") {
    workDir.set(layout.buildDirectory.dir("tmp/stageVoskModelFixtures"))
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testStageVoskModel) }

/** Red/green tests of stage_vosk.py with synthetic fixtures in temporary directories. */
val testVoskStaging = tasks.register<Exec>("testVoskStaging") {
    inputs.files("stage_vosk.py", "test_stage_vosk.py")
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine("python3", "-I", file("test_stage_vosk.py").path)
    outputs.upToDateWhen { false }
}
tasks.named("check") { dependsOn(testVoskStaging) }

/**
 * Host checks that need only the source archive: no model, no libvosk.so, no device.
 * `check` also runs lint, whose model lists the staged assets and jniLibs, so it needs every input.
 */
tasks.register("hostCheck") {
    dependsOn("testDebugUnitTest", "testReleaseUnitTest", testVoskStaging, testStageVoskModel, "verifyNoMavenVosk")
}
