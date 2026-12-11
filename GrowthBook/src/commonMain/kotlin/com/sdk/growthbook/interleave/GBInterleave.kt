package com.sdk.growthbook.interleave

import com.sdk.growthbook.model.GBArray
import com.sdk.growthbook.model.GBBoolean
import com.sdk.growthbook.model.GBJson
import com.sdk.growthbook.model.GBNumber
import com.sdk.growthbook.model.GBString
import com.sdk.growthbook.model.GBValue

/**
 * The name [com.sdk.growthbook.GrowthBookSDK.interleave] reports each interleaved impression under,
 * to the [com.sdk.growthbook.GBEventLogger] and to plugins that implement
 * [com.sdk.growthbook.plugin.tracking.CustomEventReceiver]. Matches the other GrowthBook SDKs.
 */
const val GB_INTERLEAVE_EXPOSURE_EVENT = "Interleave Exposure"

/** Receives every interleaved impression. Registered with `GBSDKBuilder.setInterleaveExposureHandler`. */
typealias GBInterleaveExposureHandler = (exposure: GBInterleaveExposure) -> Unit

/** Why [com.sdk.growthbook.GrowthBookSDK.interleave] served one ranker's list instead of interleaving. */
enum class GBInterleaveReason {
    /** The call passed `enabled = false`, or the SDK is disabled or in QA mode. */
    DISABLED,

    /**
     * The experiment is not in the payload or doesn't have two rankers. Check the key, that the
     * payload has loaded and that the SDK connection supports interleaving.
     */
    NO_EXPERIMENT,

    /**
     * The experiment's targeting or coverage excludes the user, or its `$interleave:` flag is
     * missing or names a ranker to serve.
     */
    NOT_TARGETED,

    /** The user has no value for the experiment's hash attribute. */
    NO_HASH_ATTRIBUTE,

    /** The second ranker's list could not be fetched. */
    RANKER_FAILED,

    /** An item has an empty id. */
    NO_ITEM_ID,
}

/**
 * The properties to send with engagement events on an interleaved list, next to the item's id.
 * Both are null when the list was not interleaved.
 */
@ConsistentCopyVisibility
data class GBInterleaveTrackingProps internal constructor(
    /** The interleaving's tracking key, sent as `experiment_id`. */
    val experimentId: String? = null,
    /** The ranking id, sent as `ranking_id`. */
    val rankingId: String? = null,
)

/** The outcome of a [com.sdk.growthbook.GrowthBookSDK.interleave] call. */
@ConsistentCopyVisibility
data class GBInterleaveResult<T> internal constructor(
    /** The list to show, in order. Don't re-sort or filter it: the recorded positions would no longer match. */
    val result: List<T>,
    /** True when [result] was drafted from both rankers. */
    val inExperiment: Boolean,
    /**
     * The key of the ranker whose list was served when not interleaved. Null when interleaved, or
     * when the fallback config was used.
     */
    val variation: String?,
    /** Why [result] was not interleaved. Null when it was. */
    val reason: GBInterleaveReason?,
    val rankingId: String,
    val trackingProps: GBInterleaveTrackingProps,
) {
    /**
     * The properties to log with an engagement event on one item of the list, e.g. a click: the
     * item's id and, when the list was interleaved, the experiment and ranking ids the analysis
     * joins on.
     *
     * ```
     * gb.logEvent("Product Clicked", result.eventProperties(product.id))
     * ```
     */
    fun eventProperties(itemId: String): Map<String, GBValue> = buildMap {
        put("item_id", GBString(itemId))
        trackingProps.experimentId?.let { put("experiment_id", GBString(it)) }
        trackingProps.rankingId?.let { put("ranking_id", GBString(it)) }
    }
}

/** One item of an interleaved list. */
@ConsistentCopyVisibility
data class GBInterleavedItem internal constructor(
    val itemId: String,
    /**
     * The key of the ranker that drafted the item. Arbitrary for a tie, since both rankers picked
     * it; the supplying ranker for an item left after one ranker ran out, or a `maxItems` fill.
     */
    val variation: String,
    /** The item's 0-based index in the list. */
    val position: Int,
    /** False for ties, leftovers and fills. The analysis only counts competitive items. */
    val competitive: Boolean,
)

/** One interleaved impression, reported once per [com.sdk.growthbook.GrowthBookSDK.interleave] call that drafted. */
@ConsistentCopyVisibility
data class GBInterleaveExposure internal constructor(
    /** Milliseconds since the Unix epoch. */
    val timestamp: Long,
    /** The interleaving's tracking key. */
    val experimentId: String,
    val rankingId: String,
    val hashAttribute: String,
    val hashValue: String,
    val items: List<GBInterleavedItem>,
)

/** The exposure as event properties, under the keys the other GrowthBook SDKs use. */
internal fun GBInterleaveExposure.toEventProperties(): Map<String, GBValue> = mapOf(
    "timestamp" to GBNumber(timestamp),
    "experimentId" to GBString(experimentId),
    "rankingId" to GBString(rankingId),
    "hashAttribute" to GBString(hashAttribute),
    "hashValue" to GBString(hashValue),
    "items" to GBArray(items.map { item ->
        GBJson(
            mapOf(
                "itemId" to GBString(item.itemId),
                "variation" to GBString(item.variation),
                "position" to GBNumber(item.position),
                "competitive" to GBBoolean(item.competitive),
            )
        )
    }),
)
