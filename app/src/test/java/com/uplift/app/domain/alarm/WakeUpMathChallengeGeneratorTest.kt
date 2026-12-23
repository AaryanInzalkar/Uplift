package com.uplift.app.domain.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WakeUpMathChallengeGeneratorTest {

    @Test
    fun generatedChallenges_alwaysHavePositiveIntegerAnswerAndVerifyTrimmedInput() {
        val rng = Random(42)
        repeat(50) {
            val challenge = WakeUpMathChallengeGenerator.generate(rng)
            assertTrue("Expected positive answer for ${challenge.prompt}", challenge.expectedAnswer > 0)
            assertTrue(challenge.verifyAnswer("  ${challenge.expectedAnswer}  "))
            assertFalse(challenge.verifyAnswer("${challenge.expectedAnswer + 1}"))
            assertFalse(challenge.verifyAnswer(""))
            assertFalse(challenge.verifyAnswer("abc"))
        }
    }
}
