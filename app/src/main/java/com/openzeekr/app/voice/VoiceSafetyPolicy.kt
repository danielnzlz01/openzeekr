package com.openzeekr.app.voice

import java.util.Locale

/**
 * Pure, unit-tested safety & confirmation guardrail engine for Jarvis voice commands.
 *
 * Rules:
 *  - Close / lock / comfort / HUD / Q&A actions: NEVER require confirmation (in car or away).
 *  - Away from car (Cloud only): physical open/unlock actions (`unlock`, `trunk_open`, `frunk_open`,
 *    `windows_open`, `windows_vent`) ALWAYS require confirmation. (`sunshade_open` stays allowed
 *    since the glass roof stays sealed.)
 *  - At/in car (`D`/`R`/`N`): `trunk_open` and `frunk_open` hard-block if moving (> 2 km/h) and
 *    ask confirmation if stationary.
 *  - At/in car (`P`): `trunk_open` asks confirmation when [confirmTrunkWhenParked] is enabled
 *    (default ON because Zeekr 7X does not expose per-sensor rear PDC distances to Android);
 *    non-trunk open/unlock executes immediately.
 */
object VoiceSafetyPolicy {

    const val MOVING_SPEED_KMH_THRESHOLD = 2.0f

    enum class DecisionKind {
        ALLOW,
        CONFIRM,
        BLOCK,
    }

    data class SafetyDecision(
        val kind: DecisionKind,
        val reasonEn: String = "",
        val reasonEs: String = "",
    ) {
        fun localizedReason(preferSpanish: Boolean): String =
            if (preferSpanish && reasonEs.isNotBlank()) reasonEs else reasonEn
    }

    data class VehicleSafetyContext(
        val atCar: Boolean,
        val gear: String?,
        val speedKmh: Float?,
        val confirmTrunkWhenParked: Boolean,
    ) {
        val normalizedGear: String
            get() = gear?.trim()?.uppercase(Locale.US).orEmpty()

        val isMoving: Boolean
            get() = (speedKmh ?: 0f) > MOVING_SPEED_KMH_THRESHOLD

        val isNonParkGear: Boolean
            get() = normalizedGear == "D" || normalizedGear == "R" || normalizedGear == "N"
    }

    /** Normalized action keys evaluated by [evaluate]. */
    enum class ActionKey {
        SAFE_OR_CLOSE,
        UNLOCK,
        DOOR_OPEN,
        TRUNK_OPEN,
        FRUNK_OPEN,
        WINDOWS_OPEN_OR_VENT,
        HEADLIGHTS_OFF,
    }

    fun classifyToolCall(toolName: String, args: Map<String, String>): ActionKey {
        val action = args["action"]?.trim()?.lowercase(Locale.US).orEmpty()
        val mode = args["mode"]?.trim()?.lowercase(Locale.US).orEmpty()
        return when (toolName) {
            "control_locks" -> if (action == "unlock") ActionKey.UNLOCK else ActionKey.SAFE_OR_CLOSE
            "control_doors" -> if (action == "open") ActionKey.DOOR_OPEN else ActionKey.SAFE_OR_CLOSE
            "control_trunk" -> if (action == "open") ActionKey.TRUNK_OPEN else ActionKey.SAFE_OR_CLOSE
            "control_frunk" -> if (action == "open" || action.isEmpty()) ActionKey.FRUNK_OPEN else ActionKey.SAFE_OR_CLOSE
            "control_windows" -> if (action == "open" || action == "vent") ActionKey.WINDOWS_OPEN_OR_VENT else ActionKey.SAFE_OR_CLOSE
            "control_headlights" -> if (mode == "off" || action == "off") ActionKey.HEADLIGHTS_OFF else ActionKey.SAFE_OR_CLOSE
            else -> ActionKey.SAFE_OR_CLOSE
        }
    }

