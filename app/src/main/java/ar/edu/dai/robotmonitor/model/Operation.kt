package ar.edu.dai.robotmonitor.model

/**
 * Reglas para iniciar una solicitud operativa. Son funciones puras: no dependen de Android,
 * de la UI ni de la red, así que el ViewModel las usa tanto para habilitar el botón como
 * para validar la acción al procesarla.
 */
object OperationRules {
    const val REQUIRED_STATUS = "IDLE"
    const val MIN_BATTERY = 20                 // Batería mayor o igual a 20%.
    const val MAX_TELEMETRY_AGE_MS = 30_000L   // Antigüedad no mayor a 30 segundos.

    /** Antigüedad de la telemetría en milisegundos, calculada desde updatedAt. */
    fun telemetryAgeMs(robot: Robot, now: Long): Long = now - robot.updatedAt

    /**
     * Motivos por los que no se puede solicitar. Lista vacía = se cumplen las cuatro
     * condiciones simultáneamente.
     */
    fun blockReasons(robot: Robot, now: Long, requestInProgress: Boolean): List<String> = buildList {
        if (requestInProgress) add("ya hay una solicitud en curso para este robot")
        if (robot.status != REQUIRED_STATUS) add("estado ${robot.status} (se requiere $REQUIRED_STATUS)")
        if (robot.battery < MIN_BATTERY) add("batería ${robot.battery}% (se requiere $MIN_BATTERY% o más)")
        val age = telemetryAgeMs(robot, now)
        when {
            age < 0 -> add("telemetría con fecha futura")
            age > MAX_TELEMETRY_AGE_MS ->
                add("telemetría de ${"%.1f".format(age / 1000.0)} s (máximo ${MAX_TELEMETRY_AGE_MS / 1000} s)")
        }
    }
}

/** Situación de la última solicitud operativa de un robot. Solo vive en memoria. */
sealed interface OperationState {
    /** Enviada; todavía no hay respuesta. Bloquea nuevas solicitudes para ese robot. */
    data object InProgress : OperationState

    /** El gateway aceptó la solicitud. No demuestra que el robot la haya ejecutado. */
    data class Accepted(val detail: String) : OperationState

    /** El gateway respondió y rechazó la solicitud explícitamente. */
    data class Rejected(val detail: String) : OperationState

    /** Falla de comunicación: no se sabe si el gateway la recibió. No se reenvía sola. */
    data object Unknown : OperationState
}
