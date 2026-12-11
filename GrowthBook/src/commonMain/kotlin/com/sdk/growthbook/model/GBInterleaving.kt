package com.sdk.growthbook.model

import com.sdk.growthbook.kotlinx.serialization.from
import com.sdk.growthbook.kotlinx.serialization.gbSerialize
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * An interleaving experiment as the payload carries it, keyed by experiment key under
 * `interleavings`. It compares two rankers by drafting one list from both: see
 * [com.sdk.growthbook.GrowthBookSDK.interleave].
 *
 * SDK-owned, so the constructor is internal and fields can be added without breaking callers.
 */
@ConsistentCopyVisibility
data class GBInterleaving internal constructor(

    /** Reported on exposures as the experiment id, which the analysis joins clicks on. */
    val trackingKey: String = "",

    /** The attribute that identifies the user on exposures. */
    val hashAttribute: String = "",

    /** Seeds the coin that decides which ranker picks first in each round of the draft. */
    val seed: String = "",

    /** The rankers, the control first. Interleaving needs exactly two. */
    val variations: List<GBInterleavingVariation> = emptyList(),
)

/**
 * One ranker of an interleaving experiment: its [key], reported on exposures, and its [config]
 * as authored in GrowthBook, handed as-is to the caller's ranking function.
 */
@ConsistentCopyVisibility
data class GBInterleavingVariation internal constructor(
    val key: String = "",
    val config: GBValue = GBNull,
)

/**
 * Parses an `interleavings` section leniently, like the reference SDKs: a bad section must never
 * block the payload it arrived with. A section that isn't an object yields no interleavings, and a
 * field of the wrong type is left empty — such a definition then fails the two-ranker check and
 * serves the fallback rather than failing.
 */
internal fun parseInterleavings(section: JsonElement?): Map<String, GBInterleaving>? {
    if (section == null) return null
    val obj = section as? JsonObject ?: return emptyMap()
    return obj.mapValues { (_, definition) -> parseInterleaving(definition) }
}

private fun parseInterleaving(definition: JsonElement): GBInterleaving {
    val obj = definition as? JsonObject ?: return GBInterleaving()
    return GBInterleaving(
        trackingKey = obj.stringField("trackingKey"),
        hashAttribute = obj.stringField("hashAttribute"),
        seed = obj.stringField("seed"),
        variations = (obj["variations"] as? JsonArray)
            ?.map { variation ->
                val v = variation as? JsonObject
                GBInterleavingVariation(
                    key = v?.stringField("key").orEmpty(),
                    config = v?.get("config")?.let { GBValue.from(it) } ?: GBNull,
                )
            }
            .orEmpty(),
    )
}

private fun JsonObject.stringField(name: String): String =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

/** The wire shape back, for the feature cache. */
internal fun Map<String, GBInterleaving>.toJsonElement(): JsonElement =
    JsonObject(
        mapValues { (_, definition) ->
            buildJsonObject {
                put("trackingKey", JsonPrimitive(definition.trackingKey))
                put("hashAttribute", JsonPrimitive(definition.hashAttribute))
                put("seed", JsonPrimitive(definition.seed))
                put("variations", JsonArray(definition.variations.map { variation ->
                    buildJsonObject {
                        put("key", JsonPrimitive(variation.key))
                        put("config", variation.config.gbSerialize())
                    }
                }))
            }
        }
    )
