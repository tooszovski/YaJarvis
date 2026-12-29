package local.yajarvis.credential.vault.platform

import android.content.Context
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import local.yajarvis.credential.vault.ReadResult
import local.yajarvis.credential.vault.WriteOutcome
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock

enum class LocalReadinessResult { READY, FAILED, CLEANUP_FAILED, UNSUPPORTED, TIMEOUT, CANCELLED, BUSY }

/**
 * Local device-readiness diagnostic (YJ-236): one random synthetic key-store entry and one random synthetic
 * directory under noBackupFilesDir, synthetic bytes only, no production key, record or directory.
 *
 * [run] executes on the worker of the caller and returns only after the exact cleanup. It starts no worker of its
 * own. The app owns the visible busy state and the monotonic watchdog; the watchdog stops a run with [CancelSignal].
 * One deadline starts before the first file-system access. The gate checks the cancel signal and the deadline before
 * each separately admitted key or file operation. An admitted platform call drains; after a stop no next business
 * operation starts, only the exact cleanup. A cleanup that is not confirmed locks the diagnostic for the life of the
 * process: each later call returns CLEANUP_FAILED, with no retry and no sweep.
 *
 * The real Android behaviour stays unproven until the on-device check.
 */
object LocalReadiness {
    private val lifecycle = ReadinessLifecycle()

    fun run(context: Context, clock: MonotonicClock, cancel: CancelSignal, timeoutMillis: Long): LocalReadinessResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return LocalReadinessResult.UNSUPPORTED
        return lifecycle.run(clock, cancel, timeoutMillis) { AndroidReadinessPort(context.noBackupFilesDir) }
    }
}

/** Thrown only by [ReadinessGate.enter]; no message, no stack. */
internal class ReadinessStop : RuntimeException(null, null, false, false)

/** The common stop condition of one run. The deadline starts when the gate is made. */
internal class ReadinessGate(private val clock: MonotonicClock, private val cancel: CancelSignal, private val timeoutMillis: Long) {
    private val start = clock.nowMillis()
    private var stopped: LocalReadinessResult? = null

    /** The first stop reason, or null. A reason, once seen, stays. */
    fun poll(): LocalReadinessResult? {
        stopped?.let { return it }
        stopped = when {
            cancel.cancelled -> LocalReadinessResult.CANCELLED
            clock.nowMillis() - start >= timeoutMillis -> LocalReadinessResult.TIMEOUT
            else -> null
        }
        return stopped
    }

    fun enter() {
        if (poll() != null) throw ReadinessStop()
    }

    /** Admits exactly one operation: the check comes first, then the operation runs to its end. */
    inline fun <T> admit(operation: () -> T): T {
        enter()
        return operation()
    }
}

internal interface ReadinessPort {
    fun checkKey(gate: ReadinessGate): Boolean
    fun checkFiles(gate: ReadinessGate): Boolean

    /** Removes exactly what this port made and confirms it. Runs also after a stop; it does not use the gate. */
    fun cleanup(): Boolean
}

/** BUSY until the run on the caller worker returned; CLEANUP_FAILED for the rest of the process after a failure. */
internal class ReadinessLifecycle {
    private val state = AtomicInteger(IDLE)

    fun run(clock: MonotonicClock, cancel: CancelSignal, timeoutMillis: Long, open: () -> ReadinessPort): LocalReadinessResult {
        if (state.get() == LOCKED) return LocalReadinessResult.CLEANUP_FAILED
        if (timeoutMillis !in 1..MAX_TIMEOUT_MILLIS) return LocalReadinessResult.TIMEOUT
        if (!state.compareAndSet(IDLE, RUNNING)) {
            return if (state.get() == LOCKED) LocalReadinessResult.CLEANUP_FAILED else LocalReadinessResult.BUSY
        }
        // Any exit without a confirmed cleanup, also an Error, leaves the lock.
        var outcome = LocalReadinessResult.CLEANUP_FAILED
        try {
            outcome = attempt(clock, cancel, timeoutMillis, open)
        } finally {
            state.set(if (outcome == LocalReadinessResult.CLEANUP_FAILED) LOCKED else IDLE)
        }
        return outcome
    }

    private fun attempt(clock: MonotonicClock, cancel: CancelSignal, timeoutMillis: Long, open: () -> ReadinessPort): LocalReadinessResult {
        var gate: ReadinessGate? = null
        var port: ReadinessPort? = null
        var passed = false
        var cleaned = false
        try {
            val g = ReadinessGate(clock, cancel, timeoutMillis)
            gate = g
            val p = g.admit { open() }
            port = p
            g.enter()
            if (p.checkKey(g)) {
                g.enter()
                passed = p.checkFiles(g)
            }
        } catch (_: Exception) {
            passed = false
        } finally {
            cleaned = try { port?.cleanup() ?: true } catch (_: Exception) { false }
        }
        if (!cleaned) return LocalReadinessResult.CLEANUP_FAILED
        val g = gate ?: return LocalReadinessResult.FAILED
        // The outcome is chosen only after the confirmed cleanup, with a fresh look at the stop condition.
        val stop = try { g.poll() } catch (_: Exception) { return LocalReadinessResult.FAILED }
        return stop ?: if (passed) LocalReadinessResult.READY else LocalReadinessResult.FAILED
    }

    private companion object {
        const val IDLE = 0
        const val RUNNING = 1
        const val LOCKED = 2
        const val MAX_TIMEOUT_MILLIS = 15_000L
    }
}

private class AndroidReadinessPort(private val parent: File) : ReadinessPort {
    private val id = UUID.randomUUID().toString()
    private val alias = "yajarvis.preflight.v1.$id"
    private val directory = File(parent, "yajarvis-preflight-$id")
    private var keyOwned = false
    private var directoryOwned = false

