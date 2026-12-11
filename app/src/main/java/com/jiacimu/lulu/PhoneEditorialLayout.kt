package com.jiacimu.lulu

internal object PhoneEditorialLayout {
    fun portraitHeightDp(availableDp: Float): Float =
        minOf(availableDp * .32f, 246f).coerceAtLeast(0f)

    // One continuous white veil within the photo, flat at both its
    // boundaries and the clear middle. No separate top/bottom overlay edges.
    fun portraitVeil(): List<Pair<Float, Float>> = buildList {
        val steps = 24
        fun ease(t: Float) = t * t * t * (t * (t * 6f - 15f) + 10f)
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            add(.40f * t to (1f - ease(t)))
        }
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            add(.62f + .38f * t to ease(t))
        }
    }

    // The current caption occupies the actual center, independent of how
    // many earlier lines there are or how large the system font is.
    fun currentTop(areaHeight: Int, lineHeight: Int): Int =
        (areaHeight - lineHeight).coerceAtLeast(0) / 2
}
