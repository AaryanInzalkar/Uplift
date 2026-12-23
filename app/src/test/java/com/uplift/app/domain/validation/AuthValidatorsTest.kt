package com.uplift.app.domain.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AuthValidatorsTest {

    @Test
    fun emailValidation_trimsAndChecksFormat() {
        assertEquals("user@example.com", AuthValidators.normalizeEmail("  user@example.com  "))
        assertNull(AuthValidators.validateEmail("  user@example.com "))
        assertNotNull(AuthValidators.validateEmail(""))
        assertNotNull(AuthValidators.validateEmail("not-an-email"))
        assertNotNull(AuthValidators.validateEmail("user@domain"))
    }

    @Test
    fun passwordValidation_enforcesPolicyWithoutTrimming() {
        assertNotNull(AuthValidators.validateLoginPassword(""))
        assertNull(AuthValidators.validateLoginPassword(" ")) // whitespace preserved intentionally
        assertNotNull(AuthValidators.validateNewPassword("short"))
        assertNull(AuthValidators.validateNewPassword("12345678"))
        assertNotNull(AuthValidators.validateConfirmPassword("12345678", "12345678 "))
        assertNull(AuthValidators.validateConfirmPassword("12345678", "12345678"))
    }

    @Test
    fun maskEmail_masksLocalPartSafely() {
        assertEquals("al***@example.com", AuthValidators.maskEmail("alice.smith@example.com"))
        assertEquals("a@example.com", AuthValidators.maskEmail("a@example.com"))
    }
}
