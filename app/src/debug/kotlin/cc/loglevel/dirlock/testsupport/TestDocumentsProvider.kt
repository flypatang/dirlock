package cc.loglevel.dirlock.testsupport

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/**
 * A DocumentsProvider over a private cache directory, so the instrumented test can reach SafFileTree through the
 * real SAF calls without the folder picker. Document ids are paths: a rename changes the id, as on real providers.
 * Collisions follow AOSP: create and rename both pick a free "name (n).ext" instead of failing.
 *
 * Debug builds only: it is declared in src/debug/AndroidManifest.xml with the app's own authority
 * (`${applicationId}.testdocs`), so it runs in the app's UID and is absent from release builds.
 */
class TestDocumentsProvider : DocumentsProvider() {

    private lateinit var base: File

    override fun onCreate(): Boolean {
        base = File(requireNotNull(context).cacheDir, "saf-test").apply { mkdirs() }
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        cursor.newRow()
            .add(Root.COLUMN_ROOT_ID, ROOT_ID)
            .add(Root.COLUMN_DOCUMENT_ID, ROOT_ID)
            .add(Root.COLUMN_TITLE, "SAF test")
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_LOCAL_ONLY)
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        includeFile(cursor, documentId)
        return cursor
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        resolve(parentDocumentId).listFiles()?.sortedBy { it.name }?.forEach {
            includeFile(cursor, "$parentDocumentId/${it.name}")
        }
        return cursor
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(resolve(documentId), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val dir = resolve(parentDocumentId)
        val name = uniqueName(dir, displayName)
        val file = File(dir, name)
        val created = if (mimeType == Document.MIME_TYPE_DIR) file.mkdir() else file.createNewFile()
        if (!created) throw FileNotFoundException("Cannot create $displayName")
        return "$parentDocumentId/$name"
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val source = resolve(documentId)
        if (documentId.substringAfterLast('/') == displayName) return documentId
        val dir = requireNotNull(source.parentFile)
        val name = uniqueName(dir, displayName)
        if (!source.renameTo(File(dir, name))) throw FileNotFoundException("Cannot rename to $displayName")
        return "${documentId.substringBeforeLast('/')}/$name"
    }

    override fun deleteDocument(documentId: String) {
        if (!resolve(documentId).deleteRecursively()) throw FileNotFoundException("Cannot delete $documentId")
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        documentId.startsWith("$parentDocumentId/")

    private fun includeFile(cursor: MatrixCursor, documentId: String) {
        val file = resolve(documentId)
        if (!file.exists()) throw FileNotFoundException(documentId)
        val isDir = file.isDirectory
        val flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, documentId)
            .add(Document.COLUMN_DISPLAY_NAME, if (documentId == ROOT_ID) "SAF test" else file.name)
            .add(Document.COLUMN_MIME_TYPE, if (isDir) Document.MIME_TYPE_DIR else "application/octet-stream")
            .add(Document.COLUMN_SIZE, if (isDir) null else file.length())
            .add(Document.COLUMN_FLAGS, if (isDir) flags or Document.FLAG_DIR_SUPPORTS_CREATE else flags)
    }

    private fun resolve(documentId: String): File =
        if (documentId == ROOT_ID) base else File(base, documentId.removePrefix("$ROOT_ID/"))

    private fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, "$stem ($i)$ext").exists()) i++
        return "$stem ($i)$ext"
    }

    companion object {
        const val ROOT_ID = "root"
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
        )
    }
}
