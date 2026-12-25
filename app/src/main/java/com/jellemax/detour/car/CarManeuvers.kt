package com.jellemax.detour.car

import androidx.annotation.DrawableRes
import androidx.car.app.CarContext
import androidx.car.app.model.CarIcon
import androidx.car.app.navigation.model.Maneuver
import androidx.car.app.navigation.model.Step
import androidx.core.graphics.drawable.IconCompat
import com.jellemax.detour.R
import com.jellemax.detour.data.NavInstruction

/** A car [Step] for [instruction]: the spoken/written cue plus a maneuver icon,
 *  [fallbackCue] when the router gave no text. Null when there is no
 *  instruction to show. */
internal fun stepFor(context: CarContext, instruction: NavInstruction?, fallbackCue: String): Step? {
    instruction ?: return null
    val cue = instruction.text.ifBlank { fallbackCue }
    return runCatching {
        Step.Builder(cue)
            .apply { maneuverFor(context, instruction)?.let { setManeuver(it) } }
            .build()
    }.getOrNull()
}

/**
 * The car maneuver for a GraphHopper instruction.
 *
 * Roundabouts are why this returns a nullable [Maneuver] built inside a
 * runCatching rather than a bare type int: the enter-and-exit types are the
 * only ones the host will not accept without an exit number, and
 * `Maneuver.Builder(TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW).build()` throws
 * `IllegalArgumentException("Maneuver missing roundaboutExitNumber")`. Building
 * one on the first roundabout of the drive is what was killing the car app —
 * GraphHopper *does* send the exit number (`NavInstruction.exitNumber`), it was
 * simply never passed on, and where it is missing (0, or negative when the
 * router can't tell) the plain enter type is used instead.
 *
 * The icon is not optional either, though nothing says so: the host accepts a
 * maneuver without one and then draws no turn card at all (#1082).
 */
private fun maneuverFor(context: CarContext, instruction: NavInstruction): Maneuver? {
    val exit = instruction.exitNumber
    val type = maneuverType(instruction.sign, exit)
    return runCatching {
        Maneuver.Builder(type)
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(context, maneuverIcon(type))).build())
            .apply {
                if (type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW ||
                    type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
                ) {
                    setRoundaboutExitNumber(exit)
                }
            }
            .build()
    }.getOrNull()
}

/** GraphHopper sign code → car maneuver type, same table as
 *  ui/Navigation.kt's signIcon(). Roundabout direction assumes right-hand
 *  traffic (Benelux) — CCW when entering. */
private fun maneuverType(sign: Int, exitNumber: Int): Int = when (sign) {
    -98, -8 -> Maneuver.TYPE_U_TURN_LEFT
    8 -> Maneuver.TYPE_U_TURN_RIGHT
    -7 -> Maneuver.TYPE_KEEP_LEFT
    7 -> Maneuver.TYPE_KEEP_RIGHT
    -6 -> Maneuver.TYPE_ROUNDABOUT_EXIT_CCW
    -3 -> Maneuver.TYPE_TURN_SHARP_LEFT
    -2 -> Maneuver.TYPE_TURN_NORMAL_LEFT
    -1 -> Maneuver.TYPE_TURN_SLIGHT_LEFT
    1 -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
    2 -> Maneuver.TYPE_TURN_NORMAL_RIGHT
    3 -> Maneuver.TYPE_TURN_SHARP_RIGHT
    4, 5 -> Maneuver.TYPE_DESTINATION
    6 -> {
        if (exitNumber > 0) Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
        else Maneuver.TYPE_ROUNDABOUT_ENTER_CCW
    }
    else -> Maneuver.TYPE_STRAIGHT
}

/** The turn-card glyph for a car maneuver [type] — the arrow ui/Navigation.kt's
 *  signIcon() draws for the same GraphHopper sign, so the car and the phone
 *  point the same way. One roundabout glyph for every roundabout type: the
 *  phone draws its own to the exit angle, which a fixed drawable cannot. */
@DrawableRes
internal fun maneuverIcon(type: Int): Int = when (type) {
    Maneuver.TYPE_U_TURN_LEFT -> R.drawable.ic_car_maneuver_u_turn_left
    Maneuver.TYPE_U_TURN_RIGHT -> R.drawable.ic_car_maneuver_u_turn_right
    Maneuver.TYPE_KEEP_LEFT -> R.drawable.ic_car_maneuver_keep_left
    Maneuver.TYPE_KEEP_RIGHT -> R.drawable.ic_car_maneuver_keep_right
    Maneuver.TYPE_TURN_SHARP_LEFT -> R.drawable.ic_car_maneuver_turn_sharp_left
    Maneuver.TYPE_TURN_NORMAL_LEFT -> R.drawable.ic_car_maneuver_turn_left
    Maneuver.TYPE_TURN_SLIGHT_LEFT -> R.drawable.ic_car_maneuver_turn_slight_left
    Maneuver.TYPE_TURN_SLIGHT_RIGHT -> R.drawable.ic_car_maneuver_turn_slight_right
    Maneuver.TYPE_TURN_NORMAL_RIGHT -> R.drawable.ic_car_maneuver_turn_right
    Maneuver.TYPE_TURN_SHARP_RIGHT -> R.drawable.ic_car_maneuver_turn_sharp_right
    Maneuver.TYPE_DESTINATION -> R.drawable.ic_car_maneuver_destination
    Maneuver.TYPE_ROUNDABOUT_ENTER_CCW,
    Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW,
    Maneuver.TYPE_ROUNDABOUT_EXIT_CCW,
    -> R.drawable.ic_car_maneuver_roundabout
    else -> R.drawable.ic_car_maneuver_straight
}
