package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Celebration
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.designsystem.tokens.tabularNumbers

/**
 * Reusable task row with an independent checkbox touch target and explicit scope/priority chips.
 * Zero domain/repository logic; pure presentation (`docs/UI_UX_BRIEF.md` §7.5, §10.4).
 */
@Composable
fun UpliftTaskRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
    scopeLabel: String? = null,
    priorityLabel: String? = null,
    priorityTone: UpliftStatusTone = UpliftStatusTone.Neutral,
) {
    UpliftCard(
        modifier = modifier,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = UpliftTheme.spacing.minTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
                    ),
                    color = if (checked) {
                        UpliftTheme.colors.textTertiary
                    } else {
                        UpliftTheme.colors.textPrimary
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!supportingText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                    Text(
                        text = supportingText,
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!scopeLabel.isNullOrBlank() || !priorityLabel.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
                        if (!scopeLabel.isNullOrBlank()) {
                            UpliftStatusChip(label = scopeLabel, tone = UpliftStatusTone.Neutral)
                        }
                        if (!priorityLabel.isNullOrBlank()) {
                            UpliftStatusChip(label = priorityLabel, tone = priorityTone)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Time-first alarm row with explicit Personal/Remote origin and status chips
 * (`docs/UI_UX_BRIEF.md` §10.3).
 */
@Composable
fun UpliftAlarmRow(
    timeText: String,
    label: String,
    typeLabel: String,
    statusLabel: String,
    statusTone: UpliftStatusTone,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    repeatText: String? = null,
) {
    UpliftCard(
        modifier = modifier,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
                    color = UpliftTheme.colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = UpliftTheme.colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!repeatText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                    Text(
                        text = repeatText,
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            }
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = UpliftTheme.colors.iconSecondary,
            )
        }
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
        Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space2)) {
            UpliftStatusChip(label = typeLabel, tone = UpliftStatusTone.Neutral)
            UpliftStatusChip(label = statusLabel, tone = statusTone)
        }
    }
}

/**
 * Circle summary card (`docs/UI_UX_BRIEF.md` §10.2).
 */
@Composable
fun UpliftCircleCard(
    name: String,
    memberCountText: String,
    memberNames: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    recentActivity: String? = null,
    imageModel: Any? = null,
    memberImageModels: List<Any?>? = null,
) {
    UpliftCard(
        modifier = modifier,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UpliftAvatar(name = name, size = UpliftAvatarSize.Large, imageModel = imageModel)
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleLarge,
                    color = UpliftTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                Text(
                    text = memberCountText,
                    style = MaterialTheme.typography.bodySmall,
                    color = UpliftTheme.colors.textSecondary,
                )
            }
            Icon(
                imageVector = Icons.Outlined.ChevronRight,
                contentDescription = null,
                tint = UpliftTheme.colors.iconSecondary,
            )
        }
        if (memberNames.isNotEmpty() || !recentActivity.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (memberNames.isNotEmpty()) {
                    UpliftAvatarGroup(
                        names = memberNames,
                        size = UpliftAvatarSize.Small,
                        imageModels = memberImageModels,
                    )
                }
                if (!recentActivity.isNullOrBlank()) {
                    Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
                    Text(
                        text = recentActivity,
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * Circle member row with avatar, role badge, and optional trailing control.
 */
@Composable
fun UpliftMemberRow(
    name: String,
    roleLabel: String,
    modifier: Modifier = Modifier,
    roleTone: UpliftStatusTone = UpliftStatusTone.Neutral,
    subtitle: String? = null,
    avatarName: String = name,
    imageModel: Any? = null,
    onClick: (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = null,
) {
    UpliftCard(
        modifier = modifier,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = UpliftTheme.spacing.minTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UpliftAvatar(name = avatarName, size = UpliftAvatarSize.Medium, imageModel = imageModel)
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium,
                    color = UpliftTheme.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = UpliftTheme.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
                UpliftStatusChip(label = roleLabel, tone = roleTone)
            }
            if (trailingContent != null) {
                Spacer(modifier = Modifier.width(UpliftTheme.spacing.space2))
                trailingContent()
            }
        }
    }
}

/**
 * Lightweight nudge template selector card — visually distinct from full-screen alarms
 * (`docs/UI_UX_BRIEF.md` §10.5).
 */
@Composable
fun UpliftNudgeTemplateCard(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    val container = if (selected) {
        UpliftTheme.colors.surfaceSelected
    } else {
        UpliftTheme.colors.surface
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        UpliftTheme.colors.border
    }

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = UpliftTheme.spacing.minTouchTarget),
        shape = RoundedCornerShape(UpliftTheme.radius.md),
        color = container,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(UpliftTheme.spacing.cardPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    UpliftTheme.colors.iconPrimary
                },
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(UpliftTheme.spacing.space3))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = UpliftTheme.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Stage 2 celebration media presentation shell with user-controlled play/mute/replay controls
 * and a designed fallback when media is unavailable (`docs/UI_UX_BRIEF.md` §10.3, §17).
 * Actual Media3/Coil rendering is wired in Stage 7.
 */
@Composable
fun UpliftCelebrationPlayer(
    title: String,
    subtitle: String,
    isPlaying: Boolean,
    isMuted: Boolean,
    hasMedia: Boolean,
    onTogglePlay: () -> Unit,
    onToggleMute: () -> Unit,
    onReplay: () -> Unit,
    modifier: Modifier = Modifier,
    circleLabel: String? = null,
    fallbackActionLabel: String? = null,
    onFallbackAction: (() -> Unit)? = null,
    mediaContent: @Composable (() -> Unit)? = null,
) {
    UpliftFeaturedCard(modifier = modifier) {
        if (!circleLabel.isNullOrBlank()) {
            UpliftStatusChip(label = circleLabel, tone = UpliftStatusTone.Brand)
            Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(RoundedCornerShape(UpliftTheme.radius.md))
                .background(UpliftTheme.colors.surfaceSubtle),
            contentAlignment = Alignment.Center,
        ) {
            if (hasMedia && mediaContent != null) {
                mediaContent()
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(UpliftTheme.spacing.space4),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Celebration,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(modifier = Modifier.height(UpliftTheme.spacing.space2))
                    Text(
                        text = stringResource(R.string.celebration_media_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = UpliftTheme.colors.textSecondary,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space4))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = UpliftTheme.colors.textPrimary,
        )
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space1))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = UpliftTheme.colors.textSecondary,
        )
        Spacer(modifier = Modifier.height(UpliftTheme.spacing.space3))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(UpliftTheme.spacing.space1)) {
                UpliftIconButton(
                    icon = if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    contentDescription = if (isPlaying) {
                        stringResource(R.string.cd_pause)
                    } else {
                        stringResource(R.string.cd_play)
                    },
                    onClick = onTogglePlay,
                    enabled = hasMedia,
                )
                UpliftIconButton(
                    icon = if (isMuted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                    contentDescription = if (isMuted) {
                        stringResource(R.string.cd_unmute)
                    } else {
                        stringResource(R.string.cd_mute)
                    },
                    onClick = onToggleMute,
                    enabled = hasMedia,
                )
                UpliftIconButton(
                    icon = Icons.Outlined.Replay,
                    contentDescription = stringResource(R.string.cd_replay),
                    onClick = onReplay,
                    enabled = hasMedia,
                )
            }
            if (!hasMedia && !fallbackActionLabel.isNullOrBlank() && onFallbackAction != null) {
                UpliftTextButton(
                    text = fallbackActionLabel,
                    onClick = onFallbackAction,
                )
            }
        }
    }
}
