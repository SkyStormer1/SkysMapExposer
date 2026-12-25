package com.skystormer.skysmapexposer

/**
 * The squares [span] blocks wide that cover the blocks [minX]..[maxX], [minZ]..[maxZ], by number
 * (blocks / [span]), and how far each is from the middle. Used wherever a map fills in what is on
 * screen nearest the middle first (Xaero's biome tint, JourneyMap's terrain, biome tint and other
 * maps), and wherever a block rectangle is turned into the tiles or regions under it.
 */
internal class Squares(minX: Double, minZ: Double, maxX: Double, maxZ: Double, val span: Int) {
    /** [area] as left, top, right, bottom, as JourneyMap gives what it shows. */
    constructor(area: DoubleArray, span: Int) : this(area[0], area[1], area[2], area[3], span)

    /** Whole blocks, as for a box typed or a picture's edge. */
    constructor(minX: Int, minZ: Int, maxX: Int, maxZ: Int, span: Int) :
        this(minX.toDouble(), minZ.toDouble(), maxX.toDouble(), maxZ.toDouble(), span)

    // Floored first: a cast to Int rounds towards 0, which at negative edges missed the first row and column.
    val left = of(minX, span)
    val top = of(minZ, span)
    val right = of(maxX, span)
    val bottom = of(maxZ, span)
    private val centreX = (minX + maxX) / 2
    private val centreZ = (minZ + maxZ) / 2

    /** How many squares there are. */
    val count: Long get() = (right - left + 1).toLong() * (bottom - top + 1)

    fun contains(x: Int, z: Int) = x in left..right && z in top..bottom

    /** How far square ([x], [z])'s middle is from the middle of the blocks, squared, in blocks. */
    fun distance(x: Int, z: Int): Double = distance(x, z, span, centreX, centreZ)

    /** Each square, a column ([x]) at a time. */
    inline fun forEach(action: (x: Int, z: Int) -> Unit) {
        for (x in left..right) for (z in top..bottom) action(x, z)
    }

    /** Every square, a column at a time. */
    fun all(): List<Pair<Int, Int>> = ArrayList<Pair<Int, Int>>().also { out -> forEach { x, z -> out.add(x to z) } }

    /** Every square, nearest the middle first. */
    fun nearestFirst(): List<Pair<Int, Int>> = all().sortedBy { (x, z) -> distance(x, z) }

    /**
     * The [limit] squares nearest the middle, nearest first: the same as the first of [nearestFirst],
     * but only those round the middle are looked at. Zoomed far out there are very many, and sorting
     * them all again and again held the game up.
     */
    fun nearestFirst(limit: Int): List<Pair<Int, Int>> {
        if (count <= limit) return nearestFirst()
        val middleX = of(centreX, span)
        val middleZ = of(centreZ, span)
        // In squares: a circle this wide holds [limit] of them, unless the blocks end inside it.
        var reach = Math.ceil(Math.sqrt(limit / Math.PI)).toInt() + 1
        while (true) {
            val near = ArrayList<Pair<Int, Int>>()
            val within = (reach.toDouble() * span).let { it * it }
            var inCircle = 0
            for (x in maxOf(left, middleX - reach - 1)..minOf(right, middleX + reach + 1)) {
                for (z in maxOf(top, middleZ - reach - 1)..minOf(bottom, middleZ + reach + 1)) {
                    near.add(x to z)
                    if (distance(x, z) <= within) inCircle++
                }
            }
            // Nothing left out is nearer than what is in the circle.
            if (inCircle >= limit) return near.sortedBy { (x, z) -> distance(x, z) }.take(limit)
            reach *= 2
        }
    }

    companion object {
        /** The square, [span] blocks wide, block [block] is in, along one side. */
        fun of(block: Double, span: Int): Int = Math.floorDiv(Math.floor(block).toInt(), span)

        /** The squares, [span] blocks wide, a stretch of blocks from [min] to [max] lies over, along one side. */
        fun along(min: Double, max: Double, span: Int): IntRange = of(min, span)..of(max, span)

        /** How far the middle of square ([x], [z]), [span] blocks wide, is from block ([fromX], [fromZ]), squared, in blocks. */
        fun distance(x: Int, z: Int, span: Int, fromX: Double, fromZ: Double): Double {
            val dx = x * span.toDouble() + span / 2.0 - fromX
            val dz = z * span.toDouble() + span / 2.0 - fromZ
            return dx * dx + dz * dz
        }

        /** [squares], [span] blocks wide, nearest block ([fromX], [fromZ]) first. */
        fun nearestFirst(squares: Collection<Pair<Int, Int>>, span: Int, fromX: Double, fromZ: Double): List<Pair<Int, Int>> =
            squares.sortedBy { (x, z) -> distance(x, z, span, fromX, fromZ) }
    }
}
