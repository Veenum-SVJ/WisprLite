package com.edib.openwhispr

import org.junit.Assert.*
import org.junit.Test

class PendingDictationPolicyTest {
    @Test fun `pending audio expires after seven days`() {
        val now = 20L * RetentionPolicy.DAY_MILLIS
        assertFalse(PendingDictationPolicy.expired(now - 7L * RetentionPolicy.DAY_MILLIS + 1, now))
        assertTrue(PendingDictationPolicy.expired(now - 7L * RetentionPolicy.DAY_MILLIS, now))
    }

    @Test fun `active lease cannot be stolen but expired lease can`() {
        assertFalse(PendingDictationPolicy.canClaim(PendingState.RETRYING, 2_000L, 1_999L))
        assertTrue(PendingDictationPolicy.canClaim(PendingState.RETRYING, 2_000L, 2_000L))
        assertTrue(PendingDictationPolicy.canClaim(PendingState.PENDING, 0L, 1L))
    }
}
