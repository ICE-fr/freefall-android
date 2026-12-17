package run.freefall.android.core

/**
 * Frame pixels -> display points, same rule as clients/core/src/plan.rs
 * (`Mapping::to_global`): the pixel centre is scaled into the region the
 * frame shows. Android uses raw screen pixels as its "points" (scale 1).
 */
data class Mapping(
    val region: DoubleArray = doubleArrayOf(0.0, 0.0, 1.0, 1.0),
    val frameW: Int,
    val frameH: Int,
) {
    fun toGlobal(px: Long, py: Long): Pair<Double, Double> {
        if (px < 0 || py < 0 || px >= frameW || py >= frameH) {
            throw IllegalArgumentException("bad_command: point outside the frame")
        }
        val sx = region[2] / frameW.toDouble()
        val sy = region[3] / frameH.toDouble()
        return Pair(region[0] + (px.toDouble() + 0.5) * sx, region[1] + (py.toDouble() + 0.5) * sy)
    }

    /** Frame pixel index to a continuous screen coordinate (for drawing shapes). */
    fun x(px: Double): Double = region[0] + px * region[2] / frameW.toDouble()
    fun y(py: Double): Double = region[1] + py * region[3] / frameH.toDouble()
    fun sx(len: Double): Double = len * region[2] / frameW.toDouble()
    fun sy(len: Double): Double = len * region[3] / frameH.toDouble()

    fun approxEquals(other: Mapping): Boolean =
        frameW == other.frameW && frameH == other.frameH && region.contentEquals(other.region)
}

/** Last N frame mappings, like the Rust client's ring. */
class FrameMappings(private val keep: Int = 16) {
    private val items = ArrayDeque<Pair<Int, Mapping>>()

    @Synchronized
    fun put(seq: Int, mapping: Mapping) {
        items.removeAll { it.first == seq }
        items.addLast(seq to mapping)
        while (items.size > keep) items.removeFirst()
    }

    @Synchronized
    fun get(seq: Int): Mapping? = items.firstOrNull { it.first == seq }?.second

    @Synchronized
    fun newest(): Mapping? = items.lastOrNull()?.second

    @Synchronized
    fun clear() = items.clear()
}
