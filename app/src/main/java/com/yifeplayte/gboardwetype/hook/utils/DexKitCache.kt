package com.yifeplayte.gboardwetype.hook.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed
import org.json.JSONArray
import org.luckypray.dexkit.DexKitCacheBridge
import org.luckypray.dexkit.annotations.DexKitExperimentalApi
import java.lang.reflect.Modifier

/** Key action codes resolved from Gboard's own keycode table (e.g. agpb.b). */
class GboardActions(private val all: Map<String, Int>) {
    operator fun get(name: String): Int =
        all[name] ?: error("Gboard key action $name not found")
}

/**
 * Gboard's Chinese punctuation conversion, resolved from Gboard's own tables:
 * - `leg.a` SparseIntArray: ASCII codepoint -> full-width/Chinese codepoint;
 * - `AbstractHmmChineseDecodeProcessor.C` SparseArray: special replacements
 *   (`$→￥`, `.→。`, `<→《`, `>→》`, `\→、`, `^→……`, `_→——`);
 * - `lei.a` String[][]: quote pairs toggled per input session.
 * Mirrors `AbstractHmmChineseDecodeProcessor.T(agmc)`.
 */
class GboardPunctuation(
    private val fullWidth: Map<Int, Int>,
    private val overrides: Map<Int, String>,
    private val quotePairs: List<Pair<String, String>>,
) {
    private val quoteState = arrayOfNulls<String>(quotePairs.size)

    @Synchronized
    fun convert(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            var piece = overrides[cp] ?: fullWidth[cp]?.let { String(Character.toChars(it)) }
                ?: String(Character.toChars(cp))
            for (q in quotePairs.indices) {
                val (open, close) = quotePairs[q]
                if (piece == open) {
                    if (piece == quoteState[q]) piece = close
                    quoteState[q] = piece
                    break
                }
                if (piece == close) {
                    quoteState[q] = piece
                    break
                }
            }
            out.append(piece)
        }
        return out.toString()
    }

    val debugSummary: String
        get() = "fullWidth=${fullWidth.size} overrides=${overrides.size} quotes=${quotePairs.size}"
}

data class GboardRefs(
    val classCandidate: Class<*>,
    val classCandidateBuilder: Class<*>,
    val classCandidateView: Class<*>,
    val methodSelect: java.lang.reflect.Method,
    val methodCommit: java.lang.reflect.Method,
    val methodBuildCandidate: java.lang.reflect.Method,
    /**
     * Static factory that turns a decode result into the candidate event:
     * `(List, current, hasNext, source) -> event`. This is the single exit of
     * Gboard's decoder candidate path, so replacing its arguments replaces the
     * candidates before any consumer (including space commit) sees them.
     */
    val methodBuildCandidateEvent: java.lang.reflect.Method,
    /** Reading-text candidate select handler `(candidate, boolean)Z` (Z in 18.8.4). */
    val methodReadingSelect: java.lang.reflect.Method?,
    /** Key event class (`adao` in 18.8.3, `lut` in 16.6.3). */
    val classKeyEvent: Class<*>,
    /** Main key dispatch `p(adao)Z` / `ff(lut)Z` (references -300007). */
    val methodKeyDispatch: java.lang.reflect.Method,
    /** Secondary void key dispatch `b(adao)V` / `g(lut)V`. */
    val methodKeyVoid: java.lang.reflect.Method?,
    /** Event code `adao.a()` = first key item code. */
    val methodKeyEventCode: java.lang.reflect.Method,
    /** Event action enum (`agkm`: PRESS, LONG_PRESS, SLIDE_UP/DOWN/LEFT/RIGHT, DOUBLE_TAP, DOWN, UP). */
    val fieldKeyAction: java.lang.reflect.Field,
    /** `agmc[]` key items. */
    val fieldKeyItems: java.lang.reflect.Field,
    val fieldKeyKeyEvent: java.lang.reflect.Field?,
    /** Key item (`agmc`): code (`d`), intention enum (`e`), data (`f`). */
    val fieldKeyItemCode: java.lang.reflect.Field,
    val fieldKeyItemIntention: java.lang.reflect.Field,
    val fieldKeyItemData: java.lang.reflect.Field,
    /**
     * InputMethodService entry that receives every keyboard event before
     * special events are consumed (e.g. CLEAR_ALL -10020 from the delete key's
     * SLIDE_LEFT action). `bT(adao)V` in 18.8.4.
     */
    val methodServiceKeyEvent: java.lang.reflect.Method?,
    /** InputMethodService lifecycle: keyboard/field ended or input view restarted. */
    val methodFinishInput: java.lang.reflect.Method?,
    val methodFinishInputView: java.lang.reflect.Method?,
    val methodStartInputView: java.lang.reflect.Method?,
    /** No-arg current reading text updater (protected CharSequence getter). */
    val methodReadingContent: java.lang.reflect.Method?,
    val fieldCandidateText: java.lang.reflect.Field,
    val fieldCandidateSecondary: java.lang.reflect.Field,
    val fieldCandidateDescription: java.lang.reflect.Field,
    val fieldBuilderText: java.lang.reflect.Field,
    val fieldBuilderSecondary: java.lang.reflect.Field,
    val fieldBuilderType: java.lang.reflect.Field,
    val fieldBuilderData: java.lang.reflect.Field,
    val fieldBuilderDescription: java.lang.reflect.Field,
    val fieldBuilderRemovable: java.lang.reflect.Field,
    val fieldTypeRecommendation: Any,
    /** Key action names resolved from Gboard's keycode table (PLAIN_TEXT, CLEAR_ALL, ...). */
    val actions: GboardActions,
    /** Chinese punctuation conversion resolved from Gboard's tables. */
    val punctuation: GboardPunctuation,
)

