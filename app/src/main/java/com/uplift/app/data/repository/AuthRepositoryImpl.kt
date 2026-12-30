package com.uplift.app.data.repository

import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.AuthDeepLinkHandler
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.SignUpOutcome
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.validation.AuthValidators
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.OtpType
import io.github.jan.supabase.auth.SignOutScope
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepositoryImpl internal constructor(
    private val clientProvider: SupabaseClientProvider,
    private val appConfig: AppConfig,
    private val signOutInvoker: suspend (SupabaseClient, SignOutScope) -> Unit,
) : AuthRepository {

    @Inject
    constructor(
        clientProvider: SupabaseClientProvider,
        appConfig: AppConfig,
    ) : this(
        clientProvider = clientProvider,
        appConfig = appConfig,
        signOutInvoker = { client, scope -> client.auth.signOut(scope) },
    )

    override val isConfigured: Boolean
        get() = clientProvider.isConfigured

    override fun currentUserIdOrNull(): String? =
        clientProvider.clientOrNull()?.auth?.currentUserOrNull()?.id

    override fun currentUserEmailOrNull(): String? =
        clientProvider.clientOrNull()?.auth?.currentUserOrNull()?.email

    override suspend fun restoreSession(): AppResult<String?> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val auth = clientProvider.requireClient().auth
            val status = withTimeoutOrNull(8_000L) {
                auth.sessionStatus.first { it !is SessionStatus.Initializing }
            }
            when (status) {
                is SessionStatus.Authenticated -> AppResult.Success(status.session.user?.id)
                else -> {
                    val loaded = auth.loadFromStorage()
                    val userId = if (loaded) auth.currentUserOrNull()?.id else null
                    AppResult.Success(userId)
                }
            }
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun signInWithEmail(email: String, password: String): AppResult<String> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val auth = clientProvider.requireClient().auth
            auth.signInWith(Email) {
                this.email = AuthValidators.normalizeEmail(email)
                this.password = password // never trim password
            }
            val userId = auth.currentUserOrNull()?.id
                ?: return AppResult.Failure(AppError.Unauthorized)
            AppResult.Success(userId)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun signUpWithEmail(
        email: String,
        password: String,
    ): AppResult<SignUpOutcome> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val auth = clientProvider.requireClient().auth
            auth.signUpWith(
                provider = Email,
                redirectUrl = "${appConfig.authRedirectBaseUrl}?flow=${AuthDeepLinkHandler.FLOW_SIGNUP}",
            ) {
                this.email = AuthValidators.normalizeEmail(email)
                this.password = password
            }
            val session = auth.currentSessionOrNull()
            val outcome = if (session != null) {
                SignUpOutcome.SessionActive
            } else {
                SignUpOutcome.EmailVerificationRequired
            }
            AppResult.Success(outcome)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun resendVerificationEmail(email: String): AppResult<Unit> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            clientProvider.requireClient().auth.resendEmail(
                type = OtpType.Email.SIGNUP,
                email = AuthValidators.normalizeEmail(email),
            )
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun sendPasswordResetEmail(email: String): AppResult<Unit> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            clientProvider.requireClient().auth.resetPasswordForEmail(
                email = AuthValidators.normalizeEmail(email),
                redirectUrl = "${appConfig.authRedirectBaseUrl}?flow=${AuthDeepLinkHandler.FLOW_RECOVERY}",
            )
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            // Never leak whether an account exists for a reset email request.
            val mapped = ApiErrorMapper.map(t)
            if (mapped is AppError.NetworkUnavailable ||
                mapped is AppError.Timeout ||
                mapped is AppError.RateLimited
            ) {
                AppResult.Failure(mapped)
            } else {
                AppResult.Success(Unit)
            }
        }
    }

    override suspend fun updatePassword(newPassword: String): AppResult<Unit> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            clientProvider.requireClient().auth.updateUser {
                password = newPassword
            }
            AppResult.Success(Unit)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun refreshSession(): AppResult<String?> {
        if (!isConfigured) return AppResult.Failure(AppError.NotConfigured)
        return try {
            val auth = clientProvider.requireClient().auth
            auth.refreshCurrentSession()
            AppResult.Success(auth.currentUserOrNull()?.id)
        } catch (t: Throwable) {
            AppResult.Failure(ApiErrorMapper.map(t))
        }
    }

    override suspend fun signOutBestEffort() {
        val client = clientProvider.clientOrNull() ?: return
        try {
            signOutInvoker(client, SignOutScope.LOCAL)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort local sign-out must never block account cleanup.
        }
    }
}
