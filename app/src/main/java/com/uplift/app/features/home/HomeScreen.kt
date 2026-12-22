package com.uplift.app.features.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-010 — Home tab root placeholder (Stage 2 design system shell; zero fake metrics).
 */
@Composable
fun HomeScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
        verticalArrangement = Arrangement.Center,
    ) {
        UpliftEmptyState(
            icon = Icons.Outlined.Home,
            title = stringResource(R.string.placeholder_home_title),
            message = stringResource(R.string.placeholder_home_message),
        )
    }
}
