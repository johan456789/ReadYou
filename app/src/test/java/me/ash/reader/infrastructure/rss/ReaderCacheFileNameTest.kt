package me.ash.reader.infrastructure.rss

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderCacheFileNameTest {

    @Test
    fun fileNameIsStableSha256Hex() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855.html",
            readerCacheFileName(""),
        )
        assertEquals(readerCacheFileName("1\$abc"), readerCacheFileName("1\$abc"))
    }

    @Test
    fun concurrentCallsNeverReturnAnotherArticlesName() {
        // Same-length ids, like real "accountId$guid" ids: the shape under which
        // a shared MessageDigest handed one article's name to another.
        val ids = (0 until 64).map { "1\$article-%04d".format(it) }
        val expected = ids.associateWith { readerCacheFileName(it) }
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val mismatches = java.util.concurrent.atomic.AtomicInteger()
        repeat(8) { worker ->
            pool.execute {
                start.await()
                repeat(5_000) { i ->
                    val id = ids[(i + worker) % ids.size]
                    if (readerCacheFileName(id) != expected[id]) mismatches.incrementAndGet()
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(0, mismatches.get())
    }
}
