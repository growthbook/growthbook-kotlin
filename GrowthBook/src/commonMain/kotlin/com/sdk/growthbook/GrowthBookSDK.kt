package com.sdk.growthbook

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import com.sdk.growthbook.evaluators.EvaluationContext
import com.sdk.growthbook.network.NetworkDispatcher
import com.sdk.growthbook.utils.BackoffPolicy
import com.sdk.growthbook.utils.Crypto
import com.sdk.growthbook.utils.Constants
import com.sdk.growthbook.utils.GBCacheRefreshHandler
import com.sdk.growthbook.utils.GBError
import com.sdk.growthbook.utils.GBFeatures
import com.sdk.growthbook.utils.GBFetchStatsHandler
import com.sdk.growthbook.utils.GBRemoteEvalParams
import com.sdk.growthbook.utils.Resource
import com.sdk.growthbook.utils.getFeaturesFromEncryptedFeatures
import com.sdk.growthbook.evaluators.GBExperimentHelper
import com.sdk.growthbook.evaluators.GBFeatureEvaluator
import com.sdk.growthbook.evaluators.GBExperimentEvaluator
import com.sdk.growthbook.evaluators.UserContext
import com.sdk.growthbook.features.FeaturesDataModel
import com.sdk.growthbook.features.FeaturesDataSource
import com.sdk.growthbook.features.FeaturesFlowDelegate
import com.sdk.growthbook.features.FeaturesViewModel
import com.sdk.growthbook.features.FetchResult
import com.sdk.growthbook.model.GBJson
import com.sdk.growthbook.model.GBNull
import com.sdk.growthbook.model.GBArray
import com.sdk.growthbook.model.GBString
import com.sdk.growthbook.model.GBValue
import com.sdk.growthbook.model.GBOptions
import com.sdk.growthbook.model.GBContext
import com.sdk.growthbook.model.EvalSnapshot
import com.sdk.growthbook.model.GBDefinitionsOrigin
import com.sdk.growthbook.model.GBExperiment
import com.sdk.growthbook.model.GBFeatureResult
import com.sdk.growthbook.model.GBFeatureResultWithSource
import com.sdk.growthbook.model.GBFeaturesStatus
import com.sdk.growthbook.model.GBExperimentResult
import com.sdk.growthbook.kotlinx.serialization.from
import com.sdk.growthbook.logger.GB
import kotlin.coroutines.cancellation.CancellationException
import com.sdk.growthbook.plugin.GBEventDispatch
import com.sdk.growthbook.plugin.tracking.PluginRegistry
import com.sdk.growthbook.model.GBContextualBandit
import com.sdk.growthbook.model.GBInterleaving
import com.sdk.growthbook.model.GBInterleavingVariation
import com.sdk.growthbook.interleave.GB_INTERLEAVE_EXPOSURE_EVENT
import com.sdk.growthbook.interleave.GBInterleaveExposure
import com.sdk.growthbook.interleave.GBInterleaveResult
import com.sdk.growthbook.interleave.INTERLEAVE_FEATURE_PREFIX
import com.sdk.growthbook.interleave.InterleaveInputs
import com.sdk.growthbook.interleave.runInterleave
import com.sdk.growthbook.interleave.toEventProperties
import com.sdk.growthbook.model.StackContext
import com.sdk.growthbook.utils.GBFeaturesChangeHandler
import com.sdk.growthbook.sandbox.CachingImpl
import com.sdk.growthbook.sandbox.GBCachingLayer
import com.sdk.growthbook.sandbox.GBCachingLayerAdapter
import com.sdk.growthbook.utils.GBUtils.Companion.refreshStickyBuckets
import com.sdk.growthbook.model.diffFeatures
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration.Companion.milliseconds

typealias GBTrackingCallback = (GBExperiment, GBExperimentResult) -> Unit
typealias GBFeatureUsageCallback = (featureKey: String, gbFeatureResult: GBFeatureResult) -> Unit
typealias GBExperimentRunCallback = (GBExperiment, GBExperimentResult) -> Unit

/**
 * Receives every event the SDK produces as one structured stream: `Experiment Viewed` and
 * `Feature Evaluated` from evaluation, and whatever [GrowthBookSDK.logEvent] is called with.
 * Registered with [GBSDKBuilder.setEventLogger].
 *
 * Event names are the [com.sdk.growthbook.plugin.GBTrackingEventNames] constants and the property
 * keys of the two built-in events match the other GrowthBook SDKs, so one sink can feed a
 * warehouse without per-SDK mapping. It fires *in addition to* `trackingCallback`,
 * [GBSDKBuilder.setFeatureUsageCallback] and any registered plugins — none of them replace each
 * other.
 *
 * Invoked on the evaluating thread. Return quickly and hand slow work (network, disk) to your own
 * executor; a thrown exception is logged and swallowed.
 */
typealias GBEventLogger = (
    eventName: String,
    properties: Map<String, GBValue>,
    attributes: Map<String, GBValue>?
) -> Unit

/**
 * The main export of the libraries is a simple GrowthBook wrapper class
 * that takes a Context object in the constructor.
 * It exposes two main methods: feature and run.
 */
