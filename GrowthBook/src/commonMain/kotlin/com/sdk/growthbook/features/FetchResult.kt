package com.sdk.growthbook.features

/**
 * Outcome of a single coalesced network refresh round, returned by
 * [FeaturesViewModel.awaitRefresh]. Lets a suspending caller (e.g.
 * suspendFeature()) observe how the shared in-flight refresh completed
 * without polling delegate state.
 */
internal enum class FetchResult {
    Success,
    Failed,
    NotModified,

    /**
     * A newer round made this one irrelevant, so its outcome was dropped (see [NetworkRound] and
     * [FeaturesViewModel.performNetworkRound]):
     * - remote eval: a newer generation exists, so this round's payload or failure was discarded;
     * - GET: this round failed (or timed out) after another GET round had already delivered, so its
     *   failure was not reported.
     *
     * It is deliberately neither [Success] (nothing was applied) nor [Failed] (nothing is wrong with
     * the current state): a caller awaiting the older attributes must NOT be told the refresh
     * succeeded, or it could return a stale evaluation. The awaiter should instead re-check the
     * current state (i.e. loop and await again).
     */
    Superseded
}
