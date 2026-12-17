package com.sdk.growthbook.tests

import com.sdk.growthbook.GBSDKBuilder
import com.sdk.growthbook.features.FeaturesDataModel
import com.sdk.growthbook.features.FeaturesDataSource
import com.sdk.growthbook.features.FeaturesFlowDelegate
import com.sdk.growthbook.features.FeaturesViewModel
import com.sdk.growthbook.features.FetchResult
import com.sdk.growthbook.features.NETWORK_ROUND_TIMEOUT_MILLIS
import com.sdk.growthbook.model.GBContext
import com.sdk.growthbook.model.GBContextualBandit
import com.sdk.growthbook.model.GBDefinitionsOrigin
import com.sdk.growthbook.model.GBOptions
import com.sdk.growthbook.sandbox.CachingLayer
import com.sdk.growthbook.utils.GBError
import com.sdk.growthbook.utils.GBFeatures
import com.sdk.growthbook.utils.GBRemoteEvalParams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The network-round timeout on the fire-and-forget path behind fetchFeatures() — the fetch started
 * by initialize() — and how a round that already timed out handles a callback that arrives late.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FeaturesViewModelTimeoutTests {

    private val encryptionKey = "3tfeoyW0wlo47bDnbWDkxg=="
    private val gbContext = GBContext(
        "Key",
        enabled = true, attributes = HashMap(), forcedVariations = HashMap(),
        qaMode = false,
        trackingCallback = { _, _ -> },
        encryptionKey = null,
        remoteEval = false,
    )
    private val testGbOptions = GBOptions("https://example.com", null)

    /**
     * Accepts the first [silentCalls] requests (GET or remote-eval POST) without ever calling back on
     * its own — the test decides if and when a late callback arrives through the captured lambdas —
     * and answers every later request with [laterResponse].
     */
    private class SilentClient(
        private val silentCalls: Int = Int.MAX_VALUE,
        laterResponse: String = MockResponse.successResponse,
    ) : MockNetworkClient(laterResponse, null) {
        var onSuccess: ((String) -> Unit)? = null
        var onError: ((Throwable) -> Unit)? = null
        private var calls = 0

        private fun stayQuiet(onSuccess: (String) -> Unit, onError: (Throwable) -> Unit): Boolean {
            if (calls++ >= silentCalls) return false
            this.onSuccess = onSuccess
            this.onError = onError
            return true
        }

        override fun consumeGETRequestWithNotModified(
            request: String,
            onSuccess: (String) -> Unit,
            onError: (Throwable) -> Unit,
            onNotModified: (() -> Unit)
        ): Job =
            if (stayQuiet(onSuccess, onError)) Job()
            else super.consumeGETRequestWithNotModified(request, onSuccess, onError, onNotModified)

        override fun consumePOSTRequest(
            url: String,
            bodyParams: Map<String, Any>,
            onSuccess: (String) -> Unit,
            onError: (Throwable) -> Unit
        ) {
            if (!stayQuiet(onSuccess, onError)) super.consumePOSTRequest(url, bodyParams, onSuccess, onError)
        }
    }

    private class RecordingDelegate(
        private val payloadReadyDelayMillis: Long = 0,
    ) : FeaturesFlowDelegate {
        val failures = mutableListOf<GBError>()
        var networkPayloads = 0
        var stalePayloads = 0

        override fun payloadFetchedSuccessfully(
            features: GBFeatures?,
            savedGroups: JsonObject?,
            contextualBandits: Map<String, GBContextualBandit>?,
            isRemote: Boolean,
            definitionsSource: GBDefinitionsOrigin,
        ) {
            when (definitionsSource) {
                GBDefinitionsOrigin.Network -> networkPayloads++
                GBDefinitionsOrigin.Stale -> stalePayloads++
                else -> Unit
            }
        }

        override suspend fun onPayloadReady(model: FeaturesDataModel) {
            if (payloadReadyDelayMillis > 0) delay(payloadReadyDelayMillis)
        }

        override fun featuresFetchFailed(error: GBError, isRemote: Boolean) {
            failures += error
        }

        override fun savedGroupsFetchFailed(error: GBError, isRemote: Boolean) = Unit
        override fun featuresNotModified() = Unit
    }

    private fun buildViewModel(
        client: MockNetworkClient,
        scheduler: TestCoroutineScheduler,
        delegate: FeaturesFlowDelegate,
        cachingLayer: CachingLayer = MockCachingLayer(),
        cacheMaxAge: Long? = null,
        staleTtl: Long? = null,
        serveStaleOnError: Boolean = false,
        remoteEval: Boolean = false,
    ): FeaturesViewModel = FeaturesViewModel(
        delegate = delegate,
        dataSource = FeaturesDataSource(client, gbContext, testGbOptions),
        encryptionKey = encryptionKey,
        cachingEnabled = false,
        cachingLayer = cachingLayer,
        cacheMaxAge = cacheMaxAge,
        staleTtl = staleTtl,
        serveStaleOnError = serveStaleOnError,
        remoteEval = remoteEval,
        coroutineContext = UnconfinedTestDispatcher(scheduler),
    )

    @Test
    fun fetchFeaturesReportsFailureWhenTheDispatcherNeverCallsBack() = runTest {
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(SilentClient(), testScheduler, delegate)

        viewModel.fetchFeatures()
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS - 1)
        runCurrent()
        assertTrue(delegate.failures.isEmpty(), "Must not fail before the timeout")

        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, delegate.failures.size, "A silent dispatcher must end the round as a failure")
        viewModel.close()
    }

    @Test
    fun aFailureCallbackAfterTheTimeoutIsNotReportedTwice() = runTest {
        val client = SilentClient()
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(client, testScheduler, delegate)

        viewModel.fetchFeatures()
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()
        assertNotNull(client.onError).invoke(Exception("late network error"))

        assertEquals(1, delegate.failures.size, "One round must report at most one failure")
        viewModel.close()
    }

    @Test
    fun aFailureCallbackAfterAnAwaitRefreshTimeoutIsNotReportedTwice() = runTest {
        // The coalesced path (suspendFeature retries, polling, refreshCache) shares the same guard.
        val client = SilentClient()
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(client, testScheduler, delegate)

        viewModel.awaitRefresh()
        assertNotNull(client.onError).invoke(Exception("late network error"))

        assertEquals(1, delegate.failures.size, "One round must report at most one failure")
        viewModel.close()
    }

    @Test
    fun aSuccessCallbackAfterTheTimeoutIsStillApplied() = runTest {
        // A consumer that turned the dispatcher's own timeout off may get its payload after the SDK
        // bound: the genuine payload must still land, after the early failure report.
        val client = SilentClient()
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(client, testScheduler, delegate)

        viewModel.fetchFeatures()
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()
        assertNotNull(client.onSuccess).invoke(MockResponse.successResponse)
        runCurrent()

        assertEquals(1, delegate.failures.size)
        assertEquals(1, delegate.networkPayloads, "A late but genuine payload must be applied")
        viewModel.close()
    }

    @Test
    fun aSlowPayloadApplyIsNotReportedAsATimeout() = runTest {
        // The response arrives in time, but applying it (sticky-bucket refresh) outlasts the bound.
        // The round already has its outcome, so the timeout must not add a failure on top.
        val delegate = RecordingDelegate(payloadReadyDelayMillis = NETWORK_ROUND_TIMEOUT_MILLIS * 2)
        val viewModel = buildViewModel(
            MockNetworkClient(MockResponse.successResponse, null),
            testScheduler,
            delegate,
        )

        viewModel.fetchFeatures()
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS * 3)
        runCurrent()

        assertTrue(delegate.failures.isEmpty(), "A success still applying must not be reported as timed out")
        assertEquals(1, delegate.networkPayloads)
        viewModel.close()
    }

    @Test
    fun anAwaitRefreshWhosePayloadApplySlowlyReturnsItsRealResult() = runTest {
        // The timeout bounds only the wait for a callback: a payload that arrived in time but takes
        // longer than the bound to apply is a success, not a failed round.
        val delegate = RecordingDelegate(payloadReadyDelayMillis = NETWORK_ROUND_TIMEOUT_MILLIS * 2)
        val viewModel = buildViewModel(
            MockNetworkClient(MockResponse.successResponse, null),
            testScheduler,
            delegate,
        )

        assertEquals(FetchResult.Success, viewModel.awaitRefresh())
        assertTrue(delegate.failures.isEmpty())
        viewModel.close()
    }

    @Test
    fun aTimedOutGetRoundIsNotReportedAfterANewerRoundSucceeded() = runTest {
        // initialize()'s GET hangs; a later refresh succeeds. The first round's timeout must not mark
        // the SDK as failed after fresh features have already been applied.
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(SilentClient(silentCalls = 1), testScheduler, delegate)

        viewModel.fetchFeatures()
        assertEquals(FetchResult.Success, viewModel.awaitRefresh())
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()

        assertEquals(1, delegate.networkPayloads)
        assertTrue(delegate.failures.isEmpty(), "A superseded round's timeout must not be reported")
        viewModel.close()
    }

    @Test
    fun aFailureCallbackOfAGetRoundIsNotReportedAfterANewerRoundSucceeded() = runTest {
        // Not only a timeout: an older GET that fails after a newer one delivered must stay quiet too.
        val client = SilentClient(silentCalls = 1)
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(client, testScheduler, delegate)

        viewModel.fetchFeatures()
        assertEquals(FetchResult.Success, viewModel.awaitRefresh())
        assertNotNull(client.onError).invoke(Exception("late network error"))

        assertEquals(1, delegate.networkPayloads)
        assertTrue(delegate.failures.isEmpty(), "A superseded round's failure must not be reported")
        viewModel.close()
    }

    @Test
    fun anUndecodableResponseDoesNotSupersedeAnotherRound() = runTest {
        // A 200 whose body cannot be used delivered nothing: the hanging initialize() round still
        // times out normally and serves its stale-if-error fallback.
        val fiftyHoursAgo = Clock.System.now().toEpochMilliseconds() - (50 * 60 * 60 * 1000L)
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(
            SilentClient(silentCalls = 1, laterResponse = "{}"), testScheduler, delegate,
            cachingLayer = MockCachingLayer.fromApiResponse(MockResponse.successResponse, cachedAt = fiftyHoursAgo),
            cacheMaxAge = 48 * 60 * 60 * 1000L,
            staleTtl = 60 * 60 * 1000L,
            serveStaleOnError = true,
        )

        viewModel.fetchFeatures()
        viewModel.awaitRefresh()
        assertEquals(1, delegate.failures.size, "The empty payload is reported as a failure")
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()

        assertEquals(1, delegate.stalePayloads, "The first round's stale fallback must still be served")
        viewModel.close()
    }

    @Test
    fun aTimedOutRemoteEvalRoundIsNotReportedAfterANewerGenerationSucceeded() = runTest {
        // setAttributes(A) hangs, setAttributes(B) succeeds: A's timeout belongs to a stale generation.
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(SilentClient(silentCalls = 1), testScheduler, delegate, remoteEval = true)
        val payload = GBRemoteEvalParams(emptyMap(), emptyMap(), emptyMap())

        viewModel.fetchFeatures(payload = payload)
        viewModel.fetchFeatures(payload = payload)
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()

        assertEquals(1, delegate.networkPayloads)
        assertTrue(delegate.failures.isEmpty(), "A stale generation's timeout must not be reported")
        viewModel.close()
    }

    @Test
    fun aTimeoutServesTheExpiredCacheWhenServeStaleOnErrorIsOn() = runTest {
        val fiftyHoursAgo = Clock.System.now().toEpochMilliseconds() - (50 * 60 * 60 * 1000L)
        val delegate = RecordingDelegate()
        val viewModel = buildViewModel(
            SilentClient(), testScheduler, delegate,
            cachingLayer = MockCachingLayer.fromApiResponse(MockResponse.successResponse, cachedAt = fiftyHoursAgo),
            cacheMaxAge = 48 * 60 * 60 * 1000L,
            staleTtl = 60 * 60 * 1000L,
            serveStaleOnError = true,
        )

        viewModel.fetchFeatures()
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()

        assertEquals(1, delegate.stalePayloads, "A timed-out round is a failed refresh: stale-if-error applies")
        assertTrue(delegate.failures.isEmpty(), "The stale fallback replaces the failure report")
        viewModel.close()
    }

    @Test
    fun initializeCallsTheRefreshHandlerWhenTheDispatcherNeverCallsBack() = runTest {
        val results = mutableListOf<Boolean>()
        val sdk = GBSDKBuilder(
            "some_key",
            "http://host.com",
            attributes = emptyMap(),
            remoteEval = false,
            encryptionKey = "",
            trackingCallback = { _, _ -> },
            networkDispatcher = SilentClient(),
            cachingEnabled = false,
        )
            .setCoroutineContext(UnconfinedTestDispatcher(testScheduler))
            .setRefreshHandler { isSuccess, _ -> results += isSuccess }
            .initialize()

        assertFalse(results.contains(true))
        advanceTimeBy(NETWORK_ROUND_TIMEOUT_MILLIS + 1)
        runCurrent()

        assertEquals(listOf(false), results, "initialize() must end in exactly one refresh-handler call")
        sdk.close()
    }
}
