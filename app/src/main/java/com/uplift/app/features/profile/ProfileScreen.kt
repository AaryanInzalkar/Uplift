package com.uplift.app.features.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.uplift.app.R
import com.uplift.app.core.designsystem.components.UpliftEmptyState
import com.uplift.app.core.designsystem.theme.UpliftTheme

/**
 * S-080 — Profile tab root placeholder (Stage 2 design system shell; zero fake metrics).
 */
@Composable
fun ProfileScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = UpliftTheme.spacing.pageHorizontalStandard),
        verticalArrangement = Arrangement.Center,
    ) {
        UpliftEmptyState(
            icon = Icons.Outlined.Person,
            title = stringResource(R.string.placeholder_profile_title),
            message = stringResource(R.string.placeholder_profile_message),
        )
    }
}
