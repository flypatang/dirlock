package cc.loglevel.dirlock.saf

import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.loglevel.dirlock.core.DirLocker
import cc.loglevel.dirlock.core.KeyFile
import cc.loglevel.dirlock.core.Node
import cc.loglevel.dirlock.core.WrongPasswordException
import cc.loglevel.dirlock.testsupport.TestDocumentsProvider
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lock and unlock through SafFileTree against the debug-only DocumentsProvider in the app's own process.
 * No picker UI is involved, so this runs unattended on a device or emulator.
 */
@RunWith(AndroidJUnit4::class)
class SafDirLockerInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val authority = "${context.packageName}.testdocs"
    private val treeUri = DocumentsContract.buildTreeDocumentUri(authority, TestDocumentsProvider.ROOT_ID)

    @Before
    fun emptyFolderBefore() = emptyRoot()

    @After
    fun emptyFolderAfter() = emptyRoot()

    @Test
    fun lockThenUnlockRoundTripsThroughSafOnNestedTree() {
        val tree = SafFileTree(context, treeUri)
        val big = pseudoRandom(300_000, seed = 1)
        val sub = mkdir(tree, tree.root, "sub")
        val deeper = mkdir(tree, sub, "deeper")
        val expected = linkedMapOf(
            "sub/deeper/big.bin" to big,
            "sub/notes.txt" to "notes".toByteArray(),
            "x.part" to "user temp-looking name".toByteArray(),
            "y.dlk" to "user file with a .dlk suffix".toByteArray(),
        )
        putFile(tree, deeper, "big.bin", big)
        putFile(tree, sub, "notes.txt", expected.getValue("sub/notes.txt"))
        putFile(tree, tree.root, "x.part", expected.getValue("x.part"))
        putFile(tree, tree.root, "y.dlk", expected.getValue("y.dlk"))

        val locker = DirLocker(tree)
        assertEquals(4, locker.status().plainFiles)

        val locked = locker.lock(PASSWORD.toCharArray())
        assertTrue(locked.failures.isEmpty(), locked.failures.toString())
        assertEquals(4, locked.filesProcessed)
        val status = locker.status()
        assertTrue(status.locked)
        assertEquals(4, status.encryptedFiles)
        assertEquals(0, status.plainFiles)

        // While locked, no plaintext file name is visible anywhere in the tree.
        val lockedNames = filePaths(tree)
        assertTrue(lockedNames.all { isEncryptedOrKey(it.substringAfterLast('/')) }, lockedNames.toString())

        assertFailsWith<WrongPasswordException> { locker.unlock(WRONG_PASSWORD.toCharArray()) }

        val unlocked = locker.unlock(PASSWORD.toCharArray())
        assertTrue(unlocked.failures.isEmpty(), unlocked.failures.toString())
        assertFalse(unlocked.cancelled)
        assertEquals(4, unlocked.filesProcessed)

        // After unlock: exactly the original files, byte for byte, and no encrypted, temp or key file.
        assertEquals(expected.keys, filePaths(tree).toSet())
        for ((path, bytes) in expected) {
            assertContentEquals(bytes, readBytes(tree, path), path)
        }
        assertEquals(0, locker.status().encryptedFiles)
        assertFalse(locker.status().locked)
    }

    @Test
    fun kekMatchesJvmPbkdf2ForNonAsciiPassword() {
        val kek = KeyFile.deriveKek("pässwörd🔑".toCharArray(), ByteArray(16) { it.toByte() }, 1000)
        assertEquals(EXPECTED_KEK_HEX, kek.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun renameOntoExistingNameReturnsRealNameAndKeepsBothFiles() {
        val tree = SafFileTree(context, treeUri)
        val a = putFile(tree, tree.root, "a.txt", "a".toByteArray())
        putFile(tree, tree.root, "b.txt", "b".toByteArray())
        val renamed = tree.rename(a, "b.txt")
        assertNotEquals("b.txt", renamed.name)
        assertContentEquals("b".toByteArray(), readBytes(tree, "b.txt"), "existing file must be unchanged")
        assertContentEquals("a".toByteArray(), readBytes(tree, renamed.name), "renamed file must exist under its returned name")
    }

    @Test
    fun createFileOnExistingNameReturnsUniquifiedNode() {
        val tree = SafFileTree(context, treeUri)
        putFile(tree, tree.root, "a.txt", "a".toByteArray())
        val second = tree.createFile(tree.root, "a.txt")
        assertEquals("a (1).txt", second.name)
    }

    private fun emptyRoot() {
        val tree = SafFileTree(context, treeUri)
        tree.list(tree.root).forEach { tree.delete(it) }
    }

    /** Creates a subdirectory and returns its node as listed by the provider. */
    private fun mkdir(tree: SafFileTree, parent: Node, name: String): Node {
        val parentId = (parent as SafNode).documentId
        DocumentsContract.createDocument(
            context.contentResolver,
            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId),
            Document.MIME_TYPE_DIR,
            name,
        ) ?: throw IOException("Cannot create $name")
        return tree.list(parent).single { it.name == name }
    }

    private fun putFile(tree: SafFileTree, dir: Node, name: String, bytes: ByteArray): Node {
        val node = tree.createFile(dir, name)
        assertEquals(name, node.name)
        tree.openOutput(node).use { it.write(bytes) }
        return node
    }

    private fun readBytes(tree: SafFileTree, path: String): ByteArray {
        val parts = path.split('/')
        var dir: Node = tree.root
        for (dirName in parts.dropLast(1)) dir = tree.list(dir).single { it.name == dirName }
        val file = tree.list(dir).single { it.name == parts.last() }
        return tree.openInput(file).use { it.readBytes() }
    }

    /** Relative paths of every regular file under the root, sorted. */
    private fun filePaths(tree: SafFileTree): List<String> {
        val out = mutableListOf<String>()
        fun visit(dir: Node, prefix: String) {
            for (child in tree.list(dir)) {
                if (child.isDirectory) visit(child, prefix + child.name + "/") else out += prefix + child.name
            }
        }
        visit(tree.root, "")
        return out.sorted()
    }

    private fun isEncryptedOrKey(name: String): Boolean =
        name == "dirlock.key" || Regex("[0-9a-f]{32}\\.dlk").matches(name)

    /** Deterministic bytes that span several 64 KiB chunks. */
    private fun pseudoRandom(size: Int, seed: Int): ByteArray {
        val random = java.util.Random(seed.toLong())
        return ByteArray(size).also { random.nextBytes(it) }
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val WRONG_PASSWORD = "wrong horse battery"

        /** PBKDF2-HMAC-SHA256 of "pässwörd🔑", salt 00..0f, 1000 iterations. Same value as the JVM. */
        const val EXPECTED_KEK_HEX = "339eab60dcacd656b47c0438e67be0995b1857004689c42dbea50df1b2a75a9d"
    }
}
