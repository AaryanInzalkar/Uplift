package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Approved avatar dimensions from `docs/UI_UX_BRIEF.md` §7.6.
 */
enum class UpliftAvatarSize(val dp: Dp) {
    Small(32.dp),
    Medium(40.dp),
    Large(48.dp),
}

/**
 * Extracts up to two uppercase initials from a display name without crashing on
 * blank strings, extra whitespace, or single-word names.
 */
fun extractInitials(name: String): String {
    val parts = name.trim()
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(2).uppercase()
        else -> (parts.first().take(1) + parts.last().take(1)).uppercase()
    }
}

/**
 * Person avatar showing initials fallback. Does not include online presence dots
 * because real-time presence is excluded from MVP (`docs/UI_UX_BRIEF.md` §7.6).
 */
@Composable
fun UpliftAvatar(
    name: String,
    modifier: Modifier = Modifier,
    size: UpliftAvatarSize = UpliftAvatarSize.Medium,
    contentDescription: String? = name.ifBlank { null },
    imageModel: Any? = null,
) {
    val initials = extractInitials(name)
    val labelStyle = when (size) {
        UpliftAvatarSize.Small -> MaterialTheme.typography.labelMedium
        UpliftAvatarSize.Medium -> MaterialTheme.typography.labelLarge
        UpliftAvatarSize.Large -> MaterialTheme.typography.titleMedium
    }

    Surface(
        modifier = modifier
            .size(size.dp)
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                },
            ),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        border = BorderStroke(1.dp, UpliftTheme.colors.surface),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(text = initials, style = labelStyle)
            if (imageModel != null) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * Compact overlapping avatar preview for Circle cards and shared task lists.
 */
@Composable
fun UpliftAvatarGroup(
    names: List<String>,
    modifier: Modifier = Modifier,
    maxVisible: Int = 3,
    size: UpliftAvatarSize = UpliftAvatarSize.Small,
    imageModels: List<Any?>? = null,
) {
    if (names.isEmpty()) return

    val visible = names.take(maxVisible.coerceAtLeast(1))
    val overflow = (names.size - visible.size).coerceAtLeast(0)
    val overlap = (-8).dp
    val moreDescription = if (overflow > 0) {
        pluralStringResource(R.plurals.cd_avatar_group_more, overflow, overflow)
    } else {
        null
    }

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(overlap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        visible.forEachIndexed { index, memberName ->
            UpliftAvatar(
                name = memberName,
                size = size,
                imageModel = imageModels?.getOrNull(index),
                modifier = Modifier.zIndex((visible.size - index).toFloat()),
            )
        }
        if (overflow > 0) {
            Surface(
                modifier = Modifier
                    .size(size.dp)
                    .zIndex(0f)
                    .semantics {
                        if (moreDescription != null) {
                            contentDescription = moreDescription
                        }
                    },
                shape = CircleShape,
                color = UpliftTheme.colors.surfaceSubtle,
                contentColor = UpliftTheme.colors.textSecondary,
                border = BorderStroke(1.dp, UpliftTheme.colors.surface),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = "+$overflow",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}
