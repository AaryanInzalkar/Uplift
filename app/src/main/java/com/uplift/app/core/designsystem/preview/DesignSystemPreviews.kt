package com.uplift.app.core.designsystem.preview

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.LocalDrink
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.uplift.app.core.designsystem.components.UpliftAlarmRow
import com.uplift.app.core.designsystem.components.UpliftAvatar
import com.uplift.app.core.designsystem.components.UpliftAvatarGroup
import com.uplift.app.core.designsystem.components.UpliftAvatarSize
import com.uplift.app.core.designsystem.components.UpliftCelebrationPlayer
import com.uplift.app.core.designsystem.components.UpliftCircleCard
import com.uplift.app.core.designsystem.components.UpliftDestructiveButton
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftFeaturedCard
import com.uplift.app.core.designsystem.components.UpliftLoadingSkeleton
import com.uplift.app.core.designsystem.components.UpliftMemberRow
import com.uplift.app.core.designsystem.components.UpliftNudgeTemplateCard
import com.uplift.app.core.designsystem.components.UpliftPasswordField
import com.uplift.app.core.designsystem.components.UpliftPermissionCard
import com.uplift.app.core.designsystem.components.UpliftPermissionStatus
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftProgressBar
import com.uplift.app.core.designsystem.components.UpliftSecondaryButton
import com.uplift.app.core.designsystem.components.UpliftSectionHeader
import com.uplift.app.core.designsystem.components.UpliftStatusChip
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftSwitchRow
import com.uplift.app.core.designsystem.components.UpliftTaskRow
import com.uplift.app.core.designsystem.components.UpliftTextButton
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers

/**
 * Design-time Compose preview gallery for Stage 2 Calm Energy components.
 * Preview-only sample labels are never referenced by production screens.
 */