    fun evaluate(action: ActionKey, ctx: VehicleSafetyContext): SafetyDecision {
        if (action == ActionKey.SAFE_OR_CLOSE) {
            return SafetyDecision(DecisionKind.ALLOW)
        }

        // Turning off exterior headlights is NEVER allowed while driving or outside Park.
        if (action == ActionKey.HEADLIGHTS_OFF) {
            if (ctx.isMoving || ctx.isNonParkGear) {
                return SafetyDecision(
                    kind = DecisionKind.BLOCK,
                    reasonEn = "I can't turn off the exterior headlights while driving.",
                    reasonEs = "No puedo apagar las luces exteriores mientras conduces.",
                )
            }
            return SafetyDecision(DecisionKind.ALLOW)
        }

        // Away from the car (Cloud only) -> ALWAYS confirm physical open/unlock actions
        if (!ctx.atCar) {
            val (enName, esName) = when (action) {
                ActionKey.UNLOCK -> "unlock the car" to "desbloquear el coche"
                ActionKey.DOOR_OPEN -> "open the door" to "abrir la puerta"
                ActionKey.TRUNK_OPEN -> "open the trunk" to "abrir la cajuela"
                ActionKey.FRUNK_OPEN -> "open the frunk" to "abrir el cofre"
                ActionKey.WINDOWS_OPEN_OR_VENT -> "open the windows" to "abrir las ventanas"
                ActionKey.HEADLIGHTS_OFF, ActionKey.SAFE_OR_CLOSE -> return SafetyDecision(DecisionKind.ALLOW)
            }
            return SafetyDecision(
                kind = DecisionKind.CONFIRM,
                reasonEn = "You're away from the car. Say yes to $enName.",
                reasonEs = "Estás lejos del coche. Di sí para $esName.",
            )
        }

        // At / in the car: guard motorized doors, trunk & frunk in non-Park gears and when moving
        if (action == ActionKey.DOOR_OPEN || action == ActionKey.TRUNK_OPEN || action == ActionKey.FRUNK_OPEN) {
            val (enObj, esObj) = when (action) {
                ActionKey.DOOR_OPEN -> "the door" to "la puerta"
                ActionKey.TRUNK_OPEN -> "the trunk" to "la cajuela"
                else -> "the frunk" to "el cofre"
            }
            if (ctx.isMoving) {
                return SafetyDecision(
                    kind = DecisionKind.BLOCK,
                    reasonEn = "The car is moving — I can't open $enObj.",
                    reasonEs = "El coche está en movimiento, no puedo abrir $esObj.",
                )
            }
            if (ctx.isNonParkGear) {
                return SafetyDecision(
                    kind = DecisionKind.CONFIRM,
                    reasonEn = "You're in gear ${ctx.normalizedGear}, not Park. Say yes to try opening $enObj anyway.",
                    reasonEs = "Estás en ${ctx.normalizedGear}, no en Parking. Di sí si quieres abrir $esObj de todos modos.",
                )
            }
            if (action == ActionKey.TRUNK_OPEN && ctx.confirmTrunkWhenParked) {
                return SafetyDecision(
                    kind = DecisionKind.CONFIRM,
                    reasonEn = "Check there's space behind the car. Say yes to open the trunk.",
                    reasonEs = "Verifica que haya espacio atrás. Di sí para abrir la cajuela.",
                )
            }
        }

        return SafetyDecision(DecisionKind.ALLOW)
    }

    private val AFFIRMATIVE_TOKENS = setOf(
        "yes", "yeah", "yep", "yup", "sure", "confirm", "confirmed", "ok", "okay", "do it",
        "open", "open it", "go ahead", "proceed", "please",
        "si", "sí", "claro", "dale", "confirmo", "confirmar", "adelante", "abrela", "ábrela",
        "abrelo", "ábrelo", "abrir", "hazlo", "va", "sale", "por favor",
    )

    private val NEGATIVE_TOKENS = setOf(
        "no", "nope", "nah", "cancel", "stop", "wait", "nevermind", "never mind", "dont", "don't",
        "cancelar", "cancela", "espera", "detente", "mejor no", "no abrir", "no abras",
    )

    /** Returns `true` for affirmative, `false` for negative, or `null` if unclear. */
    fun parseConfirmationReply(rawText: String?): Boolean? {
        val norm = rawText
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("[^\\p{L}\\p{N}\\s']"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            .orEmpty()
        if (norm.isEmpty()) return null
        if (NEGATIVE_TOKENS.any { norm == it || norm.startsWith("$it ") || norm.contains(" $it ") }) {
            return false
        }
        if (AFFIRMATIVE_TOKENS.any { norm == it || norm.startsWith("$it ") || norm.contains(" $it ") || norm.endsWith(" $it") }) {
            return true
        }
        return null
    }
}
