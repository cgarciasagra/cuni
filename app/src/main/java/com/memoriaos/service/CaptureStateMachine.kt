package com.memoriaos.service

import android.os.PowerManager

enum class CaptureState {
    IDLE_HOME, AMBIENT_WATCH, CONVERSATION_ACTIVE, PRIVATE_MODE, BATTERY_SAVER, THERMAL_THROTTLE;

    val micOn: Boolean get() = this == IDLE_HOME || this == AMBIENT_WATCH || this == CONVERSATION_ACTIVE

    val label: String get() = when (this) {
        IDLE_HOME -> "En casa · filtro anti-TV estricto"
        AMBIENT_WATCH -> "Atento"
        CONVERSATION_ACTIVE -> "Conversación en curso"
        PRIVATE_MODE -> "Modo privado · micrófono cerrado"
        BATTERY_SAVER -> "Ahorro de batería · micrófono cerrado"
        THERMAL_THROTTLE -> "Equipo caliente · pausa"
    }
}

data class ContextSnapshot(
    val atHome: Boolean? = null,        // null = desconocido (sin Wi-Fi, sin permiso): mantiene el último valor
    val locationBucket: String = "unknown",
    val privateRequested: Boolean = false,
    val batteryPct: Int = 100,
    val charging: Boolean = false,
    val powerSaveMode: Boolean = false,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val conversationActive: Boolean = false,
)

/**
 * Reductor puro y testeable (sin Android salvo constantes). Prioridad:
 *   PRIVATE_MODE > THERMAL_THROTTLE > BATTERY_SAVER > CONVERSATION_ACTIVE > IDLE_HOME | AMBIENT_WATCH
 * Histéresis:
 *   - casa/afuera: el cambio observado debe sostenerse 4 min (rebotes de Wi-Fi/celda no cambian nada)
 *   - batería: entra ≤15% (o ≤30% con ahorro del sistema), sale ≥25% o cargando
 *   - térmico: entra en SEVERE, sale tras 3 min seguidos en ≤ MODERATE
 * Ningún cambio genera diálogos: sólo se actualiza en silencio el texto de la notificación.
 */
class CaptureStateMachine(
    private val locationHysteresisMs: Long = 4 * 60_000L,
    private val thermalExitHoldMs: Long = 3 * 60_000L,
) {
    var state: CaptureState = CaptureState.AMBIENT_WATCH
        private set

    private var committedHome = false
    /** Ubicación ya confirmada por la histéresis (no la observada al instante). */
    val atHome: Boolean get() = committedHome
    private var candidateHome: Boolean? = null
    private var candidateSince = 0L
    private var inBatterySaver = false
    private var inThermal = false
    private var thermalCoolSince = 0L

    fun reduce(s: ContextSnapshot, now: Long): CaptureState {
        val observed = s.atHome ?: committedHome
        if (observed != committedHome) {
            if (candidateHome != observed) { candidateHome = observed; candidateSince = now }
            else if (now - candidateSince >= locationHysteresisMs) { committedHome = observed; candidateHome = null }
        } else candidateHome = null

        inBatterySaver = if (inBatterySaver) !(s.charging || s.batteryPct >= 25)
        else !s.charging && (s.batteryPct <= 15 || (s.powerSaveMode && s.batteryPct <= 30))

        if (s.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            inThermal = true; thermalCoolSince = 0L
        } else if (inThermal) {
            if (s.thermalStatus <= PowerManager.THERMAL_STATUS_MODERATE) {
                if (thermalCoolSince == 0L) thermalCoolSince = now
                if (now - thermalCoolSince >= thermalExitHoldMs) inThermal = false
            } else thermalCoolSince = 0L
        }

        state = when {
            s.privateRequested -> CaptureState.PRIVATE_MODE
            inThermal -> CaptureState.THERMAL_THROTTLE
            inBatterySaver -> CaptureState.BATTERY_SAVER
            s.conversationActive -> CaptureState.CONVERSATION_ACTIVE
            committedHome -> CaptureState.IDLE_HOME
            else -> CaptureState.AMBIENT_WATCH
        }
        return state
    }
}
