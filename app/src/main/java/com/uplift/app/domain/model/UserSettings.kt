package com.uplift.app.domain.model

data class UserSettings(
    val userId: String,
    val timezoneId: String,
    val locale: String,
    val theme: String,
    val weekStartsOn: Int,
)
