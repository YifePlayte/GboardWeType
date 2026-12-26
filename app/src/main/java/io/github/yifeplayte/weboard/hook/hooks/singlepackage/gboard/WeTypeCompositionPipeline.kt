package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import io.github.yifeplayte.weboard.engine.EngineBatch
import io.github.yifeplayte.weboard.engine.EngineInputContext
import io.github.yifeplayte.weboard.engine.EngineSelectResult
import io.github.yifeplayte.weboard.engine.PinyinEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Owns the ordered feed/main-thread hand-off and pending-commit pipeline for
 * WeType composition. Gboard hooks and UI rendering stay in [WeTypeKernel];
 * this class only serializes engine work and reports select/association
 * results through its callbacks.
 */
internal class WeTypeCompositionPipeline(
    private val mainExecutor: Executor,
    private val engineProvider: () -> PinyinEngine?,
    private val shellGeneration: () -> Int,
    private val onRemaining: (EngineBatch) -> Unit,
    private val onAssociation: (EngineBatch) -> Unit,
    private val onCommitted: (PendingCommit) -> Unit,
    private val feedExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeBoardFeed").apply { isDaemon = true }
    },
    /** Runs on the feed thread after all queued key feeds, before a commit/select. */
    private val prepareCommit: () -> Unit = {},
) {
    data class PendingCommit(val word: String, val index: Int)

    private val pendingCommits = AtomicInteger()

    @Volatile
    private var pendingCommit: PendingCommit? = null

    @Volatile
    private var pendingCommitContext: EngineInputContext? = null

    fun submitFeed(task: () -> Unit) {
        feedExecutor.execute(task)
    }

    fun postShellMain(block: () -> Unit) {
        if (pendingCommits.get() > 0) {
            feedExecutor.execute { mainExecutor.execute(block) }
        } else {
            mainExecutor.execute(block)
        }
    }

    fun clearPendingCommitContext() {
        pendingCommitContext = null
    }

    fun updatePendingCommitContext(context: EngineInputContext?) {
        pendingCommitContext = context
    }

    fun recordPendingCommit(word: String, index: Int, context: EngineInputContext?) {
        pendingCommitContext = context
        pendingCommit = PendingCommit(word, index)
    }

    fun clearPendingCommit() {
        pendingCommit = null
    }

    /**
     * Runs a commit/insert on the main thread after all queued feeds, and keeps
     * the feed queue blocked until it finishes so later keystrokes cannot reach
     * the engine before the select.
     */
    fun postAfterFeeds(block: () -> Unit) {
        pendingCommits.incrementAndGet()
        feedExecutor.execute {
            // Async key input may still be waiting for its candidate callback.
            // Settle the latest batch before the commit/select plan is built.
            runCatching { prepareCommit() }
            pendingCommit = null
            val latch = CountDownLatch(1)
            mainExecutor.execute {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await() }
            val commit = pendingCommit
            pendingCommit = null
            val commitContext = pendingCommitContext
            pendingCommitContext = null
            val commitGen = shellGeneration()
            var association: EngineBatch? = null
            var remaining: EngineBatch? = null
            if (commit != null) {
                val daemon = engineProvider()
                if (daemon != null) {
                    commitContext?.let { daemon.setInputContext(it) }
                    if (commit.index < 0) {
                        // Composition ended on already-selected segments.
                        association = runCatching { daemon.association() }.getOrNull()
                    } else when (val result = runCatching { daemon.selectDetailed(commit.index) }.getOrNull()) {
                        is EngineSelectResult.Partial -> remaining = result.batch
                        else -> association = runCatching { daemon.association() }.getOrNull()
                    }
                }
            }
            val nextAssociation = association
            val nextRemaining = remaining
            mainExecutor.execute {
                try {
                    if (nextRemaining != null) {
                        // A short word was taken: keep the rest composing with its
                        // refreshed candidates instead of clearing the input.
                        onRemaining(nextRemaining)
                    } else if (nextAssociation != null && !nextAssociation.isEmpty &&
                        commitGen == shellGeneration()
                    ) {
                        onAssociation(nextAssociation)
                    }
                    if (commit != null) {
                        onCommitted(commit)
                    }
                } finally {
                    pendingCommits.decrementAndGet()
                }
            }
        }
    }

    fun close() {
        feedExecutor.shutdownNow()
    }
}
