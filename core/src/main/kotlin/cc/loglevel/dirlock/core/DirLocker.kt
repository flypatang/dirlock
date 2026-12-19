package cc.loglevel.dirlock.core

import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.CancellationException

/**
 * Stateless, resumable folder locker. Lock and unlock may be interrupted at any storage call and re-run.
 * Lock encrypts each plain file to `<hex>.dlk.part`, verifies it, renames it, then deletes the original.
 * Unlock decrypts each `<hex>.dlk` to `<name>.dlk.part`, renames it to the plain name, then deletes the `.dlk`.
 *
 * Only own temp files (see [Format]) are ever deleted by cleanup. Any other file is user data.
 */
class DirLocker(private val tree: FileTree, private val random: SecureRandom = SecureRandom()) {

    private val cipher = FileCipher(random)

    /** [size] is captured while the file exists: a file deleted during processing reports size 0. */
    private class Entry(val node: Node, val parent: Node, val path: String) {
        val name: String get() = node.name
        val size: Long = node.size
    }

    fun status(): Status {
        var encrypted = 0
        var encryptedBytes = 0L
        var plain = 0
        var plainBytes = 0L
        for (e in walk()) {
            when {
                isKey(e) || isOwnTemp(e) -> Unit
                isEncrypted(e) -> {
                    encrypted++
                    encryptedBytes += e.node.size
                }
                else -> {
                    plain++
                    plainBytes += e.node.size
                }
            }
        }
        return Status(rootKeyNode() != null, encrypted, plain, plainBytes, encryptedBytes)
    }

    fun lock(
        password: CharArray,
        iterations: Int = Format.DEFAULT_ITERATIONS,
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {},
    ): Result {
        val existingKey = rootKeyNode()
        val dek = if (existingKey == null) {
            deleteParts()
            probeStorage()
            createKey(password, iterations)
        } else {
            unwrapKey(existingKey, password)
        }
        try {
            if (existingKey != null) deleteParts()
            val files = walk().filter(::isPlain)
            // Encrypt and verify both read the whole plaintext, so the total is twice the plaintext size.
            val progress = ProgressTracker(files.size, 2 * files.sumOf { it.size }, onProgress)
            val failures = mutableListOf<Failure>()
            var processed = 0
            var cancelled = false
            for (entry in files) {
                if (isCancelled()) {
                    cancelled = true
                    break
                }
                progress.start(entry.name)
                try {
                    encryptOne(entry, dek, progress, isCancelled)
                    processed++
                } catch (e: CancelledMidFile) {
                    cancelled = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: Exception) {
                    failures += Failure(entry.path, describe(e))
                }
                progress.finish(2 * entry.size)
            }
            return Result(processed, failures, cancelled)
        } finally {
            dek.fill(0)
        }
    }

    fun unlock(
        password: CharArray,
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {},
    ): Result {
        val keyNode = rootKeyNode() ?: throw NotLockedException()
        val dek = unwrapKey(keyNode, password)
        try {
            deleteParts()
            // Every encrypted-named file. A file without a valid header is a failure and is left untouched.
            val candidates = walk().filter(::isEncrypted)
            val progress = ProgressTracker(candidates.size, candidates.sumOf { it.size }, onProgress)
            val failures = mutableListOf<Failure>()
            var processed = 0
            var cancelled = false
            for (entry in candidates) {
                if (isCancelled()) {
                    cancelled = true
                    break
                }
                progress.start(entry.name)
                try {
                    decryptOne(entry, dek, progress, isCancelled)
                    processed++
                } catch (e: CancelledMidFile) {
                    cancelled = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: Exception) {
                    failures += Failure(entry.path, describe(e))
                }
                progress.finish(entry.size)
            }
            // A walk that throws propagates: an unreadable folder must never look empty.
            if (!cancelled && failures.isEmpty() && processed == candidates.size &&
                walk().none(::isEncrypted)
            ) {
                try {
                    tree.delete(keyNode)
                } catch (e: Exception) {
                    failures += Failure(Format.KEY_FILE_NAME, describe(e))
                }
            }
            return Result(processed, failures, cancelled)
        } finally {
            dek.fill(0)
        }
    }

    private fun encryptOne(entry: Entry, dek: ByteArray, progress: ProgressTracker, isCancelled: () -> Boolean) {
        val encName = randomHex() + Format.ENCRYPTED_SUFFIX
        val partName = encName + Format.PART_SUFFIX
        var part: Node? = null
        try {
            val created = tree.createFile(entry.parent, partName)
            part = created
            if (created.name != partName) throw UnsupportedStorageException("Storage renamed $partName to ${created.name}")

            val digest = tree.openInput(entry.node).use { plain ->
                tree.openOutput(created).use { out ->
                    cipher.encrypt(dek, entry.name, plain, out, isCancelled) { progress.bytes(it) }
                }
            }
            val verified = tree.openInput(created).use { input ->
                cipher.decrypt(dek, input, NullOutputStream, isCancelled) { progress.bytes(it) }
            }
            if (verified.name != entry.name) throw CorruptFileException("Verification: name mismatch")
            if (!verified.sha256.contentEquals(digest)) throw CorruptFileException("Verification: content mismatch")

            // If rename throws, its outcome is unknown: the old node is not used for cleanup.
            // Both copies stay on disk; the .part is removed by pattern on the next run.
            part = null
            val renamed = tree.rename(created, encName)
            part = renamed
            if (renamed.name != encName) throw UnsupportedStorageException("Storage renamed $encName to ${renamed.name}")
            part = null
            tree.delete(entry.node)
        } catch (e: Exception) {
            cleanup(part)
            throw e
        }
    }

