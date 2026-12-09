package com.jiacimu.lulu.games

import kotlin.math.abs
import kotlin.math.hypot

/** Mirrors the desk and study bounds used by home-vinyl.mjs. No model decides physics. */
internal object WanderHomeListen {
    fun track(id: String): String? = when (id) {
        "glow" -> "河面微光"
        "train" -> "末班之前"
        else -> null
    }

    fun validOptions(ids: List<String>): Boolean = ids.size == 2 && ids.toSet() == setOf("wait", "homeListen")

    fun inStudy(x: Double, y: Double, z: Double): Boolean =
        x in -43.24..-39.23 && z in 8.39..12.54 && abs(y - .05) < .16

    fun atDesk(px: Double, pz: Double, cx: Double, cz: Double): Boolean =
        hypot(px + 41.44, pz - 11.49) < .55 && hypot(px - cx, pz - cz) < 4.5
}
