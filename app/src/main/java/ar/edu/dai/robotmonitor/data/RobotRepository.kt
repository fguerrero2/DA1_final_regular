package ar.edu.dai.robotmonitor.data

import ar.edu.dai.robotmonitor.model.OperationResult
import ar.edu.dai.robotmonitor.model.Robot
import ar.edu.dai.robotmonitor.remote.RobotApi
import ar.edu.dai.robotmonitor.remote.RobotDto

/**
 * Único punto de acceso a los datos de la flota y a las solicitudes operativas.
 * La UI y el ViewModel no conocen Retrofit; los errores de comunicación se propagan
 * como excepciones para que el ViewModel decida cómo representarlos.
 */
class RobotRepository(private val api: RobotApi) {

    /** Consulta la representación completa de la flota. */
    suspend fun fetchRobots(): List<Robot> = api.obtenerRobots().map { it.toModel() }

    /** Envía una solicitud operativa. Una excepción implica resultado desconocido. */
    suspend fun requestOperation(id: String): OperationResult =
        api.solicitarOperacion(id).let { OperationResult(it.accepted, it.detail) }
}

private fun RobotDto.toModel() = Robot(id, name, sector, battery, status, updatedAt)
