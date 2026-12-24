package com.paranoik.minimal_wi_fi_over_radio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCredentialsParserTest {

    companion object {
        private const val VALID_KEY_HEX =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    }

    @Test
    fun parsesValidQrPayloadAndDecodesKeyBytes() {
        val result = QrCredentialsParser.parse("7 $VALID_KEY_HEX")

        assertTrue(result is QrParseResult.Success)
        val credentials = (result as QrParseResult.Success).credentials
        assertEquals(7, credentials.userId)
        assertEquals(VALID_KEY_HEX, credentials.secretKeyHex)
        assertArrayEquals(ByteArray(32) { it.toByte() }, credentials.secretKeyBytes)
    }

    @Test
    fun trimsOuterWhitespaceAcceptsMultipleSpacesAndUppercaseHex() {
        val result = QrCredentialsParser.parse("  \n 15   ${VALID_KEY_HEX.uppercase()} \t")

        assertTrue(result is QrParseResult.Success)
        val credentials = (result as QrParseResult.Success).credentials
        assertEquals(15, credentials.userId)
        assertEquals(VALID_KEY_HEX, credentials.secretKeyHex)
        assertArrayEquals(ByteArray(32) { it.toByte() }, credentials.secretKeyBytes)
    }

    @Test
    fun rejectsEmptyPayload() {
        assertTrue(QrCredentialsParser.parse("   \n\t ") is QrParseResult.Error)
    }

    @Test
    fun rejectsMissingSecretKey() {
        assertTrue(QrCredentialsParser.parse("5") is QrParseResult.Error)
        assertTrue(QrCredentialsParser.parse("5   ") is QrParseResult.Error)
    }

    @Test
    fun rejectsExtraFields() {
        assertTrue(QrCredentialsParser.parse("5 $VALID_KEY_HEX extra") is QrParseResult.Error)
    }

    @Test
    fun rejectsNonNumericUserId() {
        val result = QrCredentialsParser.parse("abc $VALID_KEY_HEX")
        assertTrue(result is QrParseResult.Error)
        assertFalse((result as QrParseResult.Error).message.contains(VALID_KEY_HEX))
    }

    @Test
    fun rejectsUserIdOutOfProtocolRange() {
        assertTrue(QrCredentialsParser.parse("0 $VALID_KEY_HEX") is QrParseResult.Error)
        assertTrue(QrCredentialsParser.parse("16 $VALID_KEY_HEX") is QrParseResult.Error)
        assertTrue(QrCredentialsParser.parse("-1 $VALID_KEY_HEX") is QrParseResult.Error)
    }

    @Test
    fun rejectsInvalidSecretKeyFormat() {
        val invalidKeys = listOf(
            "abcdef",
            "zz".repeat(32),
            VALID_KEY_HEX.dropLast(1),
            VALID_KEY_HEX + "00",
            "c2VjcmV0LWtleS0zMi1ieXRlcw=="
        )
        for (key in invalidKeys) {
            val result = QrCredentialsParser.parse("3 $key")
            assertTrue("Ключ должен быть отклонён: $key", result is QrParseResult.Error)
            assertFalse(
                (result as QrParseResult.Error).message.contains(key)
            )
        }
    }

    @Test
    fun credentialsToStringDoesNotLeakSecret() {
        val credentials = UserCredentials(3, VALID_KEY_HEX)
        val text = credentials.toString()

        assertTrue(text.contains("userId=3"))
        assertFalse(text.contains(VALID_KEY_HEX))
    }
}
