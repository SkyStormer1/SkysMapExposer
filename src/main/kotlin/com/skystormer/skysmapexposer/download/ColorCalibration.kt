package com.skystormer.skysmapexposer.download

/**
 * Learns a small, outlier-resistant Oklab colour alignment ([Transform]) from pixels where both
 * BlueMap's picture and the map mod's own render of real explored blocks are available.
 *
 * Pure colour math (no Minecraft classes), so it works identically for Xaero, JourneyMap, and tests.
 */
object ColorCalibration {

    /** A flat, non-water surface pair: BlueMap's 0xRRGGBB against the map mod's own 0xRRGGBB. */
    class Sample(val blueMapRgb: Int, val targetRgb: Int)

    /**
     * Multiplicative lightness scale and additive opponent-axis offsets in Oklab.
     * Kept bounded so noisy or sparse overlaps can never distort colours wildly.
     */
    data class Transform(val scaleL: Float, val biasA: Float, val biasB: Float, val samples: Int) {

        val isIdentity: Boolean get() = samples == 0 || (scaleL == 1f && biasA == 0f && biasB == 0f)

        fun applyLab(lab: BlockPalette.Lab): BlockPalette.Lab {
            if (isIdentity) return lab
            return BlockPalette.Lab(
                (lab.l * scaleL).coerceIn(0f, 1f),
                (lab.a + biasA).coerceIn(-0.4f, 0.4f),
                (lab.b + biasB).coerceIn(-0.4f, 0.4f),
            )
        }

        /** Calibrates [rgb] (0xAARRGGBB or 0xRRGGBB), preserving the top alpha byte. */
        fun applyRgb(rgb: Int): Int {
            if (isIdentity) return rgb
            val calibrated = BlockPalette.fromLab(applyLab(BlockPalette.toLab(rgb and 0xFFFFFF)))
            return (rgb and ALPHA_MASK) or calibrated
        }

        companion object {
            val IDENTITY = Transform(1f, 0f, 0f, 0)
        }
    }

    /**
     * Fits a clamped median transform from [samples]. Returns [Transform.IDENTITY] when there are
     * fewer than [MIN_SAMPLES] usable mid-tone samples.
     */
    fun fit(samples: List<Sample>): Transform {
        val ratiosL = ArrayList<Float>(samples.size)
        val diffsA = ArrayList<Float>(samples.size)
        val diffsB = ArrayList<Float>(samples.size)
        for (sample in samples) {
            val src = BlockPalette.toLab(sample.blueMapRgb and 0xFFFFFF)
            val dst = BlockPalette.toLab(sample.targetRgb and 0xFFFFFF)
            if (src.l < MIN_L || src.l > MAX_L || dst.l < MIN_L || dst.l > MAX_L) continue
            ratiosL.add(dst.l / src.l)
            diffsA.add(dst.a - src.a)
            diffsB.add(dst.b - src.b)
        }
        if (ratiosL.size < MIN_SAMPLES) return Transform.IDENTITY
        val scaleL = median(ratiosL).coerceIn(MIN_SCALE_L, MAX_SCALE_L)
        val biasA = median(diffsA).coerceIn(-MAX_CHROMA_BIAS, MAX_CHROMA_BIAS)
        val biasB = median(diffsB).coerceIn(-MAX_CHROMA_BIAS, MAX_CHROMA_BIAS)
        return Transform(scaleL, biasA, biasB, ratiosL.size)
    }

    private fun median(values: MutableList<Float>): Float {
        values.sort()
        val mid = values.size / 2
        return if (values.size % 2 == 1) values[mid] else (values[mid - 1] + values[mid]) * 0.5f
    }

    const val MIN_SAMPLES = 24
    private const val MIN_L = 0.08f
    private const val MAX_L = 0.96f
    private const val MIN_SCALE_L = 0.88f
    private const val MAX_SCALE_L = 1.12f
    private const val MAX_CHROMA_BIAS = 0.03f
    private const val ALPHA_MASK = -0x1000000
}
