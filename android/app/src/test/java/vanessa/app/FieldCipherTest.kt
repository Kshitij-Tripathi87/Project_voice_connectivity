package vanessa.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import vanessa.app.data.crypto.AesGcmFieldCipher

class FieldCipherTest {

    @Test
    fun roundTripPreservesPlaintextAndHidesIt() {
        val cipher = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        val plain = "C:/Users/me/Documents/report.pdf"
        val encoded = cipher.encrypt(plain)
        assertFalse(encoded.contains("report.pdf"))
        assertEquals(plain, cipher.decrypt(encoded))
    }

    @Test
    fun tamperedCiphertextFailsAuthentication() {
        val cipher = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        val encoded = cipher.encrypt("sensitive-plan").toCharArray()
        encoded[encoded.lastIndex] = if (encoded[encoded.lastIndex] == 'A') 'B' else 'A'
        assertThrows(Exception::class.java) { cipher.decrypt(String(encoded)) }
    }

    @Test
    fun wrongKeyCannotDecrypt() {
        val first = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        val second = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        val encoded = first.encrypt("secret")
        assertThrows(Exception::class.java) { second.decrypt(encoded) }
    }

    @Test
    fun ivIsRandomPerEncryption() {
        val cipher = AesGcmFieldCipher(AesGcmFieldCipher.generateKeyBytes())
        assertFalse(cipher.encrypt("same") == cipher.encrypt("same"))
    }
}