    private fun decryptOne(entry: Entry, dek: ByteArray, progress: ProgressTracker, isCancelled: () -> Boolean) {
        val partName = entry.name + Format.PART_SUFFIX
        var part: Node? = null
        var plainName = ""
        try {
            tree.openInput(entry.node).use { input ->
                val header = cipher.readHeader(dek, input)
                plainName = header.name
                try {
                    val node = tree.createFile(entry.parent, partName)
                    part = node
                    if (node.name != partName) throw UnsupportedStorageException("Storage renamed $partName to ${node.name}")
                    tree.openOutput(node).use { out ->
                        cipher.decryptBody(header, input, out, isCancelled) { progress.bytes(it) }
                    }
                } finally {
                    header.fileKey.fill(0)
                }
            }

            val partNode = part ?: throw IllegalStateException("Decrypted part missing")
            val siblings = tree.list(entry.parent)
            val existing = siblings.firstOrNull { !it.isDirectory && it.name == plainName }
            if (existing != null && identical(existing, partNode)) {
                // Leftover of an interrupted unlock: the plaintext is already in place.
                tree.delete(partNode)
                part = null
                tree.delete(entry.node)
                return
            }
            val target = freeName(siblings.mapTo(HashSet()) { it.name }, plainName)
            // The rename outcome may be unknown, so the .part is not cleaned up from here.
            part = null
            val renamed = tree.rename(partNode, target)
            // A storage that silently keeps the old name leaves the data only in the temp file.
            // Such a result is a failed rename: the .dlk is kept, and the .part is left for the next run.
            if (Format.isEncryptedTempName(renamed.name) || Format.isEncryptedName(renamed.name) ||
                !FileCipher.isValidPlainName(renamed.name)
            ) {
                throw UnsupportedStorageException("Rename to $target did not take effect (storage reports ${renamed.name})")
            }
            // The plaintext now sits in the folder; never remove it from here on.
            tree.delete(entry.node)
        } catch (e: Exception) {
            cleanup(part)
            throw e
        }
    }

    /** Creates the key file, verifies it by reading it back, and renames it into place. */
    private fun createKey(password: CharArray, iterations: Int): ByteArray {
        val created = KeyFile.create(password, iterations, random)
        var part: Node? = null
        try {
            val node = tree.createFile(tree.root, Format.KEY_PART_NAME)
            part = node
            if (node.name != Format.KEY_PART_NAME) {
                throw UnsupportedStorageException("Storage renamed ${Format.KEY_PART_NAME} to ${node.name}")
            }
            tree.openOutput(node).use { it.write(created.fileBytes) }
            val check = KeyFile.unwrap(KeyFile.parse(tree.openInput(node).use { it.readLimited(Format.MAX_KEY_FILE_BYTES) }), password)
            try {
                if (!check.contentEquals(created.dek)) throw UnsupportedStorageException("Key file did not read back")
            } finally {
                check.fill(0)
            }
            part = null
            val renamed = tree.rename(node, Format.KEY_FILE_NAME)
            part = renamed
            if (renamed.name != Format.KEY_FILE_NAME) {
                throw UnsupportedStorageException("Storage renamed ${Format.KEY_FILE_NAME} to ${renamed.name}")
            }
            part = null
            return created.dek
        } catch (e: Exception) {
            cleanup(part)
            created.dek.fill(0)
            throw e
        }
    }

    /** Verifies the storage can create, rename and delete files with exact names. */
    private fun probeStorage() {
        var node: Node? = null
        var renameMayHaveRun = false
        try {
            val a = tree.createFile(tree.root, Format.PROBE_PART_NAME)
            node = a
            if (a.name != Format.PROBE_PART_NAME) {
                throw UnsupportedStorageException("Storage renamed ${Format.PROBE_PART_NAME} to ${a.name}")
            }
            tree.openOutput(a).use { it.write(PROBE_BYTES) }
            renameMayHaveRun = true
            val b = tree.rename(a, Format.PROBE_PART_NAME2)
            renameMayHaveRun = false
            node = b
            if (b.name != Format.PROBE_PART_NAME2) {
                throw UnsupportedStorageException("Storage renamed ${Format.PROBE_PART_NAME2} to ${b.name}")
            }
            tree.delete(b)
            node = null
        } catch (e: Exception) {
            if (renameMayHaveRun) removeProbeNames() else cleanup(node)
            if (e is UnsupportedStorageException) throw e
            throw UnsupportedStorageException("Storage probe failed: ${describe(e)}", e)
        }
    }

