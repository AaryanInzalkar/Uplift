package com.uplift.app.core.notifications

/**
 * Abstraction for retrieving the device push token.
 * Stage 3 binds [MockFcmTokenProvider]; Stage 6 swaps in Firebase Messaging without
 * changing repositories or ViewModels.
 */
interface FcmTokenProvider {
    suspend fun getToken(): String
    suspend fun rotateToken(): String
}
