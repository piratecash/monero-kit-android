package com.m2049r.xmrwallet.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** The transfer was handed to the daemon, but whether [txId] is out is unknown: never send it again. */
class MoneroBroadcastUnconfirmedException(val txId: String, cause: Throwable) :
    Exception("Broadcast unconfirmed", cause)

/**
 * Returns if the whole transfer is out although its commit failed, throws otherwise.
 *
 * The core submits [parts] from the last one, drops each one the daemon took and stops at the first failure:
 * in [left] only the last one may be out, those before it never left the device.
 */
internal suspend fun ensureDelivered(
    parts: List<String>,
    left: List<String>,
    error: String?,
    isKnown: suspend (String) -> Boolean,
) {
    val failed = left.lastOrNull() ?: return
    val refused = isRefusal(error)
    val delivered = if (refused) lookUp(failed, isKnown) else awaitKnown(failed, isKnown)
    if (delivered && left.size == 1) return

    val failure = IllegalStateException("Transaction commit failed: $error")
    val nothingIsOut = refused && !delivered && left.size == parts.size
    throw if (nothingIsOut) failure else MoneroBroadcastUnconfirmedException(failed, failure)
}

private suspend fun awaitKnown(txId: String, isKnown: suspend (String) -> Boolean): Boolean =
    withTimeoutOrNull(15.seconds) {
        while (!lookUp(txId, isKnown)) delay(1.seconds)
        true
    } == true

/** A lookup that fails or hangs has not found the transaction. */
private suspend fun lookUp(txId: String, isKnown: suspend (String) -> Boolean): Boolean = try {
    withTimeoutOrNull(5.seconds) { isKnown(txId) } == true
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    false
}

/** The two answers of a daemon that did not take the transaction, in the words of the core's `commit`. */
private fun isRefusal(error: String?): Boolean =
    error != null && ("was rejected by daemon" in error || "daemon is busy" in error)
