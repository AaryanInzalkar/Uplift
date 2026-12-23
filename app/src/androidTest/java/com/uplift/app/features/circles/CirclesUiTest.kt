package com.uplift.app.features.circles

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.uplift.app.core.designsystem.theme.UpliftTheme
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleInvitePreview
import com.uplift.app.domain.model.CircleRole
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CirclesUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleCircle(role: CircleRole = CircleRole.OWNER) = Circle(
        id = "c1",
        name = "Study Squad",
        description = "Daily focus",
        imagePath = null,
        ownerUserId = "u1",
        myRole = role,
        memberCount = 2,
        createdAt = "2026-12-23T00:00:00Z",
        updatedAt = "2026-12-23T00:00:00Z",
    )

    @Test
    fun circlesEmptyState_showsCreateAndJoinActions() {
        var createdClicked = false
        var joinClicked = false

        composeRule.setContent {
            UpliftTheme {
                CirclesContent(
                    state = CirclesUiState(isLoading = false, circles = emptyList()),
                    onSearchQueryChanged = {},
                    onRefresh = {},
                    onCreateCircle = { createdClicked = true },
                    onJoinCircle = { joinClicked = true },
                    onOpenCircle = {},
                    onRequestLeave = {},
                    onDismissLeave = {},
                    onConfirmLeave = {},
                )
            }
        }

        composeRule.onNodeWithText("Your people make progress better.").assertIsDisplayed()
        composeRule.onNodeWithText("Create Circle").performClick()
        composeRule.onNodeWithText("Join Circle").performClick()
        assertTrue(createdClicked)
        assertTrue(joinClicked)
    }

    @Test
    fun createCircle_showsDiscardDialogWhenDirtyAndValidationError() {
        composeRule.setContent {
            UpliftTheme {
                CreateCircleContent(
                    state = CreateCircleUiState(
                        name = "A",
                        nameError = "Circle name must be at least 2 characters.",
                        showDiscardDialog = true,
                    ),
                    onBack = {},
                    onNameChanged = {},
                    onDescriptionChanged = {},
                    onChooseImage = {},
                    onRemoveImage = {},
                    onSubmit = {},
                    onDismissDiscard = {},
                    onConfirmDiscard = {},
                )
            }
        }

        composeRule.onNodeWithText("Circle name must be at least 2 characters.").assertIsDisplayed()
        composeRule.onNodeWithText("Discard changes?").assertIsDisplayed()
        composeRule.onNodeWithText("Keep editing").assertIsDisplayed()
    }

    @Test
    fun joinCircle_showsPreviewWithAcceptAndDeclineControls() {
        var accepted = false
        var declined = false

        composeRule.setContent {
            UpliftTheme {
                JoinCircleContent(
                    state = JoinCircleUiState(
                        inputText = "AbCdEf1234567890_-xy",
                        resolvedToken = "AbCdEf1234567890_-xy",
                        preview = CircleInvitePreview(
                            circleName = "Study Squad",
                            memberCount = 4,
                            expiresAt = "2026-12-30T10:00:00Z",
                            alreadyMember = false,
                        ),
                    ),
                    onBack = {},
                    onInputChanged = {},
                    onCheckInvite = {},
                    onAccept = { accepted = true },
                    onDecline = { declined = true },
                )
            }
        }

        composeRule.onNodeWithText("Study Squad").assertIsDisplayed()
        composeRule.onNodeWithText("4 members").assertIsDisplayed()
        composeRule.onNodeWithText("Accept & join").performClick()
        composeRule.onNodeWithText("Decline").performClick()
        assertTrue(accepted)
        assertTrue(declined)
    }

    @Test
    fun circleSettings_deleteButtonDisabledUntilExactNameMatches() {
        val circle = sampleCircle(CircleRole.OWNER)

        composeRule.setContent {
            UpliftTheme {
                CircleSettingsContent(
                    state = CircleSettingsUiState(
                        circleId = circle.id,
                        circle = circle,
                        name = circle.name,
                        showDeleteDialog = true,
                        deleteConfirmName = "Study",
                    ),
                    onBack = {},
                    onNameChanged = {},
                    onDescriptionChanged = {},
                    onChooseImage = {},
                    onRemoveImage = {},
                    onSave = {},
                    onReload = {},
                    onOpenMembers = {},
                    onOpenInvites = {},
                    onRequestLeave = {},
                    onDismissLeave = {},
                    onConfirmLeave = {},
                    onRequestDelete = {},
                    onDismissDelete = {},
                    onDeleteConfirmNameChanged = {},
                    onConfirmDelete = {},
                    onDismissDiscard = {},
                    onConfirmDiscard = {},
                )
            }
        }

        composeRule.onNodeWithText("Delete Study Squad?").assertIsDisplayed()
        composeRule.onNode(
            hasText("Delete Circle") and hasAnyAncestor(isDialog()),
        ).assertIsNotEnabled()
        assertTrue(
            CircleSettingsUiState(circle = circle, deleteConfirmName = "Study Squad").canConfirmDelete,
        )
    }
}
