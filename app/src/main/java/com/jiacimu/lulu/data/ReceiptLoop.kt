package com.jiacimu.lulu.data

/** One execution lease. Only the action just completed can supply the next input.
 * Returning leaves unconsumed evidence with its existing durable worker. */
internal suspend fun <T : Any> runReceiptLoop(
    initial: T?,
    key: (T) -> Pair<String, Long>,
    eligible: (T) -> Boolean,
    advance: suspend (T, Int) -> T?,
) {
    val visited = hashSetOf<Pair<String, Long>>()
    var next = initial
    while (true) {
        val current = next ?: return
        if (!visited.add(key(current)) || !eligible(current)) return
        next = advance(current, visited.size)
    }
}
