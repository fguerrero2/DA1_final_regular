package ar.edu.dai.robotmonitor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ar.edu.dai.robotmonitor.RobotApplication
import ar.edu.dai.robotmonitor.data.OperatorRepository
import ar.edu.dai.robotmonitor.data.RobotRepository
import ar.edu.dai.robotmonitor.model.FleetSnapshot
import ar.edu.dai.robotmonitor.model.OperationRules
import ar.edu.dai.robotmonitor.model.OperationState
import ar.edu.dai.robotmonitor.model.Robot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Situación de los datos de la flota que la pantalla debe distinguir. */
enum class FleetStatus {
    LOADING,          // Carga inicial: todavía no hay datos confirmados.
    CONTENT,          // Hay robots confirmados por la última consulta exitosa.
    EMPTY,            // La última consulta exitosa devolvió una lista vacía.
    ERROR_NO_DATA,    // Falló la consulta y nunca hubo datos confirmados.
    ERROR_WITH_DATA   // Falló la consulta; se muestran los datos almacenados.
}

/** Un robot tal como lo dibuja la pantalla, con lo necesario para el botón de solicitud. */
data class RobotItem(
    val robot: Robot,
    val telemetryAgeSeconds: Long,
    val blockReasons: List<String>,   // Vacía = se puede solicitar.
    val operation: OperationState?    // null = sin solicitudes en esta sesión.
) {
    val canRequest: Boolean get() = blockReasons.isEmpty()
}

/** Estado completo que la pantalla dibuja. La UI no guarda estado de negocio propio. */
data class RobotUiState(
    val robots: List<RobotItem> = emptyList(),
    val search: String = "",
    val onlyCritical: Boolean = false,
    val totalRobots: Int = 0,
    val status: FleetStatus = FleetStatus.LOADING,
    val lastSyncAt: Long? = null,
    val loading: Boolean = false,
    val message: String = "Cargando flota...",
    val operationResult: String = "Sin solicitudes",
    val operatorLoading: Boolean = false,
    val operatorMessage: String = "Sin consulta"
)

/** Estado propio de la pantalla que no proviene de Room. */
private data class ScreenState(
    val loading: Boolean = false,
    val refreshFailed: Boolean = false,
    val operations: Map<String, OperationState> = emptyMap(),
    val operationResult: String = "Sin solicitudes",
    val operatorLoading: Boolean = false,
    val operatorMessage: String = "Sin consulta"
)

