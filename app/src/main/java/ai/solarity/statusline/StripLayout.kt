package ai.solarity.statusline

// Insets do not expose individual icons. The right reserve keeps signal, Wi-Fi, battery and
// about 3 more system icons clear. The left reserve only matters on a display without a camera.
data class Config(
    val size: Float = 10f, val gap: Float = 2f, val baseline: Float = 0f,
    val left: Float = 132f, val right: Float = 115f, val camera: Float = 5f,
    val contrast: Int = 0
)

/** Half-open, physical screen pixels. Each slot includes the complete ink and outline. */
internal data class Span(val start: Int, val end: Int) {
    val width get() = end - start
}

internal data class StripPlan(val slots: List<Span>, val top: Int, val height: Int) {
    val left get() = slots.first().start
    val width get() = slots.last().end - left

    /** The system may shift an application overlay into a different frame. Reject any shift. */
    fun matches(x: Int, y: Int, w: Int, h: Int, bar: Int): Boolean =
        x == left && y == top && w == width && h == height && y >= 0 && y + h <= bar
}

internal object StripLayout {
    fun plan(
        width: Int, bar: Int, reserveLeft: Int, reserveRight: Int, obstacles: List<Span>,
        slot: Int, gap: Int, inkHeight: Int, baselineShift: Int, count: Int = 3
    ): StripPlan? {
        if (width <= 0 || reserveLeft < 0 || reserveRight < 0 || reserveLeft + reserveRight >= width ||
            slot !in 1..width || gap !in 0..width || inkHeight !in 1..bar) return null
        val y = (bar - inkHeight) / 2 + baselineShift
        if (y !in 0..(bar - inkHeight)) return null
        val limit = width - reserveRight
        var edge = reserveLeft
        val free = buildList {
            for (block in obstacles.sortedBy { it.start }) {
                if (block.end <= edge || block.start >= limit || block.end <= block.start) continue
                if (edge < block.start) add(Span(edge, block.start))
                edge = maxOf(edge, block.end)
            }
            if (edge < limit) add(Span(edge, limit))
        }

        fun needed(count: Int) = slot * count + gap * (count - 1)
        fun group(start: Int, count: Int) = List(count) { index ->
            val x = start + index * (slot + gap)
            Span(x, x + slot)
        }

        // Keep the 3 readings together in the first free span that starts at or after the display
        // center, so a centered camera always has all of them on its right. The clock and the
        // notification icons own the left half. A reading is never split from the others.
        val all = needed(count)
        val half = (width + 1) / 2
        for (span in free) {
            val start = maxOf(span.start, half)
            if (span.end - start >= all) return StripPlan(group(start, count), y, inkHeight)
        }
        return null
    }
}
