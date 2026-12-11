package ar.edu.dai.robotmonitor.data

import ar.edu.dai.robotmonitor.mock.OperatorSource
import ar.edu.dai.robotmonitor.model.OperatorInfo
import ar.edu.dai.robotmonitor.remote.ApiClient

/**
 * Consulta auxiliar del directorio ficticio de operadores. El origen (HTTPS público o
 * mock local) se decide por mock_config.json en cada consulta; no hay fallback automático.
 */
class OperatorRepository(private val client: ApiClient) {

    suspend fun fetchOperator(): OperatorInfo {
        val public = client.operatorSource() == OperatorSource.PUBLIC
        val api = if (public) client.publicOperator else client.mockOperator
        val origin = if (public) "HTTPS público" else "Mock local"
        val dto = api.consultarOperador()
        return OperatorInfo(origin, dto.name, dto.username)
    }
}
