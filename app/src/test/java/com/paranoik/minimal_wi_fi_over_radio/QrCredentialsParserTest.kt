package com.paranoik.minimal_wi_fi_over_radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCredentialsParserTest {

    @Test
    fun parsesValidQrPayload() {
        val result = QrCredentialsParser.parse("7 c2VjcmV0LWtleS0zMi1ieXRlcw==")

        assertTrue(result is QrParseResult.Success)
        val credentials = (result as QrParseResult.Success).credentials
        assertEquals(7, credentials.userId)
        assertEquals("c2VjcmV0LWtleS0zMi1ieXRlcw==", credentials.secretKeyHex)
    }

    @Test
    fun trimsOuterWhitespaceAndAcceptsMultipleSpaces() {
        val result = QrCredentialsParser.parse("  \n 15   abcdef \t")

        assertTrue(result is QrParseResult.Success)
        val credentials = (result as QrParseResult.Success).credentials
        assertEquals(15, credentials.userId)
        assertEquals("abcdef", credentials.secretKeyHex)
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
        assertTrue(QrCredentialsParser.parse("5 secret extra") is QrParseResult.Error)
    }

    @Test
    fun rejectsNonNumericUserId() {
        val result = QrCredentialsParser.parse("abc secret")
        assertTrue(result is QrParseResult.Error)
        assertFalse((result as QrParseResult.Error).message.contains("secret"))
    }

    @Test
    fun rejectsUserIdOutOfProtocolRange() {
        assertTrue(QrCredentialsParser.parse("0 secret") is QrParseResult.Error)
        assertTrue(QrCredentialsParser.parse("16 secret") is QrParseResult.Error)
        assertTrue(QrCredentialsParser.parse("-1 secret") is QrParseResult.Error)
    }

    @Test
    fun credentialsToStringDoesNotLeakSecret() {
        val credentials = UserCredentials(3, "super-secret-key")
        val text = credentials.toString()

        assertTrue(text.contains("userId=3"))
        assertFalse(text.contains("super-secret-key"))
    }
}
