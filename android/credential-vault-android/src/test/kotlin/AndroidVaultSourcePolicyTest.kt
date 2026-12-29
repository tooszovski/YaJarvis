package local.yajarvis.credential.vault.platform

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-172: source rules of the Android adapters. A host test: it reads the sources and the manifest, it calls no
 * Android API. It does not prove the platform behaviour; that is the API 30 proof (YJ-111 T3, G3).
 */
class AndroidVaultSourcePolicyTest {

    private val main: File by lazy {
        val path = System.getProperty("yajarvis.credentialVaultAndroidMain")
        assertTrue("yajarvis.credentialVaultAndroidMain is not set", !path.isNullOrEmpty())
        File(path)
    }

    private fun sources(): Map<String, String> {
        val files = File(main, "kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no main sources", files.isNotEmpty())
        return files.associate { it.name to it.readText() }
    }

    @Test
    fun theManifestAsksForNoPermissionAndDeclaresNoComponent() {
        val manifest = File(main, "AndroidManifest.xml").readText()
        for (word in listOf("uses-permission", "INTERNET", "<application", "<activity", "<service", "<receiver", "<provider")) {
            assertFalse("manifest contains '$word'", manifest.contains(word))
        }
    }

    @Test
    fun noSourceUsesNetworkLogsSharedStorageOrTextFromBytes() {
        val forbidden = listOf(
            "java.net", "javax.net", "Socket", "URL", "Http", "Log.", "println", "printStackTrace", "Thread.sleep",
            "SharedPreferences", "openFileOutput", "filesDir", "getFilesDir", "cacheDir", "getExternal", "externalCache",
            "MODE_WORLD", "AtomicFile", "decodeToString", "toCharArray", "Charsets", "Fake", "canary",
            "setUserAuthenticationRequired(false)", "setEntry", "setKeyEntry", "getEntry", ".encoded", "getEncoded"
        )
        for ((name, text) in sources()) {
            for (word in forbidden) {
                if (name == "LocalReadiness.kt" && word == ".encoded") continue
                assertFalse("$name contains '$word'", text.contains(word))
            }
            assertFalse("$name builds a String from bytes", Regex("""\bString\(""").containsMatchIn(text))
        }
    }

    /**
     * YJ-185 (YJ-180 M2): key deletion is allowed in exactly one controlled place. `deleteEntry` is called once, in
     * `destroyKeysBelow` of the cipher, only for an alias that [AndroidKeystoreSlotCipher.generationOf] parsed for
     * the slot, and only below the bound.
     */
    @Test
    fun keyDeletionHappensOnlyInOneControlledPlace() {
        val src = sources()
        for ((name, text) in src) {
            if (name != "AndroidKeystoreSlotCipher.kt" && name != "LocalReadiness.kt") assertFalse("$name deletes keys", text.contains("deleteEntry"))
        }
        assertEquals(emptyList<String>(), diagnosticViolations(src.getValue("LocalReadiness.kt")))
        val cipher = src.getValue("AndroidKeystoreSlotCipher.kt")
        assertEquals(1, Regex("""\.deleteEntry\(""").findAll(cipher).count())
        assertEquals(1, Regex("""\.aliases\(\)""").findAll(cipher).count())
        val destroy = cipher.substringAfter("override fun destroyKeysBelow(").substringBefore("private fun keyStore(")
        assertTrue(destroy.contains("val generation = generationOf(slot, alias) ?: continue"))
        assertTrue(destroy.contains("if (generation < bound) store.deleteEntry(alias)"))
        assertTrue(destroy.contains(".aliases()"))
        // YJ-194: a deletion that the provider does not confirm throws, so the vault reports the cleanup as pending.
        val delete = destroy.indexOf("store.deleteEntry(alias)")
        val confirm = destroy.indexOf("check(!store.containsAlias(alias))")
        assertTrue("delete=$delete confirm=$confirm", delete in 0 until confirm)
        assertFalse(destroy.contains("catch"))
        // Outside destroyKeysBelow: no deletion and no alias listing.
        val rest = cipher.replace(destroy, "")
        assertFalse(rest.contains("deleteEntry("))
        assertFalse(rest.contains(".aliases()"))
    }

    /** YJ-236: the diagnostic obeys its rules, and no other source names its alias or directory. */
    @Test
    fun theDiagnosticStaysExactAndIsolated() {
        val src = sources()
        assertEquals(emptyList<String>(), diagnosticViolations(src.getValue("LocalReadiness.kt")))
        for ((name, text) in src) {
            if (name == "LocalReadiness.kt") continue
            for (word in listOf("yajarvis.preflight", "yajarvis-preflight", "ReadinessGate", "LocalReadiness")) {
                assertFalse("$name contains '$word'", text.contains(word))
            }
        }
    }

