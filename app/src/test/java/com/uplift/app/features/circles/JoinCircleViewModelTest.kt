package com.uplift.app.features.circles

import com.uplift.app.core.security.EncryptedPendingInviteStore
import com.uplift.app.core.security.PendingInviteLoadResult
import com.uplift.app.domain.model.AppResult
import com.uplift.app.domain.model.CircleInvitePreview
import com.uplift.app.domain.model.JoinCircleOutcome
import com.uplift.app.domain.repository.AuthRepository
import com.uplift.app.domain.repository.CircleRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class JoinCircleViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val validToken = "AbCdEf1234567890_-xy"

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun init_prefillsFromEncryptedPendingInviteAndAcceptClearsStore() = runTest {
        val repo = mockk<CircleRepository>()
        val auth = mockk<AuthRepository>()
        val store = mockk<EncryptedPendingInviteStore>(relaxed = true)

        every { auth.currentUserIdOrNull() } returns "u2"
        coEvery { store.peekForUser("u2") } returns PendingInviteLoadResult.Valid(validToken)
        coEvery { repo.previewInvite(validToken) } returns AppResult.Success(
            CircleInvitePreview("Study Squad", 3, "2026-12-30T00:00:00Z", alreadyMember = false),
        )
        coEvery { repo.acceptInvite(validToken) } returns AppResult.Success(
            JoinCircleOutcome("c1", "Study Squad"),
        )

        val vm = JoinCircleViewModel(repo, auth, store)
        advanceUntilIdle()

        assertEquals("Study Squad", vm.uiState.value.preview?.circleName)
        vm.acceptInvite()
        advanceUntilIdle()

        assertEquals("c1", vm.uiState.value.joinedOutcome?.circleId)
        coVerify(exactly = 1) { store.clear() }
    }

    @Test
    fun decline_clearsPendingInviteWithoutCallingAccept() = runTest {
        val repo = mockk<CircleRepository>()
        val auth = mockk<AuthRepository>()
        val store = mockk<EncryptedPendingInviteStore>(relaxed = true)

        every { auth.currentUserIdOrNull() } returns "u2"
        coEvery { store.peekForUser("u2") } returns PendingInviteLoadResult.None
        coEvery { repo.previewInvite(validToken) } returns AppResult.Success(
            CircleInvitePreview("Study Squad", 3, "2026-12-30T00:00:00Z", alreadyMember = false),
        )

        val vm = JoinCircleViewModel(repo, auth, store)
        advanceUntilIdle()

        vm.onInputChanged("uplift://circles/join?token=$validToken")
        vm.checkInvite()
        advanceUntilIdle()
        vm.declineInvite()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.declined)
        assertNull(vm.uiState.value.preview)
        coVerify(exactly = 0) { repo.acceptInvite(any()) }
        coVerify(exactly = 1) { store.clear() }
    }

    @Test
    fun expiredPendingInvite_showsReopenFallbackNotice() = runTest {
        val auth = mockk<AuthRepository>()
        val store = mockk<EncryptedPendingInviteStore>(relaxed = true)
        every { auth.currentUserIdOrNull() } returns "u2"
        coEvery { store.peekForUser("u2") } returns PendingInviteLoadResult.Expired

        val vm = JoinCircleViewModel(mockk(relaxed = true), auth, store)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.expiredDeepLinkNotice)
    }
}
