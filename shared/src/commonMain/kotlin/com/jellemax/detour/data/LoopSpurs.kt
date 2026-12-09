package com.jellemax.detour.data

import kotlin.math.abs

/**
 * The out-and-back spurs GraphHopper's `round_trip` leaves at the vias it
 * places itself (#1219): the loop rides down a road to the via, is told "Make
 * a U-turn", and rides back up the same road. Nearly half of the spins
 * measured had one. Cutting the spur out gives the loop the rider expects —
 * it simply turns at the junction where the spur began.
 *
 * Only a spur on *identical* geometry is cut: polyline points mirrored around
 * the via, so the line closes on itself at [Spur.from] == [Spur.to] and the
 * trimmed polyline stays continuous. A U-turn that comes back another way (a
 * dual carriageway, a turn at a junction) is left as GraphHopper gave it, as
 * is a spur that starts at the loop's start or ends at its finish — cutting
 * those would detach the loop from where the rider stands. [LoopSpin] then
 * prefers a roll without a U-turn.
 *
 * Every index-carrying piece of a parsed route — the polyline, instruction
 * intervals, detail spans — goes through the same [Cut], so they stay in step.
 */
internal object LoopSpurs {

    /** GraphHopper's U-turn signs: -98 and -8 U-turn (left), 8 U-turn right. */
    private val U_TURN_SIGNS = setOf(-98, -8, 8)

    /** GraphHopper's "via reached" sign. */
    private const val VIA_SIGN = 5

    /** Plain turns whose sign is re-read from the geometry once they move to the junction. */
    private val TURN_SIGNS = setOf(-7, -3, -2, -1, 0, 1, 2, 3, 7)

    /** How far either side of the junction its turn angle is measured over. */
    private const val TURN_SPAN_METERS = 20.0

    /** GraphHopper's own turn-angle bands (InstructionsFromEdges), in degrees. */
    private const val STRAIGHT_DEG = 11.5
    private const val SLIGHT_DEG = 46.0
    private const val TURN_DEG = 103.0

    fun isUTurn(sign: Int): Boolean = sign in U_TURN_SIGNS

    /** polyline[from..to] rides out to a via and back on the same points; line[from] == line[to]. */
    data class Spur(val from: Int, val to: Int) {
        /** [index] once the points after [from] up to [to] are cut; indices inside collapse onto [from]. */
        fun index(index: Int): Int = when {
            index <= from -> index
            index >= to -> index - (to - from)
            else -> from
        }
    }

    /** The spurs of one route, cut last-first so an earlier spur's indices hold while a later one is cut. */
    class Cut(private val spurs: List<Spur>) {

        companion object {
            /** Cuts nothing: every index, line and instruction passes through as it came. */
            val NONE = Cut(emptyList())
        }

        fun index(index: Int): Int = spurs.fold(index) { i, spur -> spur.index(i) }

        /** [range] remapped; null when it lay wholly inside a spur. */
        fun range(range: IntRange): IntRange? {
            val first = index(range.first)
            val last = index(range.last)
            return if (first == last && range.first != range.last) null else first..last
        }

        fun line(line: List<LatLon>): List<LatLon> = spurs.fold(line) { l, spur ->
            l.subList(0, spur.from + 1) + l.subList(spur.to + 1, l.size)
        }

        fun instructions(line: List<LatLon>, instructions: List<NavInstruction>): List<NavInstruction> {
            var l = line
            var ins = instructions
            for (spur in spurs) {
                ins = trim(l, ins, spur)
                l = l.subList(0, spur.from + 1) + l.subList(spur.to + 1, l.size)
            }
            return ins
        }
    }

    /** Spurs at the U-turns that follow a via in [instructions], ready to cut. */
    fun find(line: List<LatLon>, instructions: List<NavInstruction>): Cut {
        val vias = instructions.filter { it.sign == VIA_SIGN }.map { it.startIndex }.toSet()
        val found = instructions
            .filter { isUTurn(it.sign) && it.startIndex in vias }
            .mapNotNull { spurAt(line, it.startIndex) }
            .distinct()
            .sortedByDescending { it.from }
        // Two spurs that touch can't both be cut by index; keep the later one.
        val spurs = found.fold(emptyList<Spur>()) { kept, spur ->
            if (kept.isNotEmpty() && spur.to >= kept.last().from) kept else kept + spur
        }
        return Cut(spurs)
    }

