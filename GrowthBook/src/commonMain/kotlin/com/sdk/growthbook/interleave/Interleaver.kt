package com.sdk.growthbook.interleave

import com.sdk.growthbook.logger.GB
import com.sdk.growthbook.model.GBArray
import com.sdk.growthbook.model.GBBoolean
import com.sdk.growthbook.model.GBInterleaving
import com.sdk.growthbook.model.GBJson
import com.sdk.growthbook.model.GBNull
import com.sdk.growthbook.model.GBNumber
import com.sdk.growthbook.model.GBString
import com.sdk.growthbook.model.GBValue
import com.sdk.growthbook.utils.GBUtils
import com.sdk.growthbook.utils.isJsTruthy
import com.sdk.growthbook.utils.toJsString
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal const val INTERLEAVE_FEATURE_PREFIX = "\$interleave:"

/** What [interleave] reads from one snapshot of the SDK, so a payload update mid-call can't mix generations. */
internal class InterleaveInputs(
    val interleavings: Map<String, GBInterleaving>?,
    val attributes: Map<String, GBValue>,
    /** False when the SDK is disabled or in QA mode: experiments are off. */
    val experimentsEnabled: Boolean,
    /** Evaluates a feature against the same snapshot. */
    val evaluateFeature: (featureId: String) -> GBValue?,
    val reportExposure: (GBInterleaveExposure) -> Unit,
)

/**
 * Team-draft interleaving of an experiment's two rankers, following the reference SDKs: see
 * [com.sdk.growthbook.GrowthBookSDK.interleave] for the contract.
 */
@OptIn(ExperimentalUuidApi::class)
internal suspend fun <T> runInterleave(
    inputs: InterleaveInputs,
    key: String,
    fallbackConfig: GBValue,
    rankingId: String?,
    enabled: Boolean,
    maxItems: Int?,
    getItemId: ((T) -> String)?,
    getList: suspend (config: GBValue) -> List<T>,
): GBInterleaveResult<T> {
    require(maxItems == null || maxItems >= 0) { "maxItems must not be negative" }
    val itemId: (T) -> String = getItemId ?: ::defaultItemId
    val ranking = rankingId ?: Uuid.random().toString()

    val definition = inputs.interleavings?.get(key)
    val variations = definition?.variations.orEmpty()

    // maxItems caps every list this returns, not just the drafted one
    fun cap(items: List<T>) = if (maxItems == null || items.size <= maxItems) items else items.take(maxItems)

    fun notInterleaved(variation: String?, reason: GBInterleaveReason, items: List<T>) =
        GBInterleaveResult(
            result = cap(items),
            inExperiment = false,
            variation = variation,
            reason = reason,
            rankingId = ranking,
            trackingProps = GBInterleaveTrackingProps(),
        )

    // Serves one ranker's list, or the fallback config's for index -1
    suspend fun serve(index: Int, reason: GBInterleaveReason): GBInterleaveResult<T> {
        val variation = variations.getOrNull(index)
        return notInterleaved(variation?.key, reason, getList(variation?.config ?: fallbackConfig))
    }

    if (!enabled || !inputs.experimentsEnabled) {
        return serve(if (variations.isEmpty()) -1 else 0, GBInterleaveReason.DISABLED)
    }
    if (definition == null || variations.size != 2) {
        return serve(-1, GBInterleaveReason.NO_EXPERIMENT)
    }

    val flag = inputs.evaluateFeature(INTERLEAVE_FEATURE_PREFIX + key)
    val hashValue = interleaveHashValue(inputs.attributes[definition.hashAttribute])
    if (flag !is GBJson || flag["interleave"]?.isJsTruthy() != true) {
        // Without the hash attribute the flag's rule is skipped too, and the missing attribute is
        // the cause worth reporting
        val reason = if (hashValue == null) GBInterleaveReason.NO_HASH_ATTRIBUTE else GBInterleaveReason.NOT_TARGETED
        // A flag that isn't interleaving serves its value, a ranker's key
        return if (flag is GBString) {
            serve(variations.indexOfFirst { it.key == flag.value }, reason)
        } else {
            serve(0, reason)
        }
    }
    if (hashValue == null) return serve(0, GBInterleaveReason.NO_HASH_ATTRIBUTE)

    val (control, treatment) = fetchBoth(getList, variations[0].config, variations[1].config)
    val treatmentItems = treatment.getOrElse { error ->
        // A broken ranker shouldn't take the other one's list down with it. The exception's type
        // only: its message is the caller's and may carry the query or other user data.
        GB.error(
            "GrowthBook: interleave ranker '${variations[1].key}' of '$key' failed " +
                "(${error::class.simpleName}), serving '${variations[0].key}'",
            null,
        )
        return notInterleaved(variations[0].key, GBInterleaveReason.RANKER_FAILED, control)
    }

    val lists = listOf(control, treatmentItems)
    val ids = lists.map { items -> items.map(itemId) }
    if (ids.any { list -> list.any { it.isEmpty() } }) {
        GB.error("GrowthBook: interleave needs an id for every item of '$key', pass getItemId", null)
        return notInterleaved(variations[0].key, GBInterleaveReason.NO_ITEM_ID, control)
    }

    // One hash per round, split at the midpoint: hashV2 buckets into 10000, so this is a fair coin
    val picks = teamDraft(
        ids = ids,
        firstPicker = { round ->
            val coin = GBUtils.hash(stringValue = "$ranking:$round", hashVersion = 2, seed = definition.seed) ?: 0.0
            if (coin < 0.5) 0 else 1
        },
        maxItems = maxItems,
    )

    val items = picks.map { lists[it.ranker][it.index] }
    val meta = picks.mapIndexed { position, pick ->
        GBInterleavedItem(
            itemId = ids[pick.ranker][pick.index],
            variation = variations[pick.ranker].key,
            position = position,
            competitive = pick.competitive,
        )
    }

    inputs.reportExposure(
        GBInterleaveExposure(
            timestamp = Clock.System.now().toEpochMilliseconds(),
            experimentId = definition.trackingKey,
            rankingId = ranking,
            hashAttribute = definition.hashAttribute,
            hashValue = hashValue,
            items = meta,
        )
    )

    return GBInterleaveResult(
        result = items,
        inExperiment = true,
        variation = null,
        reason = null,
        rankingId = ranking,
        trackingProps = GBInterleaveTrackingProps(experimentId = definition.trackingKey, rankingId = ranking),
    )
}