    /** Removes probe files found by a fresh listing, because a failed rename leaves their name unknown. */
    private fun removeProbeNames() {
        try {
            tree.list(tree.root)
                .filter { !it.isDirectory && (it.name == Format.PROBE_PART_NAME || it.name == Format.PROBE_PART_NAME2) }
                .forEach { cleanup(it) }
        } catch (e: Exception) {
            // Left for the next run's pattern cleanup.
        }
    }

    private fun unwrapKey(keyNode: Node, password: CharArray): ByteArray {
        val bytes = tree.openInput(keyNode).use { it.readLimited(Format.MAX_KEY_FILE_BYTES) }
        return KeyFile.unwrap(KeyFile.parse(bytes), password)
    }

    private fun rootKeyNode(): Node? =
        tree.list(tree.root).firstOrNull { !it.isDirectory && it.name == Format.KEY_FILE_NAME }

    /** Recursive walk of every file. Subdirectories that contain a dirlock.key are skipped entirely. */
    private fun walk(): List<Entry> {
        val out = ArrayList<Entry>()
        fun visit(dir: Node, children: List<Node>, prefix: String) {
            for (child in children) {
                if (child.isDirectory) {
                    val sub = tree.list(child)
                    if (sub.any { !it.isDirectory && it.name == Format.KEY_FILE_NAME }) continue
                    visit(child, sub, prefix + child.name + "/")
                } else {
                    out += Entry(child, dir, prefix + child.name)
                }
            }
        }
        val root = tree.root
        visit(root, tree.list(root), "")
        return out
    }

    private fun deleteParts() {
        for (e in walk()) {
            if (isOwnTemp(e)) cleanup(e.node)
        }
    }

    private fun isKey(e: Entry): Boolean = e.path == Format.KEY_FILE_NAME

    private fun isEncrypted(e: Entry): Boolean = Format.isEncryptedName(e.name)

    /** Own temp files: `<hex>.dlk.part` anywhere, and the fixed temp names in the root only. */
    private fun isOwnTemp(e: Entry): Boolean =
        Format.isEncryptedTempName(e.name) || (e.path == e.name && e.name in Format.ROOT_TEMP_NAMES)

    private fun isPlain(e: Entry): Boolean = !isKey(e) && !isEncrypted(e) && !isOwnTemp(e)

    private fun identical(a: Node, b: Node): Boolean =
        tree.openInput(a).use { ia -> tree.openInput(b).use { ib -> sameBytes(ia, ib) } }

    private fun sameBytes(ia: InputStream, ib: InputStream): Boolean {
        val ba = ByteArray(BUFFER)
        val bb = ByteArray(BUFFER)
        while (true) {
            val na = ia.readFully(ba, 0, BUFFER)
            val nb = ib.readFully(bb, 0, BUFFER)
            if (na != nb) return false
            if (na == 0) return true
            for (i in 0 until na) {
                if (ba[i] != bb[i]) return false
            }
        }
    }

    /** Best-effort removal of a node this code knows to exist. Failures are left for the next run. */
    private fun cleanup(node: Node?) {
        if (node == null) return
        try {
            tree.delete(node)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // Left for the next run's pattern cleanup.
        }
    }

    private fun randomHex(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun describe(e: Exception): String = e.message ?: e.javaClass.simpleName

    private companion object {
        val PROBE_BYTES = byteArrayOf(0x64, 0x6c, 0x6b, 0x0a)
        const val BUFFER = 64 * 1024
        const val MIB = 1024L * 1024L

        /** "name (1).ext", "name (2).ext", ... The first free name is chosen. */
        fun freeName(taken: Set<String>, name: String): String {
            if (name !in taken) return name
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (true) {
                val candidate = "$base ($i)$ext"
                if (candidate !in taken) return candidate
                i++
            }
        }
    }

    /**
     * Byte progress across a run. Each file gets a share (lock: 2 x size, unlock: size); [finish] sets the
     * position to the file's exact share, so the last event of a clean run equals bytesTotal.
     */
    private inner class ProgressTracker(
        private val filesTotal: Int,
        private val bytesTotal: Long,
        private val onProgress: (Progress) -> Unit,
    ) {
        private var filesDone = 0
        private var bytesDone = 0L
        private var fileStart = 0L
        private var lastReported = 0L
        private var currentName: String? = null

        fun start(name: String) {
            currentName = name
            fileStart = bytesDone
            emit()
        }

        fun bytes(n: Long) {
            bytesDone += n
            if (bytesDone - lastReported >= MIB) emit()
        }

        fun finish(share: Long) {
            bytesDone = maxOf(bytesDone, fileStart + share)
            filesDone++
            currentName = null
            emit()
        }

        private fun emit() {
            lastReported = bytesDone
            onProgress(Progress(filesDone, filesTotal, bytesDone, bytesTotal, currentName))
        }
    }
}
