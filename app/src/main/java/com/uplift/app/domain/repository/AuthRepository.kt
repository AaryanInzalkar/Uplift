package com.uplift.app.domain.repository

import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SignUpOutcome

interface AuthRepository {
    val isConfigured: Boolean
    fun currentUserIdOrNull(): String?
    fun currentUserEmailOrNull(): String?

    suspend fun restoreSession(): AppResult<String?>
    suspend fun signInWithEmail(email: String, password: String): AppResult<String>
    suspend fun signUpWithEmail(email: String, password: String): AppResult<SignUpOutcome>
    suspend fun resendVerificationEmail(email: String): AppResult<Unit>
    suspend fun sendPasswordResetEmail(email: String): AppResult<Unit>
    suspend fun updatePassword(newPassword: String): AppResult<Unit>
    suspend fun refreshSession(): AppResult<String?>
    suspend fun signOutBestEffort(): Unit
}
