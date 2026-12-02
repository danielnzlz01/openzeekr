package com.openzeekr.app.resilience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudRetryPolicyTest {

    @Test
    fun `classifies offline queue timeout and network failures as transient`() {
        assertTrue(CloudRetryPolicy.isTransient("088028: vehicle command queue full / offline"))
        assertTrue(CloudRetryPolicy.isTransient("SocketTimeoutException: timeout"))
        assertTrue(CloudRetryPolicy.isTransient("Unable to resolve host api.zeekrlife.com"))
        assertTrue(CloudRetryPolicy.isTransient("HTTP 503 Service Unavailable"))
        assertTrue(CloudRetryPolicy.isTransient(""))
        assertTrue(CloudRetryPolicy.isTransient(null))
    }

    @Test
    fun `classifies auth unlocked and unsupported errors as permanent`() {
        assertFalse(CloudRetryPolicy.isTransient("079020: Invalid token"))
        assertFalse(CloudRetryPolicy.isTransient("HTTP 401 Unauthorized"))
        assertFalse(CloudRetryPolicy.isTransient("HTTP 400 Bad Request"))
        assertFalse(CloudRetryPolicy.isTransient("HTTP 404 Not Found"))
        assertFalse(CloudRetryPolicy.isTransient("Token expired"))
        assertFalse(CloudRetryPolicy.isTransient("Not signed in"))
        assertFalse(CloudRetryPolicy.isTransient("Vehicle is not locked"))
        assertTrue(CloudRetryPolicy.isTransient("Vehicle is not locked", requireLocked = false))
        assertFalse(CloudRetryPolicy.isTransient("Feature unavailable in region"))
    }

    @Test
    fun `nextDelaySeconds walks bounded schedule and stops at end`() {
        val schedule = CloudRetryPolicy.SUNSHADE_BACKOFF_SEC // 30, 90, 180
        assertEquals(30, CloudRetryPolicy.nextDelaySeconds(0, schedule))
        assertEquals(90, CloudRetryPolicy.nextDelaySeconds(1, schedule))
        assertEquals(180, CloudRetryPolicy.nextDelaySeconds(2, schedule))
        assertNull(CloudRetryPolicy.nextDelaySeconds(3, schedule))
    }
}
