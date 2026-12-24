package com.yifeplayte.gboardwetype.hook.hooks.singlepackage.gboard

import com.yifeplayte.gboardwetype.engine.EngineBatch
import com.yifeplayte.gboardwetype.hook.utils.GboardRefs
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Gboard candidate object construction and inspection.
 *
 * Keeps the reflection-based Gboard candidate contract out of the input/session
 * state machine in [WeTypeKernel].
 */
object WeTypeCandidateRenderer {
    const val KERNEL_MARKER = "gboard_wetype_kernel"
    const val SEQ_MARKER = "gboard_wetype_seq"
    const val READING_MARKER = "gboard_wetype_reading"

    data class CandidateList(
        val candidates: List<Any>,
        val selectIndices: Map<String, Int>,
        val selectCovers: Map<String, Int>,
    )

    fun buildList(refs: GboardRefs, batch: EngineBatch): CandidateList? {
        if (batch.words.isEmpty()) return null
        val result = ArrayList<Any>()
        val seen = HashSet<String>()
        val indexMap = LinkedHashMap<String, Int>()
        val coverMap = LinkedHashMap<String, Int>()
        for (i in batch.words.indices) {
            val word = batch.words[i].trim()
            if (word.isEmpty() || !seen.add(word)) continue
            val candidate = runCatching {
                createCandidate(refs, word, KERNEL_MARKER)
            }.getOrNull() ?: continue
            indexMap[word] = batch.indices[i]
            coverMap[word] = batch.covers.getOrNull(i) ?: 0
            result.add(candidate)
        }
        if (result.isEmpty()) return null
        return CandidateList(result, indexMap, coverMap)
    }

    fun createCandidate(
        refs: GboardRefs,
        word: String,
        marker: String,
        withSecondary: Boolean = false,
    ): Any {
        val builder = refs.classCandidateBuilder.getDeclaredConstructor().newInstance()
        refs.fieldBuilderText.set(builder, word)
        if (withSecondary) refs.fieldBuilderSecondary.set(builder, word)
        refs.fieldBuilderType.set(builder, refs.fieldTypeRecommendation)
        refs.fieldBuilderData.set(builder, -1)
        refs.fieldBuilderDescription.set(builder, marker)
        if (marker == KERNEL_MARKER) {
            refs.fieldBuilderRemovable.setBoolean(builder, true)
        }
        return refs.methodBuildCandidate.invoke(builder)
            ?: error("buildCandidate returned null")
    }

    fun description(refs: GboardRefs, candidate: Any): String? =
        runCatching {
            refs.fieldCandidateDescription.get(candidate) as? String
        }.getOrNull()

    fun text(refs: GboardRefs, candidate: Any): String? {
        (refs.fieldCandidateText.get(candidate) as? CharSequence)?.toString()?.let { return it }
        return (refs.fieldCandidateSecondary.get(candidate) as? CharSequence)?.toString()
    }

    private val holderCache =
        ConcurrentHashMap<Class<*>, Pair<List<Field>, Method?>>()

    /**
     * Structural replacement for DualCandidatesViewController's candidate
     * holders and `annp.l()` reset method:
     * - holder fields: all non-static interface-typed fields whose interface
     *   exposes `List j(List)` — the fixed top-candidates strip (`anmw`) and
     *   the pageable more-candidates holder (`afjo`);
     * - reset method: unique no-arg void method declared on a superinterface
     *   (annp.l()), not on the holder interface itself (anmw.H()).
     */
    fun candidateViewHolderInfo(controller: Class<*>): Pair<List<Field>, Method?> =
        holderCache.getOrPut(controller) {
            val holderFields = ArrayList<Field>()
            var cls: Class<*>? = controller
            while (cls != null) {
                for (f in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers) || !f.type.isInterface) continue
                    if (f.type.methods.any {
                            it.parameterCount == 1 && it.parameterTypes[0] == List::class.java &&
                                it.returnType == List::class.java
                        }
                    ) {
                        f.isAccessible = true
                        holderFields.add(f)
                    }
                }
                cls = cls.superclass
            }
            val reset = holderFields.firstOrNull()?.let { f ->
                val seen = HashSet<Class<*>>()
                val queue = ArrayDeque<Class<*>>()
                queue.addAll(f.type.interfaces)
                var found: Method? = null
                while (queue.isNotEmpty() && found == null) {
                    val iface = queue.removeFirst()
                    if (!seen.add(iface)) continue
                    found = iface.declaredMethods.firstOrNull {
                        it.parameterCount == 0 && it.returnType == Void.TYPE
                    }
                    if (found == null) queue.addAll(iface.interfaces)
                }
                found?.apply { isAccessible = true }
            }
            holderFields to reset
        }
}
