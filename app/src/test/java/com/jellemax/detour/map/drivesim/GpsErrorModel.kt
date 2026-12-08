package com.jellemax.detour.map.drivesim

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * How wrong a simulated receiver is, in metres. Every part is a parameter and
 * the randomness is passed in (§10: time and randomness are arguments), so a
 * failing seed reproduces exactly.
 *
 * Three error sources, the ones that drive navigation decisions:
 * - [whiteSigma]: independent per-fix scatter on each axis.
 * - [biasSigma]/[biasTauS]: a slowly wandering offset (first-order
 *   Gauss–Markov), which is how a real receiver drifts off the road for tens
 *   of seconds at a time. White noise alone is far kinder than the field.
 * - multipath: with [multipathProbability] per fix, an episode of up to
 *   [multipathMaxFixes] fixes displaced by [multipathMinMeters]..
 *   [multipathMaxMeters] in one random direction — a reflection off a
 *   building, the urban-canyon jump #1008 was about.
 *
 * Course and speed come from Doppler on a real receiver, not from position, so
 * they stay close to the truth through a multipath jump: [courseSigmaDeg] only.
 */
internal data class GpsErrorModel(
    val whiteSigma: Double = 0.0,
    val biasSigma: Double = 0.0,
    val biasTauS: Double = 30.0,
    val multipathProbability: Double = 0.0,
    val multipathMinMeters: Double = 30.0,
    val multipathMaxMeters: Double = 80.0,
    val multipathMaxFixes: Int = 2,
    val courseSigmaDeg: Double = 0.0,
    /** What the fix reports as its accuracy (Android's 68 % radius). */
    val reportedAccuracy: Double = 4.0,
) {
    companion object {
        val PERFECT = GpsErrorModel()

        /** A good receiver on an open road: dedicated GNSS, or a phone on a
         *  clear day. */
        val GOOD = GpsErrorModel(whiteSigma = 2.0, biasSigma = 2.0, courseSigmaDeg = 2.0, reportedAccuracy = 4.0)

        /** An open road with a typical phone. */
        val OPEN_SKY = GpsErrorModel(whiteSigma = 3.0, biasSigma = 3.0, courseSigmaDeg = 3.0, reportedAccuracy = 5.0)

        /** A town centre: more scatter, more drift, and reflections. */
        val URBAN = GpsErrorModel(
            whiteSigma = 6.0, biasSigma = 8.0, multipathProbability = 0.03,
            courseSigmaDeg = 6.0, reportedAccuracy = 10.0,
        )
    }
}

/** One receiver's state through a drive: the drifting bias and any multipath
 *  episode in progress. */
internal class SimReceiver(private val model: GpsErrorModel, private val random: Random) {
    private var biasE = 0.0
    private var biasN = 0.0
    private var jumpLeft = 0
    private var jumpE = 0.0
    private var jumpN = 0.0

    /** The error (east, north) for a fix [dtS] after the previous one. */
    fun error(dtS: Double): Pair<Double, Double> {
        if (model.biasSigma > 0.0) {
            val keep = exp(-dtS / model.biasTauS)
            val drive = model.biasSigma * sqrt(1 - keep * keep)
            biasE = biasE * keep + drive * gaussian()
            biasN = biasN * keep + drive * gaussian()
        }
        if (jumpLeft == 0 && model.multipathProbability > 0.0 && random.nextDouble() < model.multipathProbability) {
            jumpLeft = 1 + random.nextInt(model.multipathMaxFixes.coerceAtLeast(1))
            val span = model.multipathMaxMeters - model.multipathMinMeters
            val m = model.multipathMinMeters + random.nextDouble() * span
            val dir = random.nextDouble() * 2 * PI
            jumpE = m * sin(dir)
            jumpN = m * cos(dir)
        }
        var e = biasE + model.whiteSigma * gaussian()
        var n = biasN + model.whiteSigma * gaussian()
        if (jumpLeft > 0) {
            e += jumpE
            n += jumpN
            jumpLeft--
        }
        return e to n
    }

    fun courseError(): Double = model.courseSigmaDeg * gaussian()

    /** Box–Muller; kotlin.random has no normal distribution. */
    private fun gaussian(): Double {
        val u = random.nextDouble().coerceAtLeast(1e-12)
        val v = random.nextDouble()
        return sqrt(-2 * ln(u)) * cos(2 * PI * v)
    }
}
