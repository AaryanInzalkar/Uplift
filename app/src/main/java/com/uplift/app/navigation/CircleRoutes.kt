package com.uplift.app.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe routes for Stage 4 Circles (`docs/APP_FLOW.md` S-041 to S-047).
 * Note: [JoinCircleRoute] is intentionally parameterless so raw invitation tokens
 * never enter Navigation Compose arguments, `SavedStateHandle`, or Activity Bundles.
 */
@Serializable
data object CreateCircleRoute

@Serializable
data object JoinCircleRoute

@Serializable
data class CircleDetailRoute(val circleId: String)

@Serializable
data class CircleMembersRoute(val circleId: String)

@Serializable
data class InviteMembersRoute(val circleId: String)

@Serializable
data class MemberProfileRoute(val circleId: String, val userId: String)

@Serializable
data class CircleSettingsRoute(val circleId: String)
