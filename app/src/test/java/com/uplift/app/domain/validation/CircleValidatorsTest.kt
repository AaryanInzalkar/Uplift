package com.uplift.app.domain.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CircleValidatorsTest {

    @Test
    fun validateName_enforcesTrimmedBounds() {
        assertNotNull(CircleValidators.validateName(""))
        assertNotNull(CircleValidators.validateName(" A "))
        assertNull(CircleValidators.validateName("Study Group"))
        assertNotNull(CircleValidators.validateName("a".repeat(61)))
    }

    @Test
    fun validateDescription_allowsOptionalUpTo240Chars() {
        assertNull(CircleValidators.validateDescription(null))
        assertNull(CircleValidators.validateDescription(""))
        assertNull(CircleValidators.validateDescription("a".repeat(240)))
        assertNotNull(CircleValidators.validateDescription("a".repeat(241)))
    }

    @Test
    fun extractInviteToken_acceptsRawAndSupportedLinksAndRejectsOthers() {
        val raw = "AbCdEf1234567890_-xy"
        assertEquals(raw, CircleValidators.extractInviteToken(raw))
        assertEquals(raw, CircleValidators.extractInviteToken("  $raw  "))
        assertEquals(raw, CircleValidators.extractInviteToken("uplift://circles/join?token=$raw"))
        assertEquals(raw, CircleValidators.extractInviteToken("uplift://circles/join?foo=1&token=$raw#frag"))
        assertEquals(raw, CircleValidators.extractInviteToken("https://uplift.app/join?token=$raw"))

        assertNull(CircleValidators.extractInviteToken(""))
        assertNull(CircleValidators.extractInviteToken("short"))
        assertNull(CircleValidators.extractInviteToken("https://evil.example/join?token=$raw"))
        assertNull(CircleValidators.extractInviteToken("uplift://auth-callback?token=$raw"))
    }
}
