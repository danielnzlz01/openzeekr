package com.openzeekr.app.resilience

import com.openzeekr.app.remote.CallResult
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CloudCommandChainTest {

    @Test
    fun isTransientBusyError_matchesTboxBusyAndSettlingMessages() {
        assertTrue(CloudCommandChain.isTransientBusyError("037005: command already in progress"))
        assertTrue(CloudCommandChain.isTransientBusyError("Vehicle is busy, please try again"))
        assertTrue(CloudCommandChain.isTransientBusyError("Vehicle must be locked before arming sentry"))
        assertTrue(CloudCommandChain.isTransientBusyError("Operation executing"))
        assertFalse(CloudCommandChain.isTransientBusyError("HTTP 401 Unauthorized"))
        assertFalse(CloudCommandChain.isTransientBusyError("Feature unavailable in region"))
        assertFalse(CloudCommandChain.isTransientBusyError(""))
        assertFalse(CloudCommandChain.isTransientBusyError(null))
    }

    @Test
    fun sendSerialized_retriesBusyErrorAndStopsOnPermanentError() = runBlocking {
        val attempts = AtomicInteger(0)
        val okRes = CloudCommandChain.sendSerialized(
            label = "TEST_BUSY",
            minGapMs = 0L,
            maxRetries = 2,
            retryDelaysMs = longArrayOf(5L, 5L),
        ) {
            if (attempts.incrementAndGet() == 1) {
                CallResult.Err("037005: previous command in progress")
            } else {
                CallResult.Ok("done")
            }
        }
        assertTrue(okRes is CallResult.Ok)
        assertEquals(2, attempts.get())

        val permAttempts = AtomicInteger(0)
        val permRes = CloudCommandChain.sendSerialized(
            label = "TEST_PERM",
            minGapMs = 0L,
            maxRetries = 2,
            retryDelaysMs = longArrayOf(5L, 5L),
        ) {
            permAttempts.incrementAndGet()
            CallResult.Err("Invalid token")
        }
        assertTrue(permRes is CallResult.Err)
        assertEquals(1, permAttempts.get())
    }

    @Test
    fun sendSerialized_enforcesSequentialMutexExecutionAcrossConcurrentCallers() = runBlocking {
        val events = mutableListOf<String>()
        val first = async {
            CloudCommandChain.sendSerialized("A", minGapMs = 0L, retryDelaysMs = longArrayOf(1L)) {
                events += "A-start"
                delay(40L)
                events += "A-end"
                CallResult.Ok(Unit)
            }
        }
        delay(10L)
        val second = async {
            CloudCommandChain.sendSerialized("B", minGapMs = 20L, retryDelaysMs = longArrayOf(1L)) {
                events += "B-start"
                events += "B-end"
                CallResult.Ok(Unit)
            }
        }
        first.await()
        second.await()
        assertEquals(listOf("A-start", "A-end", "B-start", "B-end"), events)
    }
}
