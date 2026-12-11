package ar.edu.dai.robotmonitor.data

import ar.edu.dai.robotmonitor.local.RobotDao
import ar.edu.dai.robotmonitor.local.RobotEntity
import ar.edu.dai.robotmonitor.model.FleetSnapshot
import ar.edu.dai.robotmonitor.model.OperationResult
import ar.edu.dai.robotmonitor.model.Robot
import ar.edu.dai.robotmonitor.remote.RobotApi
import ar.edu.dai.robotmonitor.remote.RobotDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Room es la fuente de verdad de la flota: la UI observa la base local y la red solo
 * la reemplaza cuando una consulta termina bien. Un error no toca los datos guardados.
 */
class RobotRepository(
    private val api: RobotApi,
    private val dao: RobotDao,
    private val now: () -> Long = { System.currentTimeMillis() }
) {

    /** Flota almacenada, observable: emite cada vez que cambia la base. */
    val fleet: Flow<FleetSnapshot> =
        combine(dao.observarTodos(), dao.observarUltimaSincronizacion()) { rows, lastSync ->
            FleetSnapshot(rows.map { it.toModel() }, lastSync)
        }

    /**
     * Consulta la flota completa y reemplaza la base en una transacción.
     * Una lista vacía válida deja la flota vacía. Si la consulta falla, lanza la
     * excepción sin modificar Room.
     */
    suspend fun refresh() {
        val robots = api.obtenerRobots()
        dao.reemplazarFlota(robots.map { it.toEntity() }, now())
    }

    /** Envía una solicitud operativa. Una excepción implica resultado desconocido. */
    suspend fun requestOperation(id: String): OperationResult =
        api.solicitarOperacion(id).let { OperationResult(it.accepted, it.detail) }
}

private fun RobotDto.toEntity() = RobotEntity(id, name, sector, battery, status, updatedAt)
private fun RobotEntity.toModel() = Robot(id, name, sector, battery, status, updatedAt)
