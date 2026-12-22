package com.uplift.app.navigation

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Person
import androidx.compose.ui.graphics.vector.ImageVector
import com.uplift.app.R
import kotlinx.serialization.Serializable

/**
 * Type-safe routes for the five approved primary tabs:
 * Home, Circles, Tasks, Activity, and Profile.
 */
@Serializable
data object HomeRoute

@Serializable
data object CirclesRoute

@Serializable
data object TasksRoute

@Serializable
data object ActivityRoute

@Serializable
data object ProfileRoute

enum class TopLevelDestination(
    val route: Any,
    @param:StringRes val labelResId: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    HOME(
        route = HomeRoute,
        labelResId = R.string.nav_home,
        selectedIcon = Icons.Filled.Home,
        unselectedIcon = Icons.Outlined.Home,
    ),
    CIRCLES(
        route = CirclesRoute,
        labelResId = R.string.nav_circles,
        selectedIcon = Icons.Filled.Groups,
        unselectedIcon = Icons.Outlined.Groups,
    ),
    TASKS(
        route = TasksRoute,
        labelResId = R.string.nav_tasks,
        selectedIcon = Icons.Filled.CheckCircle,
        unselectedIcon = Icons.Outlined.CheckCircle,
    ),
    ACTIVITY(
        route = ActivityRoute,
        labelResId = R.string.nav_activity,
        selectedIcon = Icons.Filled.Insights,
        unselectedIcon = Icons.Outlined.Insights,
    ),
    PROFILE(
        route = ProfileRoute,
        labelResId = R.string.nav_profile,
        selectedIcon = Icons.Filled.Person,
        unselectedIcon = Icons.Outlined.Person,
    ),
}
