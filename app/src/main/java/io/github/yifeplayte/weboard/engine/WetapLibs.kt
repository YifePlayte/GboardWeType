package io.github.yifeplayte.weboard.engine

/** Directory holding the extracted WeType libraries; set before WetapBusinessApi loads. */
object WetapLibs {
    @Volatile
    var directory: String? = null
}