    /** YJ-236: negative fixtures. Each changed copy of the real source breaks at least one rule. */
    @Test
    fun theDiagnosticRulesRejectChangedSources() {
        val real = sources().getValue("LocalReadiness.kt")
        val changes = listOf(
            "gate.admit { stored.encoded }" to "gate.admit { stored.getEncoded() }",
            "if (exported != null) { exported.fill(0); return false }" to "exported?.fill(0)",
            "gate.admit { encrypt.doFinal(plain) }" to "encrypt.doFinal(plain)",
            "gate.admit { files.replace(RECORD, fixture) }" to "files.replace(RECORD, fixture)",
            "gate.admit { store.load(null) }" to "store.load(null)",
            "\"yajarvis.preflight.v1.\$id\"" to "AndroidKeystoreSlotCipher.alias(CredentialSlot.OPENAI_OWNER_KEY, 1L)",
            "\"yajarvis.preflight.v1.\$id\"" to "\"yajarvis.credential-vault.v2.slot2.g1\"",
            "if (store.containsAlias(alias)) store.deleteEntry(alias)" to "store.deleteEntry(alias)",
            "store.deleteEntry(alias)" to "store.deleteEntry(other)",
            "if (keyOwned) {" to "if (true) {",
            "keyOwned = true; generator.generateKey()" to "generator.generateKey()",
            "File(parent, \"yajarvis-preflight-\$id\")" to "File(parent, \"yajarvis-credential-vault\")",
            "File(directory, name)" to "File(parent, name)",
            "return lifecycle.run(" to "Thread { }.start(); return lifecycle.run(",
            "return try { gate.admit { tampered.doFinal(sealed) }.fill(0); false } catch (_: AEADBadTagException) { true }" to "return true",
            "fixture.contentEquals(read.bytes)" to "true",
            "directoryOwned = true" to "Unit",
            "if (gate.admit { store.containsAlias(alias) }) return false" to "Unit",
        )
        for ((from, to) in changes) {
            assertTrue("fixture '$from' is not in the source", real.contains(from))
            assertFalse("no rule rejects '$to'", diagnosticViolations(real.replace(from, to)).isEmpty())
        }
        val changedAlias = real.replace("store.deleteEntry(alias)", "store.deleteEntry(other)")
        assertTrue(diagnosticViolations(changedAlias).contains("deleteEntry argument or count"))
        val unguardedWrite = real.replace("gate.admit { files.replace(RECORD, fixture) }", "files.replace(RECORD, fixture)")
        assertTrue(diagnosticViolations(unguardedWrite).contains("not admitted: replace("))
        assertFalse(diagnosticViolations(real + "\nval raw = secret.encoded\n").isEmpty())
        assertFalse(diagnosticViolations(real + "\nfun sweep() = store.deleteEntry(alias)\n").isEmpty())
        assertFalse(diagnosticViolations(real.replace("override fun cleanup(): Boolean {", "override fun cleanup(): Boolean { gate.enter()")).isEmpty())
    }

