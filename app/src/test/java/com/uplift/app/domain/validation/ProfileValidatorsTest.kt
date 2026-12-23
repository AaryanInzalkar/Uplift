package com.uplift.app.domain.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileValidatorsTest {

    @Test
    fun displayName_enforcesNonBlankAndMaxLength() {
        assertNotNull(ProfileValidators.validateDisplayName("   "))
        assertNull(ProfileValidators.validateDisplayName("Aaryan"))
        assertNotNull(ProfileValidators.validateDisplayName("a".repeat(61)))
    }

    @Test
    fun username_enforcesFormatAndLengthAndNormalization() {
        assertEquals("alice_01", ProfileValidators.normalizeUsername("  Alice_01 "))
        assertNull(ProfileValidators.validateUsername("alice_01"))
        assertNotNull(ProfileValidators.validateUsername("ab"))
        assertNotNull(ProfileValidators.validateUsername("a".repeat(31)))
        assertNotNull(ProfileValidators.validateUsername("bad-name"))
        assertNotNull(ProfileValidators.validateUsername("bad name"))
    }

    @Test
    fun bio_allowsOptionalAndEnforcesMaxLength() {
        assertNull(ProfileValidators.validateBio(""))
        assertNull(ProfileValidators.validateBio("a".repeat(160)))
        assertNotNull(ProfileValidators.validateBio("a".repeat(161)))
    }
}
