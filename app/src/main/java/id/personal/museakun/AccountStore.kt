package id.personal.museakun

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.LinkedHashSet
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Persists the account list in a small binary file (`accounts.dat`) with an
 * `accounts.bak` backup that is restored when the main file is unreadable.
 *
 * The on-disk format is kept identical to earlier versions of the app so
 * existing account data stays readable after an upgrade.
 */
class AccountStore(dir: File) {

    class Account(val id: String, val name: String, val url: String) {
        fun profileName(): String = "muse_" + id
    }

    private class State {
        var nextNumber: Long = 1L
        var activeId: String = ""
        val accounts: MutableList<Account> = ArrayList()
        val pendingDeletes: MutableSet<String> = LinkedHashSet()

        fun copy(): State {
            val state = State()
            state.nextNumber = nextNumber
            state.activeId = activeId
            state.accounts.addAll(accounts)
            state.pendingDeletes.addAll(pendingDeletes)
            return state
        }
    }

    private val file: File
    private val backup: File
    private var state: State = State()
    private var recoveredBackupFlag: Boolean = false

    /**
     * Called on the writer thread when a background save fails. The UI layer
     * sets this to surface a storage error; the in-memory state stays valid
     * and the next successful save rewrites the whole file.
     */
    var onWriteError: (() -> Unit)? = null