    /**
     * YJ-236: the rules of `LocalReadiness.kt`. An empty list means that [text] obeys them. The rules work on the text
     * only; the behaviour is in `LocalReadinessTest`.
     */
    private fun diagnosticViolations(text: String): List<String> {
        val out = mutableListOf<String>()
        fun need(ok: Boolean, rule: String) { if (!ok) out += rule }
        val lines = text.lines().map { it.trim() }
        val norm = lines.joinToString("\n")

        // Key export probes: exactly two, each admitted, each checked for null and wiped on the next line.
        need(lines.filter { it.contains("encoded", ignoreCase = true) } == listOf(
            "val exported = gate.admit { key.encoded }",
            "val storedExport = gate.admit { stored.encoded }",
        ), "export probe expressions")
        need(norm.contains("val exported = gate.admit { key.encoded }\nif (exported != null) { exported.fill(0); return false }"), "export probe check")
        need(norm.contains("val storedExport = gate.admit { stored.encoded }\nif (storedExport != null) { storedExport.fill(0); return false }"), "stored export probe check")

        // One random diagnostic alias, assigned once; no production alias, record directory or vault symbol.
        need("private val id = UUID.randomUUID().toString()" in lines, "alias id")
        need("private val alias = \"yajarvis.preflight.v1.\$id\"" in lines, "alias expression")
        need(Regex("""\balias\s*=[^=]""").findAll(text).count() == 1, "alias assignment count")
        for (word in listOf("AndroidKeystoreSlotCipher", "ALIAS_PREFIX", "CredentialSlot", "CredentialVault", "credential-vault", "slot", "Slot", ".aliases()")) {
            need(!text.contains(word), "references '$word'")
        }
        fun args(call: String) = Regex(Regex.escape(call) + """\(([^)]*)\)""").findAll(text).map { it.groupValues[1] }.toList()
        need(args("containsAlias").let { it.isNotEmpty() && it.all { arg -> arg == "alias" } }, "containsAlias argument")
        need(args("getKey") == listOf("alias, null"), "getKey argument")
        need(args("deleteEntry") == listOf("alias"), "deleteEntry argument or count")
        need(Regex("""KeyGenParameterSpec\.Builder\((\w+),""").findAll(text).map { it.groupValues[1] }.toList() == listOf("alias"), "key spec alias")
        need(norm.contains("val key = gate.admit { keyOwned = true; generator.generateKey() }"), "key ownership before generation")

        // Deletion: only in the cleanup, only of an owned entry that is present, confirmed after.
        val cleanup = norm.substringAfter("override fun cleanup(): Boolean {", "")
        val owned = cleanup.indexOf("if (keyOwned) {")
        val delete = cleanup.indexOf("if (store.containsAlias(alias)) store.deleteEntry(alias)")
        val confirm = cleanup.indexOf("!store.containsAlias(alias)")
        need(owned in 0 until delete && delete < confirm, "deletion ownership and confirmation")
        need(!cleanup.contains("gate"), "cleanup uses the gate")
        need(norm.contains("if (directoryOwned) {\nval removed = try {\nExactReadinessCleanup.remove(directory, RECORD, PlatformReadinessCleanup)"), "owned file cleanup")
        need(norm.contains("Os.lstat(directory.path)") && norm.contains("Os.remove(file.path)") && norm.contains("Os.remove(directory.path)"), "exact cleanup calls")
        need(norm.contains("if (gate.admit { store.containsAlias(alias) }) return false"), "alias precheck")
        need(norm.contains("return try { gate.admit { tampered.doFinal(sealed) }.fill(0); false } catch (_: AEADBadTagException) { true }"), "wrong aad")
        need(norm.contains("fixture.contentEquals(read.bytes)"), "fixture equality")
        need(norm.contains("if (!gate.admit { directory.mkdir() }) return false\ndirectoryOwned = true"), "directory ownership")

        // Files: one random directory under the given parent, and the two record names inside it.
        need(Regex("""\bFile\(([^)]*)\)""").findAll(text).map { it.groupValues[1] }.toList().sorted() ==
            listOf("directory, name", "parent, \"yajarvis-preflight-\$id\"").sorted(), "file expressions")
        need("const val RECORD = \"vault.ready\"" in lines, "record name")

        // Each platform call of the business steps is on a line that the gate admits.
        val steps = norm.substringAfter("override fun checkKey(gate: ReadinessGate): Boolean {", "").substringBefore("override fun cleanup(")
        need(steps.isNotEmpty(), "business steps")
        val tokens = listOf("getInstance(", "load(", "containsAlias(", ".init(", "generateKey(", "getKey(", "encoded", "updateAAD(", "doFinal(", ".iv", "mkdir(", "prepare(", "replace(", "read(")
        for (line in steps.lines()) for (token in tokens) {
            if (line.contains(token) && !line.contains("gate.admit {")) out += "not admitted: $token"
        }

        // The caller owns the worker: no own worker, no wait primitive.
        for (word in listOf("Thread", "Executor", "CountDownLatch", "Future", ".start()", "AtomicReference", "synchronized")) {
            need(!text.contains(word), "uses '$word'")
        }
        return out
    }

    /** YJ-185: a key is made only by seal, only for an alias that does not exist yet; open never makes a key. */
    @Test
    fun sealMakesANewKeyForEachGenerationAndOpenNeverMakesOne() {
        val cipher = sources().getValue("AndroidKeystoreSlotCipher.kt")
        val create = cipher.substringAfter("private fun createKey(").substringBefore("internal companion object")
        val guard = create.indexOf("check(!keyStore().containsAlias(alias))")
        val generate = create.indexOf("generator.generateKey()")
        assertTrue("guard=$guard generate=$generate", guard in 0 until generate)
        // The definition and exactly one call.
        assertEquals(2, Regex("""createKey\(""").findAll(cipher).count())
        val seal = cipher.substringAfter("override fun seal(").substringBefore("override fun open(")
        val open = cipher.substringAfter("override fun open(").substringBefore("override fun destroyKeysBelow(")
        assertTrue(seal.contains("createKey(slot, generation)"))
        assertFalse(open.contains("createKey"))
        assertTrue(open.contains("existingKey(slot, generation)"))
        // The old fixed alias of each slot is gone: each alias names a generation.
        assertFalse(cipher.contains("\".v1\""))
    }

