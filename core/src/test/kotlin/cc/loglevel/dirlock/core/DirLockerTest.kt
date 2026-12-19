package cc.loglevel.dirlock.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class DirLockerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val encRegex = Regex("[0-9a-f]{32}\\.dlk")

    private fun newRoot(name: String = "root"): File = tmp.newFolder(name)

    private fun locker(root: File) = DirLocker(LocalFileTree(root))

    private fun sampleTree(): Map<String, ByteArray> = linkedMapOf(
        "top.txt" to "hello".toByteArray(),
        "empty.bin" to ByteArray(0),
        "one.bin" to byteArrayOf(42),
        "exact.bin" to randomBytes(65536, 1),
        "plus.bin" to randomBytes(65537, 2),
        "big.bin" to randomBytes(200 * 1024 + 123, 3),
        "sub/deep/ünïcödé 名前.txt" to "unicode content".toByteArray(),
        "sub/emoji 😀.bin" to randomBytes(100, 4),
    )

    private fun encryptedNamesOnly(root: File) {
        val files = snapshot(root).keys
        for (path in files) {
            if (path == "dirlock.key") continue
            val name = path.substringAfterLast('/')
            assertTrue(encRegex.matches(name), "not an encrypted name: $path")
        }
    }

    private fun assertNoLeftovers(root: File) {
        for (path in snapshot(root).keys) {
            assertFalse(path.endsWith(".part"), "leftover part: $path")
            assertFalse(path.endsWith(".dlk"), "leftover dlk: $path")
            assertFalse(path == "dirlock.key", "key file left behind")
        }
    }

    @Test
    fun roundTripNestedTree() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)

        val lockResult = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertTrue(lockResult.failures.isEmpty(), lockResult.failures.toString())
        assertEquals(originals.size, lockResult.filesProcessed)
        assertTrue(File(root, "dirlock.key").isFile)
        assertTrue(File(root, "sub/deep").isDirectory, "directory names must be kept")
        encryptedNamesOnly(root)
        for (bytes in originals.values.filter { it.size > 100 }) {
            assertFalse(snapshot(root).values.any { it.contentEquals(bytes) }, "plaintext visible after lock")
        }

        val unlockResult = locker(root).unlock(PASSWORD)
        assertTrue(unlockResult.failures.isEmpty(), unlockResult.failures.toString())
        assertSameTree(originals, snapshot(root))
        assertNoLeftovers(root)
    }

    @Test
    fun boundarySizesRoundTrip() {
        val root = newRoot()
        val originals = linkedMapOf(
            "a" to ByteArray(0),
            "b" to randomBytes(1, 10),
            "c" to randomBytes(65536, 11),
            "d" to randomBytes(65537, 12),
            "e" to randomBytes(131072, 13),
        )
        writeTree(root, originals)
        assertTrue(locker(root).lock(PASSWORD, TEST_ITERATIONS).failures.isEmpty())
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    @Test
    fun statusCountsBeforeAndAfter() {
        val root = newRoot()
        writeTree(root, mapOf("a.txt" to ByteArray(10), "dir/b.txt" to ByteArray(5)))
        val before = locker(root).status()
        assertFalse(before.locked)
        assertEquals(2, before.plainFiles)
        assertEquals(15L, before.plainBytes)

        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val after = locker(root).status()
        assertTrue(after.locked)
        assertEquals(0, after.plainFiles)
        assertEquals(2, after.encryptedFiles)
    }

    @Test
    fun wrongPasswordOnUnlockChangesNothing() {
        val root = newRoot()
        writeTree(root, sampleTree())
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val locked = snapshot(root)
        assertFailsWith<WrongPasswordException> {
            locker(root).unlock("wrong".toCharArray(), onProgress = {})
        }
        assertSameTree(locked, snapshot(root))
    }

    @Test
    fun wrongPasswordOnRelockChangesNothing() {
        val root = newRoot()
        writeTree(root, sampleTree())
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        writeTree(root, mapOf("late.txt" to "late".toByteArray()))
        val before = snapshot(root)
        assertFailsWith<WrongPasswordException> { locker(root).lock("wrong".toCharArray(), TEST_ITERATIONS) }
        assertSameTree(before, snapshot(root))
    }

    @Test
    fun unlockOfUnlockedFolderIsNotLocked() {
        val root = newRoot()
        writeTree(root, sampleTree())
        assertFailsWith<NotLockedException> { locker(root).unlock(PASSWORD) }
    }

    @Test
    fun flippingAnyRegionOfAFileFailsOnlyThatFile() {
        val root = newRoot()
        val originals = linkedMapOf(
            "victim.txt" to randomBytes(70_000, 20),
            "other.txt" to "untouched".toByteArray(),
        )
        writeTree(root, originals)
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val lockedSnapshot = snapshot(root)
        val victim = lockedSnapshot.keys.single { it.endsWith(".dlk") && lockedSnapshot.getValue(it).size > 70_000 }
        val size = lockedSnapshot.getValue(victim).size
        // Byte 0 (magic) is covered by damagedMagicIsAFailureThatKeepsTheKey: it is reported, not skipped.
        val positions = listOf(4, 5, 21, 22, 23, 30, 65_000, size - 1)

        for (p in positions) {
            val copy = newRoot("flip-$p")
            writeTree(copy, lockedSnapshot)
            val f = File(copy, victim)
            val bytes = f.readBytes().also { it[p] = (it[p].toInt() xor 0x80).toByte() }
            f.writeBytes(bytes)

            val result = locker(copy).unlock(PASSWORD)
            assertEquals(listOf(victim), result.failures.map { it.path }, "flip at $p")
            assertTrue(File(copy, "dirlock.key").isFile, "key kept at $p")
            assertTrue(File(copy, victim).isFile, "dlk kept at $p")
            assertFalse(File(copy, "victim.txt").exists(), "no plaintext for victim at $p")
            assertEquals(originals.getValue("other.txt").toList(), File(copy, "other.txt").readBytes().toList())
        }
    }

    @Test
    fun damagedMagicIsAFailureThatKeepsTheKey() {
        val root = newRoot()
        writeTree(root, mapOf("victim.txt" to randomBytes(70_000, 21), "other.txt" to "x".toByteArray()))
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val locked = snapshot(root)
        val victim = locked.keys.single { it.endsWith(".dlk") && locked.getValue(it).size > 70_000 }
        File(root, victim).writeBytes(locked.getValue(victim).also { it[0] = 'X'.code.toByte() })
        val damaged = snapshot(root).getValue(victim)

        val result = locker(root).unlock(PASSWORD)
        assertEquals(listOf(victim), result.failures.map { it.path })
        assertTrue(result.failures.single().message.startsWith("Not a DirLock file or its header is damaged"))
        assertTrue(File(root, "dirlock.key").isFile, "key must be kept while a file is damaged")
        assertTrue(damaged.contentEquals(File(root, victim).readBytes()), "damaged file must be untouched")
        assertEquals("x", File(root, "other.txt").readText())

        // Once the damaged file is moved out of the folder, a second unlock finishes and removes the key.
        File(root, victim).renameTo(File(tmp.root, "moved.dlk"))
        val second = locker(root).unlock(PASSWORD)
        assertTrue(second.failures.isEmpty(), second.failures.toString())
        assertFalse(File(root, "dirlock.key").exists(), "key removed after the damaged file is gone")
        assertEquals("x", File(root, "other.txt").readText())
    }

    @Test
    fun truncatedAndExtendedDlkAreReported() {
        val root = newRoot()
        writeTree(root, mapOf("big.bin" to randomBytes(131072, 30)))
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val lockedSnapshot = snapshot(root)
        val name = lockedSnapshot.keys.single { it.endsWith(".dlk") }
        val bytes = lockedSnapshot.getValue(name)
        val headerLen = 23 + "big.bin".toByteArray().size + 16
        val variants = mapOf(
            "truncated at chunk boundary" to bytes.copyOf(headerLen + Format.RECORD_SIZE),
            "truncated mid chunk" to bytes.copyOf(bytes.size - 5),
            "garbage appended" to bytes + ByteArray(7),
            "full record appended" to bytes + ByteArray(Format.RECORD_SIZE),
        )
        for ((label, variant) in variants) {
            val copy = newRoot("variant-${label.replace(' ', '-')}")
            writeTree(copy, lockedSnapshot)
            File(copy, name).writeBytes(variant)
            val result = locker(copy).unlock(PASSWORD)
            assertEquals(listOf(name), result.failures.map { it.path }, label)
            assertTrue(File(copy, name).isFile, label)
        }
    }

    @Test
    fun addedFilesAreEncryptedByRelockAndEverythingUnlocks() {
        val root = newRoot()
        val originals = sampleTree().toMutableMap()
        writeTree(root, originals)
        locker(root).lock(PASSWORD, TEST_ITERATIONS)

        val added = mapOf("added/new.txt" to "new file".toByteArray())
        writeTree(root, added)
        val relock = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertEquals(1, relock.filesProcessed)
        assertTrue(relock.failures.isEmpty())
        encryptedNamesOnly(root)

        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals + added, snapshot(root))
    }

    @Test
    fun collisionAtUnlockGetsSuffixButIdenticalFileIsDeduplicated() {
        val root = newRoot()
        writeTree(root, mapOf("a.txt" to "original".toByteArray(), "b.txt" to "bee".toByteArray()))
        locker(root).lock(PASSWORD, TEST_ITERATIONS)

        // A different file with the same name appears while locked.
        writeTree(root, mapOf("a.txt" to "different".toByteArray()))
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertEquals("different", File(root, "a.txt").readText())
        assertEquals("original", File(root, "a (1).txt").readText())
        assertEquals("bee", File(root, "b.txt").readText())
        assertNoLeftovers(root)
    }

    @Test
    fun identicalLeftoverIsDeduplicated() {
        val root = newRoot()
        writeTree(root, mapOf("a.txt" to "same".toByteArray()))
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        writeTree(root, mapOf("a.txt" to "same".toByteArray()))
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertEquals(setOf("a.txt"), snapshot(root).keys)
    }

    @Test
    fun separatelyLockedSubfolderIsSkipped() {
        val root = newRoot()
        val sub = File(root, "inner")
        writeTree(root, mapOf("outer.txt" to "outer".toByteArray()))
        writeTree(sub, mapOf("secret.txt" to "inner".toByteArray()))
        DirLocker(LocalFileTree(sub)).lock("inner-pw".toCharArray(), TEST_ITERATIONS)
        val subBefore = snapshot(sub)

        val result = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertEquals(1, result.filesProcessed)
        assertSameTree(subBefore, snapshot(sub))

        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(subBefore, snapshot(sub))
        assertEquals("outer", File(root, "outer.txt").readText())
    }

    @Test
    fun cancelledLockResumesAndUnlocksEverything() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)
        var cancel = false
        val first = locker(root).lock(
            PASSWORD,
            TEST_ITERATIONS,
            isCancelled = { cancel },
            onProgress = { if (it.filesDone >= 2) cancel = true },
        )
        assertTrue(first.cancelled)
        assertEquals(2, first.filesProcessed)

        val second = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertFalse(second.cancelled)
        assertTrue(second.failures.isEmpty())
        val third = locker(root).unlock(PASSWORD)
        assertTrue(third.failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    @Test
    fun cancelledUnlockKeepsKeyAndResumes() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        var checks = 0
        val first = locker(root).unlock(PASSWORD, isCancelled = { checks++ >= 3 })
        assertTrue(first.cancelled)
        assertTrue(File(root, "dirlock.key").isFile)

        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    @Test
    fun progressIsReportedPerFileAndWithinBigFiles() {
        val root = newRoot()
        writeTree(root, mapOf("big.bin" to randomBytes(3 * 1024 * 1024, 40), "small.bin" to ByteArray(5)))
        val reports = mutableListOf<Progress>()
        locker(root).lock(PASSWORD, TEST_ITERATIONS, onProgress = { reports += it })
        assertTrue(reports.size >= 4, "progress reports: ${reports.size}")
        assertEquals(2, reports.last().filesDone)
        assertEquals(2, reports.last().filesTotal)
        // Encrypt and verify each read the plaintext once.
        assertEquals(2 * (3L * 1024 * 1024 + 5), reports.last().bytesTotal)
    }

    private fun assertMonotonicAndComplete(reports: List<Progress>) {
        for ((a, b) in reports.zipWithNext()) {
            assertTrue(b.bytesDone >= a.bytesDone, "bytesDone went backwards: ${a.bytesDone} -> ${b.bytesDone}")
        }
        val last = reports.last()
        assertEquals(last.bytesTotal, last.bytesDone, "final bytesDone must equal bytesTotal")
        assertEquals(last.filesTotal, last.filesDone)
    }

    @Test
    fun progressIsMonotonicAndEndsAtTotalForCleanLockAndUnlock() {
        val root = newRoot()
        writeTree(root, sampleTree())
        val lockReports = mutableListOf<Progress>()
        locker(root).lock(PASSWORD, TEST_ITERATIONS, onProgress = { lockReports += it })
        assertMonotonicAndComplete(lockReports)

        val unlockReports = mutableListOf<Progress>()
        locker(root).unlock(PASSWORD, onProgress = { unlockReports += it })
        assertMonotonicAndComplete(unlockReports)
        assertSameTree(sampleTree(), snapshot(root))
    }

    @Test
    fun userPartAndDlkFilesSurviveAndAreEncryptedWhileLocked() {
        val root = newRoot()
        val originals = linkedMapOf(
            "movie.mp4.part" to randomBytes(5000, 50),
            "notes.part" to "notes".toByteArray(),
            "backup.dlk" to randomBytes(300, 51),
            "sub/clip.dlk" to randomBytes(70_000, 52),
        )
        writeTree(root, originals)
        val result = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertTrue(result.failures.isEmpty(), result.failures.toString())
        assertEquals(originals.size, result.filesProcessed)
        encryptedNamesOnly(root)
        assertEquals(originals.size, locker(root).status().encryptedFiles)

        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    @Test
    fun cancellationInsideMultiChunkLockLeavesSourceAndResumes() {
        val root = newRoot()
        val big = randomBytes(3 * 1024 * 1024, 60)
        writeTree(root, mapOf("big.bin" to big, "small.bin" to "s".toByteArray()))
        var cancel = false
        val first = locker(root).lock(
            PASSWORD,
            TEST_ITERATIONS,
            isCancelled = { cancel },
            onProgress = { if (it.bytesDone >= 1024 * 1024) cancel = true },
        )
        assertTrue(first.cancelled)
        assertTrue(first.failures.isEmpty(), first.failures.toString())
        assertEquals(0, first.filesProcessed)
        assertTrue(snapshot(root).getValue("big.bin").contentEquals(big), "source must be intact")
        assertFalse(snapshot(root).keys.any { it.endsWith(".part") }, "temp file must be deleted")

        cancel = false
        val second = locker(root).lock(PASSWORD, TEST_ITERATIONS)
        assertFalse(second.cancelled)
        assertTrue(second.failures.isEmpty(), second.failures.toString())
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(mapOf("big.bin" to big, "small.bin" to "s".toByteArray()), snapshot(root))
    }

    @Test
    fun cancellationInsideMultiChunkUnlockKeepsKeyAndResumes() {
        val root = newRoot()
        val big = randomBytes(3 * 1024 * 1024, 61)
        writeTree(root, mapOf("big.bin" to big))
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        var cancel = false
        val first = locker(root).unlock(
            PASSWORD,
            isCancelled = { cancel },
            onProgress = { if (it.bytesDone >= 1024 * 1024) cancel = true },
        )
        assertTrue(first.cancelled)
        assertTrue(first.failures.isEmpty(), first.failures.toString())
        assertTrue(File(root, "dirlock.key").isFile)
        assertFalse(snapshot(root).keys.any { it.endsWith(".part") }, "temp file must be deleted")

        cancel = false
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(mapOf("big.bin" to big), snapshot(root))
    }

    @Test
    fun renameThatThrowsIsUnsupportedStorageAndChangesNothing() {
        val root = newRoot()
        writeTree(root, sampleTree())
        val before = snapshot(root)
        val broken = object : FileTree by LocalFileTree(root) {
            override fun rename(node: Node, newName: String): Node = throw IllegalStateException("no rename here")
        }
        assertFailsWith<UnsupportedStorageException> { DirLocker(broken).lock(PASSWORD, TEST_ITERATIONS) }
        assertSameTree(before, snapshot(root))
    }

    @Test
    fun storageThatRenamesToAlteredNameIsUnsupported() {
        val root = newRoot()
        writeTree(root, sampleTree())
        val before = snapshot(root)
        val tree = LocalFileTree(root)
        val altering = object : FileTree by tree {
            override fun rename(node: Node, newName: String): Node = tree.rename(node, "$newName (1)")
        }
        assertFailsWith<UnsupportedStorageException> { DirLocker(altering).lock(PASSWORD, TEST_ITERATIONS) }
        assertSameTree(before, snapshot(root))
    }

    @Test
    fun badKeyFileMagicIsKeyFileCorrupt() {
        val root = newRoot()
        writeTree(root, sampleTree())
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val key = File(root, "dirlock.key")
        key.writeBytes(key.readBytes().also { it[0] = 'X'.code.toByte() })
        assertFailsWith<KeyFileCorruptException> { locker(root).unlock(PASSWORD) }
        assertFailsWith<KeyFileCorruptException> { locker(root).lock(PASSWORD, TEST_ITERATIONS) }
    }

    @Test
    fun unsupportedKeyVersionIsKeyFileCorrupt() {
        val root = newRoot()
        writeTree(root, sampleTree())
        locker(root).lock(PASSWORD, TEST_ITERATIONS)
        val key = File(root, "dirlock.key")
        key.writeBytes(key.readBytes().also { it[4] = 2 })
        assertFailsWith<KeyFileCorruptException> { locker(root).unlock(PASSWORD) }
    }

    @Test
    fun defaultIterationsRoundTrip() {
        val root = newRoot()
        val originals = mapOf("doc.txt" to "default iterations".toByteArray())
        writeTree(root, originals)
        assertTrue(locker(root).lock(PASSWORD).failures.isEmpty())
        assertTrue(locker(root).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }
}
