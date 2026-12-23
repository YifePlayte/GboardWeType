package com.yifeplayte.gboardwetype.engine

/** Directory holding the extracted WeType libraries; set before WetapBusinessApi loads. */
object WetapLibs {
    @Volatile
    var directory: String? = null
}
