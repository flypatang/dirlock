package cc.loglevel.dirlock.core

import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Thrown from inside a file when the caller cancels mid-file. Not a failure: the caller deletes the
 * file's temp file and leaves the source untouched.
 */
internal class CancelledMidFile : CancellationException("Cancelled inside a file")

/**
 * Encrypted file layout:
 * magic "DLKF" | version u8 | fileSalt[16] | nameLen u16 | nameBlock | chunk records...
 * nameBlock = AES-GCM(fileKey, 0xFF*12, AAD "name", UTF-8 name)
 * chunk i   = AES-GCM(fileKey, 8 zero bytes || u32 i, AAD = [1 if last else 0], 64 KiB plaintext) with 16-byte tag appended
 */
internal class FileHeader(val name: String, val fileKey: ByteArray)

internal class DecryptResult(val name: String, val sha256: ByteArray)

internal class FileCipher(private val random: SecureRandom) {

    /**
     * Encrypts [input] to [output]; returns the SHA-256 of the plaintext. [isCancelled] is checked once per chunk
     * and throws [CancelledMidFile]. [onBytes] receives the plaintext byte count of each chunk.
     */
    fun encrypt(
        dek: ByteArray,
        name: String,
        input: InputStream,
        output: OutputStream,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {},
    ): ByteArray {
        val salt = ByteArray(Format.SALT_BYTES).also { random.nextBytes(it) }
        val key = fileKey(dek, salt)
        try {
            val nameBlock = aesGcm(Cipher.ENCRYPT_MODE, key, NAME_NONCE, NAME_AAD, name.toByteArray(StandardCharsets.UTF_8))
            require(nameBlock.size <= 0xFFFF) { "File name too long" }
            output.write(Format.FILE_MAGIC)
            output.write(Format.VERSION)
            output.write(salt)
            output.write(nameBlock.size ushr 8)
            output.write(nameBlock.size and 0xFF)
            output.write(nameBlock)

            val digest = MessageDigest.getInstance("SHA-256")
            // Look one chunk ahead so the final chunk is known. An empty file is one empty final chunk.
            var cur = ByteArray(Format.CHUNK_SIZE)
            var curLen = input.readFully(cur, 0, Format.CHUNK_SIZE)
            digest.update(cur, 0, curLen)
            var index = 0L
            while (true) {
                if (isCancelled()) throw CancelledMidFile()
                val next = ByteArray(Format.CHUNK_SIZE)
                val nextLen = input.readFully(next, 0, Format.CHUNK_SIZE)
                val last = nextLen == 0
                output.write(aesGcm(Cipher.ENCRYPT_MODE, key, chunkNonce(index), aad(last), cur, 0, curLen))
                onBytes(curLen.toLong())
                if (last) break
                digest.update(next, 0, nextLen)
                cur = next
                curLen = nextLen
                index++
            }
            return digest.digest()
        } finally {
            key.fill(0)
        }
    }

    /** Reads and authenticates the header, returning the plain name. The caller must zero [FileHeader.fileKey]. */
    fun readHeader(dek: ByteArray, input: InputStream): FileHeader {
        val magic = ByteArray(Format.FILE_MAGIC.size)
        val magicRead = input.readFully(magic, 0, magic.size)
        if (magicRead < magic.size || !magic.contentEquals(Format.FILE_MAGIC)) {
            throw CorruptFileException(NOT_A_DIRLOCK_FILE)
        }
        val version = input.readExactly(1)[0].toInt() and 0xFF
        if (version != Format.VERSION) throw CorruptFileException("Unsupported file version $version")
        val salt = input.readExactly(Format.SALT_BYTES)
        val lenBytes = input.readExactly(2)
        val nameLen = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
        if (nameLen < Format.TAG_BYTES) throw CorruptFileException("Bad name block length $nameLen")
        val nameBlock = input.readExactly(nameLen)
        val key = fileKey(dek, salt)
        val nameBytes = try {
            aesGcm(Cipher.DECRYPT_MODE, key, NAME_NONCE, NAME_AAD, nameBlock)
        } catch (e: BadPaddingException) {
            key.fill(0)
            throw CorruptFileException("Name block failed authentication", e)
        }
        val name = String(nameBytes, StandardCharsets.UTF_8)
        if (!isValidPlainName(name)) {
            key.fill(0)
            throw CorruptFileException("Invalid file name in encrypted header")
        }
        return FileHeader(name, key)
    }

