package com.uplift.app.data.remote.api

import com.uplift.app.core.network.ApiErrorMapper
import com.uplift.app.core.network.SupabaseClientProvider
import com.uplift.app.core.security.AccountCleanupStage
import com.uplift.app.core.security.AccountTransitionBarrier
import com.uplift.app.core.security.BarrierStateStore
import com.uplift.app.data.remote.dto.CreateRemoteAlarmRequestDto
import com.uplift.app.data.remote.dto.GrantOrUpdateAlarmPermissionRequestDto
import com.uplift.app.data.remote.dto.ListRemoteAlarmsRequestDto
import com.uplift.app.data.remote.dto.RegisterDeviceRequestDto
import com.uplift.app.data.remote.dto.RemoteAlarmListRoleWire
import com.uplift.app.data.remote.dto.RemoteAlarmStatusWire
import com.uplift.app.data.remote.dto.RemoteConfirmationMethodWire
import com.uplift.app.data.remote.dto.RemoteLifecycleEventTypeWire
import com.uplift.app.data.remote.dto.ReportLifecycleRequestDto
import com.uplift.app.data.remote.dto.RevokeDeviceRequestDto
import com.uplift.app.data.remote.dto.SchedulingFailureReasonWire
import com.uplift.app.data.remote.dto.UnconfirmedReasonWire
import com.uplift.app.data.remote.dto.UpdateSleepShieldSettingsRequestDto
import com.uplift.app.data.remote.dto.UpsertQuietWindowRequestDto
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.repository.AuthRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
class Stage6ApiClientsTest {

    private val edgeJson = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val userId = "11111111-1111-4111-8111-111111111111"
    private val peerId = "22222222-2222-4222-8222-222222222222"
    private val deviceId = "33333333-3333-4333-8333-333333333333"
    private val otherDeviceId = "44444444-4444-4444-8444-444444444444"
    private val alarmId = "55555555-5555-4555-8555-555555555555"
    private val windowId = "66666666-6666-4666-8666-666666666666"
    private val permId = "77777777-7777-4777-8777-777777777777"
    private val eventId = "88888888-8888-4888-8888-888888888888"
    private val ts = "2026-12-26T07:00:00Z"

    private class FakeBarrierStore(
        override var isCleanupInProgress: Boolean = false,
        override var lastActiveUserId: String? = null,
        override var failedStageName: String? = null,
    ) : BarrierStateStore {
        override fun commitState(
            cleanupInProgress: Boolean,
            lastActiveUserId: String?,
            failedStageName: String?,
        ): Boolean {
            isCleanupInProgress = cleanupInProgress
            this.lastActiveUserId = lastActiveUserId
            this.failedStageName = failedStageName
            return true
        }
    }

    private fun barrier(cleanupPending: Boolean = false) = AccountTransitionBarrier(
        stateStore = FakeBarrierStore(isCleanupInProgress = cleanupPending),
        stageRunners = AccountCleanupStage.entries.associateWith { {} },
    )

    @Test
    fun transport_failsClosedWhenUnconfiguredCleanupPendingUnauthenticatedOrOversized() = runTest {
        val unconfiguredProvider = mockk<SupabaseClientProvider> { every { isConfigured } returns false }
        val configuredProvider = mockk<SupabaseClientProvider> { every { isConfigured } returns true }
        val authedRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val anonRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns null }

        val tUnconfigured = SupabaseEdgeFunctionTransport(unconfiguredProvider, authedRepo, barrier())
        assertEquals(
            AppResult.Failure(AppError.NotConfigured),
            tUnconfigured.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tCleanup = SupabaseEdgeFunctionTransport(configuredProvider, authedRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            tCleanup.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tAnon = SupabaseEdgeFunctionTransport(configuredProvider, anonRepo, barrier())
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            tAnon.postJson("remote-alarms", """{"action":"list"}"""),
        )

        val tOversize = SupabaseEdgeFunctionTransport(configuredProvider, authedRepo, barrier())
        val hugePayload = """{"action":"create","label":"${"a".repeat(RemoteApiValidators.MAX_BODY_BYTES)}"}"""
        val oversizedResult = tOversize.postJson("remote-alarms", hugePayload)
        assertTrue(oversizedResult is AppResult.Failure && oversizedResult.error is AppError.Validation)
    }