class RobotViewModel(
    private val robotRepository: RobotRepository,
    private val operatorRepository: OperatorRepository,
    private val now: () -> Long = { System.currentTimeMillis() }
) : ViewModel() {

    private val screen = MutableStateFlow(ScreenState())
    private val search = MutableStateFlow("")
    private val onlyCritical = MutableStateFlow(false)

    /**
     * Última flota de Room, siempre disponible. La acción de solicitar la consulta de forma
     * síncrona para validar sin depender de que la pantalla esté observando.
     */
    private val storedFleet: StateFlow<FleetSnapshot?> =
        robotRepository.fleet.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Reloj de la pantalla: la antigüedad de la telemetría avanza aunque no cambien los datos. */
    private val clock = flow {
        while (true) {
            emit(now())
            delay(1_000)
        }
    }

    /** Estado observable: flota de Room, estado de pantalla, búsqueda, filtro y reloj. */
    val uiState: StateFlow<RobotUiState> =
        combine(storedFleet, screen, search, onlyCritical, clock) { stored, s, query, critical, time ->
            val fleet = stored ?: FleetSnapshot(emptyList(), null)
            val status = when {
                fleet.lastSyncAt == null && s.refreshFailed -> FleetStatus.ERROR_NO_DATA
                fleet.lastSyncAt == null -> FleetStatus.LOADING
                s.refreshFailed -> FleetStatus.ERROR_WITH_DATA
                fleet.robots.isEmpty() -> FleetStatus.EMPTY
                else -> FleetStatus.CONTENT
            }
            RobotUiState(
                robots = fleet.robots
                    .filter { robot ->
                        val matchesSearch = robot.name.contains(query, ignoreCase = true) ||
                            robot.id.contains(query, ignoreCase = true)
                        matchesSearch && (!critical || robot.isCritical)
                    }
                    .map { robot ->
                        val operation = s.operations[robot.id]
                        RobotItem(
                            robot = robot,
                            telemetryAgeSeconds = (OperationRules.telemetryAgeMs(robot, time) / 1000)
                                .coerceAtLeast(0),
                            blockReasons = OperationRules.blockReasons(
                                robot, time, operation is OperationState.InProgress),
                            operation = operation
                        )
                    },
                search = query,
                onlyCritical = critical,
                totalRobots = fleet.robots.size,
                status = status,
                lastSyncAt = fleet.lastSyncAt,
                loading = s.loading,
                message = messageFor(status, fleet.lastSyncAt, fleet.robots.isEmpty()),
                operationResult = s.operationResult,
                operatorLoading = s.operatorLoading,
                operatorMessage = s.operatorMessage
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RobotUiState())

    private var refreshJob: Job? = null
    private var operatorJob: Job? = null

    init {
        // Carga inicial única: el ViewModel sobrevive a la rotación y a la recomposición.
        refresh()
    }

    fun onSearchChange(query: String) {
        search.value = query
    }

    /** Alterna entre todos los robots y solo los que están en condición crítica. */
    fun onCriticalFilterChange(enabled: Boolean) {
        onlyCritical.value = enabled
    }

    /** Consulta manual. Se ignora si ya hay una consulta en curso. */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            screen.update { it.copy(loading = true) }
            try {
                robotRepository.refresh()
                screen.update { it.copy(refreshFailed = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Room no se modifica: se conserva la última información válida.
                screen.update { it.copy(refreshFailed = true) }
            } finally {
                screen.update { it.copy(loading = false) }
            }
        }
    }

    /**
     * Solicitud operativa. Valida las cuatro condiciones al procesar la acción, con la flota
     * almacenada y la hora actual, aunque el botón ya esté deshabilitado. Se invoca desde el
     * hilo principal: la verificación y la marca "en curso" ocurren sin suspensión entre
     * ambas, por lo que dos toques seguidos no generan dos solicitudes.
     */
    fun requestOperation(id: String) {
        val robot = storedFleet.value?.robots?.firstOrNull { it.id == id }
        if (robot == null) {
            screen.update { it.copy(operationResult = "$id: no se envió la solicitud (robot no encontrado en la flota almacenada).") }
            return
        }
        val inProgress = screen.value.operations[id] is OperationState.InProgress
        val reasons = OperationRules.blockReasons(robot, now(), inProgress)
        if (reasons.isNotEmpty()) {
            screen.update { it.copy(operationResult = "$id: no se envió la solicitud (${reasons.joinToString("; ")}).") }
            return
        }
        screen.update {
            it.copy(
                operations = it.operations + (id to OperationState.InProgress),
                operationResult = "$id: solicitud en curso."
            )
        }
        // Una sola llamada: no hay reintentos automáticos ni reenvíos al rotar o reconectar.
        viewModelScope.launch {
            val result = try {
                val reply = robotRepository.requestOperation(id)
                if (reply.accepted) OperationState.Accepted(reply.detail)
                else OperationState.Rejected(reply.detail)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OperationState.Unknown
            }
            val summary = when (result) {
                is OperationState.Accepted -> "solicitud aceptada (no confirma ejecución física)."
                is OperationState.Rejected -> "solicitud rechazada explícitamente."
                else -> "resultado desconocido por falla de comunicación."
            }
            screen.update {
                it.copy(operations = it.operations + (id to result), operationResult = "$id: $summary")
            }
        }
    }

    /** Consulta auxiliar de operador. Se ignora si ya hay una en curso. */
    fun fetchOperator() {
        if (operatorJob?.isActive == true) return
        operatorJob = viewModelScope.launch {
            screen.update { it.copy(operatorLoading = true, operatorMessage = "Consultando operador...") }
            val text = try {
                val info = operatorRepository.fetchOperator()
                "${info.origin}: ${info.name} (${info.username})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "No se pudo consultar el operador."
            }
            screen.update { it.copy(operatorLoading = false, operatorMessage = text) }
        }
    }

    private fun messageFor(status: FleetStatus, lastSyncAt: Long?, storedEmpty: Boolean): String {
        val time = lastSyncAt?.let { TIME_FORMAT.format(Instant.ofEpochMilli(it)) }
        return when (status) {
            FleetStatus.LOADING -> "Cargando flota..."
            FleetStatus.CONTENT -> "Flota actualizada a las $time"
            FleetStatus.EMPTY -> "Flota vacía confirmada a las $time"
            FleetStatus.ERROR_NO_DATA -> "Error de comunicación. No hay datos almacenados."
            FleetStatus.ERROR_WITH_DATA ->
                if (storedEmpty) "Error de comunicación. Última flota confirmada vacía a las $time."
                else "Error de comunicación. Se muestran los datos almacenados de las $time."
        }
    }

    companion object {
        private val TIME_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as RobotApplication
                RobotViewModel(app.container.robotRepository, app.container.operatorRepository)
            }
        }
    }
}
