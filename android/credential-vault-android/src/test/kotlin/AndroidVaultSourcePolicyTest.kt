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
            for (word in forbidden) assertFalse("$name contains '$word'", text.contains(word))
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
            if (name != "AndroidKeystoreSlotCipher.kt") assertFalse("$name deletes keys", text.contains("deleteEntry"))
        }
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
            if (name != "AndroidKeystoreSlotCipher.kt") for (word in crypto) assertFalse("$name contains '$word'", text.contains(word))
            if (name != "AndroidDurableFiles.kt") for (word in system) assertFalse("$name contains '$word'", text.contains(word))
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