    /**
     * Authenticates and writes all chunks. Throws CorruptFileException on truncation, garbage or modification.
     * [isCancelled] is checked once per record; [onBytes] receives the plaintext byte count of each record.
     */
    fun decryptBody(
        header: FileHeader,
        input: InputStream,
        output: OutputStream,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {},
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        var cur = ByteArray(Format.RECORD_SIZE)
        var curLen = input.readFully(cur, 0, Format.RECORD_SIZE)
        if (curLen == 0) throw CorruptFileException("Encrypted file has no data records")
        var index = 0L
        while (true) {
            if (isCancelled()) throw CancelledMidFile()
            val next = ByteArray(Format.RECORD_SIZE)
            val nextLen = input.readFully(next, 0, Format.RECORD_SIZE)
            val last = nextLen == 0
            if (curLen < Format.TAG_BYTES) throw CorruptFileException("Truncated data record")
            val plain = try {
                aesGcm(Cipher.DECRYPT_MODE, header.fileKey, chunkNonce(index), aad(last), cur, 0, curLen)
            } catch (e: BadPaddingException) {
                throw CorruptFileException("Data record $index failed authentication", e)
            }
            output.write(plain)
            digest.update(plain)
            onBytes(plain.size.toLong())
            if (last) return digest.digest()
            cur = next
            curLen = nextLen
            index++
        }
    }

    /** Header plus body; used to verify a file end to end. */
    fun decrypt(
        dek: ByteArray,
        input: InputStream,
        output: OutputStream,
        isCancelled: () -> Boolean = { false },
        onBytes: (Long) -> Unit = {},
    ): DecryptResult {
        val header = readHeader(dek, input)
        try {
            return DecryptResult(header.name, decryptBody(header, input, output, isCancelled, onBytes))
        } finally {
            header.fileKey.fill(0)
        }
    }

    private fun fileKey(dek: ByteArray, salt: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(dek, "HmacSHA256"))
        mac.update(FILE_KEY_LABEL)
        mac.update(salt)
        return mac.doFinal()
    }

    private fun aesGcm(
        mode: Int,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        data: ByteArray,
        off: Int = 0,
        len: Int = data.size - off,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(Format.TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(data, off, len)
    }

    companion object {
        const val NOT_A_DIRLOCK_FILE =
            "Not a DirLock file or its header is damaged; move it out of the folder to finish unlocking"
        private val FILE_KEY_LABEL = "dirlock-file-v1".toByteArray(StandardCharsets.US_ASCII)
        private val NAME_AAD = "name".toByteArray(StandardCharsets.US_ASCII)
        private val NAME_NONCE = ByteArray(Format.NONCE_BYTES) { 0xFF.toByte() }

        private fun chunkNonce(index: Long): ByteArray {
            require(index in 0..0xFFFF_FFFFL) { "File has too many chunks" }
            val n = ByteArray(Format.NONCE_BYTES)
            n[8] = (index ushr 24).toByte()
            n[9] = (index ushr 16).toByte()
            n[10] = (index ushr 8).toByte()
            n[11] = index.toByte()
            return n
        }

        private fun aad(last: Boolean): ByteArray = byteArrayOf(if (last) 1 else 0)

        /** Names an original file may have. Only encrypted-file and own-temp names are refused. */
        fun isValidPlainName(name: String): Boolean =
            name.isNotEmpty() &&
                '/' !in name &&
                '\u0000' !in name &&
                name != "." &&
                name != ".." &&
                !Format.isEncryptedName(name) &&
                !Format.isEncryptedTempName(name)
    }
}
