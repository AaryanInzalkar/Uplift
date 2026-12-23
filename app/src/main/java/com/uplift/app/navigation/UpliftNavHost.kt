package com.uplift.app.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.uplift.app.features.activity.ActivityScreen
import com.uplift.app.features.alarms.AlarmDetailScreen
import com.uplift.app.features.alarms.AlarmEditorScreen
import com.uplift.app.features.alarms.AlarmListScreen
import com.uplift.app.features.alarms.AlarmSettingsScreen
import com.uplift.app.features.auth.ForgotPasswordScreen
import com.uplift.app.features.auth.LoginDestination
import com.uplift.app.features.auth.LoginScreen
import com.uplift.app.features.auth.OnboardingOverviewScreen
import com.uplift.app.features.auth.ProfileSetupScreen
import com.uplift.app.features.auth.ResetPasswordScreen
import com.uplift.app.features.auth.SetupChecklistScreen
import com.uplift.app.features.auth.SignUpDestination
import com.uplift.app.features.auth.SignUpScreen
import com.uplift.app.features.auth.SplashScreen
import com.uplift.app.features.auth.VerifyEmailScreen
import com.uplift.app.features.auth.WelcomeScreen
import com.uplift.app.features.circles.CircleDetailScreen
import com.uplift.app.features.circles.CircleMembersScreen
import com.uplift.app.features.circles.CircleSettingsScreen
import com.uplift.app.features.circles.CirclesScreen
import com.uplift.app.features.circles.CreateCircleScreen
import com.uplift.app.features.circles.InviteMembersScreen
import com.uplift.app.features.circles.JoinCircleScreen
import com.uplift.app.features.circles.MemberProfileScreen
import com.uplift.app.features.home.HomeScreen
import com.uplift.app.features.profile.EditProfileScreen
import com.uplift.app.features.profile.ProfileScreen
import com.uplift.app.features.tasks.TasksScreen

