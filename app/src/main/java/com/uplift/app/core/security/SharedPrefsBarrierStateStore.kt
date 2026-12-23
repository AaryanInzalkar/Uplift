package com.uplift.app.core.security

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [BarrierStateStore] backed by a dedicated private `SharedPreferences` file using
 * strictly synchronous `.commit()` writes (never async `.apply()`).
 */
@Singleton
class SharedPrefsBarrierStateStore @Inject constructor(
    @ApplicationContext context: Context,
) : BarrierStateStore {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override var isCleanupInProgress: Boolean
        get() = prefs.getBoolean(KEY_CLEANUP_IN_PROGRESS, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CLEANUP_IN_PROGRESS, value).commit()
        }

    override var lastActiveUserId: String?
        get() = prefs.getString(KEY_LAST_ACTIVE_USER_ID, null)
        set(value) {
            prefs.edit().putString(KEY_LAST_ACTIVE_USER_ID, value).commit()
        }

    override var failedStageName: String?
        get() = prefs.getString(KEY_FAILED_STAGE, null)
        set(value) {
            prefs.edit().putString(KEY_FAILED_STAGE, value).commit()
        }

    override fun commitState(
        cleanupInProgress: Boolean,
        lastActiveUserId: String?,
        failedStageName: String?,
    ): Boolean = prefs.edit()
        .putBoolean(KEY_CLEANUP_IN_PROGRESS, cleanupInProgress)
        .apply {
            if (lastActiveUserId != null) {
                putString(KEY_LAST_ACTIVE_USER_ID, lastActiveUserId)
            } else {
                remove(KEY_LAST_ACTIVE_USER_ID)
            }
            if (failedStageName != null) {
                putString(KEY_FAILED_STAGE, failedStageName)
            } else {
                remove(KEY_FAILED_STAGE)
            }
        }
        .commit()

    companion object {
        const val PREFS_NAME = "uplift_account_barrier"
        private const val KEY_CLEANUP_IN_PROGRESS = "cleanup_in_progress"
        private const val KEY_LAST_ACTIVE_USER_ID = "last_active_user_id"
        private const val KEY_FAILED_STAGE = "failed_stage"
    }
}