class GrowthBookSDK internal constructor(
    private val gbContext: GBContext,
    gbOptions: GBOptions,
    private val refreshHandler: GBCacheRefreshHandler?,
    networkDispatcher: NetworkDispatcher,
    features: GBFeatures? = null,
    savedGroups: Map<String, GBValue>? = null,
    cachingEnabled: Boolean,
    // Internal seam only: the public way to set a cache freshness window is
    // GBSDKBuilder.setCacheMaxAge(). Adding these to the public constructor would break binary
    // compatibility, so the public constructor below preserves the pre-7.3.0 signature and
    // delegates here.
    private val cacheMaxAge: Long?,
    // Opt-in background polling interval (ms) exposed via GBSDKBuilder.setRefreshInterval(); null
    // disables polling. Stored so startPolling() can launch the loop on demand. Defaulted so the
    // binary-compatible public constructor below can omit it.
    private val refreshInterval: Long? = null,
    // Inner stale-while-revalidate window (ms) from GBSDKBuilder.setStaleTtl(); forwarded to the
    // view model. Defaulted for the same binary-compatibility reason as above.
    staleTtl: Long? = null,
    // stale-if-error toggle from GBSDKBuilder.setServeStaleOnError(); forwarded to the view model.
    // When true, an expired cache (past cacheMaxAge, with staleTtl set) is served as a last resort
    // if the revalidating network round fails. Defaulted for binary-compatibility, as above.
    serveStaleOnError: Boolean = false,
    // Dispatcher on which the fetched payload is processed (sticky-bucket refresh + feature
    // application + refreshHandler invocation). Defaults to the platform IO dispatcher so that work
    // runs on a defined background context rather than an arbitrary thread. Overridable (e.g. with a
    // test dispatcher) so tests can drive the async pipeline deterministically.
    coroutineContext: CoroutineContext,
    private val featuresChangeHandler: GBFeaturesChangeHandler? = null,
    // Internal seam only: the public way to plug a cache is GBSDKBuilder.setCachingLayer().
    // Adding this to the public constructor would break binary compatibility,
    // so the public constructor below preserves the pre-7.4.0 signature and delegates here.
    cachingLayer: GBCachingLayer?,
    // Internal seam only, same reasoning: set via GBSDKBuilder.setFetchStatsHandler().
    private val fetchStatsHandler: GBFetchStatsHandler? = null
    ) : IGrowthBookSDK {

    /**
     * Public constructor, kept binary-compatible with pre-7.3.0 releases. To set a cache
     * freshness window, use [com.sdk.growthbook.GBSDKBuilder.setCacheMaxAge] instead.
     */
    constructor(
        gbContext: GBContext,
        gbOptions: GBOptions,
        refreshHandler: GBCacheRefreshHandler?,
        networkDispatcher: NetworkDispatcher,
        features: GBFeatures? = null,
        savedGroups: Map<String, GBValue>? = null,
        cachingEnabled: Boolean,
    ) : this(
        gbContext = gbContext,
        gbOptions = gbOptions,
        refreshHandler = refreshHandler,
        networkDispatcher = networkDispatcher,
        features = features,
        savedGroups = savedGroups,
        cachingEnabled = cachingEnabled,
        cacheMaxAge = null,
        coroutineContext = PlatformDependentIODispatcher,
        cachingLayer = null
    )
    private var remoteSourceFeaturesFetchResult: FeaturesFetchResult =
        FeaturesFetchResult.NoResultYet
    // Counterpart of the feature-usage history on the EvalSnapshot, and deliberately not on it:
    // its key carries hashAttribute/hashValue, so it tells users apart on its own and must survive
    // a user change (A -> B -> A would otherwise re-fire A's exposure).
    private val gbExperimentHelper: GBExperimentHelper = GBExperimentHelper()
    private var subscriptions: MutableList<GBExperimentRunCallback> = mutableListOf()
    private var assigned: MutableMap<String, Pair<GBExperiment, GBExperimentResult>> =
        mutableMapOf()
    var pluginRegistry: PluginRegistry? = null
    // Set once the warning that interleave exposures go nowhere has been logged. A race only
    // costs a duplicate warning.
    private var warnedNoInterleaveConsumer = false

    /**
     * JAVA Consumers preset Features
     * SDK will not call API to fetch Features List
     */
    internal var featuresViewModel: FeaturesViewModel = FeaturesViewModel(
        delegate = object : FeaturesFlowDelegate {
            override fun payloadFetchedSuccessfully(
                features: GBFeatures?,
                savedGroups: JsonObject?,
                contextualBandits: Map<String, GBContextualBandit>?,
                interleavings: Map<String, GBInterleaving>?,
                isRemote: Boolean,
                definitionsSource: GBDefinitionsOrigin,
            ) = applyFetchedPayload(features, savedGroups, contextualBandits, isRemote, definitionsSource, interleavings)

            override suspend fun onPayloadReady(model: FeaturesDataModel) =
                this@GrowthBookSDK.onPayloadReady(model)

            override fun featuresFetchFailed(error: GBError, isRemote: Boolean) =
                this@GrowthBookSDK.featuresFetchFailed(error, isRemote)

            override fun savedGroupsFetchFailed(error: GBError, isRemote: Boolean) =
                this@GrowthBookSDK.savedGroupsFetchFailed(error, isRemote)

            override fun featuresNotModified() = this@GrowthBookSDK.featuresNotModified()
        },
        dataSource = FeaturesDataSource(
            networkDispatcher, gbContext, gbOptions, onFetchStats = fetchStatsHandler
        ),
        encryptionKey = gbContext.encryptionKey,
        cachingEnabled = cachingEnabled,
        cacheMaxAge = cacheMaxAge,
        staleTtl = staleTtl,
        serveStaleOnError = serveStaleOnError,
        cachingLayer = cachingLayer?.let { GBCachingLayerAdapter(it) } ?: CachingImpl.getLayer(),
        cacheKey = "${Constants.FEATURE_CACHE}_${gbContext.apiKey}",
        remoteEval = gbContext.remoteEval,
        remoteEvalPayloadProvider = ::buildRemoteEvalParams,
        coroutineContext = coroutineContext,
    )

    init {
        pluginRegistry = PluginRegistry(gbContext.plugins)
        pluginRegistry?.initAll()
        if (features != null) {
            gbContext.setProvidedFeatures(features)
        } else {
            if (gbContext.remoteEval) {
                refreshForRemoteEval()
            } else {
                featuresViewModel.fetchFeatures()
            }
        }
        savedGroups?.let { gbContext.savedGroups = it }
        refreshStickyBucketService()
    }

    /**
     * Manually refreshes features from the network.
     *
     * This is an explicit refresh and always bypasses the cache freshness
     * window set via [GBSDKBuilder.setCacheMaxAge]: it hits the network even
     * if the cached features are still within their max age. In remote-eval
     * mode it re-runs the remote evaluation instead.
     */
    fun refreshCache() {
        if (gbContext.remoteEval) {
            refreshForRemoteEval()
        } else {
            featuresViewModel.revalidate()
        }
    }

    /**
     * Get Context - Holding the complete data regarding cached features & attributes etc.
     */
    fun getGBContext(): GBContext {
        return gbContext
    }

    /**
     * Legacy method for enabling automatic SSE-based feature refresh.
     *
     * @deprecated Use [startAutoRefreshFeatures] instead.
     */
    @Deprecated(
        message = "Use startAutoRefreshFeatures() instead.",
        replaceWith = ReplaceWith("startAutoRefreshFeatures()"),
    )
    fun autoRefreshFeatures(): Flow<Resource<GBFeatures?>> {
        return featuresViewModel.autoRefreshFeatures()
    }

    /**
     * Starts automatic SSE-based Features updates.
     *
     * This method establishes a persistent SSE connection and emits updates
     * whenever features change on the server.
     */
    fun startAutoRefreshFeatures(): Flow<Resource<GBFeatures?>> {
        return featuresViewModel.autoRefreshFeatures()
    }

    /** Fully stops the SSE connection. */
    fun stopAutoRefreshFeatures() {
        featuresViewModel.stopAutoRefresh()
    }

    /**
     * Starts background polling that revalidates features every interval configured via
     * [GBSDKBuilder.setRefreshInterval]. No-op when no interval was configured or when SSE
     * auto-refresh is already active (the two are mutually exclusive). Idempotent — a second call
     * while polling runs does nothing.
     *
     * Tie this to your app's foreground lifecycle on mobile (and call [stopPolling] when
     * backgrounded) so the poller does not keep the radio awake while the app is not visible.
     */
    fun startPolling() {
        val interval = refreshInterval
        if (interval == null) {
            if (gbContext.enableLogging) {
                GB.log("GrowthBookSDK: startPolling ignored — no refreshInterval configured")
            }
            return
        }
        val started = featuresViewModel.startPolling(interval)
        if (!started && gbContext.enableLogging) {
            GB.log("GrowthBookSDK: startPolling ignored — SSE active or polling already running")
        }
    }

    /**
     * Logs a custom analytics event through the same pipeline the SDK's own events use: the
     * [GBSDKBuilder.setEventLogger] sink, and every registered plugin that implements
     * [com.sdk.growthbook.plugin.tracking.CustomEventReceiver] — including the built-in
     * [com.sdk.growthbook.plugin.tracking.GrowthBookTrackingPlugin], which batches it to the ingest
     * endpoint alongside exposures. Mirrors the reference JS SDK's `logEvent`.
     *
     * The instance's current attributes are attached automatically, so the event lands with the
     * same identity as an evaluation made at the same moment. Custom events are not de-duplicated:
     * logging the same event twice means it happened twice.
     *
     * The one exception, which follows the JS plugin: de-duplication branches on the event *name*
     * alone, so naming a custom event after one of the SDK's own —
     * [com.sdk.growthbook.plugin.GBTrackingEventNames.FEATURE_EVALUATED] or
     * [com.sdk.growthbook.plugin.GBTrackingEventNames.EXPERIMENT_VIEWED] — puts it under their LRU
     * and a repeat with identical properties is dropped. Pick a different name if every call must
     * be recorded.
     *
     * Returns immediately — delivery is the logger's/plugin's concern — and never throws: a
     * failing consumer callback is logged and swallowed, exactly as evaluation callbacks are, so
     * analytics can't take down the caller.
     */
    fun logEvent(eventName: String, properties: Map<String, GBValue> = emptyMap()) {
        GBEventDispatch.customEvent(
            plugins = pluginRegistry,
            eventLogger = gbContext.eventLogger,
            eventName = eventName,
            properties = properties,
            attributes = gbContext.evalSnapshot().attributes,
        )
    }

    /**
     * Drains every registered plugin that implements
     * [com.sdk.growthbook.plugin.tracking.FlushablePlugin] — the built-in
     * [com.sdk.growthbook.plugin.tracking.GrowthBookTrackingPlugin] among them — and leaves them
     * running, unlike [close].
     *
     * Call it when the app leaves the foreground: a process killed while backgrounded takes any
     * buffered exposures with it, and nothing else covers that window. The SDK takes no dependency
     * on any platform's lifecycle (the same reason [startPolling] / [stopPolling] are yours to
     * call), so the moment is the host app's to pick — `ON_STOP` on Android via `lifecycleScope`,
     * `applicationDidEnterBackground` or a `scenePhase` observer on Apple.
     *
     * Suspends until each plugin has handed its buffer to its transport, not until delivery; see
     * [com.sdk.growthbook.plugin.tracking.FlushablePlugin.flush]. Plugins are drained in
     * registration order and a plugin that throws cannot cost the others their flush.
     *
     * Not on [IGrowthBookSDK]: adding an abstract member to a public interface breaks every
     * implementor, and a fake has nothing to drain. Same reasoning as [logEvent].
     */
    suspend fun flush() {
        pluginRegistry?.flushAll()
    }

    /**
     * Merges the lists of an interleaving experiment's two rankers into one with team-draft
     * interleaving, and reports the impression to the
     * [GBSDKBuilder.setInterleaveExposureHandler] handler, the [GBEventLogger] and plugins
     * implementing [com.sdk.growthbook.plugin.tracking.CustomEventReceiver]. The same payload and
     * [rankingId] always give the same order.
     *
     * [getList] is called with each ranker's config as authored in GrowthBook, both at the same
     * time, so what it shares between the two calls must be safe for concurrent use.
     *
     * The list is not interleaved, and nothing is reported, when the experiment is not in the
     * payload, its targeting excludes the user, the user has no value for its hash attribute, the
     * SDK is disabled or in QA mode, [enabled] is false, the second ranker fails or an item has no
     * id. One ranker's list is served then, and [GBInterleaveResult.reason] says why: the first
     * ranker's, the one the experiment's `$interleave:` flag names, or [fallbackConfig]'s when the
     * experiment is not in the payload.
     *
     * Throws what [getList] throws for the list being served, which for an interleaved call is the
     * first ranker's: the first ranker is the default, so nothing is left to serve without it.
     *
     * Not on [IGrowthBookSDK]: adding an abstract member to a public interface breaks every
     * implementor. Hidden from Objective-C/Swift: [getList] is a suspend function type, which
     * exports as a `KotlinSuspendFunction1` protocol Swift code cannot practically implement.
     *
     * @param key the interleaving experiment's key
     * @param fallbackConfig the config [getList] gets when the experiment is not in the payload,
     *   e.g. before it starts or after it stops
     * @param rankingId one id per query or impression. It seeds the draft, so reusing it, e.g.
     *   across pages, replays the same list. Defaults to a random UUID
     * @param enabled false skips interleaving for this call, e.g. for a sort the user selected,
     *   and serves the first ranker's list
     * @param maxItems caps the returned list; null for no cap
     * @param getItemId an item's id, which must not be empty. Defaults to the item itself for
     *   strings and numbers, and the `id` field of a [GBJson] or [Map]
     */
    @OptIn(ExperimentalObjCRefinement::class)
    @HiddenFromObjC
    suspend fun <T> interleave(
        key: String,
        fallbackConfig: GBValue,
        rankingId: String? = null,
        enabled: Boolean = true,
        maxItems: Int? = null,
        getItemId: ((item: T) -> String)? = null,
        getList: suspend (config: GBValue) -> List<T>,
    ): GBInterleaveResult<T> {
        // One snapshot for the definition, the flag and the attributes, so a payload update during
        // the call can't pair a definition with another payload's flag
        val snapshot = gbContext.evalSnapshot()
        val inputs = InterleaveInputs(
            interleavings = snapshot.interleavings,
            attributes = snapshot.attributes + snapshot.attributeOverrides,
            experimentsEnabled = gbContext.enabled && !gbContext.qaMode,
            evaluateFeature = { featureId -> evaluateFeature(featureId, snapshot).gbValue },
            reportExposure = { reportInterleaveExposure(it, snapshot.attributes) },
        )
        return runInterleave(inputs, key, fallbackConfig, rankingId, enabled, maxItems, getItemId, getList)
    }

    /**
     * The rankers of every interleaving experiment in the payload, keyed by experiment key, with
     * the control ranker first.
     *
     * For pre-computing rankings in a background job, which has no user to call [interleave] for.
     * Nothing is evaluated and nothing is reported: these are every ranker that could be served to
     * someone, not what a given user gets. An experiment is left out when it doesn't have exactly
     * two rankers or its `$interleave:` flag isn't in the payload, since it can't be interleaved
     * then. Empty until a payload has loaded.
     */
    fun getInterleaveRankers(): Map<String, List<GBInterleavingVariation>> {
        val snapshot = gbContext.evalSnapshot()
        return snapshot.interleavings.orEmpty().keys
            .mapNotNull { key -> interleaveRankers(snapshot, key)?.let { key to it } }
            .toMap()
    }

    /** The rankers of one interleaving experiment, as [getInterleaveRankers] returns them; empty when it has none. */
    fun getInterleaveRankersForKey(key: String): List<GBInterleavingVariation> =
        interleaveRankers(gbContext.evalSnapshot(), key).orEmpty()

    private fun interleaveRankers(snapshot: EvalSnapshot, key: String): List<GBInterleavingVariation>? {
        val variations = snapshot.interleavings?.get(key)?.variations ?: return null
        if (variations.size != 2 || !snapshot.features.containsKey(INTERLEAVE_FEATURE_PREFIX + key)) return null
        return variations
    }

    private fun reportInterleaveExposure(exposure: GBInterleaveExposure, attributes: Map<String, GBValue>) {
        val handler = gbContext.interleaveExposureHandler
        val hasEventConsumer = gbContext.eventLogger != null || pluginRegistry?.hasCustomEventReceiver == true
        if (handler == null && !hasEventConsumer) {
            if (!warnedNoInterleaveConsumer) {
                warnedNoInterleaveConsumer = true
                GB.warning(
                    "GrowthBook: interleave exposures are not being recorded: set " +
                        "setInterleaveExposureHandler, an event logger or a tracking plugin"
                )
            }
            return
        }
        if (handler != null) {
            // Exposure logging must never break serving
            try {
                handler(exposure)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                GB.warning("GrowthBook: interleave exposure handler failed: $t")
            }
        }
        if (hasEventConsumer) {
            GBEventDispatch.customEvent(
                plugins = pluginRegistry,
                eventLogger = gbContext.eventLogger,
                eventName = GB_INTERLEAVE_EXPOSURE_EVENT,
                properties = exposure.toEventProperties(),
                attributes = attributes,
            )
        }
    }

    /** Stops background polling started by [startPolling]. Safe to call when not polling. */
    fun stopPolling() {
        featuresViewModel.stopPolling()
    }

    /**
     * Releases resources held by this SDK instance: flushes registered plugins (including the
     * built-in tracking plugin) so any buffered events are sent, stops any active SSE auto-refresh
     * connection or background polling, and cancels the background coroutine scope used to process
     * fetched payloads. Call this when the instance is no longer needed (e.g. on logout, or before
     * creating a replacement instance) to avoid leaking coroutines and threads. Safe to call
     * multiple times. The instance must not be used after [close].
     */
    fun close() {
        pluginRegistry?.closeAll()
        featuresViewModel.close()
        // Release the per-feature usage history, as the reference SDK's destroy() does. Its
        // trackedExperiments counterpart is deliberately left alone: gbExperimentHelper holds a
        // plain unsynchronized set read on the evaluation path, so clearing it while an evaluation
        // is in flight would be a data race, bought for nothing — the instance is unusable after
        // close(), so this is a memory release, not a semantic one. The usage history is safe to
        // drop because it is swapped behind an AtomicReference.
        gbContext.resetFeatureUsageHistory()
    }

    /**
     * Get Cached Features
     */
    fun getFeatures(): GBFeatures {
        return gbContext.features
    }

    /** Returns the origin and count of the feature definitions in the current snapshot. */
    fun getFeaturesStatus(): GBFeaturesStatus {
        val snapshot = gbContext.evalSnapshot()
        return GBFeaturesStatus(snapshot.definitionsSource, snapshot.features.size)
    }

    /**
     * Delegate that fire refreshHandler with success = true when a 304 response occurs.
     * Only treated as success when the SDK instance has a loaded feature payload.
     * Without prior state a 304 cannot guarantee features are available
     */
    fun featuresNotModified() {
        if (gbContext.evalSnapshot().definitionsSource == GBDefinitionsOrigin.None) {
            if (gbContext.enableLogging) {
                GB.log(
                    "GrowthBookSDK: Received 304 but no feature payload has been loaded by GrowthBook instance - treating as fetch failure so features are retried."
                )
            }
            remoteSourceFeaturesFetchResult = FeaturesFetchResult.Failed
            invokeRefreshHandler(
                false,
                GBError(Exception("304 received before any feature payload was loaded"))
            )
            return
        }
        remoteSourceFeaturesFetchResult = FeaturesFetchResult.Success

        if (gbContext.enableLogging) {
            GB.log(
                "GrowthBookSDK: Features not modified (304), cached data is still valid. " +
                    "Invoking refreshHandler with success=true"
            )
        }
        invokeRefreshHandler(true, null)
    }

    /**
     * The setEncryptedFeatures method takes an encrypted string with an encryption key
     * and then decrypts it with the default method of decrypting
     * or with a method of decrypting from the user
     */
    fun setEncryptedFeatures(
        encryptedString: String,
        encryptionKey: String,
        subtleCrypto: Crypto?
    ) {
        val feature = getFeaturesFromEncryptedFeatures(
            encryptedString = encryptedString,
            encryptionKey = encryptionKey,
            subtleCrypto = subtleCrypto
        )
        gbContext.setProvidedFeatures(feature ?: return)
    }

    /**
     * Delegate which inform that fetching features failed
     */
    fun featuresFetchFailed(error: GBError, isRemote: Boolean) {

        if (isRemote) {
            remoteSourceFeaturesFetchResult = FeaturesFetchResult.Failed
            invokeRefreshHandler(false, error)
        }
    }

    fun savedGroupsFetchFailed(error: GBError, isRemote: Boolean) {
        if (isRemote) {
            invokeRefreshHandler(false, error)
        }
    }

    /**
     * Preserves the four-argument method exported by GrowthBookSDK before definition origins
     * were introduced. Internal fetches pass the actual origin, including authoritative cache hits.
     */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun payloadFetchedSuccessfully(
        features: GBFeatures?,
        savedGroups: JsonObject?,
        contextualBandits: Map<String, GBContextualBandit>?,
        isRemote: Boolean,
    ) = applyFetchedPayload(
        features,
        savedGroups,
        contextualBandits,
        isRemote,
        if (isRemote) GBDefinitionsOrigin.Network else GBDefinitionsOrigin.Cache,
    )

    private fun applyFetchedPayload(
        features: GBFeatures?,
        savedGroups: JsonObject?,
        contextualBandits: Map<String, GBContextualBandit>?,
        isRemote: Boolean,
        definitionsSource: GBDefinitionsOrigin,
        interleavings: Map<String, GBInterleaving>? = null,
    ) {
        // Compute the diff only for authoritative results (network / SSE / fresh cache), against the
        // features currently applied. The non-authoritative cache pre-load that precedes a network
        // refresh must not notify, otherwise the handler double-fires on a warm start (cache, then
        // network); the subsequent authoritative result reports the real delta.
        val diff = if (isRemote && features != null) {
            featuresChangeHandler?.let { diffFeatures(gbContext.features, features) }
        } else null

        gbContext.applyPayload(
            features = features,
            savedGroups = savedGroups?.mapValues { GBValue.from(it.value) },
            contextualBandits = contextualBandits,
            // A payload with features is whole: its interleavings replace the previous ones, so an
            // interleaving that was stopped (and dropped from the payload) stops being served.
            interleavings = interleavings ?: if (features != null) emptyMap() else null,
            definitionsSource = definitionsSource,
            preserveNetworkDefinitions = !isRemote,
        )

        if (features != null) {
            if (isRemote) {
                remoteSourceFeaturesFetchResult = FeaturesFetchResult.Success
                invokeRefreshHandler(true, null)
            }
            diff?.takeIf { it.hasChanges }?.let { featuresChangeHandler?.invoke(it) }
        }

        if (savedGroups != null && isRemote) {
            invokeRefreshHandler(true, null)
        }
    }

    /**
     * The wrapper for the feature() method.
     * This method accesses a feature only if
     * features were successfully fetched from remote source.
     * If a call is in progress, it waits for the result. If network
     * call failed, it tries to call again.
     *
     * In remote-eval mode the retry goes through the remote-eval POST (see
     * [FeaturesViewModel.awaitRefresh] / [buildRemoteEvalParams]), so it never momentarily surfaces
     * non-personalized (unevaluated) feature definitions.
     *
     * @returns a [GBFeatureResult] object
     */
    override suspend fun suspendFeature(id: String): GBFeatureResult {
        val backOff = BackoffPolicy(
            initialDelayMs = INITIAL_RETRY_DELAY_MILLIS,
            maxDelayMs = MAX_RETRY_DELAY_MILLIS,
            maxAttempts = MAX_RETRY_ATTEMPTS,
        )
        var attempt = 0

        while (true) {
            when (remoteSourceFeaturesFetchResult) {
                FeaturesFetchResult.Success -> return feature(id)

                FeaturesFetchResult.NoResultYet -> {
                    delay(TIME_FOR_CALL_WAIT_MILLIS.milliseconds)
                    featuresViewModel.awaitRefresh()
                }

                FeaturesFetchResult.Failed -> {
                    if (!backOff.shouldRetry(attempt)) return feature(id)
                    // A superseded round is not a failure (nothing went wrong, its payload was just
                    // discarded by a newer generation): re-join the latest generation without burning
                    // a retry attempt or applying backoff.
                    if (featuresViewModel.awaitRefresh() == FetchResult.Superseded) continue
                    if (remoteSourceFeaturesFetchResult != FeaturesFetchResult.Failed) continue
                    val delaysMs = backOff.delayFor(attempt)
                    if (gbContext.enableLogging) {
                        GB.log("GrowthBookSDK: suspendFeature: retry attempt ${attempt + 1}/$MAX_RETRY_ATTEMPTS, waiting ${delaysMs}ms")
                    }
                    delay(delaysMs.milliseconds)
                    attempt++
                }
            }
        }
    }

    /**
     * The feature method takes a single string argument,
     * which is the unique identifier for the feature and
     * @returns a [GBFeatureResult] object
     *
     * Best-effort, synchronous read of the currently loaded state: it evaluates against whatever
     * features are in the context at call time. A remote payload is applied asynchronously (on the
     * SDK's coroutineContext, IO by default), so a call made immediately after construction — before
     * the first fetch completes — returns default/unknown values. To guarantee the fetched payload
     * (and sticky-bucket assignments) are loaded before evaluating, use [suspendFeature] instead.
     */
    override fun feature(id: String): GBFeatureResult = evaluateFeature(id, gbContext.evalSnapshot())

    /**
     * Evaluates a flag just like [feature], with the origin of the definitions from the same snapshot.
     * [GBFeatureResult.source] still describes how the result was evaluated.
     */
    fun featureWithSource(id: String): GBFeatureResultWithSource {
        val snapshot = gbContext.evalSnapshot()
        return GBFeatureResultWithSource(
            result = evaluateFeature(id, snapshot),
            definitionsSource = snapshot.definitionsSource,
            definitionPresent = snapshot.features.containsKey(id),
        )
    }

    private fun evaluateFeature(id: String, snapshot: EvalSnapshot): GBFeatureResult {
        val evalContext = createEvaluationContext(snapshot)
        val evaluator = GBFeatureEvaluator(evalContext, snapshot.forcedFeatures)
        val result = evaluator.evaluateFeature(featureKey = id, attributeOverrides = snapshot.attributeOverrides)
        // Newly-generated sticky assignments are merged into the context per-key during evaluation
        // (see EvaluationContext.onStickyAssignmentChanged) — no whole-map write-back needed here.
        return result
    }

    /**
     * The feature method takes a string argument,
     * which is the unique identifier, and the type of the accessed feature.
     * The supported types of accessed features are:
     * [Boolean], [String], [Number], [Short],
     * [Int], [Long], [Float], [Double], [GBJson]
     *
     * @returns a feature value typed with specified type
     */
    @OptIn(ExperimentalObjCRefinement::class)
    @HiddenFromObjC
    @Deprecated("Use featureValue() instead", ReplaceWith("featureValue<V>(id)"))
    inline fun <reified V> feature(id: String): V? {
        return extractFeatureValue(id)
    }

    /**
     * The featureValue method takes a string argument,
     * which is the unique identifier, and the type of the accessed feature.
     *
     * Boolean, string and numeric values are returned unwrapped ([Boolean], [String] and the
     * concrete [Number] subtype the payload decoded to); JSON objects and arrays are returned as
     * [GBJson] and [GBArray].
     *
     * @returns the feature value typed as [V], or null if the feature has no value or its value
     * is not a [V]
     */
    inline fun <reified V> featureValue(id: String): V? {
        return extractFeatureValue(id)
    }

    /**
     * The isOn method takes a single string argument,
     * which is the unique identifier for the feature and returns the feature state on/off
     */
    override fun isOn(featureId: String): Boolean {
        return feature(id = featureId).on
    }

    /**
     * The run method takes an Experiment object and returns an ExperimentResult
     */
    override fun run(experiment: GBExperiment): GBExperimentResult {
        val snapshot = gbContext.evalSnapshot()
        val evalContext = createEvaluationContext(snapshot)
        val evaluator = GBExperimentEvaluator(
            evalContext
        )
        val result = evaluator.evaluateExperiment(
            experiment = experiment,
            attributeOverrides = snapshot.attributeOverrides
        )

        // Newly-generated sticky assignments are merged into the context per-key during evaluation
        // (see EvaluationContext.onStickyAssignmentChanged) — no whole-map write-back needed here.

        fireSubscriptions(experiment, result)
        return result
    }

    /**
     * Replaces the Map of user attributes used to assign variations.
     *
     * Sticky bucket refresh runs in the background (fire-and-forget).
     * If you use Sticky Bucketing and need to evaluate experiments immediately
     * after setting attributes, use [setAttributesSync] instead.
     */
    override fun setAttributes(attributes: Map<String, GBValue>) {
        // Single atomic update so a concurrent feature()/run() never sees the new attributes paired
        // with the previous user's stale sticky docs (the docs are repopulated by the refresh below).
        notifyAttributesChanged(gbContext.setAttributesClearingStickyDocs(attributes))
        refreshStickyBucketService()
        refreshForRemoteEval()
    }

    /**
     * Shallow-merges [attributes] into the current user attributes (parity with the TypeScript
     * SDK's `updateAttributes`): new keys are added, existing keys are overwritten, and untouched
     * keys are preserved. To fully replace the attribute map use [setAttributes] instead.
     *
     * The merge is one level deep — nested [GBJson]/[GBArray] values are replaced wholesale, not
     * deep-merged. A key mapped to [GBNull] keeps the key with a null value (it is NOT removed);
     * remove a key by rebuilding the map with [setAttributes].
     *
     * Sticky bucket refresh runs in the background (fire-and-forget). If you use Sticky Bucketing
     * and need to evaluate experiments immediately after updating, use [updateAttributesSync].
     */
    fun updateAttributes(attributes: Map<String, GBValue>) {
        // Merge inside the context's atomic CAS loop (not read-then-setAttributes), so two concurrent
        // updateAttributes calls can't lose each other's keys. Side effects mirror setAttributes.
        notifyAttributesChanged(gbContext.mergeAttributesClearingStickyDocs(attributes))
        refreshStickyBucketService()
        refreshForRemoteEval()
    }

    /**
     * Coroutine version of [setAttributes] that awaits sticky bucket refresh before returning.
     *
     * Note: despite the "Sync" suffix this is a suspend function — it does not block the thread.
     * Use this when you use Sticky Bucketing and need to guarantee that assignments are loaded
     * before evaluating experiments (e.g. after login or user switch).
     *
     * Example:
     * ```kotlin
     * lifecycleScope.launch {
     *     sdk.setAttributesSync(loginAttributes)
     *     val result = sdk.feature("my-experiment") // sticky buckets guaranteed
     * }
     * ```
     */
    override suspend fun setAttributesSync(attributes: Map<String, GBValue>) {
        notifyAttributesChanged(gbContext.setAttributesReportingChange(attributes))

        if (gbContext.stickyBucketService != null) {
            refreshStickyBuckets(
                context = gbContext,
                data = null,
                attributeOverrides = gbContext.attributeOverrides
            )
        }

        refreshForRemoteEval()
    }

    /**
     * Coroutine version of [updateAttributes] that awaits sticky bucket refresh before returning.
     * Shallow-merges [attributes] into the current user attributes (see [updateAttributes] for the
     * exact merge and [GBNull] semantics).
     *
     * Note: despite the "Sync" suffix this is a suspend function — it does not block the thread.
     */
    suspend fun updateAttributesSync(attributes: Map<String, GBValue>) {
        // Atomic merge (see updateAttributes); side effects mirror setAttributesSync.
        notifyAttributesChanged(gbContext.mergeAttributes(attributes))

        if (gbContext.stickyBucketService != null) {
            refreshStickyBuckets(
                context = gbContext,
                data = null,
                attributeOverrides = gbContext.attributeOverrides
            )
        }

        refreshForRemoteEval()
    }

    /**
     * Replaces the Map of attribute overrides used for Sticky Bucketing.
     *
     * Sticky bucket refresh runs in the background (fire-and-forget).
     * If you need to guarantee assignments are loaded before evaluating experiments,
     * use [setAttributeOverridesSync] instead.
     */
    fun setAttributeOverrides(overrides: Map<String, GBValue>) {
        gbContext.attributeOverrides = overrides
        if (gbContext.stickyBucketService != null) {
            gbContext.stickyBucketAssignmentDocs = null
            refreshStickyBucketService()
        }
        refreshForRemoteEval()
    }

    /**
     * Coroutine version of [setAttributeOverrides] that awaits sticky bucket refresh before returning.
     *
     * Note: despite the "Sync" suffix this is a suspend function — it does not block the thread.
     */
    suspend fun setAttributeOverridesSync(overrides: Map<String, GBValue>) {
        gbContext.attributeOverrides = overrides

        if (gbContext.stickyBucketService != null) {
            refreshStickyBuckets(
                context = gbContext,
                data = null,
                attributeOverrides = gbContext.attributeOverrides
            )
        }

        refreshForRemoteEval()
    }

    fun getAttributeOverrides(): Map<String, Any> {
        return gbContext.attributeOverrides
    }

    fun getForcedFeatures(): Map<String, GBValue> = gbContext.forcedFeatures

    /**
     * Sets the Map of forced feature values. In remote evaluation mode this triggers a fresh
     * remote evaluation, since forced features are part of the remote-eval request payload
     * (see [GBRemoteEvalParams]).
     */
    fun setForcedFeatures(forcedFeatures: Map<String, GBValue>) {
        gbContext.forcedFeatures = forcedFeatures
        refreshForRemoteEval()
    }

    /**
     * Sets the remote saved groups the user is in. A remote saved group keeps its members outside
     * the payload, so the app resolves the user's groups (for example from its back end) and passes
     * their ids here. Conditions read them as the `__gb_remoteGroupIds` attribute, over any value
     * the attributes set for it. In remote-eval mode this triggers a fresh remote evaluation.
     *
     * Pass null while the groups are unresolved: rules that use remote groups then fail, including
     * "not in group". Don't pass an empty list for that — it means "in no group", so "not in group"
     * rules match.
     */
    fun setRemoteGroupIds(remoteGroupIds: List<String>?) {
        gbContext.remoteGroupIds = remoteGroupIds
        refreshForRemoteEval()
    }

    fun getRemoteGroupIds(): List<String>? = gbContext.remoteGroupIds

    /**
     * The setForcedVariations method setup the Map of user's (forced) variations
     * to assign a specific variation (used for QA)
     */
    fun setForcedVariations(forcedVariations: Map<String, Number>) {
        gbContext.forcedVariations = forcedVariations
        refreshForRemoteEval()
    }

    /**
     * Called after the full API payload is received, before features are applied to context.
     * Awaits sticky bucket refresh so that context is consistent when payloadFetchedSuccessfully fires.
     */
    suspend fun onPayloadReady(model: FeaturesDataModel) {
        try {
            refreshStickyBuckets(
                context = gbContext,
                data = model,
                attributeOverrides = gbContext.attributeOverrides
            )
        } catch (e: Exception) {
            if (gbContext.enableLogging) {
                GB.error("GrowthBook: Failed to refresh sticky buckets on payload ready: ${e.message}", e)
            }
        }
    }

    /**
     * Tells plugins that the instance now serves a different user, so the ones holding per-user
     * state can reset it. Fires only when the attributes actually changed — the attribute setters
     * are commonly called with an unchanged map on every screen, and a plugin that resets a
     * de-duplication cache on each of those would re-send events it correctly suppressed.
     *
     * Deliberately not fired for [setAttributeOverrides]: overrides adjust sticky-bucket
     * identity for the *same* user, they do not make it a different one.
     */
    private fun notifyAttributesChanged(published: Map<String, GBValue>?) {
        // Null means the write changed nothing. The map is the one the winning CAS published, not a
        // fresh read: with two setters racing, re-reading here would hand both observers the last
        // writer's attributes and lose the user that evaluations in between actually saw.
        if (published == null) return
        // The feature-usage history is NOT reset here. The next user's empty history was published
        // by the same CAS as these attributes (see EvalSnapshot.featureUsageHelper), which is what
        // keeps an evaluation that started before the change from writing into it. Resetting from
        // here instead would reopen exactly that race.
        pluginRegistry?.fireAttributesChanged(published)
    }

    private fun refreshStickyBucketService(dataModel: FeaturesDataModel? = null) {
        gbContext.stickyBucketService?.coroutineScope?.launch {
            try {
                refreshStickyBuckets(
                    context = gbContext,
                    data = dataModel,
                    attributeOverrides = gbContext.attributeOverrides
                )
            } catch (e: Exception) {
                if (gbContext.enableLogging) {
                    GB.error("GrowthBook: Failed to refresh sticky bucket assignments: ${e.message}", e)
                }
            }
        }
    }

    /**
     * Helper method for reified feature and featureValue.
     *
     * Delegates to the shared [extractValue] so this member and the
     * [IGrowthBookSDK.featureValue] extension can never disagree — see the note there.
     */
    @PublishedApi
    internal inline fun <reified V> extractFeatureValue(id: String): V? =
        this.feature(id).extractValue()

    /**
     * Builds the remote-eval request payload from the current context, or null when not in
     * remote-eval mode. Used both to kick off an eager re-evaluation ([refreshForRemoteEval]) and,
     * via a provider seam, so the coalesced retry in [FeaturesViewModel.awaitRefresh] can issue a
     * remote-eval POST with the latest context instead of a bare GET.
     */
    private fun buildRemoteEvalParams(): GBRemoteEvalParams? {
        if (!gbContext.remoteEval) {
            return null
        }
        val snapshot = gbContext.evalSnapshot()
        return GBRemoteEvalParams(
            snapshot.evaluationAttributes(),
            snapshot.forcedFeatures, snapshot.forcedVariations
        )
    }

    /**
     * Method for sending request evaluate features remotely
     */
    private fun refreshForRemoteEval() {
        val payload = buildRemoteEvalParams() ?: return
        featuresViewModel.fetchFeatures(payload = payload)
    }

    /**
     * Invokes the consumer [refreshHandler] defensively. Fetch results are reported from the SDK's
     * background scope (and, when polling, repeatedly), so a handler that throws must never propagate:
     * that would reach the scope's uncaught-exception path (crashing the app on Android) or abort the
     * fetch pipeline mid-way. Mirrors the try/catch already guarding tracking subscriptions in
     * [fireSubscriptions].
     */
    private fun invokeRefreshHandler(isSuccess: Boolean, error: GBError?) {
        val handler = refreshHandler ?: return
        try {
            handler.invoke(isSuccess, error)
        } catch (e: Exception) {
            if (gbContext.enableLogging) {
                GB.error("GrowthBook: refreshHandler threw and was ignored: ${e.message}", e)
            }
        }
    }

    private fun fireSubscriptions(experiment: GBExperiment, experimentResult: GBExperimentResult) {
        val key = experiment.key
        // If assigned variation has changed, fire subscriptions
        val prevAssignedExperiment = this.assigned[key]
        if (prevAssignedExperiment == null
            || prevAssignedExperiment.second.inExperiment != experimentResult.inExperiment
            || prevAssignedExperiment.second.variationId != experimentResult.variationId
        ) {
            this.assigned[key] = experiment to experimentResult
        }
        for (callback in subscriptions) {
            try {
                callback.invoke(experiment, experimentResult)
            } catch (e: Exception) {
                if (gbContext.enableLogging) {
                    GB.error("Error while run subscriptions: ${e.message}", e)
                }
            }
        }
    }

    private enum class FeaturesFetchResult {
        NoResultYet, Success, Failed
    }

    private fun createEvaluationContext(snapshot: EvalSnapshot = gbContext.evalSnapshot()): EvaluationContext {
        warnIfRemoteGroupIdsMissing(snapshot)
        return createEvaluationContext(
            gbContext, gbExperimentHelper, snapshot, pluginRegistry
        )
    }

    // Set once the missing-ids warning has been logged, so it isn't repeated on every evaluation
    private var warnedMissingRemoteGroupIds = false

    /**
     * Logs once when the payload has remote saved groups but the user has no remote group ids, since
     * every rule using them will then fail. Logs no attribute values.
     */
    private fun warnIfRemoteGroupIdsMissing(snapshot: EvalSnapshot) {
        if (warnedMissingRemoteGroupIds || !gbContext.enableLogging) return
        if (snapshot.remoteGroupIds != null || !snapshot.hasRemoteSavedGroups) return
        if (snapshot.attributes[Constants.REMOTE_GROUP_IDS_ATTRIBUTE] is GBArray) return
        warnedMissingRemoteGroupIds = true
        GB.warning(
            "GrowthBook: the payload has remote saved groups, but the user has no remote group ids. " +
                "Rules using them won't match. See setRemoteGroupIds."
        )
    }

    //@ThreadLocal
    internal companion object {

        // After this period of time a call status is checked again
        private const val TIME_FOR_CALL_WAIT_MILLIS = 1000L
        private const val INITIAL_RETRY_DELAY_MILLIS = 1000L
        private const val MAX_RETRY_DELAY_MILLIS = 60_000L
        private const val MAX_RETRY_ATTEMPTS = 5

        private fun createEvaluationContext(
            gbContext: GBContext,
            gbExperimentHelper: GBExperimentHelper,
            // One atomic read of the whole shared state: features, savedGroups, attributes, forced
            // features/variations, attribute overrides, the sticky-bucket docs and the feature-usage
            // history come from the SAME snapshot, so the evaluation can never observe a torn mix
            // (e.g. new features with stale sticky docs, or one user's attributes with another's
            // usage history). Callers pass the snapshot they read.
            snapshot: EvalSnapshot,
            pluginRegistry: PluginRegistry?
        ): EvaluationContext {
            return EvaluationContext(
                enabled = gbContext.enabled,
                features = snapshot.features,
                savedGroups = snapshot.savedGroups,
                gbExperimentHelper = gbExperimentHelper,
                gbFeatureUsageHelper = snapshot.featureUsageHelper,
                loggingEnabled = gbContext.enableLogging,
                onFeatureUsage = gbContext.onFeatureUsage,
                forcedVariations = snapshot.forcedVariations,
                trackingCallback = gbContext.trackingCallback,
                stickyBucketService = gbContext.stickyBucketService,
                userContext = UserContext(
                    qaMode = gbContext.qaMode,
                    attributes = snapshot.evaluationAttributes(),
                    stickyBucketAssignmentDocs = snapshot.stickyBucketAssignmentDocs,
                ),
                // Merge each newly-generated sticky assignment back into the shared context by its
                // single key, atomically — instead of writing the whole docs map back after
                // evaluation (which could clobber a concurrent background refresh).
                onStickyAssignmentChanged = { key, doc ->
                    gbContext.mergeStickyAssignmentDoc(key, doc)
                },
                stackContext = StackContext(null, mutableSetOf()),
                pluginRegistry = pluginRegistry,
                eventLogger = gbContext.eventLogger,
                contextualBandits = snapshot.contextualBandits
            )
        }

        /**
         * The attributes conditions see: the user's, with the resolved remote saved group ids
         * (when set) as [Constants.REMOTE_GROUP_IDS_ATTRIBUTE], over any value the attributes set for it.
         * Remote evaluation sends these too, so the server sees the same groups.
         */
        private fun EvalSnapshot.evaluationAttributes(): Map<String, GBValue> {
            val ids = remoteGroupIds ?: return attributes
            return attributes + (Constants.REMOTE_GROUP_IDS_ATTRIBUTE to GBArray(ids.map { GBString(it) }))
        }
    }
}
