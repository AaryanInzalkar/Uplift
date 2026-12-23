package com.uplift.app.features.circles

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.Circle
import com.uplift.app.domain.model.CircleRole
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.domain.validation.CircleValidators
import com.uplift.app.features.auth.toUserMessage
import com.uplift.app.navigation.CircleSettingsRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class CircleSettingsUiState(
    val circleId: String = "",
    val circle: Circle? = null,
    val name: String = "",
    val description: String = "",
    val loadedUpdatedAt: String? = null,
    val nameError: String? = null,
    val descriptionError: String? = null,
    val generalError: String? = null,
    val conflictDetected: Boolean = false,
    val isSaving: Boolean = false,
    val isUpdatingImage: Boolean = false,
    val isLeaving: Boolean = false,
    val isDeleting: Boolean = false,
    val showDiscardDialog: Boolean = false,
    val showLeaveDialog: Boolean = false,
    val showDeleteDialog: Boolean = false,
    val deleteConfirmName: String = "",
    val leftOrDeleted: Boolean = false,
    val noticeMessage: String? = null,
    val isUnavailable: Boolean = false,
) {
    val myRole: CircleRole get() = circle?.myRole ?: CircleRole.MEMBER
    val isDirty: Boolean
        get() = circle != null && (name != circle.name || description != circle.description.orEmpty())
    val canConfirmDelete: Boolean
        get() = circle != null && deleteConfirmName.trim() == circle.name.trim()
}

@HiltViewModel
class CircleSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val circleRepository: CircleRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val circleId: String = savedStateHandle.toRoute<CircleSettingsRoute>().circleId

    private val _uiState = MutableStateFlow(CircleSettingsUiState(circleId = circleId))
    val uiState: StateFlow<CircleSettingsUiState> = _uiState.asStateFlow()

    private var initializedForm = false

    init {
        viewModelScope.launch {
            circleRepository.observeCircle(circleId).collect { circle ->
                if (circle != null) {
                    _uiState.update { state ->
                        if (!initializedForm) {
                            initializedForm = true
                            state.copy(
                                circle = circle,
                                name = circle.name,
                                description = circle.description.orEmpty(),
                                loadedUpdatedAt = circle.updatedAt,
                            )
                        } else {
                            state.copy(circle = circle)
                        }
                    }
                }
            }
        }
        reloadLatest(resetForm = false)
    }

    fun reloadLatest(resetForm: Boolean = true) {
        viewModelScope.launch {
            circleRepository.refreshCircleDetail(circleId)
                .onSuccess {
                    if (resetForm) {
                        val latest = _uiState.value.circle
                        if (latest != null) {
                            _uiState.update {
                                it.copy(
                                    name = latest.name,
                                    description = latest.description.orEmpty(),
                                    loadedUpdatedAt = latest.updatedAt,
                                    conflictDetected = false,
                                    generalError = null,
                                    noticeMessage = "Reloaded latest Circle details.",
                                )
                            }
                        }
                    }
                }
                .onFailure { error ->
                    if (error is AppError.CircleUnavailable) {
                        _uiState.update { it.copy(isUnavailable = true) }
                    }
                }
        }
    }

    fun onNameChanged(value: String) {
        _uiState.update { it.copy(name = value, nameError = null, generalError = null) }
    }

    fun onDescriptionChanged(value: String) {
        _uiState.update { it.copy(description = value, descriptionError = null, generalError = null) }
    }

    fun saveChanges() {
        val current = _uiState.value
        if (current.isSaving || !current.myRole.canEditCircle) return

        val nameErr = CircleValidators.validateName(current.name, appConfig)
        val descErr = CircleValidators.validateDescription(current.description, appConfig)
        if (nameErr != null || descErr != null) {
            _uiState.update { it.copy(nameError = nameErr, descriptionError = descErr) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, generalError = null, conflictDetected = false) }
            circleRepository.updateCircle(
                circleId = circleId,
                name = current.name,
                description = current.description.ifBlank { null },
                expectedUpdatedAt = current.loadedUpdatedAt,
            ).onSuccess { updated ->
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        circle = updated,
                        name = updated.name,
                        description = updated.description.orEmpty(),
                        loadedUpdatedAt = updated.updatedAt,
                        noticeMessage = "Circle updated.",
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        conflictDetected = error is AppError.CircleConflict,
                        generalError = error.toUserMessage(),
                    )
                }
            }
        }
    }

    fun uploadImage(uri: Uri) {
        if (!_uiState.value.myRole.canEditCircle) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingImage = true, generalError = null) }
            circleRepository.uploadCircleImage(circleId, uri)
                .onSuccess {
                    _uiState.update {
                        it.copy(isUpdatingImage = false, noticeMessage = "Circle image updated.")
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isUpdatingImage = false, generalError = error.toUserMessage())
                    }
                }
        }
    }

    fun removeImage() {
        if (!_uiState.value.myRole.canEditCircle) return
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingImage = true, generalError = null) }
            circleRepository.removeCircleImage(circleId)
                .onSuccess {
                    _uiState.update {
                        it.copy(isUpdatingImage = false, noticeMessage = "Circle image removed.")
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isUpdatingImage = false, generalError = error.toUserMessage())
                    }
                }
        }
    }

    fun requestDiscard() {
        _uiState.update { it.copy(showDiscardDialog = true) }
    }

    fun dismissDiscard() {
        _uiState.update { it.copy(showDiscardDialog = false) }
    }

    fun requestLeave() {
        _uiState.update { it.copy(showLeaveDialog = true) }
    }

    fun dismissLeave() {
        _uiState.update { it.copy(showLeaveDialog = false) }
    }

    fun confirmLeave() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLeaving = true, showLeaveDialog = false) }
            circleRepository.leaveCircle(circleId)
                .onSuccess {
                    _uiState.update { it.copy(isLeaving = false, leftOrDeleted = true) }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isLeaving = false, generalError = error.toUserMessage())
                    }
                }
        }
    }

    fun requestDelete() {
        _uiState.update { it.copy(showDeleteDialog = true, deleteConfirmName = "") }
    }

    fun dismissDelete() {
        _uiState.update { it.copy(showDeleteDialog = false, deleteConfirmName = "") }
    }

    fun onDeleteConfirmNameChanged(value: String) {
        _uiState.update { it.copy(deleteConfirmName = value) }
    }

    fun confirmDelete() {
        if (!_uiState.value.canConfirmDelete) return
        viewModelScope.launch {
            _uiState.update { it.copy(isDeleting = true, showDeleteDialog = false) }
            circleRepository.deleteCircle(circleId)
                .onSuccess {
                    _uiState.update { it.copy(isDeleting = false, leftOrDeleted = true) }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(isDeleting = false, generalError = error.toUserMessage())
                    }
                }
        }
    }

    fun consumeNotice() {
        _uiState.update { it.copy(noticeMessage = null) }
    }
}
