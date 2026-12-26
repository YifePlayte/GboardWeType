package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import io.github.yifeplayte.weboard.engine.EngineBatch
import io.github.yifeplayte.weboard.engine.EngineInputContext
import io.github.yifeplayte.weboard.engine.EngineSelectResult
import io.github.yifeplayte.weboard.engine.EngineSessionProfile
import io.github.yifeplayte.weboard.engine.PinyinEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WeTypeCompositionPipelineTest {
    private class FakeEngine : PinyinEngine {
        override val isReady: Boolean = true
        override var candidateEventSink: ((String, Boolean) -> Unit)? = null
        override var cloudEventSink: (() -> Unit)? = null

        val events = ArrayList<String>()
        var selectResult: EngineSelectResult? = null
        var associationBatch: EngineBatch? = null
        var onSetContext: (() -> Unit)? = null

        override fun ensureStarted() {}
        override fun reset() {}
        override fun input(keys: String): EngineBatch? = null
        override fun inputT9(keys: String): EngineBatch? = null
        override fun inputAsync(keys: String, t9: Boolean): Boolean = true
        override fun awaitCandidates(input: String, t9: Boolean): EngineBatch? = null
        override fun separator(): EngineBatch? = null
        override fun dropLast(n: Int): EngineBatch? = null
        override fun select(index: Int): Boolean = true
        override fun selectDetailed(index: Int): EngineSelectResult? {
            events += "select:$index"
            return selectResult
        }
        override fun candidatesForInput(input: String, t9: Boolean): EngineBatch? = null
        override fun latestQueuedEvent(input: String): EngineBatch? = null
        override fun hintSyllable(index: Int): EngineBatch? = null
        override fun association(): EngineBatch? {
            events += "association"
            return associationBatch
        }
        override fun cloudInput(input: String): EngineBatch? = null
        override fun cloudAssociation(): EngineBatch? = null
        override fun setInputContext(context: EngineInputContext) {
            events += "context:${context.reason}"
            onSetContext?.invoke()
        }
        override fun setSessionProfile(profile: EngineSessionProfile) {}
        override fun setCloudEnabled(enabled: Boolean) {}
        override fun setKeyboardType(t9: Boolean) {}
    }

    private class Harness {
        val engine = FakeEngine()
        val feed = Executors.newSingleThreadExecutor()
        val remaining = AtomicReference<EngineBatch?>()
        val association = AtomicReference<EngineBatch?>()
        val committed = AtomicReference<WeTypeCompositionPipeline.PendingCommit?>()
        var generation = 1
        @Volatile
        var prepareCount = 0
        val remainingDone = CountDownLatch(1)
        val associationDone = CountDownLatch(1)
        val committedDone = CountDownLatch(1)

        val pipeline = WeTypeCompositionPipeline(
            mainExecutor = Executor { it.run() },
            engineProvider = { engine },
            shellGeneration = { generation },
            onRemaining = {
                remaining.set(it)
                remainingDone.countDown()
            },
            onAssociation = {
                association.set(it)
                associationDone.countDown()
            },
            onCommitted = {
                committed.set(it)
                committedDone.countDown()
            },
            feedExecutor = feed,
            prepareCommit = { prepareCount++ },
        )

        fun close() {
            pipeline.close()
            feed.shutdownNow()
        }
    }

    @Test
    fun partialCommitAppliesContextAndSelects() {
        val h = Harness()
        try {
            val partial = EngineBatch(1, listOf(0), listOf("好"), input = "hao")
            h.engine.selectResult = EngineSelectResult.Partial(partial)
            h.pipeline.postAfterFeeds {
                h.pipeline.recordPendingCommit("你", 5, EngineInputContext(reason = 3))
            }
            assertTrue(h.remainingDone.await(2, TimeUnit.SECONDS))
            assertTrue(h.committedDone.await(2, TimeUnit.SECONDS))
            assertEquals("context:3", h.engine.events.first())
            assertEquals("select:5", h.engine.events[1])
            assertEquals(partial, h.remaining.get())
            assertEquals("你", h.committed.get()!!.word)
            assertEquals(5, h.committed.get()!!.index)
        } finally {
            h.close()
        }
    }

    @Test
    fun fullCommitRequestsAssociationWhenGenerationMatches() {
        val h = Harness()
        try {
            val assoc = EngineBatch(1, listOf(0), listOf("好"), input = "")
            h.engine.selectResult = EngineSelectResult.All
            h.engine.associationBatch = assoc
            h.pipeline.postAfterFeeds {
                h.pipeline.recordPendingCommit("你", 2, EngineInputContext(reason = 0))
            }
            assertTrue(h.associationDone.await(2, TimeUnit.SECONDS))
            assertTrue(h.committedDone.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("context:0", "select:2", "association"), h.engine.events)
            assertEquals(assoc, h.association.get())
        } finally {
            h.close()
        }
    }

    @Test
    fun negativeIndexSkipsSelectAndAssociationNeedsMatchingGeneration() {
        val h = Harness()
        try {
            val assoc = EngineBatch(1, listOf(0), listOf("好"))
            h.engine.associationBatch = assoc
            h.generation = 10
            h.engine.onSetContext = { h.generation = 11 }
            h.pipeline.postAfterFeeds {
                h.pipeline.recordPendingCommit("", -1, EngineInputContext())
            }
            assertTrue(h.committedDone.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("context:0", "association"), h.engine.events)
            assertEquals(null, h.association.get())
            assertEquals("", h.committed.get()!!.word)
            assertEquals(-1, h.committed.get()!!.index)
        } finally {
            h.close()
        }
    }

    @Test
    fun prepareCommitRunsBeforeCommitBlock() {
        val h = Harness()
        try {
            h.pipeline.postAfterFeeds {
                h.engine.events += "block:prepared=${h.prepareCount}"
                h.pipeline.recordPendingCommit("", -1, null)
            }
            assertTrue(h.committedDone.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("block:prepared=1", "association"), h.engine.events)
        } finally {
            h.close()
        }
    }

    @Test
    fun clearedPendingCommitSkipsEngineCalls() {
        val h = Harness()
        try {
            h.pipeline.postAfterFeeds {
                h.pipeline.recordPendingCommit("你", 0, null)
                h.pipeline.clearPendingCommit()
            }
            assertEquals(emptyList<String>(), h.engine.events)
            assertEquals(null, h.committed.get())
        } finally {
            h.close()
        }
    }
}
