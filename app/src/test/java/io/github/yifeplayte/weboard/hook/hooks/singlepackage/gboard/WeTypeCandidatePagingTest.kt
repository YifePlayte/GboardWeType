package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeTypeCandidatePagingTest {
    @Test
    fun beginsAndCompletesRequests() {
        val paging = WeTypeCandidatePaging()
        assertNull(paging.beginRequest(gen = 1, loaded = 10, pageableLoaded = 10))

        val request = paging.beginRequest(
            gen = 1,
            loaded = 10,
            pageableLoaded = 10,
            minTotal = 26,
        )
        assertNotNull(request)
        assertEquals(false, request!!.prefetch)
        assertTrue(paging.isLoading(1))
        assertNull(paging.beginRequest(gen = 1, loaded = 10, pageableLoaded = 10))

        paging.complete(1)
        assertFalse(paging.isLoading(1))
        assertNull(paging.continuation(loaded = 26, pageableLoaded = 10))
        val prefetch = paging.beginRequest(
            gen = 1,
            loaded = 10,
            pageableLoaded = 10,
            prefetch = true,
        )
        assertEquals(true, prefetch!!.prefetch)
        paging.complete(1)
        assertNull(paging.beginRequest(gen = 1, loaded = 10, pageableLoaded = 10))
    }

    @Test
    fun respectsEndAndLoadedLimits() {
        val paging = WeTypeCandidatePaging()
        paging.markEnded(2)
        assertNull(paging.beginRequest(gen = 2, loaded = 1, pageableLoaded = 1, minTotal = 10))
        assertEquals(true, paging.beginRequest(gen = 3, loaded = 1, pageableLoaded = 1, minTotal = 10) != null)
        paging.complete(3)

        val loaded = WeTypeCandidatePaging.MAX_LOADED_CANDIDATES
        assertNull(paging.beginRequest(gen = 4, loaded = loaded, pageableLoaded = 0, minTotal = loaded + 1))
        assertFalse(paging.isLoading(4))
        assertNull(paging.beginRequest(gen = 4, loaded = loaded, pageableLoaded = 0, minTotal = 10))
    }

    @Test
    fun resetForNewBatchClearsDemandAndEndedState() {
        val paging = WeTypeCandidatePaging()
        assertNotNull(paging.beginRequest(gen = 1, loaded = 5, pageableLoaded = 0, minTotal = 20))
        paging.complete(1)
        paging.markEnded(1)
        paging.resetForNewBatch()
        assertNotNull(paging.beginRequest(gen = 1, loaded = 5, pageableLoaded = 0, minTotal = 20))
    }

    @Test
    fun continuationTracksPendingTargets() {
        val paging = WeTypeCandidatePaging()
        assertNotNull(paging.beginRequest(gen = 1, loaded = 5, pageableLoaded = 0, minTotal = 30))
        paging.complete(1)
        val cont = paging.continuation(loaded = 20, pageableLoaded = 0)
        assertEquals(WeTypeCandidatePaging.Continuation(30, 0), cont)
        paging.complete(1)
        assertNull(paging.continuation(loaded = 30, pageableLoaded = 0))
    }

    @Test
    fun pagePrefetchChecksPageChangeAndLoading() {
        val paging = WeTypeCandidatePaging()
        assertFalse(paging.shouldPrefetchPage(page = 0, oldPage = -1))
        assertFalse(paging.shouldPrefetchPage(page = 1, oldPage = 1))
        assertTrue(paging.shouldPrefetchPage(page = 1, oldPage = 0))

        assertNotNull(paging.beginRequest(gen = 1, loaded = 5, pageableLoaded = 0, minTotal = 30))
        assertFalse(paging.claimPagePrefetch(page = 1, loaded = 20, pageSize = 10, gen = 1))
        paging.complete(1)
        assertFalse(paging.claimPagePrefetch(page = 1, loaded = 30, pageSize = 10, gen = 1))
        assertTrue(paging.claimPagePrefetch(page = 1, loaded = 20, pageSize = 10, gen = 1))
        assertFalse(paging.shouldPrefetchPage(page = 1, oldPage = 0))
        assertTrue(paging.shouldPrefetchPage(page = 2, oldPage = 1))
    }
}
