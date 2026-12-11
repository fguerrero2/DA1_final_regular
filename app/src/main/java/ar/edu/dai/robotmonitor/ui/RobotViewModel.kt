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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Estado completo que la pantalla dibuja. La UI no guarda estado de negocio propio. */
data class RobotUiState(
    val robots: List<Robot> = emptyList(),
    val search: String = "",
    val loading: Boolean = false,
    val message: String = "Sin información",
    val operationResult: String = "Sin solicitudes",
    val operatorLoading: Boolean = false,
    val operatorMessage: String = "Sin consulta"
)

class RobotViewModel(
    private val robotRepository: RobotRepository,
    private val operatorRepository: OperatorRepository
) : ViewModel() {

    private val fleet = MutableStateFlow(RobotUiState())
    private val search = MutableStateFlow("")

    /** Estado observable: la lista visible se deriva de la flota y de la búsqueda. */
    val uiState: StateFlow<RobotUiState> = combine(fleet, search) { state, query ->
        state.copy(
            search = query,
            robots = state.robots.filter {
                it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
            }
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

    /** Consulta manual. Se ignora si ya hay una consulta en curso. */
    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            fleet.update { it.copy(loading = true) }
            try {
                val robots = robotRepository.fetchRobots()
                fleet.update { it.copy(robots = robots, message = "Consulta finalizada") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Se conservan los últimos datos; la persistencia y los estados se completan en el punto 2.
                fleet.update { it.copy(message = "Error de comunicación al consultar la flota") }
            } finally {
                fleet.update { it.copy(loading = false) }
            }
        }
    }

    fun requestOperation(id: String) {
        viewModelScope.launch {
            fleet.update { it.copy(operationResult = "Enviando solicitud para $id...") }
            val text = try {
                val reply = robotRepository.requestOperation(id)
                if (reply.accepted) "$id: solicitud aceptada (${reply.detail})"
                else "$id: solicitud rechazada (${reply.detail})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$id: resultado desconocido por falla de comunicación"
            }
            fleet.update { it.copy(operationResult = text) }
        }
    }

    /** Consulta auxiliar de operador. Se ignora si ya hay una en curso. */
    fun fetchOperator() {
        if (operatorJob?.isActive == true) return
        operatorJob = viewModelScope.launch {
            fleet.update { it.copy(operatorLoading = true, operatorMessage = "Consultando operador...") }
            val text = try {
                val info = operatorRepository.fetchOperator()
                "${info.origin}: ${info.name} (${info.username})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "No se pudo consultar el operador."
            }
            fleet.update { it.copy(operatorLoading = false, operatorMessage = text) }
        }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as RobotApplication
                RobotViewModel(app.container.robotRepository, app.container.operatorRepository)
            }
        }
    }
}