    // Saves run on a single background thread so fsync never blocks the UI.
    // Bursts (for example rememberUrl during SPA navigation) coalesce: only
    // the newest snapshot is written, always as one complete atomic file.
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "museakun-store-writer").apply { isDaemon = true }
    }
    private val pendingBytes = AtomicReference<ByteArray?>(null)
    private val writerScheduled = AtomicReference(false)

    init {
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Folder data tidak bisa dibuat.")
        }
        file = File(dir, "accounts.dat")
        backup = File(dir, "accounts.bak")
        if (file.exists() || backup.exists()) {
            try {
                state = decode(Files.readAllBytes(file.toPath()))
            } catch (e: IOException) {
                try {
                    state = decode(Files.readAllBytes(backup.toPath()))
                    recoveredBackupFlag = true
                    Files.copy(
                        backup.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (unused: IOException) {
                    throw IOException("Data akun gagal dibaca. Data asli tetap disimpan.", e)
                }
            }
        }
    }

    private fun commit(newState: State) {
        state = newState
        pendingBytes.set(encode(newState))
        if (writerScheduled.compareAndSet(false, true)) {
            writer.execute { drainWrites() }
        }
    }

    private fun drainWrites() {
        while (true) {
            val bytes = pendingBytes.getAndSet(null)
            if (bytes == null) {
                writerScheduled.set(false)
                // A commit may have raced in between; re-check before idling.
                if (pendingBytes.get() == null) {
                    return
                }
                if (!writerScheduled.compareAndSet(false, true)) {
                    return
                }
                continue
            }
            try {
                writeAtomically(bytes)
            } catch (unused: IOException) {
                onWriteError?.invoke()
            }
        }
    }

    private fun writeAtomically(bytes: ByteArray) {
        val tmp = File(file.parentFile, "accounts.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (file.isFile) {
                Files.copy(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (unused: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    /** Waits until queued saves have reached disk (used before exiting). */
    fun awaitWrites(timeoutMs: Long = 3000) {
        val latch = CountDownLatch(1)
        writer.execute { latch.countDown() }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (unused: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun indexOf(id: String): Int {
        for (i in state.accounts.indices) {
            if (state.accounts[i].id == id) {
                return i
            }
        }
        return -1
    }

    @Synchronized
    fun accounts(): List<Account> = Collections.unmodifiableList(state.accounts)

    @Synchronized
    fun activate(id: String) {
        if (find(id) == null || state.activeId == id) {
            return
        }
        val copy = state.copy()
        copy.activeId = id
        commit(copy)
    }

    @Synchronized
    fun active(): Account? = find(state.activeId)

    @Synchronized
    fun add(name: String): Account {
        val copy = state.copy()
        val account = Account(UUID.randomUUID().toString(), validName(name), HOME)
        copy.accounts.add(account)
        copy.nextNumber++
        copy.activeId = account.id
        commit(copy)
        return account
    }

    @Synchronized
    fun deletionComplete(profileName: String) {
        if (state.pendingDeletes.contains(profileName)) {
            val copy = state.copy()
            copy.pendingDeletes.remove(profileName)
            commit(copy)
        }
    }

    @Synchronized
    fun find(id: String?): Account? {
        for (account in state.accounts) {
            if (account.id == id) {
                return account
            }
        }
        return null
    }

    @Synchronized
    fun nextName(): String {
        val used = HashSet<String>()
        for (account in state.accounts) {
            used.add(account.name)
        }
        var number = 1L
        while (true) {
            val candidate = "Akun " + number
            if (!used.contains(candidate)) {
                return candidate
            }
            number++
        }
    }

    @Synchronized
    fun pendingDeletes(): Set<String> = Collections.unmodifiableSet(state.pendingDeletes)

    fun recoveredBackup(): Boolean = recoveredBackupFlag

    @Synchronized
    fun rememberUrl(id: String, url: String?) {
        val account = find(id) ?: return
        if (url == null || url == account.url || url.length > MAX_URL_LENGTH ||
            !url.startsWith("https://")
        ) {
            return
        }
        val copy = state.copy()
        copy.accounts[indexOf(id)] = Account(id, account.name, url)
        commit(copy)
    }

    @Synchronized
    fun remove(id: String) {
        val account = find(id) ?: return
        val copy = state.copy()
        val index = indexOf(id)
        copy.accounts.removeAt(index)
        copy.pendingDeletes.add(account.profileName())
        if (id == copy.activeId) {
            copy.activeId = if (copy.accounts.isEmpty()) {
                ""
            } else {
                copy.accounts[Math.min(index, copy.accounts.size - 1)].id
            }
        }
        commit(copy)
    }

    @Synchronized
    fun rename(id: String, name: String) {
        val account = find(id) ?: return
        val copy = state.copy()
        copy.accounts[indexOf(id)] = Account(id, validName(name), account.url)
        commit(copy)
    }

    companion object {
        const val HOME = "https://muse.ai"
        private const val MAGIC = 1296117809
        private const val MAX_URL_LENGTH = 16384

        private fun decode(bytes: ByteArray): State {
            try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readInt() != MAGIC) {
                        throw IOException("Format data salah.")
                    }
                    val state = State()
                    state.nextNumber = input.readLong()
                    state.activeId = readString(input)
                    if (state.nextNumber < 1) {
                        throw IOException("Nomor akun rusak.")
                    }
                    val count = readCount(input, 12)
                    val ids = LinkedHashSet<String>()
                    for (i in 0 until count) {
                        val id = readString(input)
                        val name = readString(input)
                        val url = readString(input)
                        if (UUID.fromString(id).toString() != id || !ids.add(id)) {
                            throw IOException("ID akun rusak.")
                        }
                        validName(name)
                        if (!url.startsWith("https://") || url.length > MAX_URL_LENGTH) {
                            throw IOException("Alamat akun rusak.")
                        }
                        state.accounts.add(Account(id, name, url))
                    }
                    val deleteCount = readCount(input, 4)
                    for (i in 0 until deleteCount) {
                        val profile = readString(input)
                        if (!profile.startsWith("muse_") || ids.contains(profile.substring(5))) {
                            throw IOException("Antrean hapus rusak.")
                        }
                        UUID.fromString(profile.substring(5))
                        state.pendingDeletes.add(profile)
                    }
                    if (input.available() != 0 ||
                        (state.activeId.isNotEmpty() && !ids.contains(state.activeId))
                    ) {
                        throw IOException("Data akun tidak konsisten.")
                    }
                    return state
                }
            } catch (e: IllegalArgumentException) {
                throw IOException("Data akun rusak.", e)
            }
        }

        private fun encode(state: State): ByteArray {
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { out ->
                out.writeInt(MAGIC)
                out.writeLong(state.nextNumber)
                writeString(out, state.activeId)
                out.writeInt(state.accounts.size)
                for (account in state.accounts) {
                    writeString(out, account.id)
                    writeString(out, account.name)
                    writeString(out, account.url)
                }
                out.writeInt(state.pendingDeletes.size)
                for (profile in state.pendingDeletes) {
                    writeString(out, profile)
                }
            }
            return buffer.toByteArray()
        }

        private fun readCount(input: DataInputStream, minEntryBytes: Int): Int {
            val count = input.readInt()
            if (count < 0 || count > input.available() / minEntryBytes) {
                throw IOException("Jumlah entri rusak.")
            }
            return count
        }

        private fun readString(input: DataInputStream): String {
            val length = input.readInt()
            if (length < 0 || length > input.available()) {
                throw IOException("Teks data rusak.")
            }
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return String(bytes, StandardCharsets.UTF_8)
        }

        private fun validName(name: String?): String {
            val trimmed = name?.trim() ?: ""
            if (trimmed.isEmpty() || trimmed.length > 80) {
                throw IllegalArgumentException("Nama akun harus berisi 1–80 karakter.")
            }
            return trimmed
        }

        private fun writeString(out: DataOutputStream, value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }
    }
}
