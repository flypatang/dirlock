package cc.loglevel.dirlock.core

import java.io.InputStream
import java.io.OutputStream

internal object NullOutputStream : OutputStream() {
    override fun write(b: Int) {}
    override fun write(b: ByteArray, off: Int, len: Int) {}
}

/** Reads until [len] bytes or end of stream; returns the number of bytes read (0 only at end of stream). */
internal fun InputStream.readFully(buf: ByteArray, off: Int, len: Int): Int {
    var n = 0
    while (n < len) {
        val r = read(buf, off + n, len - n)
        if (r < 0) break
        n += r
    }
    return n
}

internal fun InputStream.readExactly(len: Int): ByteArray {
    val buf = ByteArray(len)
    if (readFully(buf, 0, len) != len) throw CorruptFileException("Unexpected end of file")
    return buf
}

internal fun InputStream.readLimited(max: Int): ByteArray {
    val buf = ByteArray(max + 1)
    val n = readFully(buf, 0, max + 1)
    if (n > max) throw KeyFileCorruptException("Key file is too large")
    return buf.copyOf(n)
}
