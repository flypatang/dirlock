package cc.loglevel.dirlock.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class StorageEdgeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun newRoot(): File = tmp.newFolder()

    private fun sampleTree(): Map<String, ByteArray> = linkedMapOf(
        "top.txt" to "hello".toByteArray(),
        "empty.bin" to ByteArray(0),
        "big.bin" to randomBytes(150_000, 1),
        "sub/deep/inner.txt" to "deep".toByteArray(),
    )

    /** createFile returns a suffixed name, as a storage that resolves collisions would. */
    private class SuffixingTree(private val delegate: FileTree) : FileTree by delegate {
        override fun createFile(dir: Node, name: String): Node = delegate.createFile(dir, "$name (1)")
    }

    /** rename performs the rename, then reports failure for encrypted targets. */
    private class RenameThenThrow(private val delegate: FileTree) : FileTree by delegate {
        override fun rename(node: Node, newName: String): Node {
            val renamed = delegate.rename(node, newName)
            if (newName.endsWith(".dlk")) throw IOException("reply lost after rename")
            return renamed
        }
    }

    /** rename silently keeps the old name for targets other than the key and probe files. */
    private class RenameDoesNothing(private val delegate: FileTree) : FileTree by delegate {
        override fun rename(node: Node, newName: String): Node =
            if (newName.startsWith("dirlock")) delegate.rename(node, newName) else node
    }

    /** After every encrypted file has been deleted, list fails, as a storage that breaks at the end would. */
    private class ListFailsAfterDecrypts(private val delegate: FileTree, private val limit: Int) : FileTree by delegate {
        private var decrypted = 0

        override fun delete(node: Node) {
            delegate.delete(node)
            if (node.name.endsWith(".dlk")) decrypted++
        }

        override fun list(dir: Node): List<Node> {
            if (decrypted >= limit) throw IOException("list failed")
            return delegate.list(dir)
        }
    }

    @Test
    fun createFileWithSuffixedNameFailsCleanlyAndKeepsOriginals() {
        val root = newRoot()
        writeTree(root, sampleTree())
        val before = snapshot(root)
        assertFailsWith<UnsupportedStorageException> {
            DirLocker(SuffixingTree(LocalFileTree(root))).lock(PASSWORD, TEST_ITERATIONS)
        }
        assertEquals(before.keys, snapshot(root).keys)
        assertSameTree(before, snapshot(root))
    }

    @Test
    fun renameThatPerformsThenThrowsLosesNothingAndRerunRecovers() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)

        val first = DirLocker(RenameThenThrow(LocalFileTree(root))).lock(PASSWORD, TEST_ITERATIONS)
        assertEquals(originals.size, first.failures.size, "every file should report a failed rename")
        assertOriginalsIntact(originals, root)

        assertTrue(DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS).failures.isEmpty())
        assertTrue(DirLocker(LocalFileTree(root)).unlock(PASSWORD).failures.isEmpty())
        assertStrictlyRestored(originals, root)
    }

    @Test
    fun unlockRenameThatSilentlyDoesNothingKeepsEverythingAndRecovers() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)
        assertTrue(DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS).failures.isEmpty())
        val locked = snapshot(root)

        val result = DirLocker(RenameDoesNothing(LocalFileTree(root))).unlock(PASSWORD)
        assertEquals(originals.size, result.failures.size, "each rename must be reported as failed")
        assertEquals(0, result.filesProcessed)
        assertTrue(File(root, "dirlock.key").isFile, "key must stay")
        for (name in locked.keys.filter { it.endsWith(".dlk") }) {
            assertTrue(File(root, name).isFile, "encrypted file must stay: $name")
        }

        assertTrue(DirLocker(LocalFileTree(root)).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    @Test
    fun listFailingDuringPostUnlockWalkPropagatesAndKeepsKey() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)
        DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS)
        val encryptedCount = snapshot(root).keys.count { it.endsWith(".dlk") }

        assertFailsWith<IOException> {
            DirLocker(ListFailsAfterDecrypts(LocalFileTree(root), encryptedCount)).unlock(PASSWORD)
        }
        assertTrue(File(root, "dirlock.key").isFile, "key must survive an unreadable walk")

        assertTrue(DirLocker(LocalFileTree(root)).unlock(PASSWORD).failures.isEmpty())
        assertSameTree(originals, snapshot(root))
    }

    /** Reading the key arms the fault; the first list after that throws once, as a storage that fails mid-unlock would. */
    private class ListFailsOnceAfterKeyRead(private val delegate: FileTree) : FileTree by delegate {
        private var armed = false

        override fun openInput(file: Node): InputStream {
            if (file.name == "dirlock.key") armed = true
            return delegate.openInput(file)
        }

        override fun list(dir: Node): List<Node> {
            if (armed) {
                armed = false
                throw IOException("list failed after key read")
            }
            return delegate.list(dir)
        }
    }

    @Test
    fun listFailingRightAfterKeyReadKeepsKeyAndEncryptedFiles() {
        val root = newRoot()
        writeTree(root, sampleTree())
        assertTrue(DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS).failures.isEmpty())
        val locked = snapshot(root)

        assertFailsWith<IOException> {
            DirLocker(ListFailsOnceAfterKeyRead(LocalFileTree(root))).unlock(PASSWORD)
        }
        assertTrue(File(root, "dirlock.key").isFile, "key must survive a failed listing")
        for (name in locked.keys.filter { it.endsWith(".dlk") }) {
            assertTrue(File(root, name).isFile, "encrypted file must stay: $name")
        }
    }

    @Test
    fun encryptedNamedFilesWithoutMagicAreFailuresAndKeyIsKept() {
        val root = newRoot()
        val originals = sampleTree()
        writeTree(root, originals)
        val junkA = "nope, no magic here".toByteArray()
        val junkB = byteArrayOf(1, 2)
        val nameA = "0123456789abcdef0123456789abcdef.dlk"
        val nameB = "fedcba9876543210fedcba9876543210.dlk"
        writeTree(root, mapOf(nameA to junkA, nameB to junkB))

        assertTrue(DirLocker(LocalFileTree(root)).lock(PASSWORD, TEST_ITERATIONS).failures.isEmpty())
        assertTrue(File(root, nameA).readBytes().contentEquals(junkA), "unlock-candidate must be untouched by lock")
        assertEquals(originals.size + 2, DirLocker(LocalFileTree(root)).status().encryptedFiles)

        val result = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
        assertEquals(setOf(nameA, nameB), result.failures.map { it.path }.toSet())
        assertTrue(result.failures.all { it.message.startsWith("Not a DirLock file or its header is damaged") })
        assertTrue(File(root, "dirlock.key").isFile, "key must be kept while damaged files remain")
        assertTrue(File(root, nameA).readBytes().contentEquals(junkA), "damaged file must be untouched by unlock")
        assertTrue(File(root, nameB).readBytes().contentEquals(junkB), "short damaged file must be untouched")
        assertSameTree(originals, snapshot(root).filterKeys { it != nameA && it != nameB && it != "dirlock.key" })

        // Moving the damaged files away lets a second unlock finish and remove the key.
        File(root, nameA).renameTo(File(tmp.root, "a.dlk"))
        File(root, nameB).renameTo(File(tmp.root, "b.dlk"))
        val second = DirLocker(LocalFileTree(root)).unlock(PASSWORD)
        assertTrue(second.failures.isEmpty(), second.failures.toString())
        assertFalse(File(root, "dirlock.key").exists(), "key removed once no encrypted-named file remains")
        assertSameTree(originals, snapshot(root))
    }
}
