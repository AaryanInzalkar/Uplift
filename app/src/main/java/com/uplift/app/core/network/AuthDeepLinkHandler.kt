package com.uplift.app.core.network

import android.content.Intent
import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AuthDeepLinkResult
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Abstraction for PKCE code exchange so [AuthDeepLinkHandler] is fully unit-testable
 * without constructing a real Ktor/Supabase client.
 */
fun interface PkceCodeExchanger {
    suspend fun exchangeCode(code: String)
}

/**
 * Safely parses and processes incoming `uplift://auth-callback` deep links for both
 * email verification (`?flow=signup`) and password recovery (`?flow=recovery`).
 *
 * Replaces `supabase-kt 3.1.4`'s raw `handleDeeplinks(intent)` which lacks error callbacks
 * and flow differentiation.
 */
@Singleton
class AuthDeepLinkHandler(
    private val appConfig: AppConfig,
    private val codeExchanger: PkceCodeExchanger,
) {
    @Inject
    constructor(
        appConfig: AppConfig,
        supabaseClientProvider: SupabaseClientProvider,
    ) : this(
        appConfig = appConfig,
        codeExchanger = PkceCodeExchanger { code ->
            supabaseClientProvider.requireClient().auth.exchangeCodeForSession(code)
        },
    )

    private val _pendingResult = MutableStateFlow<AuthDeepLinkResult?>(null)
    val pendingResult: StateFlow<AuthDeepLinkResult?> = _pendingResult.asStateFlow()

    @Volatile
    private var lastHandledKey: String? = null

    fun isAuthCallbackUri(uri: Uri?): Boolean {
        uri ?: return false
        return uri.scheme.equals(appConfig.authRedirectScheme, ignoreCase = true) &&
            uri.host.equals(appConfig.authRedirectHost, ignoreCase = true)
    }

    suspend fun handleUri(uri: Uri?): AuthDeepLinkResult? {
        if (!isAuthCallbackUri(uri) || uri == null) return null

        val errorParam = uri.getQueryParameter("error")
        val errorCode = uri.getQueryParameter("error_code")
        val code = uri.getQueryParameter("code")
        val flow = uri.getQueryParameter("flow")?.lowercase()

        val dedupeKey = "${flow.orEmpty()}:${code.orEmpty()}:${errorParam.orEmpty()}:${errorCode.orEmpty()}"
        if (dedupeKey == lastHandledKey) {
            return null
        }
        lastHandledKey = dedupeKey

        val result = when {
            !errorParam.isNullOrBlank() || !errorCode.isNullOrBlank() -> {
                AuthDeepLinkResult.Error(AppError.DeepLinkInvalidOrExpired)
            }
            code.isNullOrBlank() -> {
                AuthDeepLinkResult.Error(AppError.DeepLinkInvalidOrExpired)
            }
            else -> {
                try {
                    codeExchanger.exchangeCode(code)
                    if (flow == FLOW_RECOVERY) {
                        AuthDeepLinkResult.PasswordRecoveryReady
                    } else {
                        AuthDeepLinkResult.EmailVerified
                    }
                } catch (t: Throwable) {
                    val mapped = ApiErrorMapper.map(t)
                    val safeError = if (mapped is AppError.Unknown) {
                        AppError.DeepLinkInvalidOrExpired
                    } else {
                        mapped
                    }
                    AuthDeepLinkResult.Error(safeError)
                }
            }
        }

        _pendingResult.value = result
        return result
    }

    suspend fun handleIntent(intent: Intent?): AuthDeepLinkResult? {
        val data = intent?.data ?: return null
        if (!isAuthCallbackUri(data)) return null
        // Clear spent intent data so configuration changes cannot replay the callback.
        intent.data = null
        return handleUri(data)
    }

    fun consumeResult() {
        _pendingResult.value = null
    }

    fun resetDedupeForTest() {
        lastHandledKey = null
    }

    companion object {
        const val FLOW_SIGNUP = "signup"
        const val FLOW_RECOVERY = "recovery"
    }
}
