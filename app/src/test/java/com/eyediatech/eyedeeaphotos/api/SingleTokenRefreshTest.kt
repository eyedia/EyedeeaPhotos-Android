package com.eyediatech.eyedeeaphotos.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SingleTokenRefreshTest {
    @Volatile
    private var token: String? = "old"

    @Test
    fun parallelRequestsRenewTheSignInOnce() {
        val renewals = AtomicInteger()
        val gate = SingleTokenRefresh({ token }, {
            renewals.incrementAndGet()
            Thread.sleep(50)
            token = "new"
            true
        })
        val pool = Executors.newFixedThreadPool(3)
        val ready = CountDownLatch(3)
        val results = (1..3).map {
            pool.submit(Callable {
                ready.countDown()
                ready.await()
                gate.refreshIfStillCurrent("old")
            })
        }
        results.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
        pool.shutdown()
        assertEquals(1, renewals.get())
    }

    @Test
    fun signedOutUserIsNotRenewed() {
        token = null
        val gate = SingleTokenRefresh({ token }, { throw AssertionError("must not refresh") })
        assertFalse(gate.refreshIfStillCurrent("old"))
    }

    @Test
    fun failedRenewalCanBeTriedAgain() {
        val attempts = AtomicInteger()
        val gate = SingleTokenRefresh({ token }, { attempts.incrementAndGet() == 2 })
        assertFalse(gate.refreshIfStillCurrent("old"))
        assertTrue(gate.refreshIfStillCurrent("old"))
    }
}
