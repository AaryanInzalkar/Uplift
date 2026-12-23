package com.uplift.app.core.network

import com.uplift.app.BuildConfig
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.EncryptedCodeVerifierCache
import com.uplift.app.core.security.EncryptedSessionManager
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.FlowType
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.functions.Functions
import io.github.jan.supabase.logging.LogLevel
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.realtime
import io.github.jan.supabase.storage.Storage
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lazily builds the single [SupabaseClient] configured with:
 * - PKCE flow (`FlowType.PKCE`, overriding the IMPLICIT default)
 * - Tink + Android Keystore + DataStore encrypted [EncryptedSessionManager]
 * - Tink + Android Keystore + DataStore encrypted [EncryptedCodeVerifierCache]
 * - Custom scheme `uplift://auth-callback`
 * - Zero token/body logging in both debug and release builds
 */
@Singleton
class SupabaseClientProvider @Inject constructor(
    private val appConfig: AppConfig,
    private val sessionManager: EncryptedSessionManager,
    private val codeVerifierCache: EncryptedCodeVerifierCache,
) {
    val supabaseUrl: String = BuildConfig.SUPABASE_URL.trim()
    private val publishableKey: String = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()

    val isConfigured: Boolean
        get() = supabaseUrl.isNotBlank() && publishableKey.isNotBlank()

    private val lazyClient: SupabaseClient by lazy {
        check(isConfigured) { ApiErrorMapper.NOT_CONFIGURED_MESSAGE }
        createSupabaseClient(
            supabaseUrl = supabaseUrl,
            supabaseKey = publishableKey,
        ) {
            defaultLogLevel = LogLevel.NONE
            httpEngine = OkHttp.create()
            install(Auth) {
                flowType = FlowType.PKCE
                scheme = appConfig.authRedirectScheme
                host = appConfig.authRedirectHost
                this.sessionManager = this@SupabaseClientProvider.sessionManager
                this.codeVerifierCache = this@SupabaseClientProvider.codeVerifierCache
                autoLoadFromStorage = true
                autoSaveToStorage = true
                alwaysAutoRefresh = true
            }
            install(Postgrest)
            install(Functions)
            install(Storage)
            install(Realtime)
        }
    }

    fun requireClient(): SupabaseClient = lazyClient

    fun clientOrNull(): SupabaseClient? = if (isConfigured) lazyClient else null

    /**
     * Unsubscribes all Realtime channels and closes the WebSocket cleanly during logout
     * or account switch so a previous account never receives events after transition.
     */
    suspend fun disconnectRealtimeSafely() {
        val client = clientOrNull() ?: return
        withTimeoutOrNull(2_000L) {
            runCatching { client.realtime.removeAllChannels() }
            runCatching { client.realtime.disconnect() }
        }
    }

    /**
     * Ensures signed URLs returned by local Docker containers point to the emulator host
     * (`10.0.2.2:54321`) when running against local Supabase. Never alters HTTPS URLs.
     */
    fun normalizeSignedUrlForClient(rawUrl: String): String {
        if (!supabaseUrl.startsWith("http://10.0.2.2")) return rawUrl
        return rawUrl
            .replace("http://127.0.0.1:54321", supabaseUrl)
            .replace("http://localhost:54321", supabaseUrl)
            .replace("http://kong:8000", supabaseUrl)
    }
}
