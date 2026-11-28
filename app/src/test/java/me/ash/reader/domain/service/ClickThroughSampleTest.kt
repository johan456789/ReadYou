package me.ash.reader.domain.service

import me.ash.reader.domain.model.insights.ReadingEvent
import me.ash.reader.domain.model.insights.ReadingEventContext
import me.ash.reader.domain.model.insights.ReadingEventType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class ClickThroughSampleTest {

    private fun impression(context: Int? = null, feedId: String? = "f", articleId: String? = "a") =
        ReadingEvent(
            accountId = 1,
            articleId = articleId,
            feedId = feedId,
            type = ReadingEventType.IMPRESSION,
            createdAt = Date(0),
            position = 3,
            context = context,
        )

    @Test
    fun `unread impressions are samples`() {
        assertTrue(TrainWorker.isClickThroughSample(impression()))
    }

    @Test
    fun `top picks impressions are excluded`() {
        assertFalse(
            TrainWorker.isClickThroughSample(
                impression(context = ReadingEventContext.IMPRESSION_SOURCE_TOP_PICKS)
            )
        )
    }

    @Test
    fun `impressions without ids or other event types are excluded`() {
        assertFalse(TrainWorker.isClickThroughSample(impression(feedId = null)))
        assertFalse(TrainWorker.isClickThroughSample(impression(articleId = null)))
        assertFalse(
            TrainWorker.isClickThroughSample(impression().copy(type = ReadingEventType.OPEN))
        )
    }
}
