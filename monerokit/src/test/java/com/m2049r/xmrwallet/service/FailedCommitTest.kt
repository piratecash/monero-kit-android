package com.m2049r.xmrwallet.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FailedCommitTest {
    private val lookups = mutableListOf<String>()

    private suspend fun failureOf(
        parts: List<String>,
        left: List<String>,
        error: String,
        isKnown: suspend (String) -> Boolean = { false },
    ): Throwable? = try {
        ensureDelivered(parts, left, error) {
            lookups += it
            isKnown(it)
        }
        null
    } catch (e: Exception) {
        e
    }

    private fun assertUnconfirmed(txId: String, failure: Throwable?) {
        assertTrue("$failure", failure is MoneroBroadcastUnconfirmedException)
        assertEquals(txId, (failure as MoneroBroadcastUnconfirmedException).txId)
    }

    private fun TestScope.assertWaited(range: LongRange) =
        assertTrue("waited $currentTime ms", currentTime in range)

    @Test
    fun ensureDelivered_answerLostAndDaemonHasIt_passes() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), NO_CONNECTION) { lookups.size == 3 }

        assertEquals(null, failure)
        assertEquals(listOf("a", "a", "a"), lookups)
    }

    @Test
    fun ensureDelivered_answerLostAndDaemonLacksIt_isUnconfirmed() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), NO_CONNECTION)

        assertUnconfirmed("a", failure)
        assertWaited(14_000L..16_000L)
    }

    @Test
    fun ensureDelivered_lookupNeverAnswers_isUnconfirmedInTime() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), NO_CONNECTION) { awaitCancellation() }

        assertUnconfirmed("a", failure)
        assertWaited(14_000L..16_000L)
    }

    @Test
    fun ensureDelivered_daemonRefused_failsAtOnceWithItsWords() = runTest {
        for (refusal in listOf(REJECTED, BUSY)) {
            val failure = failureOf(listOf("a"), listOf("a"), refusal)

            assertTrue("$failure", failure is IllegalStateException)
            assertEquals("Transaction commit failed: $refusal", failure?.message)
        }
        assertEquals(listOf("a", "a"), lookups)
        assertWaited(0L..0L)
    }

    @Test
    fun ensureDelivered_refusedAndLookupNeverAnswers_failsWithinItsLimit() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), BUSY) { awaitCancellation() }

        assertTrue("$failure", failure is IllegalStateException)
        assertWaited(5_000L..5_000L)
    }

    @Test
    fun ensureDelivered_answerLostAndFirstLookupHangs_looksAgain() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), NO_CONNECTION) {
            if (lookups.size == 1) awaitCancellation() else true
        }

        assertEquals(null, failure)
    }

    @Test
    fun ensureDelivered_lookupThrows_isUnconfirmed() = runTest {
        val failure = failureOf(listOf("a"), listOf("a"), NO_CONNECTION) { error("no daemon") }

        assertUnconfirmed("a", failure)
    }

    @Test
    fun ensureDelivered_refusedThoughDaemonHasIt_passes() = runTest {
        assertEquals(null, failureOf(listOf("a"), listOf("a"), REJECTED) { true })
    }

    @Test
    fun ensureDelivered_nothingLeft_passesWithoutLookup() = runTest {
        assertEquals(null, failureOf(listOf("a", "b"), emptyList(), NO_CONNECTION))
        assertEquals(emptyList<String>(), lookups)
    }

    @Test
    fun ensureDelivered_partTakenAndNextLost_asksOnlyAboutTheLostOne() = runTest {
        val failure = failureOf(listOf("a", "b", "c"), listOf("a", "b"), NO_CONNECTION)

        assertUnconfirmed("b", failure)
        assertEquals(setOf("b"), lookups.toSet())
    }

    @Test
    fun ensureDelivered_partTakenAndNextRefused_isUnconfirmed() = runTest {
        val failure = failureOf(listOf("a", "b"), listOf("a"), REJECTED)

        assertUnconfirmed("a", failure)
    }

    @Test
    fun ensureDelivered_lostPartFoundButOthersNeverLeft_isUnconfirmed() = runTest {
        val failure = failureOf(listOf("a", "b"), listOf("a", "b"), NO_CONNECTION) { true }

        assertUnconfirmed("b", failure)
    }

    private companion object {
        const val NO_CONNECTION = "no connection to daemon. Please make sure daemon is running."
        const val REJECTED = "transaction <a> was rejected by daemon with status: Failed. Reason: double spend"
        const val BUSY = "daemon is busy. Please try again later."
    }
}
