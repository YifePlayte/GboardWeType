package com.yifeplayte.gboardwetype.hook.hooks.singlepackage.gboard

import android.view.View
import com.yifeplayte.gboardwetype.engine.EngineBatch
import com.yifeplayte.gboardwetype.hook.utils.GboardRefs
import com.yifeplayte.gboardwetype.hook.utils.Log
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Narrow host port over Gboard's OutputProcessor consumer and pageable
 * candidate holder reflection. Owns the bound Gboard output/holder objects so
 * [WeTypeKernel] only deals with candidate lists and association state.
 */
internal class WeTypeCandidateHost {
    @Volatile
    private var pageableHolder: Any? = null

    @Volatile
    private var candidateTopHolder: View? = null

    @Volatile
    private var lastOutput: Any? = null

    @Volatile
    private var consumerField: Field? = null

    @Volatile
    private var consumerMethod: Method? = null

    @Volatile
    private var composingMethod: Method? = null

    @Volatile
    private var readingMethod: Method? = null

    @Volatile
    private var asyncList: List<Any>? = null

    fun configureOutput(
        field: Field,
        append: Method,
        composing: Method?,
        reading: Method?,
    ) {
        consumerField = field
        consumerMethod = append
        composingMethod = composing
        readingMethod = reading
    }

    fun onOutput(output: Any?) {
        lastOutput = output
    }

    fun setCandidateTopHolder(holder: View?) {
        candidateTopHolder = holder
    }

    fun setPageableHolder(holder: Any?) {
        pageableHolder = holder
    }

    fun isOwnList(list: Any?): Boolean = list === asyncList

    fun setComposing(text: CharSequence) {
        val method = composingMethod ?: return
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        runCatching { method.invoke(consumer, text, 1, null) }
            .onFailure { Log.w("WeType shell composing failed", it) }
    }

    fun showSyllables(refs: GboardRefs?, batch: EngineBatch?) {
        val method = readingMethod ?: return
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        val currentRefs = refs ?: return
        val list = batch?.syllables?.mapNotNull { syllable ->
            runCatching {
                WeTypeCandidateRenderer.createCandidate(
                    currentRefs,
                    syllable,
                    WeTypeCandidateRenderer.READING_MARKER,
                    withSecondary = true,
                )
            }.getOrNull()
        } ?: emptyList()
        runCatching { method.invoke(consumer, list) }
            .onFailure { Log.w("WeType shell syllable column failed", it) }
    }

    fun canPublish(): Boolean {
        val output = lastOutput ?: return false
        runCatching { consumerField?.get(output) }.getOrNull() ?: return false
        return consumerMethod != null
    }

    fun publishCandidates(candidates: List<Any>, hasMore: Boolean): Result<Unit>? {
        val output = lastOutput ?: return null
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return null
        val append = consumerMethod ?: return null
        return runCatching {
            asyncList = candidates
            append.invoke(consumer, candidates, null, hasMore)
            Unit
        }
    }

    fun hideAssociations(): Result<Unit>? {
        val output = lastOutput ?: return null
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return null
        val append = consumerMethod ?: return null
        val empty = emptyList<Any>()
        asyncList = empty
        return runCatching { append.invoke(consumer, empty, null, false); Unit }
    }

    fun showAssociations(candidates: List<Any>): Result<Unit>? {
        val output = lastOutput ?: return null
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return null
        val append = consumerMethod ?: return null
        return runCatching {
            asyncList = candidates
            append.invoke(consumer, candidates, null, false)
            Unit
        }
    }

    fun isAssociationVisible(): Boolean {
        val holder = candidateTopHolder ?: return false
        return holder.visibility == View.VISIBLE && holder.isShown
    }

    fun appendPageableCandidates(candidates: List<Any>) {
        if (candidates.isEmpty()) return
        val holder = pageableHolder ?: return
        val method = runCatching {
            holder.javaClass.getMethod("k", List::class.java)
        }.getOrNull() ?: runCatching {
            holder.javaClass.methods.firstOrNull {
                it.name == "k" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == List::class.java
            }
        }.getOrNull()
        if (method == null) {
            Log.w("WeType append more candidates: holder k(List) not found")
            return
        }
        runCatching {
            method.isAccessible = true
            method.invoke(holder, candidates)
        }.onFailure { Log.w("WeType append more candidates failed", it) }
    }

    /** Current page index stored in `eve.c`. */
    fun pageableCurrentPage(): Int {
        val holder = pageableHolder ?: return -1
        var cls: Class<*>? = holder.javaClass
        while (cls != null) {
            val f = runCatching { cls!!.getDeclaredField("c") }.getOrNull()
            if (f != null && f.type == Int::class.javaPrimitiveType) {
                return runCatching {
                    f.isAccessible = true
                    f.getInt(holder)
                }.getOrDefault(-1)
            }
            cls = cls.superclass
        }
        return -1
    }

    /** Number of candidates currently loaded into Gboard's pageable holder. */
    fun pageableLoadedCount(): Int =
        (pageableHolderField("m") as? List<*>)?.size
            ?: (pageableHolderField("f") as? List<*>)?.size
            ?: 0

    /** Gboard page capacity (rowCount * maxCandidatesPerRow), normally 24. */
    fun pageablePageSize(): Int =
        (pageableHolderField("y") as? Int)?.takeIf { it > 0 }
            ?: (pageableHolderField("p") as? Int)?.takeIf { it > 0 }
            ?: 24

    private fun pageableHolderField(name: String): Any? {
        val holder = pageableHolder ?: return null
        return runCatching {
            val f = holder.javaClass.getDeclaredField(name)
            f.isAccessible = true
            f.get(holder)
        }.getOrNull()
    }
}
