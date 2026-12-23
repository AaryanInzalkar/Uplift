package com.uplift.app

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.uplift.app.core.network.AuthDeepLinkHandler
import com.uplift.app.core.network.CircleInviteDeepLinkHandler
import com.uplift.app.core.security.EncryptedPendingInviteStore
import com.uplift.app.core.security.PendingInviteLoadResult
import com.uplift.app.domain.model.AuthDeepLinkResult
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.AlarmDetailRoute
import com.uplift.app.navigation.JoinCircleRoute
import com.uplift.app.navigation.ResetPasswordRoute
import com.uplift.app.navigation.SplashRoute
import com.uplift.app.navigation.TopLevelDestination
import com.uplift.app.navigation.UpliftNavHost
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Root Compose shell hosting a SINGLE persistent [UpliftNavHost] inside [UpliftAppScaffold].
 * Toggling `showNavigation` hides/shows bottom navigation or rail without disposing [UpliftNavHost],
 * preserving scroll position and back-stack state across nested Circle/Profile flows.
 */
@Composable
fun UpliftApp(
    authDeepLinkHandler: AuthDeepLinkHandler? = null,
    circleInviteDeepLinkHandler: CircleInviteDeepLinkHandler? = null,
    pendingInviteStore: EncryptedPendingInviteStore? = null,
    authRepository: AuthRepository? = null,
    pendingOpenAlarmIdFlow: StateFlow<String?>? = null,
    onConsumeOpenAlarmId: () -> Unit = {},
    startDestination: Any = SplashRoute,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val inboxNotice = stringResource(R.string.stage2_inbox_notice)
    val inviteExpiredNotice = stringResource(R.string.circle_invite_link_expired_reopen)

    val deepLinkResult by (authDeepLinkHandler?.pendingResult?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf<AuthDeepLinkResult?>(null) })

    val pendingInviteSignal by (circleInviteDeepLinkHandler?.pendingInviteSignal?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(0L) })

    val pendingOpenAlarmId by (pendingOpenAlarmIdFlow?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf<String?>(null) })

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

    LaunchedEffect(isTopLevelRoute, pendingOpenAlarmId) {
        val alarmId = pendingOpenAlarmId ?: return@LaunchedEffect
        if (!isTopLevelRoute) return@LaunchedEffect
        onConsumeOpenAlarmId()
        navController.navigate(AlarmDetailRoute(alarmId)) {
            launchSingleTop = true
        }
    }

    // Route process-death-safe pending Circle invite once user reaches an authenticated top-level tab.
    LaunchedEffect(isTopLevelRoute, pendingInviteSignal) {
        if (!isTopLevelRoute) return@LaunchedEffect
        val userId = authRepository?.currentUserIdOrNull() ?: return@LaunchedEffect
        val store = pendingInviteStore ?: return@LaunchedEffect
        if (pendingInviteSignal > 0L) {
            circleInviteDeepLinkHandler?.consumeSignal()
        }
        when (store.peekForUser(userId)) {
            is PendingInviteLoadResult.Valid -> {
                if (currentDestination?.hasRoute(JoinCircleRoute::class) != true) {
                    navController.navigate(JoinCircleRoute) {
                        launchSingleTop = true
                    }
                }
            }
            PendingInviteLoadResult.Expired -> {
                snackbarHostState.showSnackbar(inviteExpiredNotice)
            }
            PendingInviteLoadResult.None -> Unit
        }
    }

    val navDestinations = remember(selectedTopLevel) {
        TopLevelDestination.entries
    }.map { destination ->
        UpliftNavDestination(
            id = destination.name,
            label = stringResource(destination.labelResId),
            selectedIcon = destination.selectedIcon,
            unselectedIcon = destination.unselectedIcon,
        )
    }

    UpliftAppScaffold(
        destinations = navDestinations,
        selectedDestinationId = (selectedTopLevel ?: TopLevelDestination.HOME).name,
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
        showNavigation = isTopLevelRoute,
        topBar = {
            if (selectedTopLevel != null) {
                UpliftTopBar(
                    title = stringResource(selectedTopLevel.labelResId),
                    onInboxClick = {
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(inboxNotice)
                        }
                    },
                )
            }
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
}