@Composable
private fun DesignSystemCatalogContent() {
    Surface(color = UpliftTheme.colors.background) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(UpliftTheme.spacing.pageHorizontalStandard),
            verticalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space4),
        ) {
            UpliftSectionHeader(title = "Buttons", actionLabel = "See all", onActionClick = {})
            UpliftPrimaryButton(text = "Send alarm request", onClick = {})
            UpliftPrimaryButton(text = "Sending...", onClick = {}, loading = true)
            UpliftSecondaryButton(text = "View alarms", onClick = {})
            UpliftDestructiveButton(text = "Revoke permission", onClick = {})
            UpliftTextButton(text = "Learn more", onClick = {})

            UpliftSectionHeader(title = "Inputs")
            UpliftTextField(
                value = "Morning study",
                onValueChange = {},
                label = "Alarm label",
                optional = true,
                helperText = "Shown on the ringing screen.",
            )
            UpliftPasswordField(
                value = "",
                onValueChange = {},
                label = "Password",
                errorText = "Enter at least 8 characters.",
            )

            UpliftSectionHeader(title = "Status chips & avatars")
            Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                UpliftStatusChip(label = "Scheduled", tone = UpliftStatusTone.Success)
                UpliftStatusChip(label = "Waiting", tone = UpliftStatusTone.Info)
                UpliftStatusChip(label = "Needs setup", tone = UpliftStatusTone.Warning)
                UpliftStatusChip(label = "Failed", tone = UpliftStatusTone.Error)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space3)) {
                UpliftAvatar(name = "Aarav Rao", size = UpliftAvatarSize.Small)
                UpliftAvatar(name = "Maya Lin", size = UpliftAvatarSize.Medium)
                UpliftAvatar(name = "Dev Patel", size = UpliftAvatarSize.Large)
                UpliftAvatarGroup(names = listOf("Aarav Rao", "Maya Lin", "Dev Patel", "Zara Khan", "Noah Roy"))
            }

            UpliftSectionHeader(title = "Featured & progress")
            UpliftFeaturedCard {
                Text(
                    text = "06:30",
                    style = MaterialTheme.typography.displayLarge.tabularNumbers(),
                    color = UpliftTheme.colors.textPrimary,
                )
                Text(
                    text = "Wake up for morning review",
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
            UpliftProgressBar(progress = 0.6f, label = "Daily tasks", valueText = "3 / 5")
            UpliftLoadingSkeleton(modifier = Modifier.fillMaxWidth())

            UpliftSectionHeader(title = "Domain cards")
            UpliftAlarmRow(
                timeText = "07:00",
                label = "Study Circle wake-up",
                typeLabel = "Remote",
                statusLabel = "Scheduled",
                statusTone = UpliftStatusTone.Success,
                repeatText = "Mon, Wed, Fri",
                onClick = {},
            )
            UpliftTaskRow(
                title = "Finish lab report outline",
                checked = false,
                onCheckedChange = {},
                onClick = {},
                supportingText = "Due today",
                scopeLabel = "Personal",
                priorityLabel = "High",
                priorityTone = UpliftStatusTone.Warning,
            )
            UpliftCircleCard(
                name = "Study Group",
                memberCountText = "4 members",
                memberNames = listOf("Aarav", "Maya", "Dev", "Zara"),
                recentActivity = "Shared task updated",
                onClick = {},
            )
            UpliftMemberRow(name = "Maya Lin", roleLabel = "Admin", roleTone = UpliftStatusTone.Brand)
            UpliftNudgeTemplateCard(icon = Icons.Outlined.LocalDrink, title = "Drink some water", onClick = {}, selected = true)
            UpliftNudgeTemplateCard(icon = Icons.AutoMirrored.Outlined.MenuBook, title = "Start studying", onClick = {})
            UpliftSwitchRow(
                title = "Allow remote alarms",
                description = "Only pre-authorised Circle members can send requests.",
                checked = true,
                onCheckedChange = {},
            )
            UpliftCelebrationPlayer(
                title = "Good morning!",
                subtitle = "Fallback shown when celebration media is unavailable.",
                circleLabel = "Study Group",
                isPlaying = false,
                isMuted = true,
                hasMedia = false,
                onTogglePlay = {},
                onToggleMute = {},
                onReplay = {},
                fallbackActionLabel = "Choose media",
                onFallbackAction = {},
            )

            UpliftSectionHeader(title = "Feedback states")
            UpliftPermissionCard(
                title = "Exact alarms",
                description = "Required to schedule alarms accurately on Android 12+.",
                status = UpliftPermissionStatus.NeedsSetup,
                actionLabel = "Open settings",
                onActionClick = {},
            )
            UpliftEmptyState(
                icon = Icons.Outlined.TaskAlt,
                title = "Nothing on your list yet",
                message = "Add a task to track your day.",
                actionLabel = "Add task",
                onActionClick = {},
            )
            UpliftErrorState(
                title = "Couldn't connect",
                message = "Your changes are still here. Try again.",
                onRetry = {},
            )
        }
    }
}

@Preview(name = "Calm Energy — Light", showBackground = true, heightDp = 2400)
@Composable
private fun DesignSystemLightPreview() {
    UpliftTheme(darkTheme = false) {
        DesignSystemCatalogContent()
    }
}

@Preview(
    name = "Calm Energy — Dark",
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    heightDp = 2400,
)
@Composable
private fun DesignSystemDarkPreview() {
    UpliftTheme(darkTheme = true) {
        DesignSystemCatalogContent()
    }
}

@Preview(name = "Alarm Row — Large Font", fontScale = 1.5f, showBackground = true)
@Composable
private fun AlarmRowLargeFontPreview() {
    UpliftTheme {
        Surface(
            color = UpliftTheme.colors.background,
            modifier = Modifier.padding(16.dp),
        ) {
            UpliftAlarmRow(
                timeText = "06:30",
                label = "Early morning review session",
                typeLabel = "Personal",
                statusLabel = "Waiting for device",
                statusTone = UpliftStatusTone.Info,
                repeatText = "Every day",
                onClick = {},
            )
        }
    }
}
