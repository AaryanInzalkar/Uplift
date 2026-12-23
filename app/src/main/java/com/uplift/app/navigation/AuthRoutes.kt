package com.uplift.app.navigation

import kotlinx.serialization.Serializable

/**
 * Type-safe routes for Stage 3 bootstrap, authentication, email verification,
 * password recovery, and onboarding flows (`docs/APP_FLOW.md` S-001 to S-009).
 */
@Serializable
data object SplashRoute

@Serializable
data object WelcomeRoute

@Serializable
data object LoginRoute

@Serializable
data object SignUpRoute

@Serializable
data object ForgotPasswordRoute

@Serializable
data object ResetPasswordRoute

@Serializable
data class VerifyEmailRoute(val email: String)

@Serializable
data object ProfileSetupRoute

@Serializable
data object OnboardingOverviewRoute

@Serializable
data object SetupChecklistRoute