    @Test
    fun deviceRegistrationApi_emitsDefaultsAndSetsAllowDuringCleanupOnlyOnRevoke() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            if (call.jsonBody.contains("\"revoke\"")) {
                AppResult.Success(EdgeFunctionHttpResponse(200, """{"revoked":true,"revoked_count":1}"""))
            } else {
                AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"device_id":"$deviceId","is_primary_alarm_device":true,"updated_at":"$ts"}""",
                    ),
                )
            }
        }
        val api = DeviceRegistrationApiImpl(transport, edgeJson)

        val regRes = api.registerDevice(
            RegisterDeviceRequestDto(
                fcmToken = "tok_123",
                notificationsEnabled = true,
                exactAlarmAvailable = false,
            ),
        )
        assertTrue(regRes is AppResult.Success)
        val regCall = transport.lastCall()
        assertEquals("register-device", regCall.functionName)
        assertFalse(regCall.viaDeviceRevokeCleanupPath)
        val regJson = regCall.bodyAsJsonObject()
        assertEquals("register", regJson["action"]?.jsonPrimitive?.content)
        assertEquals("android", regJson["platform"]?.jsonPrimitive?.content)
        assertEquals(true, regJson["notifications_enabled"]?.jsonPrimitive?.boolean)
        assertEquals(false, regJson["exact_alarm_available"]?.jsonPrimitive?.boolean)

        val revRes = api.revokeDevice(RevokeDeviceRequestDto(deviceId = deviceId, fcmToken = "tok_123"))
        assertTrue(revRes is AppResult.Success && revRes.data.revokedCount == 1)
        assertTrue(transport.lastCall().viaDeviceRevokeCleanupPath)
    }

    @Test
    fun remoteAlarmApi_createOmitsRepeatRuleAndHandles201AndReplayAndTimeline() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val obj = call.bodyAsJsonObject()
            when (obj["action"]?.jsonPrimitive?.content) {
                "create" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        201,
                        """{"alarm_id":"$alarmId","status":"pending_device","state_version":1,"scheduled_at":"$ts","request_expires_at":"$ts","created_at":"$ts","replayed":false}""",
                    ),
                )
                "cancel" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","status":"cancel_requested","state_version":2,"replayed":true}""",
                    ),
                )
                "list" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarms":[{"alarm_id":"$alarmId","role":"sender","requested_by_user_id":"$userId","recipient_user_id":"$peerId","scheduled_at":"$ts","timezone_id":"UTC","confirmation_method":"maths","status":"scheduled","state_version":2,"follow_up_enabled":false,"created_at":"$ts","updated_at":"$ts"}]}""",
                    ),
                )
                "timeline" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","events":[{"id":"$eventId","event_type":"requested","occurrence_key":"alarm","actor_role":"sender","created_at":"$ts","display_reason":null}]}""",
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }
        val api = RemoteAlarmApiImpl(transport, edgeJson)

        val created = api.createRemoteAlarm(
            CreateRemoteAlarmRequestDto(
                recipientUserId = peerId,
                scheduledAt = ts,
                timezoneId = "UTC",
                label = "Wake up",
            ),
        )
        assertTrue(created is AppResult.Success && created.data.stateVersion == 1L)
        val createJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("create", createJson["action"]?.jsonPrimitive?.content)
        assertFalse(createJson.containsKey("repeat_rule"))

        val cancelled = api.cancelRemoteAlarm(alarmId)
        assertTrue(cancelled is AppResult.Success && cancelled.data.replayed && cancelled.data.cancellationRequestedAt == null)

        val listed = api.listRemoteAlarms(
            ListRemoteAlarmsRequestDto(
                role = RemoteAlarmListRoleWire.SENT,
                status = RemoteAlarmStatusWire.SCHEDULED,
                limit = 10,
            ),
        )
        assertTrue(listed is AppResult.Success && listed.data.alarms.size == 1)
        val listJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("list", listJson["action"]?.jsonPrimitive?.content)
        assertEquals("sent", listJson["role"]?.jsonPrimitive?.content)
        assertEquals("scheduled", listJson["status"]?.jsonPrimitive?.content)

        val timeline = api.getAlarmTimeline(alarmId)
        assertTrue(timeline is AppResult.Success && timeline.data.events.single().id == eventId)
    }

    @Test
    fun alarmDeviceSyncApi_validatesBoundariesAndRejectsMalformedResponses() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val obj = call.bodyAsJsonObject()
            when (obj["action"]?.jsonPrimitive?.content) {
                "reconcile_pending" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"complete":true,"server_now":"$ts","device_id":"$otherDeviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[]}""",
                    ),
                )
                "confirm_scheduled" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"outcome":"cancel_requested","status":"cancel_requested","state_version":3,"must_cancel_local":true,"reason":"cancelled"}""",
                    ),
                )
                "report_lifecycle" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"alarm_id":"$alarmId","status":"completed","state_version":4,"confirmed_at":"$ts"}""",
                    ),
                )
                "force_revoke_device_and_migrate" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        """{"revoked_device_id":"$deviceId","migrated_to_device_id":"$otherDeviceId","migrated_alarms_count":2,"residual_offline_ring_warning":true}""",
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        // > 200 IDs rejected locally
        val tooManyIds = List(RemoteApiValidators.MAX_KNOWN_LOCAL_ALARM_IDS + 1) { alarmId }
        val overLimit = api.reconcilePending(deviceId, tooManyIds)
        assertTrue(overLimit is AppResult.Failure && overLimit.error is AppError.Validation)

        // Mismatched device_id in reconcile_pending response fails closed
        val mismatched = api.reconcilePending(deviceId, listOf(alarmId))
        assertTrue(mismatched is AppResult.Failure && mismatched.error is AppError.Unknown)

        // confirm_scheduled emits default precision="exact" and action
        val confirmRes = api.confirmScheduled(alarmId, deviceId)
        assertTrue(confirmRes is AppResult.Success && confirmRes.data.mustCancelLocal)
        assertEquals("exact", transport.lastCall().bodyAsJsonObject()["precision"]?.jsonPrimitive?.content)

        // confirm_wakeup requires confirmed_at and rejects wasAutoSilenced=true
        val missingConfirm = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = null,
            ),
        )
        assertTrue(missingConfirm is AppResult.Failure && missingConfirm.error is AppError.Validation)

        val autoSilencedConfirm = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = ts,
                wasAutoSilenced = true,
            ),
        )
        assertEquals(AppResult.Failure(AppError.ConfirmationRejected), autoSilencedConfirm)

        // unconfirmed requires unconfirmedReason
        val missingUnconfirmedReason = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.UNCONFIRMED,
                unconfirmedReason = null,
            ),
        )
        assertTrue(missingUnconfirmedReason is AppResult.Failure && missingUnconfirmedReason.error is AppError.Validation)

        // valid confirm_wakeup succeeds
        val validWakeup = api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.CONFIRM_WAKEUP,
                confirmedAt = ts,
            ),
        )
        assertTrue(validWakeup is AppResult.Success)
        val wakeupJson = transport.lastCall().bodyAsJsonObject()
        assertEquals("confirm_wakeup", wakeupJson["event_type"]?.jsonPrimitive?.content)
        assertEquals(false, wakeupJson["was_auto_silenced"]?.jsonPrimitive?.boolean)

        // Distinct force_revoke_device_and_migrate response shape
        val forceRevoke = api.forceRevokeDeviceAndMigrate(deviceId)
        assertTrue(forceRevoke is AppResult.Success)
        val fr = (forceRevoke as AppResult.Success).data
        assertEquals(2, fr.migratedAlarmsCount)
        assertTrue(fr.residualOfflineRingWarning)

        // Enum serialization checks for report_scheduling_failed / unconfirmed
        val failRes = api.reportSchedulingFailed(alarmId, deviceId, SchedulingFailureReasonWire.EXACT_ALARM_DENIED)
        assertTrue(failRes is AppResult.Failure) // handler returns Unknown, still verifies request JSON
        assertEquals("exact_alarm_denied", transport.lastCall().bodyAsJsonObject()["failure_reason"]?.jsonPrimitive?.content)

        api.reportLifecycle(
            ReportLifecycleRequestDto(
                alarmId = alarmId,
                deviceId = deviceId,
                eventType = RemoteLifecycleEventTypeWire.UNCONFIRMED,
                unconfirmedReason = UnconfirmedReasonWire.AUTO_SILENCED,
            ),
        )
        assertEquals("auto_silenced", transport.lastCall().bodyAsJsonObject()["unconfirmed_reason"]?.jsonPrimitive?.content)
    }

    @Test
    fun sleepShieldPermissionsAndUserSafetyApis_preserveDistinctContractsAndErrors() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            when (call.functionName) {
                "sleep-shield" -> when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                    "get" -> AppResult.Success(
                        EdgeFunctionHttpResponse(200, """{"settings":null,"quiet_windows":[],"devices":[]}"""),
                    )
                    "revoke_device" -> AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"revoked_device_id":"$deviceId","migrated_to_device_id":null,"force_migrated_count":3,"residual_offline_ring_risk":true}""",
                        ),
                    )
                    else -> AppResult.Failure(ApiErrorMapper.mapEdgeErrorBody(409, """{"error":{"code":"QUIET_WINDOW_LIMIT_REACHED"}}"""))
                }
                "alarm-permissions" -> when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                    "list_trusted_contacts" -> AppResult.Success(
                        EdgeFunctionHttpResponse(
                            200,
                            """{"contacts":[{"id":"$permId","sender_user_id":"$peerId","enabled":true,"allow_recurring":false,"updated_at":"$ts","sender":null}]}""",
                        ),
                    )
                    else -> AppResult.Failure(ApiErrorMapper.mapEdgeErrorBody(403, """{"error":{"code":"CIRCLE_RELATIONSHIP_REQUIRED"}}"""))
                }
                "user-safety" -> AppResult.Success(
                    EdgeFunctionHttpResponse(
                        200,
                        when (call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content) {
                            "get_state" -> """{"target_user_id":"$peerId","is_blocked":false,"is_muted":true}"""
                            "block" -> """{"blocked":true,"target_user_id":"$peerId"}"""
                            "unblock" -> """{"blocked":false,"target_user_id":"$peerId"}"""
                            "mute" -> """{"muted":true,"target_user_id":"$peerId"}"""
                            else -> """{"muted":false,"target_user_id":"$peerId"}"""
                        },
                    ),
                )
                else -> AppResult.Failure(AppError.Unknown())
            }
        }

        val sleepApi = SleepShieldApiImpl(transport, edgeJson)
        val got = sleepApi.getSleepShield()
        assertTrue(got is AppResult.Success && got.data.settings == null)

        val ssRevoke = sleepApi.revokeDevice(deviceId)
        assertTrue(ssRevoke is AppResult.Success)
        val ssData = (ssRevoke as AppResult.Success).data
        assertEquals(3, ssData.forceMigratedCount)
        assertTrue(ssData.residualOfflineRingRisk)
        assertNull(ssData.migratedToDeviceId)

        val badWindow = sleepApi.upsertQuietWindow(
            UpsertQuietWindowRequestDto(startTime = "22:00", endTime = "22:00:00", daysOfWeek = listOf(1)),
        )
        assertTrue(badWindow is AppResult.Failure && badWindow.error is AppError.Validation)

        val recurringSettings = sleepApi.updateSettings(
            UpdateSleepShieldSettingsRequestDto(
                remoteAlarmsEnabled = true,
                dailyLimit = 3,
                minimumIntervalMinutes = 30,
                maxDaysAhead = 7,
                allowRecurring = true,
                followUpEnabled = false,
                confirmationMethod = RemoteConfirmationMethodWire.MATHS,
            ),
        )
        assertEquals(AppResult.Failure(AppError.RecurringNotSupported), recurringSettings)

        val permsApi = AlarmPermissionsApiImpl(transport, edgeJson)
        val contacts = permsApi.listTrustedContacts()
        assertTrue(contacts is AppResult.Success && contacts.data.contacts.single().sender == null)

        val recurringPerm = permsApi.grantOrUpdatePermission(
            GrantOrUpdateAlarmPermissionRequestDto(senderUserId = peerId, enabled = true, allowRecurring = true),
        )
        assertEquals(AppResult.Failure(AppError.RecurringNotSupported), recurringPerm)

        val safetyApi = UserSafetyApiImpl(transport, edgeJson)
        val state = safetyApi.getState(peerId)
        assertTrue(state is AppResult.Success && !state.data.isBlocked && state.data.isMuted)
        val block = safetyApi.block(peerId)
        assertTrue(block is AppResult.Success && block.data.blocked)
        val invalidSafety = safetyApi.block("not-a-uuid")
        assertTrue(invalidSafety is AppResult.Failure && invalidSafety.error is AppError.Validation)

        // Confirm broken JSON fails closed
        val brokenTransport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, "{not-valid-json"))
        }
        val brokenApi = SleepShieldApiImpl(brokenTransport, edgeJson)
        assertTrue(brokenApi.getSleepShield() is AppResult.Failure)

        // Confirm valid window UUID validation passes through to transport
        val validWindowRes = sleepApi.upsertQuietWindow(
            UpsertQuietWindowRequestDto(
                windowId = windowId,
                startTime = "22:00",
                endTime = "07:00",
                daysOfWeek = listOf(1, 2, 3, 4, 5),
            ),
        )
        assertEquals(AppResult.Failure(AppError.QuietWindowLimitReached), validWindowRes)
    }

    @Test
    fun transport_enforcesExactUtf8ByteBoundaryAndRestrictsCleanupBypassToDeviceRevoke() = runTest {
        class ClientReachedSentinel : RuntimeException("client_reached")

        var clientReachedCount = 0
        var unconfiguredClientReachedCount = 0

        val sentinelProvider = mockk<SupabaseClientProvider> {
            every { isConfigured } returns true
            every { requireClient() } answers {
                clientReachedCount++
                throw ClientReachedSentinel()
            }
        }
        val unconfiguredProvider = mockk<SupabaseClientProvider> {
            every { isConfigured } returns false
            every { requireClient() } answers {
                unconfiguredClientReachedCount++
                throw ClientReachedSentinel()
            }
        }
        val authedRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns userId }
        val anonRepo = mockk<AuthRepository> { every { currentUserIdOrNull() } returns null }

        fun makePayloadWithExactUtf8Bytes(targetBytes: Int, useMultibyte: Boolean): String {
            val prefix = """{"action":"create","label":""""
            val suffix = """"}"""
            val fixedBytes = (prefix + suffix).toByteArray(Charsets.UTF_8).size
            val needed = targetBytes - fixedBytes
            val fill = if (useMultibyte) {
                // "é" is 2 UTF-8 bytes; pad with 1 ASCII byte if odd.
                "é".repeat(needed / 2) + "a".repeat(needed % 2)
            } else {
                "a".repeat(needed)
            }
            val payload = prefix + fill + suffix
            assertEquals(targetBytes, payload.toByteArray(Charsets.UTF_8).size)
            if (useMultibyte) {
                assertTrue("Multibyte string length must be <= 16384 chars", payload.length < RemoteApiValidators.MAX_BODY_BYTES)
            }
            return payload
        }

        val transport = SupabaseEdgeFunctionTransport(sentinelProvider, authedRepo, barrier(cleanupPending = false))

        // Exact 16,384 ASCII bytes passes size check and reaches requireClient() exactly once.
        val ascii16384 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES, useMultibyte = false)
        val ascii16384Res = transport.postJson("remote-alarms", ascii16384) as AppResult.Failure
        assertTrue("Expected non-Validation (passed size check), got ${ascii16384Res.error}", ascii16384Res.error is AppError.Unknown)
        assertEquals(1, clientReachedCount)

        // Exact 16,385 ASCII bytes fails locally with Validation without reaching requireClient().
        val ascii16385 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES + 1, useMultibyte = false)
        val ascii16385Res = transport.postJson("remote-alarms", ascii16385) as AppResult.Failure
        assertTrue(ascii16385Res.error is AppError.Validation)
        assertEquals(1, clientReachedCount)

        // Exact 16,384 multibyte UTF-8 bytes (< 16,384 chars) passes size check and reaches requireClient().
        val mb16384 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES, useMultibyte = true)
        val mb16384Res = transport.postJson("remote-alarms", mb16384) as AppResult.Failure
        assertTrue("Expected non-Validation for exact 16,384 UTF-8 bytes", mb16384Res.error is AppError.Unknown)
        assertEquals(2, clientReachedCount)

        // Exact 16,385 multibyte UTF-8 bytes (< 16,384 chars) is rejected by byte length without reaching requireClient().
        val mb16385 = makePayloadWithExactUtf8Bytes(RemoteApiValidators.MAX_BODY_BYTES + 1, useMultibyte = true)
        val mb16385Res = transport.postJson("remote-alarms", mb16385) as AppResult.Failure
        assertTrue(mb16385Res.error is AppError.Validation)
        assertEquals(2, clientReachedCount)

        // Cleanup bypass tests on postDeviceRevokeDuringCleanup:
        val cleanupTransport = SupabaseEdgeFunctionTransport(sentinelProvider, authedRepo, barrier(cleanupPending = true))
        val validRevoke = """{"action":"revoke","device_id":"$deviceId"}"""

        // Unrelated endpoints cannot bypass cleanup via postJson and must not reach requireClient().
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            cleanupTransport.postJson("remote-alarms", """{"action":"list"}"""),
        )
        assertEquals(2, clientReachedCount)
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            cleanupTransport.postJson("register-device", """{"action":"register","platform":"android","fcm_token":"t"}"""),
        )
        assertEquals(2, clientReachedCount)

        // postDeviceRevokeDuringCleanup rejects non-revoke actions & malformed JSON without reaching requireClient().
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{"action":"register"}""") as AppResult.Failure).error is AppError.Validation)
        assertEquals(2, clientReachedCount)
        assertTrue((cleanupTransport.postDeviceRevokeDuringCleanup("""{bad-json""") as AppResult.Failure).error is AppError.Validation)
        assertEquals(2, clientReachedCount)

        // Valid revoke passes cleanup gate and reaches client invocation exactly once.
        val revokeReachedClient = cleanupTransport.postDeviceRevokeDuringCleanup(validRevoke) as AppResult.Failure
        assertTrue("Valid revoke should pass cleanup check and reach client", revokeReachedClient.error is AppError.Unknown)
        assertEquals(3, clientReachedCount)

        // Still enforces configured, authenticated, and 16,384-byte limit during cleanup without reaching requireClient().
        val unconfiguredCleanup = SupabaseEdgeFunctionTransport(unconfiguredProvider, authedRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.NotConfigured),
            unconfiguredCleanup.postDeviceRevokeDuringCleanup(validRevoke),
        )
        assertEquals(0, unconfiguredClientReachedCount)
        val anonCleanup = SupabaseEdgeFunctionTransport(sentinelProvider, anonRepo, barrier(cleanupPending = true))
        assertEquals(
            AppResult.Failure(AppError.Unauthorized),
            anonCleanup.postDeviceRevokeDuringCleanup(validRevoke),
        )
        assertEquals(3, clientReachedCount)
        val hugeRevoke = """{"action":"revoke","fcm_token":"${"x".repeat(RemoteApiValidators.MAX_BODY_BYTES)}"}"""
        val hugeRevokeRes = cleanupTransport.postDeviceRevokeDuringCleanup(hugeRevoke) as AppResult.Failure
        assertTrue(hugeRevokeRes.error is AppError.Validation)
        assertEquals(3, clientReachedCount)
    }

    @Test
    fun reconcilePending_enforcesCompleteAndExactOneToOneResolutionsIncludingNotFound() = runTest {
        var scriptedBody = ""
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, scriptedBody))
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        // Valid empty input -> empty resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Success)

        // Rejects non-empty resolutions when empty input was sent.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Valid non-empty input with duplicate requested ID -> 1:1 distinct resolutions incl. not_found.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[{"alarm_id":"$alarmId","state_version":2,"status":"scheduled","migration_state":"none","assigned_to_this_device":true,"scheduled_at":"$ts","timezone_id":"UTC","requested_by_user_id":"$peerId","confirmation_method":"maths","follow_up_enabled":false}],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":"scheduled","migration_state":"none","assigned_to_this_device":true},{"alarm_id":"$windowId","resolution":"not_found","state_version":0,"status":null,"expiry_outcome":null,"cancel_reason":null,"assigned_to_this_device":false}]}"""
        val validNonEmpty = api.reconcilePending(deviceId, listOf(alarmId, alarmId, windowId))
        assertTrue(validNonEmpty is AppResult.Success)
        assertEquals(2, (validNonEmpty as AppResult.Success).data.knownAlarmResolutions.size)

        // Rejects complete=false.
        scriptedBody = """{"complete":false,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Rejects missing requested ID.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId, windowId)) is AppResult.Failure)

        // Rejects duplicate alarm ID in resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true},{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"cancelled","assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Rejects unexpected extra alarm ID in resolutions.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[],"known_alarm_resolutions":[{"alarm_id":"$alarmId","resolution":"active","state_version":1,"status":"scheduled","assigned_to_this_device":true},{"alarm_id":"$permId","resolution":"not_found","state_version":0,"status":null,"assigned_to_this_device":false}]}"""
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)
    }

    @Test
    fun reconcilePending_rejectsMissingRequiredListsAndInvalidFieldsWhileAllowingValidNullables() = runTest {
        var scriptedBody = ""
        val transport = FakeEdgeFunctionTransport {
            AppResult.Success(EdgeFunctionHttpResponse(200, scriptedBody))
        }
        val api = AlarmDeviceSyncApiImpl(transport, edgeJson)

        fun validActiveAlarmJson(
            id: String = alarmId,
            status: String = "scheduled",
            migrationState: String = "none",
            confirmationMethod: String = "maths",
            requestExpiresAt: String = """"$ts"""",
            circleId: String = "null",
            cancelReason: String = "null",
            label: String = "null",
            senderDisplayName: String = "null",
            followUpDelayMinutes: String = "null",
        ): String =
            """{"alarm_id":"$id","state_version":2,"status":"$status","cancel_reason":$cancelReason,"migration_state":"$migrationState","assigned_to_this_device":true,"scheduled_at":"$ts","request_expires_at":$requestExpiresAt,"timezone_id":"UTC","circle_id":$circleId,"label":$label,"sender_display_name":$senderDisplayName,"requested_by_user_id":"$peerId","confirmation_method":"$confirmationMethod","follow_up_enabled":false,"follow_up_delay_minutes":$followUpDelayMinutes}"""

        fun wrap(
            activeAlarms: String = "[]",
            resolutions: String = "[]",
        ): String =
            """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":$activeAlarms,"known_alarm_resolutions":$resolutions}"""

        // Missing active_alarms must fail decoding.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"known_alarm_resolutions":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Missing known_alarm_resolutions must fail decoding.
        scriptedBody = """{"complete":true,"server_now":"$ts","device_id":"$deviceId","is_primary_alarm_device":true,"active_alarms":[]}"""
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Duplicate active alarm IDs (case-insensitive) must fail.
        scriptedBody = wrap(
            activeAlarms = "[${validActiveAlarmJson(id = alarmId.lowercase())},${validActiveAlarmJson(id = alarmId.uppercase())}]",
        )
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Unknown active alarm status must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(status = "cancelled")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(status = "unknown_status")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Unknown migration state must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(migrationState = "migrating")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid confirmation method must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(confirmationMethod = "tap")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid request_expires_at timestamp must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(requestExpiresAt = "\"not-a-timestamp\"")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Invalid circle_id UUID must fail.
        scriptedBody = wrap(activeAlarms = "[${validActiveAlarmJson(circleId = "\"not-a-uuid\"")}]")
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Failure)

        // Valid nullable fields + valid migration states + one_tap confirmation method succeed.
        scriptedBody = wrap(
            activeAlarms = "[${
                validActiveAlarmJson(
                    id = alarmId,
                    status = "pending_device",
                    migrationState = "awaiting_new_schedule",
                    confirmationMethod = "one_tap",
                    requestExpiresAt = "null",
                    circleId = "null",
                    cancelReason = "null",
                    label = "null",
                    senderDisplayName = "null",
                    followUpDelayMinutes = "null",
                )
            },${
                validActiveAlarmJson(
                    id = windowId,
                    status = "cancel_requested",
                    migrationState = "awaiting_old_cancel",
                    confirmationMethod = "maths",
                    requestExpiresAt = "\"$ts\"",
                    circleId = "\"$permId\"",
                )
            }]",
        )
        assertTrue(api.reconcilePending(deviceId, emptyList()) is AppResult.Success)

        // Valid not_found, reassigned_to_other_device, and terminal statuses succeed.
        scriptedBody = wrap(
            resolutions = """[
                {"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":null,"expiry_outcome":null,"cancel_reason":null,"assigned_to_this_device":false},
                {"alarm_id":"$windowId","resolution":"reassigned_to_other_device","state_version":3,"status":"pending_device","migration_state":"awaiting_new_schedule","assigned_to_this_device":false},
                {"alarm_id":"$permId","resolution":"terminal","state_version":4,"status":"triggered","migration_state":"none","assigned_to_this_device":false},
                {"alarm_id":"$eventId","resolution":"terminal","state_version":5,"status":"completed","migration_state":"none","assigned_to_this_device":false},
                {"alarm_id":"$otherDeviceId","resolution":"terminal","state_version":6,"status":"expired","migration_state":"none","assigned_to_this_device":false}
            ]""",
        )
        assertTrue(
            api.reconcilePending(deviceId, listOf(alarmId, windowId, permId, eventId, otherDeviceId)) is AppResult.Success,
        )

        // Invalid not_found combinations must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":1,"status":null,"assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"not_found","state_version":0,"status":null,"migration_state":"none","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Invalid non-not_found state versions and statuses must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":0,"status":"scheduled","assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":null,"assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"active","state_version":2,"status":"cancelled","assigned_to_this_device":true}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"scheduled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"unknown_state","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":2,"status":"   ","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"terminal","state_version":0,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)

        // Unknown resolution type must fail.
        scriptedBody = wrap(
            resolutions = """[{"alarm_id":"$alarmId","resolution":"stale","state_version":1,"status":"cancelled","assigned_to_this_device":false}]""",
        )
        assertTrue(api.reconcilePending(deviceId, listOf(alarmId)) is AppResult.Failure)
    }

    @Test
    fun remainingApiMethods_serializeActionsAndParseResponses() = runTest {
        val transport = FakeEdgeFunctionTransport { call ->
            val action = call.bodyAsJsonObject()["action"]?.jsonPrimitive?.content
            val body = when ("${call.functionName}:$action") {
                "remote-alarms:retry_failed" -> """{"alarm_id":"$alarmId","status":"pending_device","state_version":3,"request_expires_at":"$ts","scheduled_at":"$ts"}"""
                "remote-alarms:get" -> """{"alarm":{"alarm_id":"$alarmId","role":"recipient","requested_by_user_id":"$peerId","recipient_user_id":"$userId","scheduled_at":"$ts","timezone_id":"UTC","confirmation_method":"maths","status":"scheduled","state_version":2,"follow_up_enabled":false,"created_at":"$ts","updated_at":"$ts"}}"""
                "alarm-device-sync:confirm_cancelled" -> """{"alarm_id":"$alarmId","status":"cancelled","state_version":4,"cancelled_at":"$ts"}"""
                "alarm-device-sync:report_missed" -> """{"alarm_id":"$alarmId","status":"expired","expiry_outcome":"missed_reported_by_device","state_version":5}"""
                "alarm-device-sync:set_primary_device", "sleep-shield:set_primary_device" -> """{"primary_device_id":"$deviceId","migrating_alarms_count":1}"""
                "alarm-device-sync:confirm_migration_release" -> """{"alarm_id":"$alarmId","status":"pending_device","state_version":6,"migration_state":"awaiting_new_schedule","request_expires_at":"$ts"}"""
                "sleep-shield:list_devices" -> """{"devices":[{"id":"$deviceId","platform":"android","is_primary_alarm_device":true,"notifications_enabled":true,"exact_alarm_available":true,"updated_at":"$ts"}]}"""
                "sleep-shield:update_settings" -> """{"settings":{"remote_alarms_enabled":true,"daily_limit":3,"minimum_interval_minutes":30,"max_days_ahead":7,"allow_recurring":false,"follow_up_enabled":true,"follow_up_delay_minutes":10,"confirmation_method":"maths","updated_at":"$ts"}}"""
                "sleep-shield:delete_quiet_window" -> """{"deleted":true,"window_id":"$windowId"}"""
                "alarm-permissions:grant_or_update" -> """{"permission":{"id":"$permId","sender_user_id":"$peerId","enabled":true,"allow_recurring":false,"updated_at":"$ts"},"affected_alarms_count":0}"""
                "alarm-permissions:revoke" -> """{"revoked":true,"affected_alarms_count":1}"""
                "alarm-permissions:check_eligibility" -> """{"can_request":true,"allow_recurring":false,"max_days_ahead":7}"""
                "user-safety:unblock" -> """{"blocked":false,"target_user_id":"$peerId"}"""
                "user-safety:mute" -> """{"muted":true,"target_user_id":"$peerId"}"""
                "user-safety:unmute" -> """{"muted":false,"target_user_id":"$peerId"}"""
                else -> error("Unhandled route ${call.functionName}:$action")
            }
            AppResult.Success(EdgeFunctionHttpResponse(200, body))
        }

        val remoteApi = RemoteAlarmApiImpl(transport, edgeJson)
        assertTrue(remoteApi.retryFailedRemoteAlarm(alarmId, deviceId) is AppResult.Success)
        assertTrue(remoteApi.getRemoteAlarm(alarmId) is AppResult.Success)

        val syncApi = AlarmDeviceSyncApiImpl(transport, edgeJson)
        assertTrue(syncApi.confirmCancelled(alarmId, deviceId) is AppResult.Success)
        assertTrue(syncApi.reportMissed(alarmId, deviceId, ts) is AppResult.Success)
        assertTrue(syncApi.setPrimaryDevice(deviceId) is AppResult.Success)
        assertTrue(syncApi.confirmMigrationRelease(alarmId, deviceId) is AppResult.Success)

        val sleepApi = SleepShieldApiImpl(transport, edgeJson)
        assertTrue(sleepApi.listDevices() is AppResult.Success)
        assertTrue(
            sleepApi.updateSettings(
                UpdateSleepShieldSettingsRequestDto(
                    remoteAlarmsEnabled = true,
                    dailyLimit = 3,
                    minimumIntervalMinutes = 30,
                    maxDaysAhead = 7,
                    followUpEnabled = true,
                    followUpDelayMinutes = 10,
                    confirmationMethod = RemoteConfirmationMethodWire.MATHS,
                ),
            ) is AppResult.Success,
        )
        assertTrue(sleepApi.deleteQuietWindow(windowId) is AppResult.Success)
        assertTrue(sleepApi.setPrimaryDevice(deviceId) is AppResult.Success)

        val permsApi = AlarmPermissionsApiImpl(transport, edgeJson)
        assertTrue(
            permsApi.grantOrUpdatePermission(
                GrantOrUpdateAlarmPermissionRequestDto(senderUserId = peerId, enabled = true),
            ) is AppResult.Success,
        )
        assertTrue(permsApi.revokePermission(peerId) is AppResult.Success)
        assertTrue(permsApi.checkEligibility(peerId) is AppResult.Success)

        val safetyApi = UserSafetyApiImpl(transport, edgeJson)
        assertTrue(safetyApi.unblock(peerId) is AppResult.Success)
        assertTrue(safetyApi.mute(peerId) is AppResult.Success)
        assertTrue(safetyApi.unmute(peerId) is AppResult.Success)
    }
}
