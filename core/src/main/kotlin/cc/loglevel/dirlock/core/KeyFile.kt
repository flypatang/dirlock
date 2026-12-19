package cc.loglevel.dirlock.core

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Key file layout (big-endian):
 * magic "DLKK" | version u8 | kdf u8 | iterations i32 | saltLen u8 | salt[16] | wrapNonce[12] | wrapped DEK[48]
 * The wrapped DEK is AES-256-GCM(KEK, wrapNonce, AAD = every byte before it).
 */
internal class ParsedKeyFile(
    val header: ByteArray,
    val iterations: Int,
    val salt: ByteArray,
    val nonce: ByteArray,
    val wrapped: ByteArray,
)

internal class NewKeyFile(val fileBytes: ByteArray, val dek: ByteArray)

object KeyFile {
    private const val HEADER_BYTES = 4 + 1 + 1 + 4 + 1 + Format.SALT_BYTES + Format.NONCE_BYTES
    private const val FILE_BYTES = HEADER_BYTES + Format.WRAPPED_KEY_BYTES

    internal fun create(password: CharArray, iterations: Int, random: SecureRandom): NewKeyFile {
        require(iterations in Format.MIN_ITERATIONS..Format.MAX_ITERATIONS) { "Iterations out of range: $iterations" }
        val salt = ByteArray(Format.SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(Format.NONCE_BYTES).also { random.nextBytes(it) }
        val dek = ByteArray(Format.DEK_BYTES).also { random.nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .put(Format.KEY_MAGIC)
            .put(Format.VERSION.toByte())
            .put(Format.KDF_PBKDF2_SHA256.toByte())
            .putInt(iterations)
            .put(Format.SALT_BYTES.toByte())
            .put(salt)
            .put(nonce)
            .array()
        val kek = deriveKek(password, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            val wrapped = cipher.doFinal(dek)
            return NewKeyFile(header + wrapped, dek)
        } finally {
            kek.fill(0)
        }
    }

    internal fun parse(bytes: ByteArray): ParsedKeyFile {
        if (bytes.size < HEADER_BYTES || !bytes.copyOfRange(0, 4).contentEquals(Format.KEY_MAGIC)) {
            throw KeyFileCorruptException("Not a dirlock key file")
        }
        val version = bytes[4].toInt() and 0xFF
        if (version != Format.VERSION) throw KeyFileCorruptException("Unsupported key file version $version")
        val kdf = bytes[5].toInt() and 0xFF
        if (kdf != Format.KDF_PBKDF2_SHA256) throw KeyFileCorruptException("Unsupported key derivation id $kdf")
        val iterations = ByteBuffer.wrap(bytes, 6, 4).int
        if (iterations !in Format.MIN_ITERATIONS..Format.MAX_ITERATIONS) {
            throw KeyFileCorruptException("Iteration count out of range: $iterations")
        }
        val saltLen = bytes[10].toInt() and 0xFF
        if (saltLen != Format.SALT_BYTES) throw KeyFileCorruptException("Unexpected salt length $saltLen")
        if (bytes.size != FILE_BYTES) throw KeyFileCorruptException("Key file has unexpected size ${bytes.size}")
        val saltStart = 11
        val nonceStart = saltStart + Format.SALT_BYTES
        val wrappedStart = nonceStart + Format.NONCE_BYTES
        return ParsedKeyFile(
            header = bytes.copyOfRange(0, wrappedStart),
            iterations = iterations,
            salt = bytes.copyOfRange(saltStart, nonceStart),
            nonce = bytes.copyOfRange(nonceStart, wrappedStart),
            wrapped = bytes.copyOfRange(wrappedStart, bytes.size),
        )
    }

    /** Returns the DEK. Throws WrongPasswordException when the GCM tag does not verify. The caller zeroes the result. */
    internal fun unwrap(parsed: ParsedKeyFile, password: CharArray): ByteArray {
        val kek = deriveKek(password, parsed.salt, parsed.iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"), GCMParameterSpec(128, parsed.nonce))
            cipher.updateAAD(parsed.header)
            return cipher.doFinal(parsed.wrapped)
        } catch (e: BadPaddingException) {
            throw WrongPasswordException(cause = e)
        } finally {
            kek.fill(0)
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 key-encryption key from a password. The password is UTF-8 encoded by the JCE provider;
     * the caller owns [password] and should zero it.
     */
    fun deriveKek(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        // PBEKeySpec clones the password, so clearPassword() wipes only that copy; the caller owns its array.
        val spec = PBEKeySpec(password, salt, iterations, Format.KEK_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
