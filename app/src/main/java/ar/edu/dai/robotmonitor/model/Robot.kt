package ar.edu.dai.robotmonitor.model

/** Modelo de dominio que consume la UI; independiente de Retrofit y de Room. */
data class Robot(
    val id: String,
    val name: String,
    val sector: String,
    val battery: Int,
    val status: String,
    val updatedAt: Long // Epoch milliseconds; instante de generación de la muestra.
) {
    /** Condición crítica: estado ERROR o batería estrictamente inferior al 20%. */
    val isCritical: Boolean get() = status == "ERROR" || battery < CRITICAL_BATTERY

    companion object {
        const val CRITICAL_BATTERY = 20
    }
}

/** Respuesta del gateway a una solicitud operativa. Aceptar no implica ejecución física. */
data class OperationResult(val accepted: Boolean, val detail: String)

/** Ficha del directorio ficticio de operadores, con el origen que la respondió. */
data class OperatorInfo(val origin: String, val name: String, val username: String)

/** Flota almacenada en Room y el instante de la última consulta exitosa (null = nunca). */
data class FleetSnapshot(val robots: List<Robot>, val lastSyncAt: Long?)