@Composable
fun UpliftNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    startDestination: Any = SplashRoute,
    onShowMessage: (String) -> Unit = {},
) {
    fun clearAndNavigate(target: Any) {
        navController.navigate(target) {
            popUpTo(0) { inclusive = true }
            launchSingleTop = true
        }
    }

    fun navigateForLoginDestination(dest: LoginDestination) {
        when (dest) {
            LoginDestination.ProfileSetup -> clearAndNavigate(ProfileSetupRoute)
            LoginDestination.Onboarding -> clearAndNavigate(OnboardingOverviewRoute)
            LoginDestination.Home -> clearAndNavigate(HomeRoute)
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier,
    ) {
        composable<SplashRoute> {
            SplashScreen(
                onGoToWelcome = { clearAndNavigate(WelcomeRoute) },
                onGoToProfileSetup = { clearAndNavigate(ProfileSetupRoute) },
                onGoToOnboarding = { clearAndNavigate(OnboardingOverviewRoute) },
                onGoToHome = { clearAndNavigate(HomeRoute) },
            )
        }
        composable<WelcomeRoute> {
            WelcomeScreen(
                onCreateAccountClick = { navController.navigate(SignUpRoute) },
                onLogInClick = { navController.navigate(LoginRoute) },
            )
        }
        composable<LoginRoute> {
            LoginScreen(
                onBack = { navController.popBackStack() },
                onForgotPasswordClick = { navController.navigate(ForgotPasswordRoute) },
                onCreateAccountClick = {
                    navController.navigate(SignUpRoute) {
                        popUpTo(LoginRoute) { inclusive = true }
                    }
                },
                onAuthenticated = ::navigateForLoginDestination,
            )
        }
        composable<SignUpRoute> {
            SignUpScreen(
                onBack = { navController.popBackStack() },
                onLogInClick = {
                    navController.navigate(LoginRoute) {
                        popUpTo(SignUpRoute) { inclusive = true }
                    }
                },
                onSignedUp = { dest ->
                    when (dest) {
                        is SignUpDestination.VerifyEmail -> {
                            onShowMessage("Account created. Check your email to verify.")
                            navController.navigate(VerifyEmailRoute(dest.email)) {
                                launchSingleTop = true
                            }
                        }
                        SignUpDestination.ProfileSetup -> clearAndNavigate(ProfileSetupRoute)
                    }
                },
            )
        }
        composable<ForgotPasswordRoute> {
            ForgotPasswordScreen(onBack = { navController.popBackStack() })
        }
        composable<ResetPasswordRoute> {
            ResetPasswordScreen(
                onPasswordUpdated = {
                    onShowMessage("Password updated.")
                    clearAndNavigate(HomeRoute)
                },
            )
        }
        composable<VerifyEmailRoute> {
            VerifyEmailScreen(
                onChangeEmail = { navController.popBackStack() },
                onVerified = ::navigateForLoginDestination,
            )
        }
        composable<ProfileSetupRoute> {
            ProfileSetupScreen(
                onComplete = { warning ->
                    if (!warning.isNullOrBlank()) {
                        onShowMessage(warning)
                    }
                    clearAndNavigate(OnboardingOverviewRoute)
                },
            )
        }
        composable<OnboardingOverviewRoute> {
            OnboardingOverviewScreen(
                onGetStarted = { navController.navigate(SetupChecklistRoute) },
                onSkippedToHome = { clearAndNavigate(HomeRoute) },
            )
        }
        composable<SetupChecklistRoute> {
            SetupChecklistScreen(
                onBack = { navController.popBackStack() },
                onOpenCircles = {
                    clearAndNavigate(CirclesRoute)
                },
                onOpenAlarmEditor = { navController.navigate(AlarmEditorRoute()) },
                onOpenAlarmSettings = { navController.navigate(AlarmSettingsRoute) },
                onFinish = { clearAndNavigate(HomeRoute) },
            )
        }

        // Five approved primary tabs
        composable<HomeRoute> {
            HomeScreen(
                onOpenAlarmList = { navController.navigate(AlarmListRoute) },
                onAddAlarm = { navController.navigate(AlarmEditorRoute()) },
                onOpenAlarmDetail = { id -> navController.navigate(AlarmDetailRoute(id)) },
                onOpenCircles = { navController.navigate(CirclesRoute) { launchSingleTop = true } },
            )
        }
        composable<AlarmListRoute> {
            AlarmListScreen(
                onBack = { navController.popBackStack() },
                onAddAlarm = { navController.navigate(AlarmEditorRoute()) },
                onOpenAlarm = { id -> navController.navigate(AlarmDetailRoute(id)) },
                onOpenSettings = { navController.navigate(AlarmSettingsRoute) },
                onShowMessage = onShowMessage,
            )
        }
        composable<AlarmEditorRoute> {
            AlarmEditorScreen(
                onBack = { navController.popBackStack() },
                onSaved = { id, approximate ->
                    onShowMessage(
                        if (approximate) {
                            "Alarm saved with approximate timing."
                        } else {
                            "Alarm scheduled."
                        },
                    )
                    navController.navigate(AlarmDetailRoute(id)) {
                        popUpTo(AlarmEditorRoute()) { inclusive = true }
                    }
                },
                onDeleted = {
                    onShowMessage("Alarm deleted.")
                    navController.popBackStack()
                },
            )
        }
        composable<AlarmDetailRoute> {
            AlarmDetailScreen(
                onBack = { navController.popBackStack() },
                onEdit = { id -> navController.navigate(AlarmEditorRoute(alarmId = id)) },
                onDeleted = {
                    onShowMessage("Alarm deleted.")
                    navController.popBackStack()
                },
                onShowMessage = onShowMessage,
            )
        }
        composable<AlarmSettingsRoute> {
            AlarmSettingsScreen(onBack = { navController.popBackStack() })
        }
        composable<CirclesRoute> {
            CirclesScreen(
                onCreateCircle = { navController.navigate(CreateCircleRoute) },
                onJoinCircle = { navController.navigate(JoinCircleRoute) },
                onOpenCircle = { circleId -> navController.navigate(CircleDetailRoute(circleId)) },
                onShowMessage = onShowMessage,
            )
        }
        composable<CreateCircleRoute> {
            CreateCircleScreen(
                onBack = { navController.popBackStack() },
                onCircleCreated = { circleId, warning ->
                    onShowMessage(warning ?: "Circle created! Invite friends to join.")
                    navController.navigate(CircleDetailRoute(circleId)) {
                        popUpTo(CreateCircleRoute) { inclusive = true }
                    }
                },
            )
        }
        composable<JoinCircleRoute> {
            JoinCircleScreen(
                onBack = { navController.popBackStack() },
                onJoined = { circleId, circleName ->
                    onShowMessage("You've joined $circleName.")
                    navController.navigate(CircleDetailRoute(circleId)) {
                        popUpTo(JoinCircleRoute) { inclusive = true }
                    }
                },
            )
        }
        composable<CircleDetailRoute> {
            CircleDetailScreen(
                onBack = { navController.popBackStack() },
                onOpenMembers = { id -> navController.navigate(CircleMembersRoute(id)) },
                onOpenInvites = { id -> navController.navigate(InviteMembersRoute(id)) },
                onOpenSettings = { id -> navController.navigate(CircleSettingsRoute(id)) },
            )
        }
        composable<CircleMembersRoute> {
            CircleMembersScreen(
                onBack = { navController.popBackStack() },
                onOpenInvites = { id -> navController.navigate(InviteMembersRoute(id)) },
                onOpenMemberProfile = { circleId, userId ->
                    navController.navigate(MemberProfileRoute(circleId, userId))
                },
                onLeftCircle = {
                    onShowMessage("You left the Circle.")
                    navController.navigate(CirclesRoute) {
                        popUpTo(CirclesRoute) { inclusive = false }
                        launchSingleTop = true
                    }
                },
                onShowMessage = onShowMessage,
            )
        }
        composable<InviteMembersRoute> {
            InviteMembersScreen(
                onBack = { navController.popBackStack() },
                onShowMessage = onShowMessage,
            )
        }
        composable<MemberProfileRoute> {
            MemberProfileScreen(
                onBack = { navController.popBackStack() },
                onShowMessage = onShowMessage,
            )
        }
        composable<CircleSettingsRoute> {
            CircleSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenMembers = { id -> navController.navigate(CircleMembersRoute(id)) },
                onOpenInvites = { id -> navController.navigate(InviteMembersRoute(id)) },
                onLeftOrDeleted = {
                    navController.navigate(CirclesRoute) {
                        popUpTo(CirclesRoute) { inclusive = false }
                        launchSingleTop = true
                    }
                },
                onShowMessage = onShowMessage,
            )
        }
        composable<TasksRoute> { TasksScreen() }
        composable<ActivityRoute> { ActivityScreen() }
        composable<ProfileRoute> {
            ProfileScreen(
                onEditProfile = { navController.navigate(EditProfileRoute) },
                onOpenAlarmSettings = { navController.navigate(AlarmSettingsRoute) },
                onSignedOut = { clearAndNavigate(WelcomeRoute) },
                onShowMessage = onShowMessage,
            )
        }
        composable<EditProfileRoute> {
            EditProfileScreen(
                onBack = { navController.popBackStack() },
                onSaved = {
                    onShowMessage("Profile updated.")
                    navController.popBackStack()
                },
            )
        }
    }
}
