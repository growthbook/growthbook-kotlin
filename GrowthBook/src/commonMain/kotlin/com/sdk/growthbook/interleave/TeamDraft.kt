package com.sdk.growthbook.interleave

/** One item of a drafted list: the ranker it came from and its index in that ranker's list. */
internal data class DraftPick(val ranker: Int, val index: Int, val competitive: Boolean)

/**
 * Team-draft interleaving over the two rankers' item ids, as the reference SDK drafts.
 *
 * Each round, [firstPicker] says which ranker (0 or 1) picks first; each ranker then takes its
 * highest-ranked item not already placed. A shared top is placed once as a non-competitive tie, so
 * the two items placed in a competitive round are always distinct. Once one ranker runs out, the
 * other's remainder is placed as non-competitive. [maxItems] caps the list; a round places two
 * items, so a single slot an earlier tie left is filled non-competitively.
 */
internal fun teamDraft(
    ids: List<List<String>>,
    firstPicker: (round: Int) -> Int,
    maxItems: Int?,
): List<DraftPick> {
    val picks = ArrayList<DraftPick>()
    val taken = HashSet<String>()
    val cursors = IntArray(2)

    fun next(ranker: Int): Int? {
        val list = ids[ranker]
        var c = cursors[ranker]
        while (c < list.size && list[c] in taken) c++
        cursors[ranker] = c
        return if (c < list.size) c else null
    }

    fun place(ranker: Int, index: Int, competitive: Boolean) {
        taken += ids[ranker][index]
        picks += DraftPick(ranker, index, competitive)
    }

    fun capped(count: Int) = maxItems != null && picks.size + count > maxItems

    var round = 0
    while (true) {
        val first = firstPicker(round++)
        val second = 1 - first
        val firstIndex = next(first)
        val secondIndex = next(second)

        if (firstIndex != null && secondIndex != null) {
            if (ids[first][firstIndex] == ids[second][secondIndex]) {
                if (capped(1)) break
                place(first, firstIndex, competitive = false)
                continue
            }
            if (capped(2)) {
                if (!capped(1)) place(first, firstIndex, competitive = false)
                break
            }
            place(first, firstIndex, competitive = true)
            place(second, secondIndex, competitive = true)
            continue
        }

        // One ranker is out of items; the other's remainder isn't competitive
        val ranker = when {
            firstIndex != null -> first
            secondIndex != null -> second
            else -> break
        }
        if (capped(1)) break
        place(ranker, firstIndex ?: secondIndex!!, competitive = false)
    }
    return picks
}
