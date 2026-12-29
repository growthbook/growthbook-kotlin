package com.sdk.growthbook.tests

import com.sdk.growthbook.features.FetchResult
import com.sdk.growthbook.features.NetworkRound
import com.sdk.growthbook.utils.GBError
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkRoundTest {

    private val reported = mutableListOf<GBError>()
    private var superseded = false

    private val round = NetworkRound(
        generation = 0,
        isSuperseded = { superseded },
        reportFailure = { reported += it },
    )

    private fun error(message: String) = GBError(Exception(message))

    @Test
    fun aFailureIsReportedOnce() {
        assertEquals(FetchResult.Failed, round.fail(error("network error")))
        assertEquals(FetchResult.Failed, round.fail(error("late callback")))

        assertEquals(1, reported.size)
        assertEquals("network error", reported.single().errorMessage)
    }

    @Test
    fun aFailureAfterASuccessIsNotReported() {
        round.onSucceeded()

        assertEquals(FetchResult.Failed, round.fail(error("late callback")))
        assertTrue(reported.isEmpty())
    }

    @Test
    fun aSupersededRoundReportsNothing() = runTest {
        superseded = true

        assertEquals(FetchResult.Superseded, round.fail(error("network error")))
        assertEquals(FetchResult.Superseded, round.timedOut(error("timeout")))
        assertTrue(reported.isEmpty())
    }

    @Test
    fun aTimeoutWithNoCallbackIsReportedAsAFailure() = runTest {
        assertEquals(FetchResult.Failed, round.timedOut(error("timeout")))

        assertEquals("timeout", reported.single().errorMessage)
    }

    @Test
    fun aTimeoutAfterAReportedFailureIsNotReportedAgain() = runTest {
        round.fail(error("network error"))

        assertEquals(FetchResult.Failed, round.timedOut(error("timeout")))
        assertEquals(1, reported.size)
    }

    @Test
    fun aTimeoutAfterASuccessWaitsForTheApply() = runTest {
        round.onSucceeded()

        val result = async { round.timedOut(error("timeout")) }
        runCurrent()
        assertFalse(result.isCompleted, "Must wait until the payload is applied")

        round.onApplied(FetchResult.Success)

        assertEquals(FetchResult.Success, result.await())
        assertTrue(reported.isEmpty(), "A success still applying is not a timeout")
    }
}
