package com.uplift.app.core.designsystem.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.uplift.app.R
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * Lightweight descriptor for top-level navigation destinations so the design system
 * remains decoupled from feature navigation routes.
 */
data class UpliftNavDestination(
    val id: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

data class UpliftOverflowAction(
    val label: String,
    val onClick: () -> Unit,
)

/**
 * Consistent Calm Energy top app bar (`docs/UI_UX_BRIEF.md` §8.2).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpliftTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onNavigateBack: (() -> Unit)? = null,
    inboxUnreadCount: Int = 0,
    onInboxClick: (() -> Unit)? = null,
    overflowActions: List<UpliftOverflowAction> = emptyList(),
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val inboxDescription = if (inboxUnreadCount > 0) {
        pluralStringResource(R.plurals.cd_inbox_unread, inboxUnreadCount, inboxUnreadCount)
    } else {
        stringResource(R.string.cd_inbox)
    }

    TopAppBar(
        modifier = modifier,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            if (onNavigateBack != null) {
                UpliftIconButton(
                    icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.cd_navigate_back),
                    onClick = onNavigateBack,
                )
            }
        },
        actions = {
            if (onInboxClick != null) {
                BadgedBox(
                    badge = {
                        if (inboxUnreadCount > 0) {
                            Badge(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ) {
                                Text(
                                    text = if (inboxUnreadCount > 99) "99+" else inboxUnreadCount.toString(),
                                )
                            }
                        }
                    },
                ) {
                    UpliftIconButton(
                        icon = Icons.Outlined.Notifications,
                        contentDescription = inboxDescription,
                        onClick = onInboxClick,
                    )
                }
            }
            if (overflowActions.isNotEmpty()) {
                Box {
                    UpliftIconButton(
                        icon = Icons.Outlined.MoreVert,
                        contentDescription = stringResource(R.string.cd_more_options),
                        onClick = { menuExpanded = true },
                    )
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = UpliftTheme.colors.surface,
                    ) {
                        overflowActions.forEach { action ->
                            DropdownMenuItem(
                                text = { Text(action.label) },
                                onClick = {
                                    menuExpanded = false
                                    action.onClick()
                                },
                            )
                        }
                    }
                }
            }
        },
        windowInsets = WindowInsets.statusBars,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = UpliftTheme.colors.background,
            titleContentColor = UpliftTheme.colors.textPrimary,
            navigationIconContentColor = UpliftTheme.colors.iconPrimary,
            actionIconContentColor = UpliftTheme.colors.iconPrimary,
        ),
    )
}

/**
 * Five-destination bottom navigation bar with Calm Energy soft green active indicator
 * (`docs/UI_UX_BRIEF.md` §8.1).
 */
@Composable
fun UpliftBottomNavigation(
    destinations: List<UpliftNavDestination>,
    selectedDestinationId: String,
    onSelectDestination: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationBar(
        modifier = modifier,
        containerColor = UpliftTheme.colors.surface,
        contentColor = UpliftTheme.colors.textSecondary,
        tonalElevation = 0.dp,
        windowInsets = WindowInsets.navigationBars,
    ) {
        destinations.forEach { destination ->
            val selected = destination.id == selectedDestinationId
            NavigationBarItem(
                selected = selected,
                onClick = { onSelectDestination(destination.id) },
                icon = {
                    Icon(
                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                        contentDescription = destination.label,
                    )
                },
                label = {
                    Text(
                        text = destination.label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = UpliftTheme.colors.iconSecondary,
                    unselectedTextColor = UpliftTheme.colors.textSecondary,
                ),
            )
        }
    }
}

/**
 * Adaptive navigation rail used on wide screens / tablets (`>= 840 dp`, `docs/UI_UX_BRIEF.md` §11.4).
 */
@Composable
fun UpliftNavigationRail(
    destinations: List<UpliftNavDestination>,
    selectedDestinationId: String,
    onSelectDestination: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationRail(
        modifier = modifier.fillMaxHeight(),
        containerColor = UpliftTheme.colors.surface,
        contentColor = UpliftTheme.colors.textSecondary,
        windowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Vertical + WindowInsetsSides.Start,
        ),
    ) {
        destinations.forEach { destination ->
            val selected = destination.id == selectedDestinationId
            NavigationRailItem(
                selected = selected,
                onClick = { onSelectDestination(destination.id) },
                icon = {
                    Icon(
                        imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                        contentDescription = destination.label,
                    )
                },
                label = {
                    Text(
                        text = destination.label,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                },
                colors = NavigationRailItemDefaults.colors(
                    selectedIconColor = MaterialTheme.colorScheme.primary,
                    selectedTextColor = MaterialTheme.colorScheme.primary,
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    unselectedIconColor = UpliftTheme.colors.iconSecondary,
                    unselectedTextColor = UpliftTheme.colors.textSecondary,
                ),
            )
        }
    }
}

/**
 * Shared adaptive application shell switching between bottom navigation (`< 840 dp`)
 * and navigation rail (`>= 840 dp`), centering readable content width on large screens.
 */
@Composable
fun UpliftAppScaffold(
    destinations: List<UpliftNavDestination>,
    selectedDestinationId: String,
    onSelectDestination: (String) -> Unit,
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    showNavigation: Boolean = true,
    content: @Composable (PaddingValues) -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useRail = showNavigation && maxWidth >= UpliftTheme.spacing.navigationRailBreakpoint
        val readableWidth = UpliftTheme.spacing.maxReadableContentWidth

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                UpliftNavigationRail(
                    destinations = destinations,
                    selectedDestinationId = selectedDestinationId,
                    onSelectDestination = onSelectDestination,
                )
            }
            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = UpliftTheme.colors.background,
                contentColor = UpliftTheme.colors.textPrimary,
                topBar = topBar,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                bottomBar = {
                    if (showNavigation && !useRail) {
                        UpliftBottomNavigation(
                            destinations = destinations,
                            selectedDestinationId = selectedDestinationId,
                            onSelectDestination = onSelectDestination,
                        )
                    }
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = readableWidth)
                            .fillMaxWidth(),
                    ) {
                        content(PaddingValues(0.dp))
                    }
                }
            }
        }
    }
}
