package ar.edu.dai.robotmonitor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ar.edu.dai.robotmonitor.RobotApplication
import ar.edu.dai.robotmonitor.data.OperatorRepository
import ar.edu.dai.robotmonitor.data.RobotRepository
import ar.edu.dai.robotmonitor.model.Robot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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

/** Estado completo que la pantalla dibuja. La UI no guarda estado de negocio propio. */
data class RobotUiState(
    val robots: List<Robot> = emptyList(),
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
    val operationResult: String = "Sin solicitudes",
    val operatorLoading: Boolean = false,
    val operatorMessage: String = "Sin consulta"
)

class RobotViewModel(
    private val robotRepository: RobotRepository,
    private val operatorRepository: OperatorRepository
) : ViewModel() {

    private val screen = MutableStateFlow(ScreenState())
    private val search = MutableStateFlow("")
    private val onlyCritical = MutableStateFlow(false)

    /** Estado observable: combina la flota de Room, el estado de la pantalla, la búsqueda y el filtro. */
    val uiState: StateFlow<RobotUiState> =
        combine(robotRepository.fleet, screen, search, onlyCritical) { fleet, s, query, critical ->
            val status = when {
                fleet.lastSyncAt == null && s.refreshFailed -> FleetStatus.ERROR_NO_DATA
                fleet.lastSyncAt == null -> FleetStatus.LOADING
                s.refreshFailed -> FleetStatus.ERROR_WITH_DATA
                fleet.robots.isEmpty() -> FleetStatus.EMPTY
                else -> FleetStatus.CONTENT
            }
            RobotUiState(
                robots = fleet.robots.filter { robot ->
                    val matchesSearch = robot.name.contains(query, ignoreCase = true) ||
                        robot.id.contains(query, ignoreCase = true)
                    matchesSearch && (!critical || robot.isCritical)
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

    fun requestOperation(id: String) {
        viewModelScope.launch {
            screen.update { it.copy(operationResult = "Enviando solicitud para $id...") }
            val text = try {
                val reply = robotRepository.requestOperation(id)
                if (reply.accepted) "$id: solicitud aceptada (${reply.detail})"
                else "$id: solicitud rechazada (${reply.detail})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$id: resultado desconocido por falla de comunicación"
            }
            screen.update { it.copy(operationResult = text) }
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
