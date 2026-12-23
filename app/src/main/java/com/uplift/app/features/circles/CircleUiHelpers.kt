package com.uplift.app.features.circles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.uplift.app.core.designsystem.components.UpliftLoadingSkeleton
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.CircleActivity
import com.uplift.app.domain.model.CircleActivityType
import com.uplift.app.domain.model.CircleMember
import com.uplift.app.domain.model.CircleRole
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun CircleRole.displayLabel(): String = when (this) {
    CircleRole.OWNER -> "Owner"
    CircleRole.ADMIN -> "Admin"
    CircleRole.MEMBER -> "Member"
}

fun CircleRole.statusTone(): UpliftStatusTone = when (this) {
    CircleRole.OWNER -> UpliftStatusTone.Brand
    CircleRole.ADMIN -> UpliftStatusTone.Info
    CircleRole.MEMBER -> UpliftStatusTone.Neutral
}

fun CircleActivityType.shortSnippet(): String = when (this) {
    CircleActivityType.CIRCLE_CREATED -> "Circle created"
    CircleActivityType.MEMBER_JOINED -> "A member joined"
    CircleActivityType.MEMBER_LEFT -> "A member left"
    CircleActivityType.MEMBER_REMOVED -> "A member was removed"
    CircleActivityType.ROLE_CHANGED -> "A role was updated"
    CircleActivityType.OWNERSHIP_TRANSFERRED -> "Ownership transferred"
    CircleActivityType.WAKEUP_CONFIRMED -> "Wake-up confirmed"
    CircleActivityType.TASK_COMPLETED -> "Shared task completed"
    CircleActivityType.CHALLENGE_COMPLETED -> "Challenge completed"
    CircleActivityType.ACHIEVEMENT_EARNED -> "Achievement earned"
}

fun formatActivityMessage(
    activity: CircleActivity,
    membersById: Map<String, CircleMember>,
): String {
    val actorName = activity.actorUserId?.let { membersById[it]?.displayName } ?: "Someone"
    val targetName = activity.targetUserId?.let { membersById[it]?.displayName } ?: "a member"
    return when (activity.eventType) {
        CircleActivityType.CIRCLE_CREATED -> "$actorName created this Circle."
        CircleActivityType.MEMBER_JOINED -> "$actorName joined the Circle."
        CircleActivityType.MEMBER_LEFT -> "$actorName left the Circle."
        CircleActivityType.MEMBER_REMOVED -> "$actorName removed $targetName."
        CircleActivityType.ROLE_CHANGED -> {
            val newRole = Regex("\"new_role\"\\s*:\\s*\"([^\"]+)\"")
                .find(activity.summaryJson)
                ?.groupValues
                ?.getOrNull(1)
                ?.replaceFirstChar { it.uppercase() }
                ?: "member"
            "$actorName updated $targetName's role to $newRole."
        }
        CircleActivityType.OWNERSHIP_TRANSFERRED -> "$actorName transferred ownership to $targetName."
        CircleActivityType.WAKEUP_CONFIRMED -> "$actorName confirmed waking up."
        CircleActivityType.TASK_COMPLETED -> "$actorName completed a shared task."
        CircleActivityType.CHALLENGE_COMPLETED -> "$actorName completed a challenge."
        CircleActivityType.ACHIEVEMENT_EARNED -> "$actorName earned an achievement."
    }
}

private val SHORT_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())

fun formatShortTimestamp(isoString: String): String =
    runCatching {
        Instant.parse(isoString)
            .atZone(ZoneId.systemDefault())
            .format(SHORT_DATE_FORMATTER)
    }.getOrDefault(isoString.take(16))

fun formatMemberCount(count: Int): String =
    if (count == 1) "1 member" else "$count members"

@Composable
fun CircleListSkeleton(
    count: Int = 3,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3),
    ) {
        repeat(count) {
            UpliftLoadingSkeleton(
                modifier = Modifier.fillMaxWidth(),
                height = 72.dp,
                cornerRadius = UpliftTheme.radius.md,
            )
        }
    }
}