    override fun checkKey(gate: ReadinessGate): Boolean {
        val store = gate.admit { KeyStore.getInstance(PROVIDER) }
        gate.admit { store.load(null) }
        if (gate.admit { store.containsAlias(alias) }) return false
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        val generator = gate.admit { KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER) }
        gate.admit { generator.init(spec) }
        // The entry can exist although generation failed, so the cleanup owns it from the admission on.
        val key = gate.admit { keyOwned = true; generator.generateKey() }
        val plain = byteArrayOf(1, 4, 9, 16)
        val aad = byteArrayOf(2, 3, 5)
        val wrong = byteArrayOf(2, 3, 6)
        val wipe = mutableListOf(plain, aad, wrong)
        try {
            val exported = gate.admit { key.encoded }
            if (exported != null) { exported.fill(0); return false }
            val stored = gate.admit { store.getKey(alias, null) } ?: return false
            val storedExport = gate.admit { stored.encoded }
            if (storedExport != null) { storedExport.fill(0); return false }
            val encrypt = gate.admit { Cipher.getInstance(TRANSFORMATION) }
            gate.admit { encrypt.init(Cipher.ENCRYPT_MODE, key) }
            gate.admit { encrypt.updateAAD(aad) }
            val sealed = gate.admit { encrypt.doFinal(plain) }.also { wipe += it }
            val nonce = gate.admit { encrypt.iv }?.also { wipe += it } ?: return false
            val decrypt = gate.admit { Cipher.getInstance(TRANSFORMATION) }
            gate.admit { decrypt.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce)) }
            gate.admit { decrypt.updateAAD(aad) }
            val opened = gate.admit { decrypt.doFinal(sealed) }.also { wipe += it }
            if (!plain.contentEquals(opened)) return false
            val tampered = gate.admit { Cipher.getInstance(TRANSFORMATION) }
            gate.admit { tampered.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce)) }
            gate.admit { tampered.updateAAD(wrong) }
            return try { gate.admit { tampered.doFinal(sealed) }.fill(0); false } catch (_: AEADBadTagException) { true }
        } finally {
            wipe.forEach { it.fill(0) }
        }
    }

    override fun checkFiles(gate: ReadinessGate): Boolean {
        if (!gate.admit { directory.mkdir() }) return false
        directoryOwned = true
        // One admitted transaction of the trusted adapter: the directory check and the sync of the parent.
        val files = gate.admit { AndroidDurableFiles.prepare(directory) }
        val fixture = byteArrayOf(17, 23, 42, 99)
        try {
            // One admitted atomic durable transaction: temporary write and sync, rename, directory sync. Once
            // admitted it drains to its end; the gate stops only the next operation.
            if (gate.admit { files.replace(RECORD, fixture) } != WriteOutcome.DURABLE) return false
            val read = gate.admit { files.read(RECORD, fixture.size) }
            if (read !is ReadResult.Bytes) return false
            return try { fixture.contentEquals(read.bytes) } finally { read.bytes.fill(0) }
        } finally {
            fixture.fill(0)
        }
    }

    override fun cleanup(): Boolean {
        var ok = true
        if (keyOwned) {
            ok = try {
                val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
                if (store.containsAlias(alias)) store.deleteEntry(alias)
                !store.containsAlias(alias)
            } catch (_: Exception) {
                false
            }
        }
        if (directoryOwned) {
            val removed = try {
                ExactReadinessCleanup.remove(directory, RECORD, PlatformReadinessCleanup)
            } catch (_: Exception) {
                false
            }
            ok = ok && removed
        }
        return ok
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val RECORD = "vault.ready"
    }
}

internal interface ReadinessCleanupSteps {
    fun directoryState(directory: File): Int
    fun unlink(file: File)
    fun rmdir(directory: File)
    fun sync(parent: File): Boolean
}

internal object ExactReadinessCleanup {
    const val ABSENT = 0
    const val DIRECTORY = 1
    fun remove(directory: File, record: String, steps: ReadinessCleanupSteps): Boolean {
        when (steps.directoryState(directory)) {
            ABSENT -> return steps.sync(directory.parentFile ?: return false)
            DIRECTORY -> Unit
            else -> return false
        }
        for (name in listOf(record, record + AndroidDurableFiles.TEMP_SUFFIX)) {
            steps.unlink(File(directory, name))
        }
        steps.rmdir(directory)
        if (steps.directoryState(directory) != ABSENT) return false
        return steps.sync(directory.parentFile ?: return false)
    }
}

/**
 * Android exposes public Os.remove for both the exact file and empty directory targets.
 * ENOENT is the only accepted absence; all other errno values fail closed.
 * The randomized directory is app-private and only this serialized worker owns it.
 */
private object PlatformReadinessCleanup : ReadinessCleanupSteps {
    override fun directoryState(directory: File): Int = try {
        if (OsConstants.S_ISDIR(Os.lstat(directory.path).st_mode)) ExactReadinessCleanup.DIRECTORY else -1
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) ExactReadinessCleanup.ABSENT else throw e
    }
    override fun unlink(file: File) {
        try { Os.remove(file.path) } catch (e: ErrnoException) { if (e.errno != OsConstants.ENOENT) throw e }
    }
    override fun rmdir(directory: File) {
        try { Os.remove(directory.path) } catch (e: ErrnoException) { if (e.errno != OsConstants.ENOENT) throw e }
    }
    override fun sync(parent: File): Boolean = AndroidDurableFiles.syncDirectory(parent)
}
