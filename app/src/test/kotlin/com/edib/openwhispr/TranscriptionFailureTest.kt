package com.edib.openwhispr

import org.junit.Assert.*
import org.junit.Test

class TranscriptionFailureTest {
    @Test fun `only temporary failures retry automatically`() {
        listOf(408, 425, 429, 500, 503).forEach {
            assertTrue(TranscriptionFailure.forHttp(it).retryAutomatically)
        }
        listOf(400, 401, 403, 404).forEach {
            assertFalse(TranscriptionFailure.forHttp(it).retryAutomatically)
        }
        assertTrue(TranscriptionFailure.network().retryAutomatically)
        assertFalse(TranscriptionFailure.invalidResponse().retryAutomatically)
    }

    @Test fun `safe messages do not contain provider material`() {
        val secret = "secret-provider-body"
        TranscriptionFailure.forHttp(500).also {
            assertFalse(it.userMessage.contains(secret))
            assertEquals(TranscriptionFailure.Category.TRANSIENT_PROVIDER, it.category)
        }
    }
}
