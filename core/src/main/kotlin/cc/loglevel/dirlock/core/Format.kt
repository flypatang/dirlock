package cc.loglevel.dirlock.core

import java.nio.charset.StandardCharsets

/** On-disk format constants. See FileCipher and KeyFile for the byte layouts. */
object Format {
    const val KEY_FILE_NAME = "dirlock.key"
    const val KEY_PART_NAME = "dirlock.key.part"
    const val PROBE_PART_NAME = "dirlock-probe.part"
    const val PROBE_PART_NAME2 = "dirlock-probe2.part"
    const val ENCRYPTED_SUFFIX = ".dlk"
    const val PART_SUFFIX = ".part"

    const val DEFAULT_ITERATIONS = 600_000
    const val MIN_ITERATIONS = 1
    const val MAX_ITERATIONS = 10_000_000

    const val VERSION = 1
    const val KDF_PBKDF2_SHA256 = 1
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val DEK_BYTES = 32
    const val KEK_BITS = 256
    const val TAG_BYTES = 16
    const val WRAPPED_KEY_BYTES = DEK_BYTES + TAG_BYTES
    const val MAX_KEY_FILE_BYTES = 4096

    const val CHUNK_SIZE = 65_536
    const val RECORD_SIZE = CHUNK_SIZE + TAG_BYTES

    val KEY_MAGIC: ByteArray = "DLKK".toByteArray(StandardCharsets.US_ASCII)
    val FILE_MAGIC: ByteArray = "DLKF".toByteArray(StandardCharsets.US_ASCII)

    private val ENCRYPTED_NAME = Regex("^[0-9a-f]{32}\\.dlk$")
    private val OWN_TEMP_NAME = Regex("^[0-9a-f]{32}\\.dlk\\.part$")

    /** Root-only temp names this library creates. */
    val ROOT_TEMP_NAMES: Set<String> = setOf(KEY_PART_NAME, PROBE_PART_NAME, PROBE_PART_NAME2)

    /** An encrypted file: 32 lowercase hex digits followed by ".dlk". */
    fun isEncryptedName(name: String): Boolean = ENCRYPTED_NAME.matches(name)

    /** The temp file of an encrypted file: `<hex>.dlk.part`. */
    fun isEncryptedTempName(name: String): Boolean = OWN_TEMP_NAME.matches(name)
}
