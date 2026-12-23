package com.example.telegramalramrelay

import com.example.telegramalramrelay.util.ListenerReconnectPolicy
import com.example.telegramalramrelay.util.ReconnectAction
import org.junit.Assert.assertEquals
import org.junit.Test

class ListenerReconnectPolicyTest {

    @Test
    fun decideAction_returnsNoneWhenConnectedOrMissingAccess() {
        val policy = ListenerReconnectPolicy()

        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = true,
                hasAccess = true,
                force = false,
                nowMillis = 10_000L,
                lastAttemptMillis = 0L,
                lastToggleMillis = 0L,
                consecutiveFailures = 0
            )
        )
        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = true,
                hasAccess = true,
                force = true,
                nowMillis = 10_000L,
                lastAttemptMillis = 0L,
                lastToggleMillis = 0L,
                consecutiveFailures = 3
            )
        )
        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = false,
                hasAccess = false,
                force = true,
                nowMillis = 10_000L,
                lastAttemptMillis = 0L,
                lastToggleMillis = 0L,
                consecutiveFailures = 0
            )
        )
    }

    @Test
    fun decideAction_firstAutoAttemptRequestsRebindOnlyAndSecondEscalatesToToggle() {
        val policy = ListenerReconnectPolicy()

        // First automatic attempt -> REQUEST_REBIND_ONLY
        assertEquals(
            ReconnectAction.REQUEST_REBIND_ONLY,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 10_000L,
                lastAttemptMillis = 0L,
                lastToggleMillis = 0L,
                consecutiveFailures = 0
            )
        )

        // Too soon after first failure (required backoff = 15_000L) -> NONE
        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 20_000L,
                lastAttemptMillis = 10_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 1
            )
        )

        // After 15s backoff expires -> escalates to REQUEST_REBIND_AND_TOGGLE
        assertEquals(
            ReconnectAction.REQUEST_REBIND_AND_TOGGLE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 25_000L,
                lastAttemptMillis = 10_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 1
            )
        )

        // If toggle happened < 30s ago, subsequent auto attempt downgrades to REQUEST_REBIND_ONLY
        assertEquals(
            ReconnectAction.REQUEST_REBIND_ONLY,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 45_000L,
                lastAttemptMillis = 25_000L,
                lastToggleMillis = 25_000L,
                consecutiveFailures = 1
            )
        )
    }

    @Test
    fun decideAction_manualForceTogglesWithDebounce() {
        val policy = ListenerReconnectPolicy(manualToggleDebounceMs = 2_000L)

        // First manual force -> toggles component immediately
        assertEquals(
            ReconnectAction.REQUEST_REBIND_AND_TOGGLE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = true,
                nowMillis = 10_000L,
                lastAttemptMillis = 9_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 1
            )
        )

        // Rapid double-tap within 2s -> rebind only without hammering component toggle
        assertEquals(
            ReconnectAction.REQUEST_REBIND_ONLY,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = true,
                nowMillis = 11_500L,
                lastAttemptMillis = 10_000L,
                lastToggleMillis = 10_000L,
                consecutiveFailures = 2
            )
        )

        // After 2s debounce window -> toggles again
        assertEquals(
            ReconnectAction.REQUEST_REBIND_AND_TOGGLE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = true,
                nowMillis = 12_000L,
                lastAttemptMillis = 11_500L,
                lastToggleMillis = 10_000L,
                consecutiveFailures = 3
            )
        )
    }

    @Test
    fun nextAutoDelayMs_followsBackoffScheduleAndClamps() {
        val policy = ListenerReconnectPolicy()

        assertEquals(5_000L, policy.nextAutoDelayMs(-1))
        assertEquals(5_000L, policy.nextAutoDelayMs(0))
        assertEquals(15_000L, policy.nextAutoDelayMs(1))
        assertEquals(60_000L, policy.nextAutoDelayMs(2))
        assertEquals(300_000L, policy.nextAutoDelayMs(3))
        assertEquals(300_000L, policy.nextAutoDelayMs(10))
    }
}
