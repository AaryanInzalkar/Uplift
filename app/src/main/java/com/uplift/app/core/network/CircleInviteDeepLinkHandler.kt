package com.uplift.app.core.network

import android.content.Intent
import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.core.security.EncryptedPendingInviteStore
import com.uplift.app.domain.validation.CircleValidators
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles incoming Circle invitation deep links (`uplift://circles/join?token=...`).
 *
 * Security invariants (Requirement C):
 * - Clears spent `intent.data = null` immediately so rotation cannot replay the link.
 * - Persists the validated raw token exclusively inside [EncryptedPendingInviteStore]
 *   (never inside Navigation arguments, `SavedStateHandle`, Room, or logs).
 * - Emits only a monotonic signal counter (`pendingInviteSignal`) so authenticated UI
 *   routes to the parameterless `JoinCircleRoute`.
 */
@Singleton
class CircleInviteDeepLinkHandler @Inject constructor(
    private val appConfig: AppConfig,
    private val pendingInviteStore: EncryptedPendingInviteStore,
) {
    private val signalCounter = AtomicLong(0L)
    private val _pendingInviteSignal = MutableStateFlow(0L)
    val pendingInviteSignal: StateFlow<Long> = _pendingInviteSignal.asStateFlow()

    @Volatile
    private var lastHandledRaw: String? = null

    fun isCircleInviteUri(uri: Uri?): Boolean {
        uri ?: return false
        val isCustom = uri.scheme.equals(appConfig.authRedirectScheme, ignoreCase = true) &&
            uri.host.equals(appConfig.circleInviteHost, ignoreCase = true) &&
            (uri.path.orEmpty().trimEnd('/') == appConfig.circleInvitePath.trimEnd('/'))
        val isHttps = uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("uplift.app", ignoreCase = true) &&
            uri.path.orEmpty().trimEnd('/') == "/join"
        return isCustom || isHttps
    }

    suspend fun handleIntent(intent: Intent?, currentUserId: String?): Boolean {
        val data = intent?.data ?: return false
        if (!isCircleInviteUri(data)) return false
        intent.data = null
        return handleUri(data, currentUserId)
    }

    suspend fun handleUri(uri: Uri?, currentUserId: String?): Boolean {
        if (!isCircleInviteUri(uri) || uri == null) return false
        val rawString = uri.toString()
        if (rawString == lastHandledRaw) return false
        lastHandledRaw = rawString

        val token = CircleValidators.extractInviteToken(rawString) ?: return false
        pendingInviteStore.savePendingToken(token = token, currentUserId = currentUserId)
        _pendingInviteSignal.value = signalCounter.incrementAndGet()
        return true
    }

    fun consumeSignal() {
        _pendingInviteSignal.value = 0L
    }

    fun resetDedupeForTest() {
        lastHandledRaw = null
    }
}
