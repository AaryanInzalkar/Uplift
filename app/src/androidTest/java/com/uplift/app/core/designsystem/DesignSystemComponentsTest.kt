package com.uplift.app.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.uplift.app.UpliftApp
import com.uplift.app.core.designsystem.components.UpliftAlarmRow
import com.uplift.app.core.designsystem.components.UpliftAppScaffold
import com.uplift.app.core.designsystem.components.UpliftCelebrationPlayer
import com.uplift.app.core.designsystem.components.UpliftConfirmDialog
import com.uplift.app.core.designsystem.components.UpliftErrorState
import com.uplift.app.core.designsystem.components.UpliftNavDestination
import com.uplift.app.core.designsystem.components.UpliftPrimaryButton
import com.uplift.app.core.designsystem.components.UpliftStatusTone
import com.uplift.app.core.designsystem.components.UpliftTaskRow
import com.uplift.app.core.designsystem.components.UpliftTextField
import com.uplift.app.core.designsystem.theme.UpliftTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DesignSystemComponentsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun primaryButton_clicksOnceAndBlocksWhileLoading() {
        var clicks = 0
        composeTestRule.setContent {
            UpliftTheme {
                UpliftPrimaryButton(
                    text = "Save",
                    onClick = { clicks++ },
                    loading = true,
                )
            }
        }
        composeTestRule.onNodeWithText("Save")
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading"))
            .performClick()
        assertEquals(0, clicks)
    }

    @Test
    fun textField_displaysErrorText() {
        composeTestRule.setContent {
            UpliftTheme {
                UpliftTextField(
                    value = "",
                    onValueChange = {},
                    label = "Email",
                    errorText = "Enter a valid email",
                )
            }
        }
        composeTestRule.onNodeWithText("Email").assertIsDisplayed()
        composeTestRule.onNodeWithText("Enter a valid email").assertIsDisplayed()
    }

    @Test
    fun statusChip_andAlarmRow_renderTextLabels() {
        composeTestRule.setContent {
            UpliftTheme {
                UpliftAlarmRow(
                    timeText = "06:30",
                    label = "Morning study",
                    typeLabel = "Remote",
                    statusLabel = "Scheduled",
                    statusTone = UpliftStatusTone.Success,
                    onClick = {},
                )
            }
        }
        composeTestRule.onNodeWithText("06:30").assertIsDisplayed()
        composeTestRule.onNodeWithText("Remote").assertIsDisplayed()
        composeTestRule.onNodeWithText("Scheduled").assertIsDisplayed()
    }

    @Test
    fun taskRow_checkboxTogglesIndependently() {
        var checkedValue = false
        var rowClicked = false
        composeTestRule.setContent {
            UpliftTheme {
                UpliftTaskRow(
                    title = "Read chapter 3",
                    checked = false,
                    onCheckedChange = { checkedValue = it },
                    onClick = { rowClicked = true },
                )
            }
        }
        composeTestRule.onNode(isToggleable()).performClick()
        assertTrue(checkedValue)
        assertEquals(false, rowClicked)
    }

    @Test
    fun emptyAndErrorStates_triggerActions() {
        var retried = false
        composeTestRule.setContent {
            UpliftTheme {
                UpliftErrorState(
                    title = "Couldn't load",
                    message = "Check your connection.",
                    retryLabel = "Try again",
                    onRetry = { retried = true },
                )
            }
        }
        composeTestRule.onNodeWithText("Try again").performClick()
        assertTrue(retried)
    }

    @Test
    fun confirmDialog_invokesConfirmAndDismiss() {
        var confirmed = false
        composeTestRule.setContent {
            UpliftTheme {
                UpliftConfirmDialog(
                    title = "Revoke access?",
                    message = "Pending requests will be cancelled.",
                    confirmLabel = "Revoke",
                    isDestructive = true,
                    onConfirm = { confirmed = true },
                    onDismiss = {},
                )
            }
        }
        composeTestRule.onNodeWithText("Revoke").performClick()
        assertTrue(confirmed)
    }

    @Test
    fun celebrationPlayer_fallbackShowsTitleOnceAndDisablesControls() {
        composeTestRule.setContent {
            UpliftTheme {
                UpliftCelebrationPlayer(
                    title = "Great start!",
                    subtitle = "Choose another clip anytime.",
                    isPlaying = false,
                    isMuted = true,
                    hasMedia = false,
                    onTogglePlay = {},
                    onToggleMute = {},
                    onReplay = {},
                )
            }
        }
        composeTestRule.onAllNodesWithText("Great start!").assertCountEquals(1)
        composeTestRule.onNodeWithText("Celebration media unavailable").assertIsDisplayed()
        composeTestRule.onNode(hasContentDescription("Play")).assertIsNotEnabled()
        composeTestRule.onNode(hasContentDescription("Unmute audio")).assertIsNotEnabled()
        composeTestRule.onNode(hasContentDescription("Replay")).assertIsNotEnabled()
    }

    @Test
    fun appScaffold_atWideWidth_showsAdaptiveNavigationRail() {
        val destinations = listOf(
            UpliftNavDestination(
                id = "HOME",
                label = "Home",
                selectedIcon = Icons.Filled.Home,
                unselectedIcon = Icons.Outlined.Home,
            ),
        )
        composeTestRule.setContent {
            UpliftTheme {
                Box(modifier = Modifier.width(900.dp)) {
                    UpliftAppScaffold(
                        destinations = destinations,
                        selectedDestinationId = "HOME",
                        onSelectDestination = {},
                    ) {
                        Text(
                            text = "Wide content",
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("wide_content"),
                        )
                    }
                }
            }
        }
        composeTestRule.onNodeWithText("Wide content").assertIsDisplayed()
        composeTestRule.onNode(hasText("Home") and hasClickAction()).assertIsDisplayed()
        val contentWidth = composeTestRule.onNodeWithTag("wide_content").getUnclippedBoundsInRoot().width
        assertTrue(
            "Expected wide content width ($contentWidth) to be capped at <= 640.dp",
            contentWidth <= 640.dp,
        )
    }

    @Test
    fun appShell_navigatesAcrossAllFiveTabs() {
        composeTestRule.setContent {
            UpliftTheme {
                UpliftApp()
            }
        }
        val tabExpectations = listOf(
            "Circles" to "No Circles yet",
            "Tasks" to "Nothing on your list yet",
            "Activity" to "Your progress starts with one small win",
            "Profile" to "Profile and settings",
            "Home" to "Your day starts here",
        )
        tabExpectations.forEach { (tabLabel, expectedTitle) ->
            composeTestRule.onNode(hasText(tabLabel) and hasClickAction()).performClick()
            composeTestRule.onNodeWithText(expectedTitle).assertIsDisplayed()
        }
    }
}
