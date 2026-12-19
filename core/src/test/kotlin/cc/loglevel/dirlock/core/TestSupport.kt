package cc.loglevel.dirlock.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Random

const val TEST_ITERATIONS = 1000
val PASSWORD = "correct horse battery staple".toCharArray()

fun randomBytes(size: Int, seed: Long): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

/** Writes relative path -> bytes under [root], creating parent directories. */
fun writeTree(root: File, files: Map<String, ByteArray>) {
    for ((path, bytes) in files) {
        val f = File(root, path)
        f.parentFile.mkdirs()
        f.writeBytes(bytes)
    }
}

/** Relative path (with '/') -> bytes for every regular file under [root]. */
fun snapshot(root: File): Map<String, ByteArray> {
    val out = sortedMapOf<String, ByteArray>()
    fun visit(dir: File, prefix: String) {
        for (f in dir.listFiles()!!.sortedBy { it.name }) {
            if (f.isDirectory) visit(f, prefix + f.name + "/") else out[prefix + f.name] = f.readBytes()
        }
    }
    visit(root, "")
    return out
}

/** Every original is present with identical bytes. Other files are not checked. */
fun assertOriginalsIntact(originals: Map<String, ByteArray>, root: File) {
    val actual = snapshot(root)
    for ((path, bytes) in originals) {
        val got = actual[path] ?: throw AssertionError("missing: $path")
        if (!got.contentEquals(bytes)) throw AssertionError("altered: $path")
    }
}

private val EXTRA_NAME = Regex("""^(.+) \(\d+\)(\.[^/]*)?$""")

/**
 * Strict end state after a completed unlock: every original is present and identical. Every other file must be
 * named "base (n).ext" next to an original "base.ext" and be byte-identical to it. Nothing else may exist.
 */
fun assertStrictlyRestored(originals: Map<String, ByteArray>, root: File) {
    assertOriginalsIntact(originals, root)
    val actual = snapshot(root)
    for ((path, bytes) in actual) {
        if (path in originals) continue
        val slash = path.lastIndexOf('/')
        val prefix = path.substring(0, slash + 1)
        val match = EXTRA_NAME.matchEntire(path.substring(slash + 1))
            ?: throw AssertionError("unexpected leftover: $path")
        val original = prefix + match.groupValues[1] + match.groupValues[2]
        val originalBytes = originals[original] ?: throw AssertionError("leftover without original: $path")
        if (!bytes.contentEquals(originalBytes)) throw AssertionError("duplicate differs from $original: $path")
    }
}

/** Compares two trees by path and byte content (ByteArray equality in maps is by identity). */
fun assertSameTree(expected: Map<String, ByteArray>, actual: Map<String, ByteArray>) {
    kotlin.test.assertEquals(expected.keys, actual.keys, "tree paths differ")
    for ((path, bytes) in expected) {
        kotlin.test.assertTrue(bytes.contentEquals(actual.getValue(path)), "content differs: $path")
    }
}

/**
 * Simulated process death. It is an Error, so production catch (Exception) blocks cannot absorb it, and it is
 * thrown from every storage call after the crash point, including cleanup calls.
 */
class ProcessDeath : Error("simulated process death")

/**
 * CRASH_*: from call [at] onward every call throws [ProcessDeath]. CRASH_BEFORE stops call [at] before it has an
 * effect (a write leaves half its bytes); CRASH_AFTER performs call [at] and then dies.
 * IO_*: only call [at] fails with an IOException, before or after performing.
 */
enum class Fault { NONE, CRASH_BEFORE, CRASH_AFTER, IO_BEFORE, IO_AFTER }

/** Counts storage calls (FileTree methods, plus each write and close on returned streams) and fires [fault] at call [at]. */
class FaultInjector(private val at: Int, private val fault: Fault) {
    var calls = 0
        private set

    /** True once call number [at] has happened. */
    val fired: Boolean get() = calls > at

    fun <T> op(perform: () -> T, partial: (() -> Unit)? = null): T {
        val n = calls++
        val crash = fault == Fault.CRASH_BEFORE || fault == Fault.CRASH_AFTER
        if (crash && n > at) throw ProcessDeath()
        if (fault == Fault.NONE || n != at) return perform()
        if (fault == Fault.CRASH_AFTER || fault == Fault.IO_AFTER) perform() else partial?.invoke()
        throw if (crash) ProcessDeath() else IOException("injected I/O error at call $n")
    }
}

/** Storage wrapper that routes every call through [injector]. */
class InjectingFileTree(private val delegate: FileTree, private val injector: FaultInjector) : FileTree {
    override val root: Node get() = delegate.root

    override fun list(dir: Node): List<Node> = injector.op({ delegate.list(dir) })

    override fun openInput(file: Node): InputStream = injector.op({ delegate.openInput(file) })

    override fun createFile(dir: Node, name: String): Node = injector.op({ delegate.createFile(dir, name) })

    override fun openOutput(file: Node): OutputStream = injector.op({ Tracked(delegate.openOutput(file)) })

    override fun rename(node: Node, newName: String): Node = injector.op({ delegate.rename(node, newName) })

    override fun delete(node: Node) {
        injector.op({ delegate.delete(node) })
    }

    private inner class Tracked(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            injector.op({ out.write(b) })
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            injector.op({ out.write(b, off, len) }, { out.write(b, off, len / 2) })
        }

        override fun close() {
            injector.op({ out.close() }, { out.close() })
        }
    }
}