    /** YJ-185 (YJ-180 M1): one vault for each process, bound to the canonical directory. */
    @Test
    fun theCompositionBindsOneVaultToTheCanonicalDirectory() {
        val text = sources().getValue("AndroidCredentialVault.kt")
        assertTrue(text.contains("File(context.noBackupFilesDir, DIRECTORY).canonicalFile"))
        assertTrue(text.contains("binding.bind(directory.path, clock)"))
        // The vault is made only inside the binding.
        val create = text.substringAfter("fun create(").substringBefore("class VaultBindingConflict")
        val bind = create.indexOf("binding.bind(")
        val make = create.indexOf("CredentialVault(")
        assertTrue("bind=$bind make=$make", bind in 0 until make)
        assertEquals(1, Regex("""\bCredentialVault\(""").findAll(text).count())
    }

    @Test
    fun cryptoAndKeyStoreCodeStaysInTheCipherAndSystemCallsInTheFileAdapter() {
        val src = sources()
        val crypto = listOf("javax.crypto", "AndroidKeyStore", "KeyGenParameterSpec", "java.security.KeyStore")
        val system = listOf("android.system", "Os.")
        for ((name, text) in src) {
            if (name != "AndroidKeystoreSlotCipher.kt" && name != "LocalReadiness.kt") for (word in crypto) assertFalse("$name contains '$word'", text.contains(word))
            if (name != "AndroidDurableFiles.kt" && name != "LocalReadiness.kt") for (word in system) assertFalse("$name contains '$word'", text.contains(word))
        }
        val cipher = src.getValue("AndroidKeystoreSlotCipher.kt")
        for (word in listOf("BLOCK_MODE_GCM", "ENCRYPTION_PADDING_NONE", "setRandomizedEncryptionRequired(true)", "KEY_BITS = 256", "TAG_BITS = 128")) {
            assertTrue("cipher lacks '$word'", cipher.contains(word))
        }
        // The cipher never sets its own nonce for encryption: the provider makes it.
        assertEquals(1, Regex("""GCMParameterSpec\(""").findAll(cipher).count())
    }

    @Test
    fun recordsGoToTheNoBackupDirectoryAndEachReplaceSyncsTheRecordAndTheDirectory() {
        val src = sources()
        assertTrue(src.getValue("AndroidCredentialVault.kt").contains("context.noBackupFilesDir"))
        val files = src.getValue("AndroidDurableFiles.kt")
        for (word in listOf("fd.sync()", "Os.rename(", "Os.fsync(", "Os.stat(", "OsConstants.ENOENT")) {
            assertTrue("file adapter lacks '$word'", files.contains(word))
        }
        // The order inside replace: sync of the temporary record, rename, sync of the directory.
        val body = files.substringAfter("override fun replace(").substringBefore("internal companion object")
        val sync = body.indexOf("fd.sync()")
        val rename = body.indexOf("Os.rename(")
        val dir = body.indexOf("syncDirectory(directory)")
        assertTrue("order: sync=$sync rename=$rename dir=$dir", sync in 0 until rename && rename < dir)
    }

    /**
     * YJ-194: the adapter is made only after [DirectoryPreparation] confirmed the directory, and the platform step of
     * that check is the real directory sync. The behaviour of the check is in [DirectoryPreparationTest].
     */
    @Test
    fun theAdapterIsMadeOnlyAfterTheDirectoryEntryIsSynced() {
        val files = sources().getValue("AndroidDurableFiles.kt")
        val prepare = files.substringAfter("fun prepare(directory: File): AndroidDurableFiles {").substringBefore("}")
        val check = prepare.indexOf("DirectoryPreparation.prepare(directory, PlatformDirectorySteps)")
        val make = prepare.indexOf("AndroidDurableFiles(directory)")
        assertTrue("check=$check make=$make", check in 0 until make)
        assertTrue(files.contains("override fun sync(directory: File): Boolean = syncDirectory(directory)"))
        // The engine of the check has no platform call: it only sees the steps.
        val engine = sources().getValue("DirectoryPreparation.kt")
        assertTrue(engine.contains("if (!steps.sync(parent)) throw VaultDirectoryUnavailable()"))
        assertFalse(engine.contains("mkdir"))
    }
}
