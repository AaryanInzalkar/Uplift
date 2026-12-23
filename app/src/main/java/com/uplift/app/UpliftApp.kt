package com.uplift.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.uplift.app.core.designsystem.components.UpliftAppScaffold
import com.uplift.app.core.designsystem.components.UpliftNavDestination
import com.uplift.app.core.designsystem.components.UpliftTopBar
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.core.network.AuthDeepLinkHandler
import com.uplift.app.domain.model.AuthDeepLinkResult
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.ResetPasswordRoute
import com.uplift.app.navigation.SplashRoute
import com.uplift.app.navigation.TopLevelDestination
import com.uplift.app.navigation.UpliftNavHost
import kotlinx.coroutines.launch

/**
 * Root Compose shell hosting both full-screen auth/onboarding/edit flows (no bottom bar)
 * and the persistent five-tab authenticated shell (`docs/APP_FLOW.md` §1.1).
 */
@Composable
fun UpliftApp(
    authDeepLinkHandler: AuthDeepLinkHandler? = null,
    startDestination: Any = SplashRoute,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val inboxNotice = stringResource(R.string.stage2_inbox_notice)

    val deepLinkResult by (authDeepLinkHandler?.pendingResult?.collectAsStateWithLifecycle()
        ?: remember { androidx.compose.runtime.mutableStateOf<AuthDeepLinkResult?>(null) })

    LaunchedEffect(deepLinkResult) {
        val result = deepLinkResult ?: return@LaunchedEffect
        authDeepLinkHandler?.consumeResult()
        when (result) {
            AuthDeepLinkResult.EmailVerified -> {
                navController.navigate(SplashRoute) {
                    popUpTo(0) { inclusive = true }
                    launchSingleTop = true
                }
            }
            AuthDeepLinkResult.PasswordRecoveryReady -> {
                navController.navigate(ResetPasswordRoute) {
                    launchSingleTop = true
                }
            }
            is AuthDeepLinkResult.Error -> {
                snackbarHostState.showSnackbar(result.error.toUserMessage())
            }
        }
    }

    val selectedTopLevel = TopLevelDestination.entries.firstOrNull { destination ->
        currentDestination?.hasRoute(destination.route::class) == true
    }

    val isTopLevelRoute = selectedTopLevel != null

    if (isTopLevelRoute) {
        val navDestinations = TopLevelDestination.entries.map { destination ->
            UpliftNavDestination(
                id = destination.name,
                label = stringResource(destination.labelResId),
                selectedIcon = destination.selectedIcon,
                unselectedIcon = destination.unselectedIcon,
            )
        }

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
                startDestination = startDestination,
                onShowMessage = { message ->
                    coroutineScope.launch { snackbarHostState.showSnackbar(message) }
                },
                modifier = Modifier.padding(innerPadding),
            )
        }
    } else {
        Scaffold(
            containerColor = UpliftTheme.colors.background,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                UpliftNavHost(
                    navController = navController,
                    startDestination = startDestination,
                    onShowMessage = { message ->
                        coroutineScope.launch { snackbarHostState.showSnackbar(message) }
                    },
                )
            }
        }
    }
}
