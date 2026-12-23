package com.uplift.app.core.notifications

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stage 3 mock FCM token provider persisted per app installation.
 * Exercises the real `register-device` Edge Function and transactional PostgreSQL
 * token-rebinding logic without requiring Firebase or `google-services.json` yet.
 */
@Singleton
class MockFcmTokenProvider @Inject constructor(
    @ApplicationContext context: Context,
) : FcmTokenProvider {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override suspend fun getToken(): String {
        val existing = prefs.getString(KEY_MOCK_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        return rotateToken()
    }

    override suspend fun rotateToken(): String {
        val next = "mock_fcm_${UUID.randomUUID()}"
        prefs.edit().putString(KEY_MOCK_TOKEN, next).commit()
        return next
    }

    companion object {
        private const val PREFS_NAME = "uplift_device_install_prefs"
        private const val KEY_MOCK_TOKEN = "mock_fcm_token"
    }
}
