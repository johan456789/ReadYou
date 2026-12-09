package me.ash.reader.domain.service

import java.util.Date

/**
 * Pure admission policy for Top picks: the best-scoring article from each
 * feed, at most [PER_FEED_CAP] per feed, with no overall limit. Every feed
 * with unread articles gets one pick, so feeds you rarely open still show up
 * (at the bottom), which also gives them exposure to learn from.
 *
 * Plain data-in/data-out so the contract is unit testable without a database.
 */
internal object RankAdmission {

    /** One pick per feed: Top picks is for breadth across feeds. */
    const val PER_FEED_CAP = 1

    data class Entry(
        val articleId: String,
        val feedId: String,
        val date: Date,
        val score: Float,
    )

    fun admit(candidates: List<Entry>): Set<String> {
        val admittedIds = LinkedHashSet<String>()
        val perFeedCount = HashMap<String, Int>()
        for (candidate in candidates.sortedByDescending { it.score }) {
            val count = perFeedCount.getOrDefault(candidate.feedId, 0)
            if (count >= PER_FEED_CAP) continue
            perFeedCount[candidate.feedId] = count + 1
            admittedIds.add(candidate.articleId)
        }
        return admittedIds
    }
}
