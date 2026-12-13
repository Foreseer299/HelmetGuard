package com.helmet.guard

import com.helmet.guard.core.location.LocationRegistration
import com.helmet.guard.core.location.locationAgeMs
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocationClockBoundaryTest {
    @Test fun monotonicAgeTruncatesSubMillisButRejectsEvenOneNanosecondInFuture() {
        val fix = 123_456_789L
        assertEquals(0L, locationAgeMs(fix, fix + 999_999, 500, 1))
        assertEquals(30_000L, locationAgeMs(fix, fix + 30_000_999_999, 500, 1))
        assertEquals(300_001L, locationAgeMs(fix, fix + 300_001_000_000, 1, 1))
        assertNull(locationAgeMs(fix, fix - 1, 1, 2))
    }

    @Test fun wallClockFallbackCannotProduceNegativeAgeOnOverflow() {
        assertNull(locationAgeMs(0, 0, Long.MIN_VALUE, 1))
        assertEquals(0L, locationAgeMs(0, 1, 2, 2))
        assertEquals(1L, locationAgeMs(Long.MAX_VALUE - 1_000_000, Long.MAX_VALUE, 0, 0))
    }

    @Test fun cancellationFirstSkipsAllProvidersAndLateCallback() {
        val registration = LocationRegistration()
        assertTrue(registration.finish {})
        repeat(2) { registration.whileOpen { fail("registered after cancellation") } }
        registration.whileOpen { fail("late fix") }
        assertFalse(registration.finish { fail("double removal") })
    }

    @Test fun cancellationDuringRegistrationRemovesExactlyOnceAfterRequestReturns() {
        val registration = LocationRegistration()
        val events = mutableListOf<String>()
        val cancelling = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val cancellation = java.util.concurrent.FutureTask {
                cancelling.countDown()
                registration.finish { events += "remove" }
            }
            registration.whileOpen {
                assertTrue(Thread.holdsLock(registration))
                executor.execute(cancellation)
                assertTrue(cancelling.await(5, TimeUnit.SECONDS))
                events += "registered"
            }
            assertTrue(cancellation.get(5, TimeUnit.SECONDS))
            registration.whileOpen { events += "late callback" }
            assertFalse(registration.finish { events += "duplicate" })
            assertEquals(listOf("registered", "remove"), events)
        } finally {
            executor.shutdownNow()
        }
    }
}
