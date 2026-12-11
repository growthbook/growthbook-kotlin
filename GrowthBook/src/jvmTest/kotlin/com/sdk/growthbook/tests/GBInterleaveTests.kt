package com.sdk.growthbook.tests

import com.sdk.growthbook.GBSDKBuilder
import com.sdk.growthbook.GrowthBookSDK
import com.sdk.growthbook.features.FeaturePayloadDecoder
import com.sdk.growthbook.features.FeaturesDataModel
import com.sdk.growthbook.features.gbSerialize
import com.sdk.growthbook.interleave.GB_INTERLEAVE_EXPOSURE_EVENT
import com.sdk.growthbook.interleave.GBInterleaveExposure
import com.sdk.growthbook.interleave.GBInterleaveReason
import com.sdk.growthbook.interleave.GBInterleavedItem
import com.sdk.growthbook.interleave.defaultItemId
import com.sdk.growthbook.interleave.interleaveHashValue
import com.sdk.growthbook.interleave.teamDraft
import com.sdk.growthbook.kotlinx.serialization.from
import com.sdk.growthbook.model.GBArray
import com.sdk.growthbook.model.GBBoolean
import com.sdk.growthbook.model.GBExperiment
import com.sdk.growthbook.model.GBExperimentResult
import com.sdk.growthbook.model.GBJson
import com.sdk.growthbook.model.GBNull
import com.sdk.growthbook.model.GBNumber
import com.sdk.growthbook.model.GBString
import com.sdk.growthbook.model.GBValue
import com.sdk.growthbook.model.parseInterleavings
import com.sdk.growthbook.plugin.tracking.CustomEventReceiver
import com.sdk.growthbook.plugin.tracking.GrowthBookPlugin
import com.sdk.growthbook.sandbox.CachingJvm
import com.sdk.growthbook.serializable_model.SerializableFeaturesDataModel
import com.sdk.growthbook.serializable_model.gbDeserialize
import com.sdk.growthbook.utils.DefaultCrypto
import com.sdk.growthbook.utils.decodeBase64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GBInterleaveTests {

    @Rule
    @JvmField
    var tempFolder = TemporaryFolder()

    // Cache reads happen even with writes off, so point them at an empty dir per test
    @BeforeTest
    fun setUp() {
        CachingJvm.baseDir = tempFolder.newFolder()
    }

    private val cases: JsonObject by lazy {
        val usrDir = System.getProperty("user.dir")
        Json.parseToJsonElement(
            java.io.File("$usrDir/src/jvmTest/kotlin/com/sdk/growthbook/tests/cases.json").readText()
        ).jsonObject
    }

    private fun sdk(
        payload: String,
        attributes: Map<String, GBValue> = mapOf("id" to GBString("u1")),
        enabled: Boolean? = null,
        qaMode: Boolean? = null,
        encryptionKey: String? = null,
        configure: GBSDKBuilder.() -> Unit = {},
    ): GrowthBookSDK = GBSDKBuilder(
        "test-key",
        "https://cdn.growthbook.io",
        attributes = attributes,
        encryptionKey = encryptionKey,
        trackingCallback = { _: GBExperiment, _: GBExperimentResult? -> },
        networkDispatcher = MockNetworkClient(null, null),
        cachingEnabled = false,
    )
        .setInitialPayload(payload)
        .apply {
            enabled?.let { setEnabled(it) }
            qaMode?.let { setQAMode(it) }
            configure()
        }
        .initialize()

    // region spec

    @Test
    fun teamDraftSpec() {
        val failures = mutableListOf<String>()
        for (case in cases.getValue("teamDraft").jsonArray) {
            val c = case.jsonArray
            val name = c[0].jsonPrimitive.content
            val lists = listOf(c[1].jsonArray, c[2].jsonArray)
            val firstPickers = c[3].jsonArray.map { it.jsonPrimitive.intOrNull!! }
            val maxItems = c[4].jsonPrimitive.intOrNull
            val expected = c[5].jsonObject

            val ids = lists.map { list -> list.map { defaultItemId(GBValue.from(it)) } }
            val picks = teamDraft(ids, { round -> firstPickers[round % firstPickers.size] }, maxItems)

            val items = JsonArray(picks.map { lists[it.ranker][it.index] })
            val meta = picks.mapIndexed { position, pick ->
                GBInterleavedItem(ids[pick.ranker][pick.index], listOf("A", "B")[pick.ranker], position, pick.competitive)
            }
            if (items != expected.getValue("items") || meta != expected.getValue("meta").toItems()) {
                failures += "$name: got $items / $meta"
            }
        }
        assertEquals(emptyList(), failures)
    }

    @Test
    fun interleaveSpec() = runTest {
        val failures = mutableListOf<String>()
        for (case in cases.getValue("interleave").jsonArray) {
            val c = case.jsonArray
            val name = c[0].jsonPrimitive.content
            val env = c[1].jsonObject
            val opts = c[2].jsonObject
            val expected = c[3].jsonObject

            val exposures = mutableListOf<GBInterleaveExposure>()
            val gb = sdk(
                payload = env.getValue("payload").toString(),
                attributes = (env["attributes"] as? JsonObject).orEmpty().mapValues { GBValue.from(it.value) },
                enabled = env["enabled"]?.jsonPrimitive?.booleanOrNull,
                qaMode = env["qaMode"]?.jsonPrimitive?.booleanOrNull,
            ) { setInterleaveExposureHandler { exposures += it } }
            val lists = opts.getValue("lists").jsonObject

            val outcome = runCatching {
                gb.interleave(
                    key = opts.getValue("key").jsonPrimitive.content,
                    fallbackConfig = GBValue.from(opts.getValue("fallbackConfig")),
                    rankingId = opts.getValue("rankingId").jsonPrimitive.content,
                    enabled = opts["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    maxItems = opts["maxItems"]?.jsonPrimitive?.intOrNull,
                ) { config ->
                    val listName = ((config as? GBJson)?.get("list") as? GBString)?.value
                    val list = lists[listName] ?: error("no list $listName")
                    list.jsonArray.map { GBValue.from(it) }
                }
            }

            if (expected["error"]?.jsonPrimitive?.booleanOrNull == true) {
                if (outcome.isSuccess || exposures.isNotEmpty()) failures += "$name: expected an error"
                continue
            }
            val result = outcome.getOrElse { failures += "$name: threw $it"; continue }
            val expectedExposure = expected["exposure"]?.takeUnless { it is JsonNull }?.jsonObject
            val problems = listOfNotNull(
                "result".takeIf { result.result != expected.getValue("result").jsonArray.map { GBValue.from(it) } },
                "inExperiment".takeIf {
                    result.inExperiment != expected.getValue("inExperiment").jsonPrimitive.booleanOrNull
                },
                "variation".takeIf { result.variation != expected["variation"]?.jsonPrimitive?.content },
                "trackingProps".takeIf {
                    val props = expected.getValue("trackingProps").jsonObject
                    result.trackingProps.experimentId != props["experiment_id"]?.jsonPrimitive?.content ||
                        result.trackingProps.rankingId != props["ranking_id"]?.jsonPrimitive?.content
                },
                "reason".takeIf { result.inExperiment == (result.reason != null) },
                "exposure".takeIf {
                    if (expectedExposure == null) exposures.isNotEmpty()
                    else exposures.size != 1 || exposures[0].timestamp <= 0 ||
                        exposures[0].copy(timestamp = 0) != expectedExposure.toExposure()
                },
            )
            if (problems.isNotEmpty()) failures += "$name: $problems (got $result, $exposures)"
        }
        assertEquals(emptyList(), failures)
    }

    private fun JsonElement.toItems() = jsonArray.map { element ->
        val o = element.jsonObject
        GBInterleavedItem(
            itemId = o.getValue("itemId").jsonPrimitive.content,
            variation = o.getValue("variation").jsonPrimitive.content,
            position = o.getValue("position").jsonPrimitive.intOrNull!!,
            competitive = o.getValue("competitive").jsonPrimitive.booleanOrNull!!,
        )
    }

    private fun JsonObject.toExposure() = GBInterleaveExposure(
        timestamp = 0,
        experimentId = getValue("experimentId").jsonPrimitive.content,
        rankingId = getValue("rankingId").jsonPrimitive.content,
        hashAttribute = getValue("hashAttribute").jsonPrimitive.content,
        hashValue = getValue("hashValue").jsonPrimitive.content,
        items = getValue("items").toItems(),
    )

    // endregion

    // region API

    private val payload = """
        {
          "features": {
            "${'$'}interleave:search": {
              "defaultValue": "popular",
              "rules": [{"id": "r", "force": {"interleave": true}, "coverage": 1, "hashAttribute": "id",
                         "seed": "search-seed", "hashVersion": 2}]
            }
          },
          "interleavings": {
            "search": {
              "trackingKey": "search-tk", "hashAttribute": "id", "seed": "search-seed",
              "variations": [
                {"key": "popular", "config": {"list": "popular"}},
                {"key": "buyers-pick", "config": {"list": "buyers"}}
              ]
            }
          }
        }
    """.trimIndent()

    private val rankings = mapOf(
        "popular" to listOf("a", "b", "c", "d", "e"),
        "buyers" to listOf("a", "x", "c", "y", "z"),
        "fallback" to listOf("f1", "f2"),
    )

    private val fallback = GBJson(mapOf("list" to GBString("fallback")))

    private fun rank(config: GBValue): List<String> =
        rankings.getValue((((config as GBJson)["list"]) as GBString).value)

    @Test
    fun stringItemsDraftWithoutGetItemId() = runTest {
        val result = sdk(payload).interleave("search", fallback, rankingId = "r1") { rank(it) }

        assertTrue(result.inExperiment)
        assertEquals(listOf("a", "b", "x", "c", "d", "y", "e", "z"), result.result)
        assertNull(result.reason)
        assertEquals("search-tk", result.trackingProps.experimentId)
        assertEquals("r1", result.trackingProps.rankingId)
    }

    @Test
    fun rankingIdDefaultsToAFreshUuid() = runTest {
        val gb = sdk(payload)
        val first = gb.interleave("search", fallback) { rank(it) }
        val second = gb.interleave("search", fallback) { rank(it) }

        assertEquals(36, first.rankingId.length)
        assertNotEquals(first.rankingId, second.rankingId)
    }

    @Test
    fun sameRankingIdReplaysTheSameList() = runTest {
        val gb = sdk(payload)
        val runs = (1..3).map { gb.interleave("search", fallback, rankingId = "page-1") { rank(it) }.result }
        assertEquals(1, runs.toSet().size)
    }

    @Test
    fun objectItemsNeedGetItemIdWhenTheyHaveNoIdField() = runTest {
        data class Product(val sku: String)

        val gb = sdk(payload)
        val withoutId = gb.interleave("search", fallback, rankingId = "r1") { c -> rank(c).map(::Product) }
        val withId = gb.interleave("search", fallback, rankingId = "r1", getItemId = Product::sku) { c ->
            rank(c).map(::Product)
        }

        assertFalse(withoutId.inExperiment)
        assertEquals(GBInterleaveReason.NO_ITEM_ID, withoutId.reason)
        assertEquals("popular", withoutId.variation)
        assertTrue(withId.inExperiment)
        assertEquals("abxcdyez", withId.result.joinToString("") { it.sku })
    }

    @Test
    fun rankersAreFetchedConcurrently() = runTest {
        val bothStarted = CompletableDeferred<Unit>()
        var started = 0
        val result = sdk(payload).interleave("search", fallback, rankingId = "r1") { config ->
            if (++started == 2) bothStarted.complete(Unit)
            // Deadlocks unless the second call starts while the first is suspended here
            bothStarted.await()
            rank(config)
        }
        assertTrue(result.inExperiment)
    }

    @Test
    fun secondRankerFailureServesTheFirst() = runTest {
        val result = sdk(payload).interleave("search", fallback, rankingId = "r1", maxItems = 2) { config ->
            if (rank(config) == rankings["buyers"]) throw IllegalStateException("ranker down")
            rank(config)
        }

        assertFalse(result.inExperiment)
        assertEquals(GBInterleaveReason.RANKER_FAILED, result.reason)
        assertEquals("popular", result.variation)
        assertEquals(listOf("a", "b"), result.result)
    }

    @Test
    fun firstRankerFailureIsThrown() = runTest {
        val exposures = mutableListOf<GBInterleaveExposure>()
        val gb = sdk(payload) { setInterleaveExposureHandler { exposures += it } }

        assertFailsWith<IllegalStateException> {
            gb.interleave("search", fallback, rankingId = "r1") { config ->
                if (rank(config) == rankings["popular"]) throw IllegalStateException("ranker down")
                rank(config)
            }
        }
        assertTrue(exposures.isEmpty())
    }

    @Test
    fun disabledCallServesTheFirstRanker() = runTest {
        val result = sdk(payload).interleave("search", fallback, enabled = false) { rank(it) }

        assertEquals(GBInterleaveReason.DISABLED, result.reason)
        assertEquals("popular", result.variation)
        assertEquals(rankings["popular"], result.result)
    }

    @Test
    fun unknownKeyServesTheFallbackConfig() = runTest {
        val result = sdk(payload).interleave("nope", fallback) { rank(it) }

        assertEquals(GBInterleaveReason.NO_EXPERIMENT, result.reason)
        assertNull(result.variation)
        assertEquals(rankings["fallback"], result.result)
    }

    @Test
    fun missingHashAttributeIsReported() = runTest {
        val result = sdk(payload, attributes = emptyMap()).interleave("search", fallback) { rank(it) }

        assertEquals(GBInterleaveReason.NO_HASH_ATTRIBUTE, result.reason)
        assertEquals("popular", result.variation)
    }

    @Test
    fun exposureReachesEventLoggerAndCustomEventPlugins() = runTest {
        val logged = mutableListOf<Pair<String, Map<String, GBValue>>>()
        val plugin = RecordingPlugin()
        val gb = sdk(payload) {
            setEventLogger { name, properties, _ -> logged += name to properties }
            setPlugins(listOf(plugin))
        }

        gb.interleave("search", fallback, rankingId = "r1", maxItems = 2) { rank(it) }

        // The $interleave: flag's own evaluation is logged too, as in the reference SDK
        assertEquals(listOf("Feature Evaluated", "Interleave Exposure"), logged.map { it.first })
        val properties = logged.single { it.first == GB_INTERLEAVE_EXPOSURE_EVENT }.second
        assertEquals(GBString("search-tk"), properties["experimentId"])
        assertEquals(GBString("r1"), properties["rankingId"])
        assertEquals(GBString("id"), properties["hashAttribute"])
        assertEquals(GBString("u1"), properties["hashValue"])
        assertTrue((properties["timestamp"] as GBNumber).value.toLong() > 0)
        assertEquals(
            GBArray(
                listOf(
                    GBJson(
                        mapOf(
                            "itemId" to GBString("a"),
                            "variation" to GBString("popular"),
                            "position" to GBNumber(0),
                            "competitive" to GBBoolean(false),
                        )
                    ),
                    GBJson(
                        mapOf(
                            "itemId" to GBString("b"),
                            "variation" to GBString("popular"),
                            "position" to GBNumber(1),
                            "competitive" to GBBoolean(false),
                        )
                    ),
                )
            ),
            properties["items"],
        )
        assertEquals(listOf(GB_INTERLEAVE_EXPOSURE_EVENT), plugin.events)
    }

    @Test
    fun throwingExposureHandlerDoesNotBreakServing() = runTest {
        val gb = sdk(payload) { setInterleaveExposureHandler { throw IllegalStateException("boom") } }

        val result = gb.interleave("search", fallback, rankingId = "r1") { rank(it) }

        assertTrue(result.inExperiment)
    }

    @Test
    fun eventPropertiesCarryTheJoinKeysOnlyWhenInterleaved() = runTest {
        val gb = sdk(payload)
        val drafted = gb.interleave("search", fallback, rankingId = "r1") { rank(it) }
        val single = gb.interleave("search", fallback, enabled = false) { rank(it) }

        assertEquals(
            mapOf(
                "item_id" to GBString("x"),
                "experiment_id" to GBString("search-tk"),
                "ranking_id" to GBString("r1"),
            ),
            drafted.eventProperties("x"),
        )
        assertEquals(mapOf<String, GBValue>("item_id" to GBString("x")), single.eventProperties("x"))
    }

    @Test
    fun negativeMaxItemsIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> {
            sdk(payload).interleave("search", fallback, maxItems = -1) { rank(it) }
        }
    }

    // endregion

    // region payload

    @Test
    fun rankersAreListedOnlyForInterleavableExperiments() {
        val gb = sdk(
            """
            {
              "features": {"${'$'}interleave:search": {"defaultValue": {"interleave": true}},
                           "${'$'}interleave:three": {"defaultValue": {"interleave": true}}},
              "interleavings": {
                "search": {"variations": [{"key": "a", "config": {"n": 1}}, {"key": "b", "config": {"n": 2}}]},
                "orphan": {"variations": [{"key": "a"}, {"key": "b"}]},
                "three": {"variations": [{"key": "a"}, {"key": "b"}, {"key": "c"}]}
              }
            }
            """.trimIndent()
        )

        assertEquals(setOf("search"), gb.getInterleaveRankers().keys)
        val rankers = gb.getInterleaveRankersForKey("search")
        assertEquals(listOf("a", "b"), rankers.map { it.key })
        assertEquals(GBJson(mapOf("n" to GBNumber(1))), rankers[0].config)
        assertTrue(gb.getInterleaveRankersForKey("orphan").isEmpty())
        assertTrue(gb.getInterleaveRankersForKey("missing").isEmpty())
    }

    @Test
    fun malformedInterleavingsDoNotBlockThePayload() {
        val gb = sdk("""{"features": {"f": {"defaultValue": true}}, "interleavings": ["not", "an", "object"]}""")

        assertTrue(gb.feature("f").on)
        assertTrue(gb.getInterleaveRankers().isEmpty())
    }

    @Test
    fun wrongTypedFieldsAreLeftEmpty() {
        val parsed = parseInterleavings(
            Json.parseToJsonElement(
                """{"s": {"trackingKey": 5, "seed": "s1", "variations": [{"key": "a"}, 7]}, "t": "x"}"""
            )
        )!!

        assertEquals("", parsed.getValue("s").trackingKey)
        assertEquals("s1", parsed.getValue("s").seed)
        assertEquals(listOf("a", ""), parsed.getValue("s").variations.map { it.key })
        assertEquals(GBNull, parsed.getValue("s").variations[0].config)
        assertTrue(parsed.getValue("t").variations.isEmpty())
        assertNull(parseInterleavings(null))
    }

    @Test
    fun interleavingsSurviveTheCacheRoundTrip() {
        val json = Json { ignoreUnknownKeys = true }
        val model = json.decodeFromString(SerializableFeaturesDataModel.serializer(), payload).gbDeserialize()

        val cached = json.encodeToString(SerializableFeaturesDataModel.serializer(), model.gbSerialize())
        val restored = json.decodeFromString(SerializableFeaturesDataModel.serializer(), cached).gbDeserialize()

        assertEquals(model.interleavings, restored.interleavings)
        assertEquals("search-tk", restored.interleavings!!.getValue("search").trackingKey)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun encryptedInterleavingsAreDecrypted() {
        val key = "Ns04T5n9+59rl2x3SlNHtQ=="
        val iv = ByteArray(16) { it.toByte() } // fixed IV: deterministic test vector
        val plain = """{"search": {"trackingKey": "tk", "variations": [{"key": "a"}, {"key": "b"}]}}"""
        val cipher = DefaultCrypto().encrypt(plain.encodeToByteArray(), decodeBase64(key), iv)
        val model = FeaturesDataModel(encryptedInterleavings = "${Base64.encode(iv)}.${Base64.encode(cipher)}")

        val decoded = FeaturePayloadDecoder(key).decode(model).interleavings

        assertEquals("tk", decoded!!.getValue("search").trackingKey)
        assertNull(FeaturePayloadDecoder("AAAAAAAAAAAAAAAAAAAAAA==").decode(model).interleavings)
    }

    @Test
    fun aPayloadWithFeaturesReplacesTheInterleavings() {
        val gb = sdk(payload)
        assertEquals(setOf("search"), gb.getInterleaveRankers().keys)

        // A payload without features keeps them; one with features but no interleavings drops them
        gb.invokeLegacyPayloadFetchedSuccessfully(null, JsonObject(emptyMap()), null, isRemote = true)
        assertEquals(setOf("search"), gb.getInterleaveRankers().keys)
        gb.invokeLegacyPayloadFetchedSuccessfully(gb.getFeatures(), null, null, isRemote = true)
        assertTrue(gb.getInterleaveRankers().isEmpty())
    }

    @Test
    fun hashValueFollowsJsTruthinessAndFormatting() {
        assertNull(interleaveHashValue(null))
        assertNull(interleaveHashValue(GBNull))
        assertNull(interleaveHashValue(GBString("")))
        assertNull(interleaveHashValue(GBNumber(0)))
        assertNull(interleaveHashValue(GBBoolean(false)))
        assertEquals("123", interleaveHashValue(GBNumber(123)))
        assertEquals("1.5", interleaveHashValue(GBNumber(1.5)))
        assertEquals("1", interleaveHashValue(GBNumber(1.0)))
        assertEquals("true", interleaveHashValue(GBBoolean(true)))
        assertEquals("[object Object]", interleaveHashValue(GBJson(emptyMap())))
        assertEquals("false,0,,a", interleaveHashValue(GBArray(listOf(GBBoolean(false), GBNumber(0), GBNull, GBString("a")))))
    }

    @Test
    fun defaultItemIds() {
        assertEquals("a", defaultItemId("a"))
        assertEquals("7", defaultItemId(7))
        assertEquals("7", defaultItemId(7L))
        assertEquals("1.5", defaultItemId(1.5))
        assertEquals("0.1", defaultItemId(0.1f))
        assertEquals("", defaultItemId(mapOf("id" to GBJson(mapOf("id" to GBString("x"))))))
        assertEquals("z", defaultItemId(mapOf("id" to GBString("z"))))
        assertEquals("2", defaultItemId(2.0))
        assertEquals("x", defaultItemId(GBJson(mapOf("id" to GBString("x")))))
        assertEquals("3", defaultItemId(GBJson(mapOf("id" to GBNumber(3)))))
        assertEquals("", defaultItemId(GBJson(mapOf("id" to GBJson(emptyMap())))))
        assertEquals("y", defaultItemId(mapOf("id" to "y")))
        assertEquals("", defaultItemId(mapOf("id" to mapOf("id" to "y"))))
        assertEquals("", defaultItemId(Any()))
        assertEquals("", defaultItemId(null))
    }

    // endregion

    private class RecordingPlugin : GrowthBookPlugin, CustomEventReceiver {
        val events = mutableListOf<String>()
        override fun onEvent(eventName: String, properties: Map<String, GBValue>, attributes: Map<String, GBValue>?) {
            events += eventName
        }
    }
}
