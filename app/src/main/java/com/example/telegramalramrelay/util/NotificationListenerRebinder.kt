package com.example.telegramalramrelay.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import com.example.telegramalramrelay.NotificationListenerServiceImpl

enum class ReconnectAction {
    NONE,
    REQUEST_REBIND_ONLY,
    REQUEST_REBIND_AND_TOGGLE
}

class ListenerReconnectPolicy(
    private val autoBackoffScheduleMs: LongArray = longArrayOf(5_000L, 15_000L, 60_000L, 300_000L),
    private val minComponentToggleIntervalMs: Long = 30_000L,
    private val manualToggleDebounceMs: Long = 2_000L
) {
    fun decideAction(
        isConnected: Boolean,
        hasAccess: Boolean,
        force: Boolean,
        nowMillis: Long,
        lastAttemptMillis: Long,
        lastToggleMillis: Long,
        consecutiveFailures: Int
    ): ReconnectAction {
        if (isConnected || !hasAccess) return ReconnectAction.NONE

        if (force) {
            return if (
                lastToggleMillis == 0L ||
                nowMillis < lastToggleMillis ||
                nowMillis - lastToggleMillis >= manualToggleDebounceMs
            ) {
                ReconnectAction.REQUEST_REBIND_AND_TOGGLE
            } else {
                ReconnectAction.REQUEST_REBIND_ONLY
            }
        }

        val requiredInterval = nextAutoDelayMs(consecutiveFailures)
        if (
            lastAttemptMillis > 0L &&
            nowMillis >= lastAttemptMillis &&
            nowMillis - lastAttemptMillis < requiredInterval
        ) {
            return ReconnectAction.NONE
        }

        if (consecutiveFailures <= 0) {
            return ReconnectAction.REQUEST_REBIND_ONLY
        }

        return if (
            lastToggleMillis == 0L ||
            nowMillis < lastToggleMillis ||
            nowMillis - lastToggleMillis >= minComponentToggleIntervalMs
        ) {
            ReconnectAction.REQUEST_REBIND_AND_TOGGLE
        } else {
            ReconnectAction.REQUEST_REBIND_ONLY
        }
    }

    fun nextAutoDelayMs(consecutiveFailures: Int): Long {
        if (autoBackoffScheduleMs.isEmpty()) return 5_000L
        return autoBackoffScheduleMs[consecutiveFailures.coerceIn(0, autoBackoffScheduleMs.lastIndex)]
    }
}

object NotificationListenerRebinder {
    private val lock = Any()
    private val policy = ListenerReconnectPolicy()

    private var lastAttemptMillis: Long = 0L
    private var lastToggleMillis: Long = 0L
    private var consecutiveFailures: Int = 0

    fun hasNotificationAccess(context: Context): Boolean {
        return try {
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        } catch (_: Exception) {
            try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    "enabled_notification_listeners"
                ) ?: ""
                enabled.contains(context.packageName)
            } catch (_: Exception) {
                false
            }
        }
    }

    fun ensureComponentEnabled(context: Context) {
        try {
            val appCtx = context.applicationContext
            val pm = appCtx.packageManager
            val component = ComponentName(appCtx, NotificationListenerServiceImpl::class.java)
            if (pm.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
        } catch (_: Exception) {}
    }

    fun resetState() {
        synchronized(lock) {
            consecutiveFailures = 0
            lastAttemptMillis = 0L
            lastToggleMillis = 0L
        }
    }

    fun nextAutoDelayMs(): Long {
        synchronized(lock) {
            return policy.nextAutoDelayMs(consecutiveFailures)
        }
    }

    fun attemptReconnect(context: Context, force: Boolean = false): ReconnectAction {
        val appCtx = context.applicationContext
        val isConnected = NotificationListenerServiceImpl.isConnected.value
        val hasAccess = hasNotificationAccess(appCtx)
        val now = System.currentTimeMillis()

        val action = synchronized(lock) {
            val decided = policy.decideAction(
                isConnected = isConnected,
                hasAccess = hasAccess,
                force = force,
                nowMillis = now,
                lastAttemptMillis = lastAttemptMillis,
                lastToggleMillis = lastToggleMillis,
                consecutiveFailures = consecutiveFailures
            )
            if (decided != ReconnectAction.NONE) {
                lastAttemptMillis = now
                consecutiveFailures++
                if (decided == ReconnectAction.REQUEST_REBIND_AND_TOGGLE) {
                    lastToggleMillis = now
                }
            }
            decided
        }

        if (action == ReconnectAction.NONE) return ReconnectAction.NONE

        val pm = appCtx.packageManager
        val component = ComponentName(appCtx, NotificationListenerServiceImpl::class.java)

        if (action == ReconnectAction.REQUEST_REBIND_AND_TOGGLE) {
            try {
                pm.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (_: Exception) {
            } finally {
                try {
                    pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                    )
                } catch (_: Exception) {}
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                NotificationListenerService.requestRebind(component)
            } catch (_: Exception) {}
        }

        return action
    }
}
