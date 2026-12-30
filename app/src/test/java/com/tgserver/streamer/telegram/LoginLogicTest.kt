package com.tgserver.streamer.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Login regression tests. On 30 Dec 2026 a user whose ISP could not
 * reach Telegram DC2 got an icon-only blank toast and never reached
 * the OTP page: Pyrogram raises a bare ConnectionError with an empty
 * message, and the empty string travelled all the way to the UI.
 * These tests pin the guarantee that a login error is never blank.
 */
class LoginLogicTest {

    @Test
    fun `empty exception message still produces a visible error`() {
        // Bare ConnectionError / TimeoutError stringify to "".
        for (e in listOf(Exception(""), Exception(), RuntimeException("  "))) {
            val msg = LoginLogic.errorMessage(e, "Failed to send code")
            assertTrue(msg.isNotBlank())
            assertTrue(msg.contains("Failed to send code"))
        }
        assertTrue(LoginLogic.errorMessage(null as Throwable?, "Failed").isNotBlank())
        assertTrue(LoginLogic.errorMessage("", "Failed to send code").isNotBlank())
        assertTrue(LoginLogic.errorMessage(null as String?, "Failed").isNotBlank())
    }

    @Test
    fun `real error message is preserved`() {
        assertEquals(
            "Too many attempts. Please wait 60 seconds.",
            LoginLogic.errorMessage(Exception("Too many attempts. Please wait 60 seconds."), "Failed")
        )
    }

    @Test
    fun `phone normalization accepts typed formats`() {
        assertEquals("+919876543210", LoginLogic.normalizePhone("+91 98765-43210"))
        assertEquals("+919876543210", LoginLogic.normalizePhone("0091 98765 43210"))
        assertEquals("+15551234567", LoginLogic.normalizePhone("+1 (555) 123-4567"))
        assertNull(LoginLogic.normalizePhone("9876543210"))
        assertNull(LoginLogic.normalizePhone("+91"))
        assertNull(LoginLogic.normalizePhone("abc"))
        assertNotNull(LoginLogic.phoneError("9876543210"))
        assertNull(LoginLogic.phoneError("+91 98765 43210"))
    }

    @Test
    fun `every delivery type gets its own label`() {
        assertEquals("SMS", LoginLogic.deliveryType("SMS"))
        assertEquals("CALL", LoginLogic.deliveryType("CALL"))
        assertEquals("FLASH_CALL", LoginLogic.deliveryType("FLASH_CALL"))
        assertEquals("MISSED_CALL", LoginLogic.deliveryType("MISSED_CALL"))
        assertEquals("EMAIL", LoginLogic.deliveryType("EMAIL"))
        assertEquals("APP", LoginLogic.deliveryType("APP"))
        assertEquals("Resend via SMS", LoginLogic.resendLabel("SMS"))
        assertEquals("Resend via call", LoginLogic.resendLabel("CALL"))
        assertEquals("Resend code", LoginLogic.resendLabel(""))
        assertTrue(LoginLogic.deliveryMessage("CALL").contains("call"))
        assertTrue(LoginLogic.deliveryMessage("APP").contains("Telegram app"))
    }
}
