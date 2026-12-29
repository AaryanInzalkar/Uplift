package com.uplift.app.core.notifications

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.uplift.app.data.remote.api.RemoteApiValidators
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

internal sealed interface FcmMessageHandlingOutcome {
    data object IgnoredEmpty : FcmMessageHandlingOutcome
    data class RejectedPayload(val reason: String) : FcmMessageHandlingOutcome
    data class Dispatched(val result: FcmCallbackHandoffResult) : FcmMessageHandlingOutcome
}

internal sealed interface FcmTokenHandlingOutcome {
    data object IgnoredInvalidToken : FcmTokenHandlingOutcome
    data class Dispatched(val result: FcmCallbackHandoffResult) : FcmTokenHandlingOutcome
}

/**
 * Pure JVM-testable callback router isolating payload validation and token sanitization
 * from [FirebaseMessagingService] Android framework lifecycle hooks.
 *
 * Security & lifecycle guarantees:
 * - Malformed/unknown/oversized messages return [FcmMessageHandlingOutcome.RejectedPayload]
 *   without invoking [FcmCallbackExecutor] or [FcmDataIngressPort].
 * - Never logs raw FCM tokens, payloads, or sensitive identifiers.
 * - Never schedules alarms or mutates Room alarm tables directly.
 */
internal class FcmServiceCallbackHandler(
    private val dataIngressPort: FcmDataIngressPort,
    private val tokenRotationPort: FcmTokenRotationPort,
    private val callbackExecutor: FcmCallbackExecutor,
) {
    fun handleIncomingData(data: Map<String, String>): FcmMessageHandlingOutcome {
        if (data.isEmpty()) {
            return FcmMessageHandlingOutcome.IgnoredEmpty
        }
        return when (val parsed = FcmPayloadParser.parse(data)) {
            is FcmParseResult.Rejected -> FcmMessageHandlingOutcome.RejectedPayload(parsed.reason)
            is FcmParseResult.Valid -> {
                val result = callbackExecutor.executeLocalHandoff {
                    dataIngressPort.onValidAlarmPayload(parsed.payload)
                }
                FcmMessageHandlingOutcome.Dispatched(result)
            }
        }
    }

    fun handleNewToken(token: String?): FcmTokenHandlingOutcome {
        val trimmed = token?.trim().orEmpty()
        if (
            trimmed.isEmpty() ||
            trimmed.length > RemoteApiValidators.MAX_FCM_TOKEN_LENGTH ||
            trimmed.any { it.isWhitespace() }
        ) {
            return FcmTokenHandlingOutcome.IgnoredInvalidToken
        }
        val result = callbackExecutor.executeLocalHandoff {
            tokenRotationPort.onNewFcmToken(trimmed)
        }
        return FcmTokenHandlingOutcome.Dispatched(result)
    }
}

/**
 * Firebase Cloud Messaging transport entry point.
 *
 * In Subphase 3.D.1, validated commands and token rotations are forwarded via bounded local
 * handoff to safe no-op ports (`NoOpFcmDataIngressPort`, `NoOpFcmTokenRotationPort`).
 */
@AndroidEntryPoint
class UpliftFirebaseMessagingService : FirebaseMessagingService() {

    @Inject
    lateinit var dataIngressPort: FcmDataIngressPort

    @Inject
    lateinit var tokenRotationPort: FcmTokenRotationPort

    @Inject
    lateinit var callbackExecutor: FcmCallbackExecutor

    override fun onMessageReceived(message: RemoteMessage) {
        callbackHandler().handleIncomingData(message.data)
    }

    override fun onNewToken(token: String) {
        callbackHandler().handleNewToken(token)
    }

    private fun callbackHandler(): FcmServiceCallbackHandler =
        FcmServiceCallbackHandler(
            dataIngressPort = dataIngressPort,
            tokenRotationPort = tokenRotationPort,
            callbackExecutor = callbackExecutor,
        )
}
