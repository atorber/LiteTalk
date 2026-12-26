package dev.agentwechat.litetalk.mediacache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class BoundedRemoteImagesTest {
    @Test fun httpsUrl_acceptsOnlyHttpsWithHostUnlessUpgradeRequested() {
        assertEquals("https://cdn.example/a.jpg", BoundedRemoteImages.httpsUrl(" https://cdn.example/a.jpg "))
        assertNull(BoundedRemoteImages.httpsUrl(null))
        assertNull(BoundedRemoteImages.httpsUrl(""))
        assertNull(BoundedRemoteImages.httpsUrl("http://cdn.example/a.jpg"))
        assertNull(BoundedRemoteImages.httpsUrl("https:///no-host"))
        assertNull(BoundedRemoteImages.httpsUrl("file:///etc/passwd"))
        assertNull(BoundedRemoteImages.httpsUrl("https://cdn.example/a b.jpg"))
        assertNull(BoundedRemoteImages.httpsUrl("https://cdn.example/\u0000x"))
        assertEquals(
            "https://cdn.example/a.jpg",
            BoundedRemoteImages.httpsUrl("http://cdn.example/a.jpg", upgradeHttp = true),
        )
        assertNull(BoundedRemoteImages.httpsUrl("ftp://cdn.example/a.jpg", upgradeHttp = true))
    }

    @Test fun sampleSizeFor_capsLongestEdgeWithPowerOfTwo() {
        assertEquals(1, BoundedRemoteImages.sampleSizeFor(800, 600, 1024))
        assertEquals(2, BoundedRemoteImages.sampleSizeFor(800, 600, 480))
        assertEquals(8, BoundedRemoteImages.sampleSizeFor(1000, 1000, 240))
        assertEquals(16, BoundedRemoteImages.sampleSizeFor(2400, 1080, 240))
        assertEquals(16, BoundedRemoteImages.sampleSizeFor(4000, 100, 480))
        assertEquals(1, BoundedRemoteImages.sampleSizeFor(0, 100, 240))
        assertEquals(1, BoundedRemoteImages.sampleSizeFor(100, -1, 240))
        assertEquals(1, BoundedRemoteImages.sampleSizeFor(100, 100, 0))
        var sample = BoundedRemoteImages.sampleSizeFor(2400, 1080, 240)
        assertTrue(sample and (sample - 1) == 0)
        assertTrue(maxOf(2400, 1080) / sample <= 240)
        sample = 1
        while (maxOf(2400, 1080) / sample > 240) sample *= 2
        assertEquals(sample, BoundedRemoteImages.sampleSizeFor(2400, 1080, 240))
    }

    @Test fun readBounded_enforcesByteCapAndRejectsEmpty() {
        val data = ByteArray(10) { it.toByte() }
        assertEquals(10, BoundedRemoteImages.readBounded(ByteArrayInputStream(data), 10)!!.size)
        assertNull(BoundedRemoteImages.readBounded(ByteArrayInputStream(data), 9))
        assertNull(BoundedRemoteImages.readBounded(ByteArrayInputStream(ByteArray(0)), 10))
        assertNull(BoundedRemoteImages.readBounded(ByteArrayInputStream(data), 0))
        assertNull(BoundedRemoteImages.readBounded(ByteArrayInputStream(data), -1))
        val chunked = BoundedRemoteImages.readBounded(ByteArrayInputStream(data), 10, bufferSize = 3)
        assertEquals(10, chunked!!.size)
        val exact = BoundedRemoteImages.readBounded(ByteArrayInputStream(data), 5, bufferSize = 5)
        assertNull(exact)
    }

    @Test fun readBounded_rejectsStreamThatOnlyReturnsZeroForever() {
        var reads = 0
        val zeroStream = object : InputStream() {
            override fun read(): Int {
                reads++
                return 0
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                return 0
            }
        }
        assertNull(BoundedRemoteImages.readBounded(zeroStream, 16, bufferSize = 4))
        assertTrue("zero-read loop must terminate quickly, reads=$reads", reads <= 512)
    }

    @Test fun redirectTargetValidatesEveryHopStaysHttpsWithValidHost() {
        val current = "https://cdn.example/a.jpg"
        assertEquals("https://cdn2.example/b.jpg", BoundedRemoteImages.redirectTarget(current, "https://cdn2.example/b.jpg"))
        assertEquals("https://cdn.example/c.jpg", BoundedRemoteImages.redirectTarget(current, "/c.jpg"))
        assertEquals("https://cdn2.example/b.jpg", BoundedRemoteImages.redirectTarget(current, "//cdn2.example/b.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, "http://cdn2.example/b.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, "https:///no-host"))
        assertNull(BoundedRemoteImages.redirectTarget(current, "https://user:pass@cdn.example/a.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, "https://cdn.example:8443/a.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, ""))
        assertNull(BoundedRemoteImages.redirectTarget(current, "https://cdn.example/a b.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, "https://cdn.example/a\n.jpg"))
        assertNull(BoundedRemoteImages.redirectTarget(current, null))
    }

    @Test fun fetchBoundedWithFetcherFollowsHttpsRedirectsAndRejectsDowngradesAndSchemes() {
        val requested = mutableListOf<String>()
        fun redirect(code: Int, location: String?, nextUrl: String, body: ByteArray) =
            BoundedRemoteImages.fetchBoundedWithFetcher(
                initialUrl = "https://cdn.example/start.jpg",
                maxBytes = 16,
            ) { url ->
                requested.add(url)
                when (url) {
                    "https://cdn.example/start.jpg" ->
                        BoundedRemoteImages.BoundedFetchResponse(code, location = location)
                    nextUrl -> BoundedRemoteImages.BoundedFetchResponse(200, bytes = body)
                    else -> null
                }
            }

        // 301/302 https -> https allowed, including a relative Location.
        assertEquals("ok", String(redirect(301, "https://cdn2.example/a.jpg", "https://cdn2.example/a.jpg", "ok".toByteArray())!!))
        assertEquals("ok", String(redirect(302, "https://cdn2.example/a.jpg", "https://cdn2.example/a.jpg", "ok".toByteArray())!!))
        assertEquals("ok", String(redirect(302, "/hop.jpg", "https://cdn.example/hop.jpg", "ok".toByteArray())!!))
        assertTrue(requested.contains("https://cdn.example/hop.jpg"))

        // https -> http downgrade is rejected and the http URL is never fetched.
        requested.clear()
        assertNull(redirect(302, "http://cdn.example/plain.jpg", "http://cdn.example/plain.jpg", "bad".toByteArray()))
        assertEquals(listOf("https://cdn.example/start.jpg"), requested)

        // Non-http(s) schemes and missing Location are rejected.
        assertNull(redirect(302, "ftp://cdn.example/a.jpg", "ftp://cdn.example/a.jpg", "bad".toByteArray()))
        assertNull(redirect(302, "file:///etc/passwd", "file:///etc/passwd", "bad".toByteArray()))
        assertNull(redirect(302, "", "", "bad".toByteArray()))
        assertNull(redirect(302, null, "", "bad".toByteArray()))

        // Redirect hop limit: MAX_REDIRECT_HOPS redirects allowed, one more fails.
        var hops = 0
        val hopLimited = BoundedRemoteImages.fetchBoundedWithFetcher(
            initialUrl = "https://cdn.example/loop",
            maxBytes = 16,
        ) { _ ->
            hops++
            BoundedRemoteImages.BoundedFetchResponse(302, location = "/loop")
        }
        assertNull(hopLimited)
        assertEquals(BoundedRemoteImages.MAX_REDIRECT_HOPS + 1, hops)

        // Initial non-https or oversize body never reaches the fetcher.
        var calls = 0
        assertNull(BoundedRemoteImages.fetchBoundedWithFetcher("http://cdn.example/a", 16) { calls++; null })
        assertEquals(0, calls)
        assertNull(BoundedRemoteImages.fetchBoundedWithFetcher("https://cdn.example/big", 4) {
            BoundedRemoteImages.BoundedFetchResponse(200, bytes = ByteArray(5))
        })
    }

    @Test fun readBounded_stopsReadingAfterCrossingCap() {
        var observed = 0
        val stream = object : InputStream() {
            private var remaining = 1_000_000
            override fun read(): Int {
                observed++
                if (remaining-- <= 0) return -1
                return 1
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, remaining, 32)
                if (n <= 0) return -1
                observed += 1
                remaining -= n
                return n
            }
        }
        assertNull(BoundedRemoteImages.readBounded(stream, 20, bufferSize = 8))
        assertTrue("read should stop soon after crossing the cap, observed=$observed", observed <= 5)
    }

    @Test fun byteLru_evictsLeastRecentlyUsedAndHonoursEntryLimit() {
        val cache = BoundedByteLruCache<String, String>(maxBytes = 100, maxEntries = 3) { it.length }
        assertTrue(cache.put("a", "a".repeat(40)))
        assertTrue(cache.put("b", "b".repeat(40)))
        assertTrue(cache.put("c", "c".repeat(30)))
        assertEquals(listOf("b", "c"), cache.keysSnapshot())
        assertEquals(70, cache.sizeBytes())
        assertNotNull(cache.get("b"))
        assertTrue(cache.put("d", "d".repeat(40)))
        assertEquals(listOf("b", "d"), cache.keysSnapshot())
        assertEquals(80, cache.sizeBytes())
    }

    @Test fun byteLru_rejectsOversizeKeepsExistingAndSupportsRemoveTrimClear() {
        val cache = BoundedByteLruCache<String, String>(maxBytes = 100, maxEntries = 10) { it.length }
        assertTrue(cache.put("a", "a".repeat(60)))
        assertFalse(cache.put("big", "x".repeat(101)))
        assertNull(cache.get("big"))
        assertEquals(60, cache.sizeBytes())
        assertTrue(cache.put("a", "a".repeat(20)))
        assertEquals(20, cache.sizeBytes())
        assertEquals(listOf("a"), cache.keysSnapshot())

        assertTrue(cache.put("b", "b".repeat(30)))
        assertTrue(cache.put("c", "c".repeat(40)))
        assertEquals(3, cache.size())
        assertEquals(90, cache.sizeBytes())
        assertEquals(1, cache.trimToBytes(70))
        assertEquals(70, cache.sizeBytes())
        assertEquals(listOf("b", "c"), cache.keysSnapshot())
        assertNotNull(cache.remove("b"))
        assertEquals(40, cache.sizeBytes())
        cache.clear()
        assertEquals(0, cache.sizeBytes())
        assertEquals(0, cache.size())
        assertEquals(0, cache.trimToBytes(-1))
    }

    @Test fun byteLru_enforcesMaxEntriesAndValidatesConstructor() {
        val cache = BoundedByteLruCache<String, ByteArray>(maxBytes = 1000, maxEntries = 2) { it.size }
        cache.put("a", ByteArray(10))
        cache.put("b", ByteArray(10))
        cache.put("c", ByteArray(10))
        assertEquals(listOf("b", "c"), cache.keysSnapshot())
        assertEquals(20, cache.sizeBytes())

        assertThrows(IllegalArgumentException::class.java) {
            BoundedByteLruCache<String, String>(-1, 1) { 1 }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BoundedByteLruCache<String, String>(10, 0) { 1 }
        }
    }
}