/**
 * Fetches both rankers' lists concurrently. The control's failure is the caller's: the control is
 * the default, so nothing is left to serve. The treatment's failure is returned instead, so it
 * only costs the interleaving.
 */
private suspend fun <T> fetchBoth(
    getList: suspend (GBValue) -> List<T>,
    control: GBValue,
    treatment: GBValue,
): Pair<List<T>, Result<List<T>>> = coroutineScope {
    val treatmentList = async {
        try {
            Result.success(getList(treatment))
        } catch (t: Throwable) {
            // A cancellation of this scope is not a ranker failure
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            Result.failure(t)
        }
    }
    val controlList = try {
        getList(control)
    } catch (t: Throwable) {
        treatmentList.cancel()
        throw t
    }
    controlList to treatmentList.await()
}

/**
 * The id of an item that carries its own: strings and numbers are their own ids, and a JSON
 * object or map uses its `id` field. Empty for anything else, which then needs `getItemId`.
 */
internal fun defaultItemId(item: Any?): String = when (item) {
    is String -> item
    is Number -> GBNumber(item).toJsString()
    is GBString -> item.value
    is GBNumber -> item.toJsString()
    is GBJson -> scalarId(item["id"])
    is Map<*, *> -> scalarId(item["id"])
    else -> ""
}

/** An object's `id` field as an id: only a string or a number is one. */
private fun scalarId(value: Any?): String = when (value) {
    is String, is Number, is GBString, is GBNumber -> defaultItemId(value)
    else -> ""
}

/**
 * A hash attribute's value as the exposure records it (JS `String(value)`), or null when it is
 * missing or falsy — null, false, 0, NaN and "" — as the reference SDK tests it.
 */
internal fun interleaveHashValue(value: GBValue?): String? {
    if (value == null || !value.isJsTruthy()) return null
    return when (value) {
        is GBString -> value.value
        is GBNumber -> value.toJsString()
        is GBBoolean -> value.value.toString()
        is GBJson -> "[object Object]"
        is GBArray -> value.jsString()
        GBNull, GBValue.Unknown -> null
    }
}

/** JS `String(value)` for an array element: null and undefined become "", unlike in [interleaveHashValue]. */
private fun GBValue.jsString(): String = when (this) {
    is GBString -> value
    is GBNumber -> toJsString()
    is GBBoolean -> value.toString()
    is GBJson -> "[object Object]"
    is GBArray -> joinToString(",") { it.jsString() }
    GBNull, GBValue.Unknown -> ""
}
