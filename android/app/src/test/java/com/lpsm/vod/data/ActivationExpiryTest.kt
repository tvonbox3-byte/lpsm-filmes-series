package com.lpsm.vod.data

import org.junit.Assert.*
import org.junit.Test

class ActivationExpiryTest {
    @Test fun expiry() {
        assertTrue(ActivationExpiry.valid("", 0))
        assertTrue(ActivationExpiry.valid("2027-01-01T00:00:00.000Z", 0))
        assertFalse(ActivationExpiry.valid("1970-01-01T00:00:00.000Z", 0))
        assertFalse(ActivationExpiry.valid("invalid", 0))
    }
}
