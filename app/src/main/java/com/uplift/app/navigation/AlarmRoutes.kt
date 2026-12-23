package com.uplift.app.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe routes for Stage 5 Local Alarm Engine (`docs/APP_FLOW.md` S-020, S-021, S-022, S-083).
 */
@Serializable
data object AlarmListRoute

@Serializable
data class AlarmEditorRoute(val alarmId: String? = null)

@Serializable
data class AlarmDetailRoute(val alarmId: String)

@Serializable
data object AlarmSettingsRoute
