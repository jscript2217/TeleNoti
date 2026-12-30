package com.example.telegramalramrelay

import com.example.telegramalramrelay.util.ListenerReconnectPolicy
import com.example.telegramalramrelay.util.ReconnectAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun decideAction_autoModeOnlyRequestsRebindAndStopsAfterMaxAttempts() {
        val policy = ListenerReconnectPolicy()

        assertTrue(policy.hasMoreAutoAttempts(0))
        assertTrue(policy.hasMoreAutoAttempts(1))
        assertTrue(policy.hasMoreAutoAttempts(2))
        assertFalse(policy.hasMoreAutoAttempts(3))
        assertFalse(policy.hasMoreAutoAttempts(10))

        // Attempt 1 (failures = 0) -> REQUEST_REBIND_ONLY (never component toggle)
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

        // Too soon after attempt 1 (required backoff for failures=1 is 60_000L) -> NONE
        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 50_000L,
                lastAttemptMillis = 10_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 1
            )
        )

        // Attempt 2 after 60s -> STILL REQUEST_REBIND_ONLY
        assertEquals(
            ReconnectAction.REQUEST_REBIND_ONLY,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 70_000L,
                lastAttemptMillis = 10_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 1
            )
        )

        // Attempt 3 after 300s -> STILL REQUEST_REBIND_ONLY
        assertEquals(
            ReconnectAction.REQUEST_REBIND_ONLY,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 370_000L,
                lastAttemptMillis = 70_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 2
            )
        )

        // After maxAutoAttempts (3) -> NONE even after waiting long time
        assertEquals(
            ReconnectAction.NONE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = false,
                nowMillis = 10_000_000L,
                lastAttemptMillis = 370_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 3
            )
        )
    }

    @Test
    fun decideAction_manualForceTogglesWithDebounce() {
        val policy = ListenerReconnectPolicy(manualToggleDebounceMs = 2_000L)

        // First manual force -> toggles component immediately even after max auto attempts
        assertEquals(
            ReconnectAction.REQUEST_REBIND_AND_TOGGLE,
            policy.decideAction(
                isConnected = false,
                hasAccess = true,
                force = true,
                nowMillis = 10_000L,
                lastAttemptMillis = 9_000L,
                lastToggleMillis = 0L,
                consecutiveFailures = 3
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
                consecutiveFailures = 4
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
                consecutiveFailures = 5
            )
        )
    }

    @Test
    fun nextAutoDelayMs_followsBackoffScheduleAndClamps() {
        val policy = ListenerReconnectPolicy()

        assertEquals(15_000L, policy.nextAutoDelayMs(-1))
        assertEquals(15_000L, policy.nextAutoDelayMs(0))
        assertEquals(60_000L, policy.nextAutoDelayMs(1))
        assertEquals(300_000L, policy.nextAutoDelayMs(2))
        assertEquals(300_000L, policy.nextAutoDelayMs(10))
    }
}
