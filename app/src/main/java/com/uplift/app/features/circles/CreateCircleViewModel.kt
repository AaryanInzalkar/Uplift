package com.uplift.app.features.circles

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.onFailure
import com.uplift.app.domain.model.onSuccess
import com.uplift.app.domain.repository.CircleRepository
import com.uplift.app.domain.validation.CircleValidators
import com.uplift.app.features.auth.toUserMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

data class CreateCircleUiState(
    val name: String = "",
    val description: String = "",
    val selectedImageUri: Uri? = null,
    val nameError: String? = null,
    val descriptionError: String? = null,
    val generalError: String? = null,
    val isSubmitting: Boolean = false,
    val showDiscardDialog: Boolean = false,
    val createdCircleId: String? = null,
    val warningMessage: String? = null,
) {
    val isDirty: Boolean
        get() = name.isNotBlank() || description.isNotBlank() || selectedImageUri != null
}

@HiltViewModel
class CreateCircleViewModel @Inject constructor(
    private val circleRepository: CircleRepository,
    private val appConfig: AppConfig,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CreateCircleUiState())
    val uiState: StateFlow<CreateCircleUiState> = _uiState.asStateFlow()

    // Stable per-form idempotency key prevents double-tap / retry duplicate Circles.
    private val idempotencyKey: String = "create_${UUID.randomUUID()}"

    fun onNameChanged(value: String) {
        _uiState.update { it.copy(name = value, nameError = null, generalError = null) }
    }

    fun onDescriptionChanged(value: String) {
        _uiState.update { it.copy(description = value, descriptionError = null, generalError = null) }
    }

    fun onImageSelected(uri: Uri?) {
        _uiState.update { it.copy(selectedImageUri = uri, generalError = null) }
    }

    fun onRemoveImage() {
        _uiState.update { it.copy(selectedImageUri = null) }
    }

    fun requestDiscard() {
        if (_uiState.value.isDirty && !_uiState.value.isSubmitting) {
            _uiState.update { it.copy(showDiscardDialog = true) }
        }
    }

    fun dismissDiscardDialog() {
        _uiState.update { it.copy(showDiscardDialog = false) }
    }

    fun submit() {
        val current = _uiState.value
        if (current.isSubmitting) return

        val nameErr = CircleValidators.validateName(current.name, appConfig)
        val descErr = CircleValidators.validateDescription(current.description, appConfig)
        if (nameErr != null || descErr != null) {
            _uiState.update { it.copy(nameError = nameErr, descriptionError = descErr) }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isSubmitting = true, generalError = null) }
            circleRepository.createCircle(
                name = current.name,
                description = current.description.ifBlank { null },
                idempotencyKey = idempotencyKey,
            ).onSuccess { circle ->
                var warning: String? = null
                val imageUri = current.selectedImageUri
                if (imageUri != null) {
                    circleRepository.uploadCircleImage(circle.id, imageUri)
                        .onFailure {
                            warning = "Circle created, but the image couldn't be uploaded. You can add it later in settings."
                        }
                }
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        createdCircleId = circle.id,
                        warningMessage = warning,
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        generalError = error.toUserMessage(),
                    )
                }
            }
        }
    }
}
