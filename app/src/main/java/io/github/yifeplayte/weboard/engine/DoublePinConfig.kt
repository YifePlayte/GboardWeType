package io.github.yifeplayte.weboard.engine

/**
 * 26-key double-pinyin settings shared by the module UI and the engine adapter.
 *
 * Values mirror official `SessionConfig.DoublePinSolution`:
 * 0 = disabled (full pinyin), 1 = Sogou, 2 = Microsoft, 3 = Xiaohe,
 * 4 = Pinyin++, 5 = Ziranma, 6 = Ziguang, 7 = Smart ABC.
 * Sogou/Microsoft/Ziguang use `;` as the `ing` final key.
 */
object DoublePinConfig {
    const val KEY = "ime_double_pin_solution"

    val SOLUTIONS: List<Int> = (0..7).toList()

    fun normalize(value: Int): Int = if (value in 1..7) value else 0

    fun usesSemicolon(value: Int): Boolean {
        val normalized = normalize(value)
        return normalized == 1 || normalized == 2 || normalized == 6
    }
}
