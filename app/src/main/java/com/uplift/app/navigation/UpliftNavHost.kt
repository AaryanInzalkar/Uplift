package com.uplift.app.navigation

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.uplift.app.features.activity.ActivityScreen
import com.uplift.app.features.circles.CirclesScreen
import com.uplift.app.features.home.HomeScreen
import com.uplift.app.features.profile.ProfileScreen
import com.uplift.app.features.tasks.TasksScreen

@Composable
fun UpliftNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = HomeRoute,
        modifier = modifier,
    ) {
        composable<HomeRoute> { HomeScreen() }
        composable<CirclesRoute> { CirclesScreen() }
        composable<TasksRoute> { TasksScreen() }
        composable<ActivityRoute> { ActivityScreen() }
        composable<ProfileRoute> { ProfileScreen() }
    }
}
