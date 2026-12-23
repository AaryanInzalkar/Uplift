package com.uplift.app.core.network

import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Scoped Supabase Realtime manager for Circles (Requirement B).
 *
 * Security & reliability contract:
 * - Realtime events are treated STRICTLY as untrusted invalidation hints (`Unit`),
 *   NEVER as authoritative state or authorization proof.
 * - Collectors always respond to emissions by re-querying PostgreSQL/RPC under RLS.
 * - Also emits reconciliation hints whenever the WebSocket reconnects or network
 *   connectivity returns, so missed `DELETE` events are purged via set-difference sync.
 * - Each subscription uses a unique channel topic AND cleans up via a non-cancelled
 *   [cleanupScope] so rapid `ON_STOP`/`ON_START` transitions never reuse a joined channel.
 */
@OptIn(FlowPreview::class)
@Singleton
class CircleRealtimeManager @Inject constructor(
    private val clientProvider: SupabaseClientProvider,
    private val networkMonitor: NetworkMonitor,
) {
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subscriptionSeq = AtomicLong(0L)

    /**
     * Emits invalidation hints while viewing S-040 (Circles list).
     * Automatically unsubscribes and removes the channel when collection stops (e.g. `ON_STOP`).
     */
    fun observeCirclesListInvalidations(userId: String): Flow<Unit> = callbackFlow {
        val client = clientProvider.clientOrNull()
        if (client == null) {
            awaitClose { }
            return@callbackFlow
        }

        val topic = "circles-list-$userId-${subscriptionSeq.incrementAndGet()}"
        val channel = client.realtime.channel(topic)
        val membershipFlow = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "circle_members"
            filter("user_id", FilterOperator.EQ, userId)
        }

        val collectJob = launch {
            membershipFlow.collect { trySend(Unit) }
        }
        val statusJob = launch {
            client.realtime.status
                .drop(1)
                .filter { it == Realtime.Status.CONNECTED }
                .collect { trySend(Unit) }
        }
        val networkJob = launch {
            networkMonitor.onlineFlow
                .drop(1)
                .filter { it }
                .collect { trySend(Unit) }
        }
        val subscribeJob = launch {
            runCatching {
                client.realtime.setAuth()
                channel.subscribe(blockUntilSubscribed = false)
            }
        }

        awaitClose {
            subscribeJob.cancel()
            collectJob.cancel()
            statusJob.cancel()
            networkJob.cancel()
            // Remove channel on an independent scope so closing callbackFlow never cancels cleanup.
            cleanupScope.launch {
                runCatching { client.realtime.removeChannel(channel) }
            }
        }
    }.debounce(DEBOUNCE_MS)

    /**
     * Emits invalidation hints while viewing S-043 / S-044 / S-045 for a specific Circle.
     */
    fun observeCircleInvalidations(
        circleId: String,
        includeInvites: Boolean = false,
    ): Flow<Unit> = callbackFlow {
        val client = clientProvider.clientOrNull()
        if (client == null) {
            awaitClose { }
            return@callbackFlow
        }

        val topic = "circle-detail-$circleId-$includeInvites-${subscriptionSeq.incrementAndGet()}"
        val channel = client.realtime.channel(topic)

        val circleChanges = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "circles"
            filter("id", FilterOperator.EQ, circleId)
        }
        val memberChanges = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "circle_members"
            filter("circle_id", FilterOperator.EQ, circleId)
        }
        val activityChanges = channel.postgresChangeFlow<PostgresAction>(schema = "public") {
            table = "circle_activities"
            filter("circle_id", FilterOperator.EQ, circleId)
        }
        val inviteChanges = if (includeInvites) {
            channel.postgresChangeFlow<PostgresAction>(schema = "public") {
                table = "circle_invites"
                filter("circle_id", FilterOperator.EQ, circleId)
            }
        } else {
            null
        }

        val flows = buildList {
            add(circleChanges)
            add(memberChanges)
            add(activityChanges)
            if (inviteChanges != null) add(inviteChanges)
        }

        val collectJob = launch {
            flows.merge().collect { trySend(Unit) }
        }
        val statusJob = launch {
            client.realtime.status
                .drop(1)
                .filter { it == Realtime.Status.CONNECTED }
                .collect { trySend(Unit) }
        }
        val networkJob = launch {
            networkMonitor.onlineFlow
                .drop(1)
                .filter { it }
                .collect { trySend(Unit) }
        }
        val subscribeJob = launch {
            runCatching {
                client.realtime.setAuth()
                channel.subscribe(blockUntilSubscribed = false)
            }
        }

        awaitClose {
            subscribeJob.cancel()
            collectJob.cancel()
            statusJob.cancel()
            networkJob.cancel()
            cleanupScope.launch {
                runCatching { client.realtime.removeChannel(channel) }
            }
        }
    }.debounce(DEBOUNCE_MS)

    companion object {
        private const val DEBOUNCE_MS = 250L
    }
}
