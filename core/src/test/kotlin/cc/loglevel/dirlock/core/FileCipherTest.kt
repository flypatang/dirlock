package cc.loglevel.dirlock.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileCipherTest {
    private val dek = ByteArray(32) { it.toByte() }
    private val cipher = FileCipher(SecureRandom())

    private fun encrypt(name: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        cipher.encrypt(dek, name, ByteArrayInputStream(data), out)
        return out.toByteArray()
    }

    private fun decrypt(bytes: ByteArray): DecryptResult =
        cipher.decrypt(dek, ByteArrayInputStream(bytes), NullOutputStream)

    @Test
    fun roundTripAtChunkBoundaries() {
        for (n in listOf(0, 1, 65535, 65536, 65537, 131072, 131073)) {
            val data = randomBytes(n, n.toLong())
            val enc = encrypt("f$n.bin", data)
            val records = maxOf(1, (n + Format.CHUNK_SIZE - 1) / Format.CHUNK_SIZE)
            val nameBlock = "f$n.bin".toByteArray().size + 16
            // magic + version + salt + length + name block + plaintext + one tag per record
            assertEquals(4 + 1 + 16 + 2 + nameBlock + n + 16 * records, enc.size, "size for $n")
            val out = ByteArrayOutputStream()
            val result = cipher.decrypt(dek, ByteArrayInputStream(enc), out)
            assertEquals("f$n.bin", result.name)
            assertContentEquals(data, out.toByteArray())
        }
    }

    @Test
    fun digestMatchesPlaintext() {
        val data = randomBytes(70_000, 7)
        val out = ByteArrayOutputStream()
        val digest = cipher.encrypt(dek, "x", ByteArrayInputStream(data), out)
        assertContentEquals(digest, cipher.decrypt(dek, ByteArrayInputStream(out.toByteArray()), NullOutputStream).sha256)
    }

    @Test
    fun flippedByteAnywhereIsDetected() {
        val enc = encrypt("name.txt", randomBytes(70_000, 3))
        val positions = listOf(0, 4, 5, 21, 22, 23, 40, 65_000, enc.size - 1)
        for (p in positions) {
            val tampered = enc.copyOf().also { it[p] = (it[p].toInt() xor 0x01).toByte() }
            assertFailsWith<CorruptFileException>("flip at $p") { decrypt(tampered) }
        }
    }

    @Test
    fun truncationAtChunkBoundaryIsDetected() {
        val enc = encrypt("t.bin", randomBytes(131072, 5))
        val headerLen = 23 + "t.bin".toByteArray().size + 16
        val oneRecordEnd = headerLen + Format.RECORD_SIZE
        assertFailsWith<CorruptFileException> { decrypt(enc.copyOf(oneRecordEnd)) }
        assertFailsWith<CorruptFileException> { decrypt(enc.copyOf(enc.size - 1)) }
        assertFailsWith<CorruptFileException> { decrypt(enc.copyOf(headerLen)) }
    }

    @Test
    fun trailingGarbageIsDetected() {
        val enc = encrypt("g.bin", randomBytes(65536, 9))
        assertFailsWith<CorruptFileException> { decrypt(enc + ByteArray(10)) }
        assertFailsWith<CorruptFileException> { decrypt(enc + ByteArray(Format.RECORD_SIZE) { 1 }) }
    }

    @Test
    fun wrongKeyIsCorrupt() {
        val enc = encrypt("k.bin", randomBytes(10, 1))
        val other = ByteArray(32) { 9 }
        assertFailsWith<CorruptFileException> {
            cipher.decrypt(other, ByteArrayInputStream(enc), NullOutputStream)
        }
    }
}
