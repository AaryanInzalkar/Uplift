package com.uplift.app.domain.alarm

import com.uplift.app.domain.model.MathChallenge
import kotlin.random.Random

/**
 * Generates calm, fair two-operand arithmetic questions for wake-up confirmation.
 * Every answer is a strictly positive integer so numeric keypad entry is unambiguous.
 */
object WakeUpMathChallengeGenerator {

    fun generate(random: Random = Random.Default): MathChallenge {
        return when (random.nextInt(3)) {
            0 -> {
                val a = random.nextInt(12, 49)
                val b = random.nextInt(7, 35)
                MathChallenge(prompt = "$a + $b = ?", expectedAnswer = a + b)
            }
            1 -> {
                val b = random.nextInt(6, 25)
                val answer = random.nextInt(8, 36)
                val a = answer + b
                MathChallenge(prompt = "$a - $b = ?", expectedAnswer = answer)
            }
            else -> {
                val a = random.nextInt(3, 10)
                val b = random.nextInt(4, 10)
                MathChallenge(prompt = "$a × $b = ?", expectedAnswer = a * b)
            }
        }
    }
}
