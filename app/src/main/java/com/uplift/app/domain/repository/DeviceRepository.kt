package com.uplift.app.domain.repository

import com.uplift.app.domain.model.AppResult

interface DeviceRepository {
    suspend fun registerCurrentDevice(): AppResult<String>
    suspend fun revokeCurrentDeviceBestEffort(): Unit
}