@OptIn(DexKitExperimentalApi::class)
object DexKitCache {
    private const val PREFERENCES_NAME = "gboard_wetype_dex_cache"

    /** Removes persisted DexKit lookup cache from the host app. */
    fun clearCache(context: Context) {
        runCatching { context.deleteSharedPreferences(PREFERENCES_NAME) }
    }

    @Volatile
    private var initialized = false

    fun open(context: Context, apkPath: String): GboardRefs {
        ensureInitialized(context)
        return resolve(context, apkPath)
    }

    private fun resolve(context: Context, apkPath: String): GboardRefs {
        val bridge = DexKitCacheBridge.create(appTag(context), apkPath)
        try {
            val loader = EzXposed.safeClassLoader
            val classCandidate = bridge.getClass("class_candidate") {
                matcher {
                    usingStrings = listOf("Candidate : text = '")
                }
            }.getInstance(loader)

            // aelu dispatches aelv events; the event class carries the candidate list.
            val dispatcherClasses = bridge.getClasses("class_candidate_dispatcher") {
                matcher {
                    usingStrings = listOf(
                        "com/google/android/libraries/inputmethod/ime/processor/core" +
                            "/ImeProcessorManager"
                    )
                }
            }.map { it.getInstance(loader) }
            val classCandidateDispatcher = dispatcherClasses.firstOrNull { clazz ->
                clazz.declaredMethods.any { method ->
                    method.parameterCount == 1 &&
                        method.returnType == java.lang.Boolean.TYPE &&
                        method.parameterTypes[0].declaredFields.any { it.type == classCandidate } &&
                        method.parameterTypes[0].declaredFields.any { it.type == List::class.java }
                }
            } ?: error("candidate dispatcher not found")
            val classCandidateEvent = classCandidateDispatcher.declaredMethods.first {
                it.parameterCount == 1 && it.returnType == java.lang.Boolean.TYPE
            }.parameterTypes[0]
            // The keyboard's candidate view controller renders the visible
            // strip; async updates need it to reset a full holder first.
            val classCandidateView = bridge.getClasses("class_candidate_view") {
                matcher {
                    usingStrings = listOf(
                        "com/google/android/libraries/inputmethod/keyboard" +
                            "/impl/DualCandidatesViewController"
                    )
                }
            }.map { it.getInstance(loader) }.firstOrNull { clazz ->
                clazz.declaredMethods.any { method ->
                    method.parameterCount == 3 &&
                        method.parameterTypes[0] == List::class.java &&
                        method.parameterTypes[2] == java.lang.Boolean.TYPE
                }
            } ?: error("candidate view controller not found")
            val classCandidateBuilder = classCandidate.declaredConstructors
                .first { it.parameterCount == 1 }
                .parameterTypes[0]
            // Builder method that turns the builder into the immutable candidate.
            val methodBuildCandidate = classCandidateBuilder.declaredMethods.firstOrNull {
                it.parameterCount == 0 && it.returnType == classCandidate
            }?.apply { isAccessible = true }
                ?: error("candidate builder build method not found")

            val candidateInstanceFields = classCandidate.declaredFields.filter {
                !Modifier.isStatic(it.modifiers)
            }
            val candidateCharFields = candidateInstanceFields.filter {
                it.type == CharSequence::class.java
            }
            val fieldCandidateText = candidateCharFields.getOrNull(0)
                ?: error("candidate text field not found")
            val fieldCandidateSecondary = candidateCharFields.getOrNull(1)
                ?: fieldCandidateText
            val fieldCandidateDescription = candidateInstanceFields.firstOrNull {
                it.type == String::class.java
            }?.also { it.isAccessible = true }
                ?: error("candidate description field not found")
            val builderInstanceFields = classCandidateBuilder.declaredFields.filter {
                !Modifier.isStatic(it.modifiers)
            }
            val builderCharFields = builderInstanceFields.filter {
                it.type == CharSequence::class.java
            }
            val fieldBuilderText = builderCharFields.getOrNull(0)
                ?: error("builder text field not found")
            val fieldBuilderSecondary = builderCharFields.getOrNull(1)
                ?: fieldBuilderText
            val fieldBuilderDescription = builderInstanceFields.firstOrNull {
                it.type == String::class.java
            }?.also { it.isAccessible = true }
                ?: error("builder description field not found")
            val fieldBuilderType = builderInstanceFields.firstOrNull {
                it.type.isEnum
            }?.also { it.isAccessible = true }
                ?: error("builder type enum field not found")
            val fieldBuilderData = builderInstanceFields.firstOrNull {
                it.type == Any::class.java
            }?.also { it.isAccessible = true }
                ?: error("builder data field not found")
            val fieldBuilderRemovable = builderInstanceFields.firstOrNull {
                it.type == java.lang.Boolean.TYPE
            }?.also { it.isAccessible = true }
                ?: error("builder removable field not found")
            val classCandidateType = fieldBuilderType.type
            val fieldTypeRecommendation =
                classCandidateType.declaredFields.firstOrNull {
                    Modifier.isStatic(it.modifiers) && it.type == classCandidateType
                }?.apply { isAccessible = true }?.get(null) as Any
                    ?: error("candidate type RECOMMENDATION constant not found")
            fieldCandidateText.isAccessible = true
            fieldCandidateSecondary.isAccessible = true

            // AbstractHmmChineseDecodeProcessor methods: select handler contains
            // the "PREDICT" log string; reading-column handler logs "GESTURE_READING".
            val chineseClassName =
                "com.google.android.apps.inputmethod.libs.chinese.ime.hmm" +
                    ".AbstractHmmChineseDecodeProcessor"
            val chineseClass = loader.loadClass(chineseClassName)
            fun processorMethodsUsing(tag: String, text: String): List<java.lang.reflect.Method> =
                runCatching {
                    bridge.getMethods(tag) {
                        matcher {
                            usingStrings = listOf(text)
                        }
                    }.mapNotNull { data ->
                        runCatching { data.getMethodInstance(loader) }.getOrNull()
                    }
                }.getOrDefault(emptyList())
            val candidateBoolMethods = chineseClass.declaredMethods.filter {
                it.parameterCount == 2 &&
                    it.parameterTypes[0] == classCandidate &&
                    it.parameterTypes[1] == java.lang.Boolean.TYPE &&
                    it.returnType == java.lang.Boolean.TYPE
            }
            val methodSelect = (processorMethodsUsing("proc_select", "PREDICT").firstOrNull {
                it in candidateBoolMethods
            } ?: error("candidate select (candidate, boolean) not found")).apply {
                isAccessible = true
            }

            // The commit/insert method is obfuscated per Gboard version
            // (af in 18.8.3, ag in 16.6.3); locate it by its signature.
            val methodCommit = findMethodByTypes(
                methodSelect.declaringClass,
                String::class.java,
                String::class.java,
                java.lang.Integer.TYPE,
                java.lang.Boolean.TYPE,
            )?.apply { isAccessible = true }
                ?: error("commit(String, String, int, boolean) not found")

            val imeCls = loader.loadClass(
                "com.google.android.libraries.inputmethod.ime.processor.ProcessorBasedIme"
            )
            // The key event class is the parameter shared by a boolean method
            // (p/ff) and a void method (b/g) declared on the IME interface that
            // AbstractIme implements (aeht in 18.8.3, mem in 16.6.3). Other
            // interfaces such as mfz/aekc also expose single-event methods, so
            // restrict to the AbstractIme interface.
            val abstractIme = loader.loadClass(
                "com.google.android.libraries.inputmethod.ime.AbstractIme"
            )
            fun allInterfaces(clazz: Class<*>): List<Class<*>> {
                val out = ArrayList<Class<*>>()
                val queue = ArrayDeque<Class<*>>()
                var current: Class<*>? = clazz
                while (current != null) {
                    queue.addAll(current.interfaces)
                    current = current.superclass
                }
                while (queue.isNotEmpty()) {
                    val iface = queue.removeFirst()
                    if (out.contains(iface)) continue
                    out.add(iface)
                    queue.addAll(iface.interfaces)
                }
                return out
            }
            var methodKeyDispatch: java.lang.reflect.Method? = null
            var methodKeyVoid: java.lang.reflect.Method? = null
            var classKeyEvent: Class<*>? = null
            for (iface in allInterfaces(abstractIme)) {
                for (m in iface.declaredMethods) {
                    if (m.parameterCount != 1 || m.returnType != java.lang.Boolean.TYPE) continue
                    val eventType = m.parameterTypes[0]
                    val voidMethod = iface.declaredMethods.firstOrNull {
                        it.parameterCount == 1 && it.parameterTypes[0] == eventType &&
                            it.returnType == Void.TYPE
                    } ?: continue
                    val dispatch = imeCls.declaredMethods.firstOrNull {
                        it.name == m.name && it.parameterCount == 1 &&
                            it.parameterTypes[0] == eventType
                    } ?: continue
                    val voidImpl = imeCls.declaredMethods.firstOrNull {
                        it.name == voidMethod.name && it.parameterCount == 1 &&
                            it.parameterTypes[0] == eventType
                    } ?: imeCls.declaredMethods.firstOrNull {
                        it.parameterCount == 1 && it.parameterTypes[0] == eventType &&
                            it.returnType == Void.TYPE
                    }
                    methodKeyDispatch = dispatch
                    methodKeyVoid = voidImpl
                    classKeyEvent = eventType
                    break
                }
                if (classKeyEvent != null) break
            }
            if (classKeyEvent == null) {
                // Structural fallback: a boolean single-event dispatch whose
                // parameter is the key-event class (enum action field + array
                // of key items with int/enum/object fields), paired with the
                // void dispatch for the same event class.
                for (m in imeCls.declaredMethods) {
                    if (m.parameterCount != 1 || m.returnType != java.lang.Boolean.TYPE) continue
                    val eventType = m.parameterTypes[0]
                    val eventFields = eventType.declaredFields.filter {
                        !Modifier.isStatic(it.modifiers)
                    }
                    val hasAction = eventFields.any { it.type.isEnum }
                    val hasItems = eventFields.any { f ->
                        f.type.isArray && !f.type.componentType.isPrimitive &&
                            f.type.componentType.declaredFields.count {
                                !Modifier.isStatic(it.modifiers)
                            } >= 2
                    }
                    if (!hasAction || !hasItems) continue
                    val voidImpl = imeCls.declaredMethods.firstOrNull {
                        it.parameterCount == 1 && it.parameterTypes[0] == eventType &&
                            it.returnType == Void.TYPE
                    } ?: continue
                    methodKeyDispatch = m
                    methodKeyVoid = voidImpl
                    classKeyEvent = eventType
                    break
                }
                if (classKeyEvent == null) error("key dispatch method not found")
            }
            methodKeyDispatch!!.isAccessible = true
            methodKeyVoid?.isAccessible = true
            val keyEventFields = classKeyEvent.declaredFields.filter {
                !Modifier.isStatic(it.modifiers)
            }
            val methodKeyEventCode = classKeyEvent.declaredMethods.firstOrNull {
                it.parameterCount == 0 && it.returnType == java.lang.Integer.TYPE &&
                    !Modifier.isStatic(it.modifiers)
            }?.apply { isAccessible = true }
                ?: error("key event code method not found")
            val fieldKeyAction = keyEventFields.firstOrNull {
                it.type.isEnum
            }?.also { it.isAccessible = true }
                ?: error("key event action field not found")
            val fieldKeyKeyEvent = keyEventFields.firstOrNull {
                it.type == android.view.KeyEvent::class.java
            }?.also { it.isAccessible = true }
            val fieldKeyItems = keyEventFields.firstOrNull { field ->
                field.type.isArray && !field.type.componentType.isPrimitive &&
                    runCatching {
                        val component = field.type.componentType
                        val componentFields = component.declaredFields.filter {
                            !Modifier.isStatic(it.modifiers)
                        }
                        componentFields.any { it.type == java.lang.Integer.TYPE } &&
                            componentFields.any { it.type.isEnum } &&
                            componentFields.any { it.type == Any::class.java }
                    }.getOrDefault(false)
            }?.also { it.isAccessible = true }
                ?: error("key event items field not found")
            val classKeyItem = fieldKeyItems.type.componentType
            val keyItemFields = classKeyItem.declaredFields.filter {
                !Modifier.isStatic(it.modifiers)
            }
            val fieldKeyItemCode = keyItemFields.firstOrNull {
                it.type == java.lang.Integer.TYPE
            }?.also { it.isAccessible = true }
                ?: error("key item code field not found")
            val fieldKeyItemIntention = keyItemFields.firstOrNull {
                it.type.isEnum
            }?.also { it.isAccessible = true }
                ?: error("key item intention field not found")
            val fieldKeyItemData = keyItemFields.firstOrNull {
                it.type == Any::class.java
            }?.also { it.isAccessible = true }
                ?: error("key item data field not found")

            val methodBuildCandidateEvent = classCandidateEvent.declaredMethods.firstOrNull {
                java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.parameterCount == 4 &&
                    it.parameterTypes[0] == List::class.java &&
                    it.parameterTypes[1] == classCandidate &&
                    it.parameterTypes[2] == java.lang.Boolean.TYPE &&
                    it.parameterTypes[3] == Any::class.java &&
                    it.returnType == classCandidateEvent
            }?.apply { isAccessible = true }
                ?: error("candidate event factory not found")

            // Reading text updater: protected 0-arg CharSequence method (the
            // public final getter returns the cached field without recomputing).
            val readingContentMethods = chineseClass.declaredMethods.filter {
                it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) &&
                    it.returnType == CharSequence::class.java
            }
            val methodReadingContent = (readingContentMethods.firstOrNull {
                Modifier.isProtected(it.modifiers)
            } ?: readingContentMethods.firstOrNull {
                !Modifier.isPublic(it.modifiers)
            } ?: readingContentMethods.firstOrNull())?.apply { isAccessible = true }
            // Reading-column select handler logs "GESTURE_READING"; fall back to
            // the other (candidate, boolean)Z declaration.
            val methodReadingSelect = (processorMethodsUsing("proc_reading_select", "GESTURE_READING").firstOrNull {
                it in candidateBoolMethods && it != methodSelect
            } ?: candidateBoolMethods.firstOrNull { it != methodSelect })?.apply {
                isAccessible = true
            }

            val serviceClass = runCatching {
                bridge.getClass("class_ime_service") {
                    matcher {
                        usingStrings = listOf("StartInputHistory")
                    }
                }.getInstance(loader)
            }.getOrNull()
            val methodServiceKeyEvent = serviceClass?.declaredMethods?.firstOrNull {
                it.parameterCount == 1 &&
                    it.parameterTypes[0] == classKeyEvent &&
                    it.returnType == Void.TYPE
            }?.apply { isAccessible = true }
            val methodFinishInput = serviceClass?.declaredMethods?.firstOrNull {
                it.name == "onFinishInput" && it.parameterCount == 0
            }?.apply { isAccessible = true }
            val methodFinishInputView = serviceClass?.declaredMethods?.firstOrNull {
                it.name == "onFinishInputView" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true }
            val methodStartInputView = serviceClass?.declaredMethods?.firstOrNull {
                it.name == "onStartInputView" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == android.view.inputmethod.EditorInfo::class.java &&
                    it.parameterTypes[1] == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true }

            // Key action codes: class containing the named action strings and a
            // static String->Integer map (agpb.b in 18.8.4 / 16.6.3).
            fun mapLookup(map: Any, key: String): Int? {
                if (map is Map<*, *>) return (map[key] as? Number)?.toInt()
                return runCatching {
                    val getter = map.javaClass.methods.firstOrNull {
                        it.name == "get" && it.parameterCount == 1 &&
                            it.parameterTypes[0] == Any::class.java
                    } ?: return@runCatching null
                    (getter.invoke(map, key) as? Number)?.toInt()
                }.getOrNull()
            }
            val actionClasses = bridge.getClasses("class_key_action_codes") {
                matcher {
                    usingStrings = listOf("READING_TEXT_SELECT", "PLAIN_TEXT", "ALPHABET", "CLEAR_ALL")
                }
            }.mapNotNull { runCatching { it.getInstance(loader) }.getOrNull() }
            var actionMapObj: Any? = null
            outer@ for (clazz in actionClasses) {
                for (f in clazz.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers)) continue
                    f.isAccessible = true
                    val v = runCatching { f.get(null) }.getOrNull() ?: continue
                    if (mapLookup(v, "READING_TEXT_SELECT") != null &&
                        mapLookup(v, "PLAIN_TEXT") != null) {
                        actionMapObj = v
                        break@outer
                    }
                }
            }
            val actionMap = actionMapObj ?: error("Gboard key action map not found")
            val actionNames = listOf(
                "READING_TEXT_SELECT", "PLAIN_TEXT", "ALPHABET", "CLEAR_ALL",
                "DELETE_FINISH", "CANDIDATE_SELECT", "SHOW_KEYBOARD_VIEW",
                "GESTURE", "GESTURE_FINISH", "SOURCE_TOKEN",
            )
            val actions = GboardActions(actionNames.associateWith { name ->
                mapLookup(actionMap, name) ?: error("Gboard key action $name missing")
            })

            // Punctuation tables from AbstractHmmChineseDecodeProcessor.C (SparseArray)
            // and leg.a (SparseIntArray), plus quote pairs from lei.a (String[][]).
            var punctArray: android.util.SparseArray<*>? = null
            var cc: Class<*>? = chineseClass
            while (cc != null && punctArray == null) {
                val f = cc.declaredFields.firstOrNull {
                    Modifier.isStatic(it.modifiers) && it.type == android.util.SparseArray::class.java
                }
                if (f != null) {
                    f.isAccessible = true
                    punctArray = runCatching { f.get(null) as? android.util.SparseArray<*> }.getOrNull()
                }
                cc = cc.superclass
            }
            val punctOverrides = HashMap<Int, String>()
            punctArray?.let { sa ->
                for (i in 0 until sa.size()) {
                    val k = sa.keyAt(i)
                    val v = sa.valueAt(i)
                    if (v is CharSequence) punctOverrides[k] = v.toString()
                }
            }
            val fullWidth = HashMap<Int, Int>()
            val sparseIntClasses = bridge.getClasses("class_fullwidth_punct") {
                matcher { addFieldForType("android.util.SparseIntArray") }
            }.mapNotNull { runCatching { it.getInstance(loader) }.getOrNull() }
            outer@ for (clazz in sparseIntClasses) {
                for (f in clazz.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers) || f.type != android.util.SparseIntArray::class.java) continue
                    f.isAccessible = true
                    val arr = runCatching { f.get(null) as? android.util.SparseIntArray }.getOrNull() ?: continue
                    if (arr.size() < 30) continue
                    val candidate = HashMap<Int, Int>(arr.size())
                    for (i in 0 until arr.size()) candidate[arr.keyAt(i)] = arr.valueAt(i)
                    if (candidate[44] == 0xff0c || candidate[33] == 0xff01) {
                        fullWidth.putAll(candidate)
                        break@outer
                    }
                }
            }
            val quotePairs = ArrayList<Pair<String, String>>()
            val quoteClasses = bridge.getClasses("class_quote_pairs") {
                matcher {
                    usingStrings = listOf("‘", "’", "“", "”", "「", "」", "『", "』")
                }
            }.mapNotNull { runCatching { it.getInstance(loader) }.getOrNull() }
            outer@ for (clazz in quoteClasses) {
                for (f in clazz.declaredFields) {
                    if (!Modifier.isStatic(f.modifiers) || !f.type.isArray) continue
                    f.isAccessible = true
                    val arr = runCatching { f.get(null) as? Array<*> }.getOrNull() ?: continue
                    if (arr.size != 4) continue
                    val pairs = arr.mapNotNull { row ->
                        val r = row as? Array<*> ?: return@mapNotNull null
                        if (r.size != 2) return@mapNotNull null
                        val a = r[0]?.toString() ?: return@mapNotNull null
                        val b = r[1]?.toString() ?: return@mapNotNull null
                        if (a.isEmpty() || b.isEmpty()) return@mapNotNull null
                        a to b
                    }
                    if (pairs.size == 4) {
                        quotePairs.addAll(pairs)
                        break@outer
                    }
                }
            }
            val punctuation = GboardPunctuation(fullWidth, punctOverrides, quotePairs)
            Log.i("WeType gboard tables ${punctuation.debugSummary} actions=${actions["PLAIN_TEXT"]},${actions["CLEAR_ALL"]}")

            return GboardRefs(
                classCandidate = classCandidate,
                classCandidateBuilder = classCandidateBuilder,
                classCandidateView = classCandidateView,
                methodSelect = methodSelect,
                methodCommit = methodCommit,
                methodBuildCandidate = methodBuildCandidate,
                methodBuildCandidateEvent = methodBuildCandidateEvent,
                methodReadingSelect = methodReadingSelect,
                classKeyEvent = classKeyEvent,
                methodKeyDispatch = methodKeyDispatch,
                methodKeyVoid = methodKeyVoid,
                methodKeyEventCode = methodKeyEventCode,
                fieldKeyAction = fieldKeyAction,
                fieldKeyItems = fieldKeyItems,
                fieldKeyKeyEvent = fieldKeyKeyEvent,
                fieldKeyItemCode = fieldKeyItemCode,
                fieldKeyItemIntention = fieldKeyItemIntention,
                fieldKeyItemData = fieldKeyItemData,
                methodServiceKeyEvent = methodServiceKeyEvent,
                methodFinishInput = methodFinishInput,
                methodFinishInputView = methodFinishInputView,
                methodStartInputView = methodStartInputView,
                methodReadingContent = methodReadingContent,
                fieldCandidateText = fieldCandidateText,
                fieldCandidateSecondary = fieldCandidateSecondary,
                fieldCandidateDescription = fieldCandidateDescription,
                fieldBuilderText = fieldBuilderText,
                fieldBuilderSecondary = fieldBuilderSecondary,
                fieldBuilderType = fieldBuilderType,
                fieldBuilderData = fieldBuilderData,
                fieldBuilderDescription = fieldBuilderDescription,
                fieldBuilderRemovable = fieldBuilderRemovable,
                fieldTypeRecommendation = fieldTypeRecommendation,
                actions = actions,
                punctuation = punctuation,
            )
        } finally {
            bridge.close()
        }
    }

    private fun loadDexKit() {
        System.loadLibrary("dexkit")
    }

    private fun appTag(context: Context): String {
        val versionCode = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        }.getOrDefault(0L)
        return "${context.packageName}:$versionCode"
    }

    private fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            loadDexKit()
            DexKitCacheBridge.cachePolicy = DexKitCacheBridge.CachePolicy(
                cacheSuccess = true,
                failurePolicy = DexKitCacheBridge.CacheFailurePolicy.QUERY_ONLY,
            )
            DexKitCacheBridge.idleTimeoutMillis = 15_000L
            DexKitCacheBridge.init(
                PreferencesCache(
                    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                )
            )
            initialized = true
        }
    }

    private fun field(clazz: Class<*>, name: String): java.lang.reflect.Field =
        clazz.getDeclaredField(name).apply { isAccessible = true }

    private fun findMethodByTypes(
        clazz: Class<*>,
        vararg parameterTypes: Class<*>,
    ): java.lang.reflect.Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull { method ->
                method.parameterCount == parameterTypes.size &&
                    method.parameterTypes.indices.all {
                        method.parameterTypes[it] == parameterTypes[it]
                    }
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private class PreferencesCache(
        private val preferences: SharedPreferences,
    ) : DexKitCacheBridge.Cache {
        override fun getString(key: String, default: String?): String? =
            preferences.getString(key, default)

        override fun putString(key: String, value: String) {
            preferences.edit { putString(key, value) }
        }

        override fun getStringList(key: String, default: List<String>?): List<String>? {
            val encoded = preferences.getString(key, null) ?: return default
            return runCatching {
                val array = JSONArray(encoded)
                List(array.length()) { array.getString(it) }
            }.getOrNull() ?: default
        }

        override fun putStringList(key: String, value: List<String>) {
            preferences.edit { putString(key, JSONArray(value).toString()) }
        }

        override fun remove(key: String) {
            preferences.edit { remove(key) }
        }

        override fun getAllKeys(): Collection<String> = preferences.all.keys

        override fun clearAll() {
            preferences.edit { clear() }
        }
    }
}
