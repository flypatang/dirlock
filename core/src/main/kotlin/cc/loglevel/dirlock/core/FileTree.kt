package cc.loglevel.dirlock.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

interface Node {
    val name: String
    val isDirectory: Boolean
    val size: Long
}

interface FileTree {
    val root: Node
    fun list(dir: Node): List<Node>
    fun openInput(file: Node): InputStream
    /** Creates an empty file. The storage may alter the name (sanitise, or append " (1)" on collision): callers must check the returned node's name. */
    fun createFile(dir: Node, name: String): Node
    /** Truncates and opens the file for writing. */
    fun openOutput(file: Node): OutputStream
    /** Renames within the same directory. The storage may pick a different name on collision: callers must check the returned node's name. Throws IOException if unsupported. */
    fun rename(node: Node, newName: String): Node
    /** Throws IOException on failure. */
    fun delete(node: Node)
}

/** java.io.File based tree. Names are kept exactly; createFile and rename refuse to overwrite. */
class LocalFileTree(rootDir: File) : FileTree {

    private class LocalNode(val file: File) : Node {
        override val name: String get() = file.name
        override val isDirectory: Boolean get() = file.isDirectory
        override val size: Long get() = if (file.isFile) file.length() else 0L
    }

    private val rootFile: File = rootDir.absoluteFile

    override val root: Node = LocalNode(rootFile)

    init {
        if (!rootFile.isDirectory) throw IOException("Not a directory: $rootFile")
    }

    override fun list(dir: Node): List<Node> {
        val children = fileOf(dir).listFiles() ?: throw IOException("Cannot list ${fileOf(dir)}")
        return children.sortedBy { it.name }.map { LocalNode(it) }
    }

    override fun openInput(file: Node): InputStream = FileInputStream(fileOf(file))

    override fun createFile(dir: Node, name: String): Node {
        checkName(name)
        val target = File(fileOf(dir), name)
        if (!target.createNewFile()) throw IOException("Already exists: $name")
        return LocalNode(target)
    }

    override fun openOutput(file: Node): OutputStream = FileOutputStream(fileOf(file))

    override fun rename(node: Node, newName: String): Node {
        checkName(newName)
        val source = fileOf(node)
        val target = File(source.parentFile, newName)
        if (target.exists()) throw IOException("Already exists: $newName")
        if (!source.renameTo(target)) throw IOException("Cannot rename ${source.name} to $newName")
        return LocalNode(target)
    }

    override fun delete(node: Node) {
        val f = fileOf(node)
        if (f.exists() && !f.delete()) throw IOException("Cannot delete ${f.name}")
    }

    private fun fileOf(node: Node): File =
        (node as? LocalNode)?.file ?: throw IllegalArgumentException("Node does not belong to LocalFileTree")

    private fun checkName(name: String) {
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/')) throw IOException("Invalid name: $name")
    }
}
