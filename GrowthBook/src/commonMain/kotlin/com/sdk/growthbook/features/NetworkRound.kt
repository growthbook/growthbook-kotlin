@file:OptIn(ExperimentalAtomicApi::class)

package com.sdk.growthbook.features

import com.sdk.growthbook.utils.GBError
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Bookkeeping for one network round in [FeaturesViewModel]: decides who reports the round's outcome,
 * and lets the timeout ([timedOut]) wait for a payload that is still being applied.
 *
 * It holds the mechanics only. What makes a round superseded and how a failure is reported depend on
 * SDK state (remote-eval generations, the stale-if-error fallback, the delegate), so the view model
 * passes those in.
 *
 * Rules:
 * - A round reports at most one failure. Once a success/304 callback has arrived or a failure has been
 *   reported, later failures (a callback after a timeout, a timeout during an apply) are dropped.
 * - A failure of a superseded round is never reported; [fail] returns [FetchResult.Superseded].
 *
 * @param generation the remote-eval generation this round belongs to (0 for a GET round).
 * @param isSuperseded whether a newer round makes this round's failure irrelevant.
 * @param reportFailure reports the round's failure to the SDK; called at most once.
 */
internal class NetworkRound(
    val generation: Long,
    private val isSuperseded: () -> Boolean,
    private val reportFailure: (GBError) -> Unit,
) {
    // Set once the outcome has been claimed — by a success/304 callback, or by the first reported
    // failure (callback, synchronous throw or timeout). Later failures are dropped.
    private val settled = AtomicBoolean(false)
    private val succeeded = AtomicBoolean(false)
    private val applied = CompletableDeferred<FetchResult>()

    /** A success or 304 callback arrived; call before its payload is applied. */
    fun onSucceeded() {
        // `succeeded` before `settled`: a timeout that loses the claim on `settled` to this success
        // is then guaranteed to see `succeeded` and wait for the apply (see [timedOut]).
        succeeded.store(true)
        settled.store(true)
    }

    /** The payload of a successful callback has been applied (or declined as superseded). */
    fun onApplied(result: FetchResult) {
        applied.complete(result)
    }

    /**
     * The timeout fired before the round's continuation was resumed.
     *
     * If a success or 304 has already arrived, this is not a timeout: it waits for the payload to be
     * applied and returns that result, however long the apply takes. Otherwise the round is reported
     * as failed, unless it is superseded or a failure was already reported. A success that arrives
     * concurrently and wins the claim is waited for as well, so the round never comes back as
     * [FetchResult.Failed] while its payload is being applied.
     */
    suspend fun timedOut(error: GBError): FetchResult {
        if (succeeded.load()) return applied.await()
        if (isSuperseded()) return FetchResult.Superseded
        if (settled.compareAndSet(expectedValue = false, newValue = true)) {
            reportFailure(error)
            return FetchResult.Failed
        }
        // Lost the claim: either to a success (wait for its apply) or to an earlier failure.
        return if (succeeded.load()) applied.await() else FetchResult.Failed
    }

    /**
     * Reports a failed round unless it is superseded or already settled.
     *
     * @return [FetchResult.Superseded] when a newer round makes the failure irrelevant, otherwise
     *   [FetchResult.Failed] (whether this call reported it or an earlier one already had).
     */
    fun fail(error: GBError): FetchResult {
        if (isSuperseded()) return FetchResult.Superseded
        if (settled.compareAndSet(expectedValue = false, newValue = true)) reportFailure(error)
        return FetchResult.Failed
    }
}