    private fun spurAt(line: List<LatLon>, via: Int): Spur? {
        var k = 0
        while (via - k - 1 >= 0 && via + k + 1 <= line.lastIndex && line[via - k - 1] == line[via + k + 1]) k++
        val spur = Spur(via - k, via + k)
        return spur.takeIf { k > 0 && spur.from > 0 && spur.to < line.lastIndex }
    }

    /**
     * [instructions] with [spur] cut out of [line]: those inside it (the turn
     * in, the via, the U-turn) go, the one that straddles its mouth keeps the
     * part before it, and the one leading out of it moves to the junction with
     * its turn re-read from the geometry the rider now rides. Distance and
     * time shrink by the share of road each one lost.
     */
    private fun trim(line: List<LatLon>, instructions: List<NavInstruction>, spur: Spur): List<NavInstruction> {
        val cutLine = line.subList(0, spur.from + 1) + line.subList(spur.to + 1, line.size)
        return instructions.mapNotNull { ins ->
            val start = ins.startIndex
            val end = ins.endIndex
            when {
                end <= spur.from -> ins
                start > spur.to -> ins.copy(startIndex = spur.index(start), endIndex = spur.index(end))
                start >= spur.from && end <= spur.to -> null
                else -> {
                    val kept = scaled(ins, line, spur).copy(startIndex = spur.index(start), endIndex = spur.index(end))
                    if (start >= spur.from) atJunction(kept, cutLine, spur.from) else kept
                }
            }
        }
    }

    /** [ins] with its distance and time cut to the share of its road outside [spur]. */
    private fun scaled(ins: NavInstruction, line: List<LatLon>, spur: Spur): NavInstruction {
        val total = length(line, ins.startIndex, ins.endIndex)
        val lost = length(line, maxOf(ins.startIndex, spur.from), minOf(ins.endIndex, spur.to))
        val share = if (total > 0.0) (total - lost) / total else 1.0
        return ins.copy(
            distanceMeters = ins.distanceMeters * share,
            timeMs = ins.timeMs?.let { (it * share).toLong() },
        )
    }

    private fun length(line: List<LatLon>, from: Int, to: Int): Double =
        (from until to).sumOf { RoadRoulette.distanceMeters(line[it], line[it + 1]) }

    /** [ins], now starting at [junction] of [line], told as the turn made there. */
    private fun atJunction(ins: NavInstruction, line: List<LatLon>, junction: Int): NavInstruction {
        if (ins.sign !in TURN_SIGNS && !isUTurn(ins.sign)) return ins // a roundabout keeps its own
        val before = walk(line, junction, TURN_SPAN_METERS, forward = false) ?: line[junction - 1]
        val after = walk(line, junction, TURN_SPAN_METERS, forward = true) ?: line[junction + 1]
        val turn = (
            RoadRoulette.bearingDeg(line[junction], after) -
                RoadRoulette.bearingDeg(before, line[junction]) + 540.0
            ) % 360.0 - 180.0
        val sign = signFor(turn)
        return ins.copy(sign = sign, text = phrase(sign) + ontoSuffix(ins.text))
    }

    /** GraphHopper's sign for a heading change of [deg] (negative left). */
    internal fun signFor(deg: Double): Int {
        val magnitude = when {
            abs(deg) < STRAIGHT_DEG -> 0
            abs(deg) < SLIGHT_DEG -> 1
            abs(deg) < TURN_DEG -> 2
            else -> 3
        }
        return if (deg < 0) -magnitude else magnitude
    }

    /** GraphHopper's English wording for [sign] (the app asks for no other locale). */
    private fun phrase(sign: Int): String = when (sign) {
        0 -> "Continue"
        -1 -> "Turn slight left"
        1 -> "Turn slight right"
        -2 -> "Turn left"
        2 -> "Turn right"
        -3 -> "Turn sharp left"
        else -> "Turn sharp right"
    }

    /** The " onto <street>" tail of a GraphHopper instruction text, or empty. */
    private fun ontoSuffix(text: String): String {
        val at = text.indexOf(" onto ")
        return if (at < 0) "" else text.substring(at)
    }
}
