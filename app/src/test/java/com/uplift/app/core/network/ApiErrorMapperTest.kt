package com.uplift.app.core.network

import com.uplift.app.domain.model.AppError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class ApiErrorMapperTest {

    @Test
    fun map_translatesNetworkAndTimeoutErrorsSafely() {
        assertEquals(AppError.NetworkUnavailable, ApiErrorMapper.map(IOException("boom")))
        assertEquals(AppError.Timeout, ApiErrorMapper.map(SocketTimeoutException("timeout")))
        assertEquals(
            AppError.NotConfigured,
            ApiErrorMapper.map(IllegalStateException(ApiErrorMapper.NOT_CONFIGURED_MESSAGE)),
        )
    }

    @Test
    fun map_neverLeaksRawInternalExceptionMessages() {
        val result = ApiErrorMapper.map(RuntimeException("SELECT * FROM secret_table jwt=eyJhbG..."))
        assertTrue(result is AppError.Unknown)
        assertEquals(
            "Something went wrong. Please try again.",
            (result as AppError.Unknown).message,
        )
    }

    @Test
    fun mapEdgeErrorBody_mapsKnownEnvelopeCodesAndStatuses() {
        assertEquals(
            AppError.InvalidImageFormat,
            ApiErrorMapper.mapEdgeErrorBody(400, """{"error":{"code":"INVALID_IMAGE_FORMAT","message":"bad"}}"""),
        )
        assertEquals(
            AppError.FileTooLarge,
            ApiErrorMapper.mapEdgeErrorBody(413, """{"error":{"code":"FILE_TOO_LARGE","message":"big"}}"""),
        )
        assertEquals(AppError.RateLimited, ApiErrorMapper.mapEdgeErrorBody(429, null))
        assertEquals(AppError.Unauthorized, ApiErrorMapper.mapEdgeErrorBody(401, null))
    }
}
