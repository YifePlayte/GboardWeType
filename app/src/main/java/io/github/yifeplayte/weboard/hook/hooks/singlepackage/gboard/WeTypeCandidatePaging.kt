package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import kotlin.concurrent.Volatile

/**
 * State machine for WeType's "more candidates" pagination.
 *
 * Tracks the current input generation, in-flight request, reached-end marker
 * and pending demand from Gboard's visibility/page hooks. Gboard reflection
 * and engine calls stay in [WeTypeKernel]; this class only owns decisions and
 * can be unit-tested without Android.
 */
internal class WeTypeCandidatePaging {
    companion object {
        const val MORE_MIN_LOADED = 25
        const val MAX_LOADED_CANDIDATES = 10_000
        const val PREFETCH_DEBOUNCE_MILLIS = 120L
    }

    data class Request(val prefetch: Boolean)
    data class Continuation(val minTotal: Int, val minPageable: Int)

    @Volatile
    private var loadingGen = -1

    @Volatile
    private var endedGen = -1

    @Volatile
    private var pendingPageable = 0

    @Volatile
    private var pendingTotal = 0

    @Volatile
    private var pendingPrefetch = false

    @Volatile
    private var lastPagePrefetch = 0

    /** Called when a fresh candidate batch is rendered for the current input. */
    fun resetForNewBatch() {
        endedGen = -1
        pendingPageable = 0
        pendingTotal = 0
        pendingPrefetch = false
        lastPagePrefetch = 0
    }

    fun isLoading(gen: Int): Boolean = loadingGen == gen

    /**
     * Registers demand and returns the request to start, or null when no work
     * is needed, the iterator has ended, or a request is already in flight.
     */
    fun beginRequest(
        gen: Int,
        loaded: Int,
        pageableLoaded: Int,
        minTotal: Int = 0,
        minPageable: Int = 0,
        prefetch: Boolean = false,
    ): Request? {
        if (endedGen == gen) return null
        if (minPageable > pendingPageable) pendingPageable = minPageable
        if (minTotal > pendingTotal) pendingTotal = minTotal
        if (prefetch) pendingPrefetch = true
        val needTotal = pendingTotal > 0 && loaded < pendingTotal
        val needPageable = pendingPageable > 0 && pageableLoaded < pendingPageable
        if (!needTotal && !needPageable && !pendingPrefetch) {
            clearPending()
            return null
        }
        if (loaded >= MAX_LOADED_CANDIDATES) {
            clearPending()
            return null
        }
        if (loadingGen == gen) return null
        loadingGen = gen
        val prefetchNow = pendingPrefetch
        pendingPrefetch = false
        return Request(prefetchNow)
    }

    fun complete(gen: Int) {
        if (loadingGen == gen) loadingGen = -1
    }

    fun markEnded(gen: Int) {
        endedGen = gen
        clearPending()
        if (loadingGen == gen) loadingGen = -1
    }

    /**
     * After a successful append, returns the pending targets that still need
     * another request, or clears pending demand when everything was satisfied.
     */
    fun continuation(loaded: Int, pageableLoaded: Int): Continuation? {
        if (loaded < MAX_LOADED_CANDIDATES &&
            ((pendingTotal > 0 && loaded < pendingTotal) ||
                (pendingPageable > 0 && pageableLoaded < pendingPageable))
        ) {
            return Continuation(pendingTotal, pendingPageable)
        }
        pendingTotal = 0
        pendingPageable = 0
        pendingPrefetch = false
        return null
    }

    /** Hook-thread filter for a real page change before posting to main. */
    fun shouldPrefetchPage(page: Int, oldPage: Int): Boolean =
        page > 0 && page != oldPage && page > lastPagePrefetch

    /** Main-thread check; claims [page] when a prefetch is still worthwhile. */
    fun claimPagePrefetch(
        page: Int,
        loaded: Int,
        pageSize: Int,
        gen: Int,
    ): Boolean {
        if (loadingGen == gen || loaded >= (page + 2) * pageSize) return false
        lastPagePrefetch = page
        return true
    }

    private fun clearPending() {
        pendingPageable = 0
        pendingTotal = 0
        pendingPrefetch = false
    }
}
