package cc.loglevel.dirlock.saf

import android.content.Context
import android.database.Cursor
import android.os.Bundle
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import cc.loglevel.dirlock.core.FileTree
import cc.loglevel.dirlock.core.Node
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.SyncFailedException

/** A document inside a SAF tree. [documentId] is only meaningful together with the tree URI that produced it. */
data class SafNode(
    val documentId: String,
    override val name: String,
    override val isDirectory: Boolean,
    override val size: Long,
) : Node

/**
 * [FileTree] over a SAF tree URI, using [DocumentsContract] directly. Every provider failure is rethrown as an
 * [IOException] so that core only ever sees IOExceptions from storage.
 */
class SafFileTree(context: Context, private val treeUri: Uri) : FileTree {

    private val resolver = context.contentResolver

    override val root: Node = guard("open folder") {
        SafNode(DocumentsContract.getTreeDocumentId(treeUri), name = ROOT_NAME, isDirectory = true, size = 0L)
    }

    override fun list(dir: Node): List<Node> = guard("list ${dir.name}") {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentIdOf(dir))
        val cursor = resolver.query(uri, PROJECTION, null, null, null)
            ?: throw IOException("Provider returned no listing for ${dir.name}")
        cursor.use { c ->
            checkExtras(c.extras, dir.name)
            val out = ArrayList<Node>(c.count)
            while (c.moveToNext()) {
                out += readRow(c)
            }
            out
        }
    }

    override fun openInput(file: Node): InputStream = guard("read ${file.name}") {
        resolver.openInputStream(documentUri(file)) ?: throw IOException("Cannot open ${file.name}")
    }

    override fun createFile(dir: Node, name: String): Node = guard("create $name") {
        val created = DocumentsContract.createDocument(resolver, documentUri(dir), OCTET_STREAM, name)
            ?: throw IOException("Storage did not create $name")
        nodeFor(DocumentsContract.getDocumentId(created))
    }

    override fun openOutput(file: Node): OutputStream = guard("write ${file.name}") {
        val uri = documentUri(file)
        val stream = try {
            resolver.openOutputStream(uri, "wt")
        } catch (e: FileNotFoundException) {
            retryTruncateless(file, uri, e)
        } catch (e: IllegalArgumentException) {
            retryTruncateless(file, uri, e)
        } catch (e: UnsupportedOperationException) {
            retryTruncateless(file, uri, e)
        } ?: throw IOException("Cannot open ${file.name} for writing")
        SyncOnCloseOutputStream(stream)
    }

    /** Some providers reject "wt" for empty files only. An empty file has nothing to truncate, so "w" is safe there. */
    private fun retryTruncateless(file: Node, uri: Uri, cause: Exception): OutputStream? {
        if (file.size != 0L) throw IOException("Cannot truncate ${file.name} for writing", cause)
        return resolver.openOutputStream(uri, "w")
    }

    override fun rename(node: Node, newName: String): Node = guard("rename ${node.name}") {
        // The provider may keep the same document id; then the returned URI is null and the old id is still valid.
        val renamed = DocumentsContract.renameDocument(resolver, documentUri(node), newName)
        // A name that differs from newName is returned as is; core checks the name and cleans up.
        nodeFor(renamed?.let { DocumentsContract.getDocumentId(it) } ?: documentIdOf(node))
    }

    override fun delete(node: Node) = guard("delete ${node.name}") {
        if (!DocumentsContract.deleteDocument(resolver, documentUri(node))) {
            throw IOException("Cannot delete ${node.name}")
        }
    }

    /** Queries the document's real name and type rather than trusting the name that was requested. */
    private fun nodeFor(documentId: String): SafNode {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        resolver.query(uri, PROJECTION, null, null, null)?.use { c ->
            if (c.moveToFirst()) return readRow(c)
        }
        throw IOException("Document $documentId is no longer in the folder")
    }

    /** A loading or failed listing must never look like a folder with fewer files. */
    private fun checkExtras(extras: Bundle?, what: String) {
        if (extras == null) return
        if (extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
            throw IOException("Storage reported an error for $what: ${extras.getString(DocumentsContract.EXTRA_ERROR)}")
        }
        if (extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) {
            throw IOException("Storage is still loading this folder; try again in a moment")
        }
    }

    private fun readRow(c: Cursor): SafNode {
        val id = c.getString(c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID))
            ?: throw IOException("Storage returned an entry without an id")
        val name = c.getString(c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME))
            ?: throw IOException("Storage returned an entry without a name")
        val isDir = c.getString(c.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)) == Document.MIME_TYPE_DIR
        val sizeIndex = c.getColumnIndexOrThrow(Document.COLUMN_SIZE)
        val size = if (c.isNull(sizeIndex)) 0L else c.getLong(sizeIndex)
        return SafNode(id, name, isDir, size)
    }

    private fun documentIdOf(node: Node): String =
        (node as? SafNode)?.documentId ?: throw IOException("Not a node of this SAF folder: ${node.name}")

    private fun documentUri(node: Node): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, documentIdOf(node))

    private companion object {
        const val OCTET_STREAM = "application/octet-stream"
        const val ROOT_NAME = "(selected folder)"
        val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
        )
    }
}

/**
 * Flushes on close and asks the file system to persist the bytes first, so a later rename or delete cannot
 * overtake data still in the write cache. A failing sync is ignored; a failing flush or close is not.
 */
private class SyncOnCloseOutputStream(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = out.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

    override fun flush() = out.flush()

    override fun close() {
        try {
            out.flush()
            if (out is FileOutputStream) {
                try {
                    out.fd.sync()
                } catch (e: SyncFailedException) {
                    // Best effort: the provider may not support sync.
                } catch (e: IOException) {
                    // Best effort: the provider may not support sync.
                }
            }
        } finally {
            out.close()
        }
    }
}

/** Runs a provider call; runtime exceptions (SecurityException, IllegalArgumentException, ...) become IOException. */
private inline fun <T> guard(action: String, block: () -> T): T =
    try {
        block()
    } catch (e: IOException) {
        throw e
    } catch (e: RuntimeException) {
        throw IOException("Cannot $action: ${e.message ?: e.javaClass.simpleName}", e)
    }
