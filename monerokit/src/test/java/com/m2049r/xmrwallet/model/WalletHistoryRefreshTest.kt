package com.m2049r.xmrwallet.model

import com.piratecash.monero.MoneroNative
import io.mockk.every
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WalletHistoryRefreshTest {
    private val executor = Executors.newCachedThreadPool()

    @Before
    fun setUp() {
        // Wallet's static initializer loads libmonerujo.
        mockkStatic(MoneroNative::class)
        every { MoneroNative.load() } just runs
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
        assertTrue(executor.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        unmockkStatic(MoneroNative::class)
    }

    @Test
    fun refreshNativeExclusive_concurrentCalls_runOneAtATime() {
        val wallet = Wallet(0)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val first = executor.submit {
            wallet.refreshNativeExclusive {
                firstEntered.countDown()
                releaseFirst.await()
            }
        }
        assertTrue(firstEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        val secondThread = AtomicReference<Thread>()
        val secondRan = AtomicBoolean()
        val second = executor.submit {
            secondThread.set(Thread.currentThread())
            wallet.refreshNativeExclusive { secondRan.set(true) }
        }
        try {
            assertTrue(awaitBlocked(secondThread))
            assertFalse(secondRan.get())
        } finally {
            releaseFirst.countDown()
        }
        first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertTrue(secondRan.get())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
    }
}
