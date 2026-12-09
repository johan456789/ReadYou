package me.ash.reader.domain.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class RankAdmissionTest {

    private fun entry(id: String, feed: String, score: Float) =
        RankAdmission.Entry(articleId = id, feedId = feed, date = Date(), score = score)

    @Test
    fun `every feed gets a pick with no overall limit`() {
        val candidates = (1..100).map { entry("a$it", "feed$it", it.toFloat()) }
        assertEquals(100, RankAdmission.admit(candidates).size)
    }

    @Test
    fun `per-feed cap limits any single feed`() {
        val candidates = (1..30).map { entry("a$it", "feed", it.toFloat()) }
        assertEquals(RankAdmission.PER_FEED_CAP, RankAdmission.admit(candidates).size)
    }

    @Test
    fun `each feed keeps its best article`() {
        val candidates =
            listOf(entry("low", "f1", 1f), entry("high", "f1", 9f), entry("mid", "f2", 5f))
        assertEquals(setOf("high", "mid"), RankAdmission.admit(candidates))
    }

    @Test
    fun `admitted ids are always a subset of the input`() {
        val refined = (1..10).map { entry("r$it", "f${it % 3}", it.toFloat()) }
        val admitted = RankAdmission.admit(refined)
        assertTrue(admitted.all { id -> refined.any { it.articleId == id } })
    }
}
