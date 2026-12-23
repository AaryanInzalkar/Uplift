package com.uplift.app.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.uplift.app.features.activity.ActivityScreen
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
import com.uplift.app.features.circles.CirclesScreen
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
                onFinish = { clearAndNavigate(HomeRoute) },
            )
        }

        // Five approved primary tabs
        composable<HomeRoute> { HomeScreen() }
        composable<CirclesRoute> { CirclesScreen() }
        composable<TasksRoute> { TasksScreen() }
        composable<ActivityRoute> { ActivityScreen() }
        composable<ProfileRoute> {
            ProfileScreen(
                onEditProfile = { navController.navigate(EditProfileRoute) },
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
