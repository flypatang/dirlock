package cc.loglevel.dirlock.core

import kotlin.test.Test
import kotlin.test.assertEquals

class KeyFileTest {
    /**
     * Computed with Python, independently of the Kotlin code:
     * hashlib.pbkdf2_hmac('sha256', 'pässwörd\U0001F511'.encode('utf-8'), bytes(range(16)), 1000, 32).hex()
     * The Android side pins the same value to check that both platforms agree on non-ASCII passwords.
     */
    private val expectedKekHex = "339eab60dcacd656b47c0438e67be0995b1857004689c42dbea50df1b2a75a9d"

    @Test
    fun deriveKekMatchesPinnedPbkdf2VectorForNonAsciiPassword() {
        val salt = ByteArray(16) { it.toByte() }
        val kek = KeyFile.deriveKek("pässwörd🔑".toCharArray(), salt, 1000)
        assertEquals(expectedKekHex, kek.joinToString("") { "%02x".format(it) })
    }
}
