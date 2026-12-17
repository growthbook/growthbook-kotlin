package com.sdk.growthbook.serializable_model

import com.sdk.growthbook.features.FeaturesDataModel
import kotlinx.serialization.Serializable
import com.sdk.growthbook.model.parseInterleavings
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Data class for Feature API Response
 */
@Serializable
internal data class SerializableFeaturesDataModel(
    val features: Map<String, SerializableGBFeature>? = null,
    val encryptedFeatures: String? = null,
    val savedGroups: JsonObject? = null,
    val encryptedSavedGroups: String? = null,
    val contextualBandits: Map<String, SerializableGBContextualBandit>? = null,
    val encryptedContextualBandits: String? = null,
    // Kept as raw JSON and parsed leniently by hand: a malformed interleavings section must not
    // fail the decode of the whole payload, features included.
    val interleavings: JsonElement? = null,
    val encryptedInterleavings: String? = null,
    val cachedAt: Long? = null
)

internal fun SerializableFeaturesDataModel.gbDeserialize() =
    FeaturesDataModel(
        features = features?.mapValues { it.value.gbDeserialize() },
        encryptedFeatures = encryptedFeatures,
        savedGroups = savedGroups,
        encryptedSavedGroups = encryptedSavedGroups,
        contextualBandits = contextualBandits?.mapValues { it.value.gbDeserialize() },
        encryptedContextualBandits = encryptedContextualBandits,
        interleavings = parseInterleavings(interleavings),
        encryptedInterleavings = encryptedInterleavings,
    )
