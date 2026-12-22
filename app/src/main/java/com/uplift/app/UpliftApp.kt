package com.uplift.app

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.uplift.app.core.designsystem.components.UpliftAppScaffold
import com.uplift.app.core.designsystem.components.UpliftNavDestination
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.navigation.TopLevelDestination
import com.uplift.app.navigation.UpliftNavHost
import kotlinx.coroutines.launch

/**
 * Root Compose shell built on [UpliftAppScaffold] with persistent five-tab navigation:
 * Home, Circles, Tasks, Activity, and Profile (adaptive rail on >= 840 dp screens).
 */
@Composable
fun UpliftApp() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val inboxNotice = stringResource(R.string.stage2_inbox_notice)

    val navDestinations = TopLevelDestination.entries.map { destination ->
        UpliftNavDestination(
            id = destination.name,
            label = stringResource(destination.labelResId),
            selectedIcon = destination.selectedIcon,
            unselectedIcon = destination.unselectedIcon,
        )
    }

    val selectedTopLevel = TopLevelDestination.entries.firstOrNull { destination ->
        currentDestination?.hasRoute(destination.route::class) == true
    } ?: TopLevelDestination.HOME

    UpliftAppScaffold(
        destinations = navDestinations,
        selectedDestinationId = selectedTopLevel.name,
        onSelectDestination = { destinationId ->
            val target = TopLevelDestination.entries.firstOrNull { it.name == destinationId }
                ?: return@UpliftAppScaffold
            navController.navigate(target.route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        },
        snackbarHostState = snackbarHostState,
        topBar = {
            UpliftTopBar(
                title = stringResource(selectedTopLevel.labelResId),
                onInboxClick = {
                    coroutineScope.launch {
                        snackbarHostState.showSnackbar(inboxNotice)
                    }
                },
            )
        },
    ) { innerPadding ->
        UpliftNavHost(
            navController = navController,
            modifier = Modifier.padding(innerPadding),
        )
    }
}
