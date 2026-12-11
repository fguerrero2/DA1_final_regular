# Cambios manuales — Parte 4: Validación de solicitudes y feedback

Guía paso a paso para implementar el punto 4 de la consigna:

> Una nueva solicitud solo puede iniciarse cuando se cumplen simultáneamente estas cuatro condiciones: estado IDLE; batería mayor o igual a 20%; antigüedad de telemetría no mayor a 30 segundos, calculada desde `updatedAt`; ninguna solicitud en curso para ese robot. La validación debe existir también fuera del botón, al procesar la acción. Evitar solicitudes duplicadas mientras una anterior está en curso. Mostrar el motivo cuando no se permita solicitar. Distinguir solicitud en curso, aceptada, rechazada explícitamente y resultado desconocido por falla de comunicación. La aceptación no demuestra ejecución física. No reenviar automáticamente solicitudes operativas pendientes o desconocidas al rotar, reiniciar o recuperar la comunicación. Los resultados deben seguir disponibles al regresar de segundo plano si el ViewModel permanece vivo.

**Punto de partida:** esta guía se aplica sobre el código con los puntos 1, 2 y 3 ya integrados (Room, `FleetStatus`, filtro crítico). No usar fragmentos de versiones anteriores.

**La idea:**
- Las cuatro condiciones son una **función pura** (`OperationRules.blockReasons`) que devuelve la lista de motivos por los que no se puede solicitar. Lista vacía = se puede.
- El ViewModel usa esa misma función en dos lugares: al **armar el estado** (para habilitar el botón y mostrar el motivo) y al **procesar la acción** `requestOperation` (validación fuera del botón).
- El resultado de cada robot es un `OperationState` (en curso, aceptada, rechazada, desconocida) guardado en el ViewModel. Sobrevive a la rotación y a la vuelta desde segundo plano, y no se persiste: tras la muerte del proceso no queda nada pendiente que reenviar.
- Un **reloj** de un segundo en el ViewModel hace que la antigüedad de la telemetría avance aunque no cambien los datos: un robot se bloquea solo cuando su telemetría supera los 30 s.

Se modifican 3 archivos:

| Paso | Archivo | Cambio |
|---|---|---|
| 1 | `model/Operation.kt` | **Nuevo**: `OperationRules` y `OperationState` |
| 2 | `ui/RobotViewModel.kt` | Reemplazo completo |
| 3 | `ui/RobotScreen.kt` | Reemplazo completo |

Todas las rutas son relativas a `app/src/main/java/ar/edu/dai/robotmonitor/`. Los repositorios, Room y el mock no cambian.

---

## Paso 0: crear una rama

```bash
git checkout -b feat/validacion-solicitudes
```

## Paso 1: crear `model/Operation.kt`

Archivo nuevo:

```kotlin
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
```

**Qué hace:**
- **`OperationRules.blockReasons`** evalúa las cuatro condiciones y devuelve **todos** los motivos que fallan, no solo el primero, para que el operador vea todo lo que impide la solicitud.
  - Estado: `status != "IDLE"` bloquea.
  - Batería: `battery < 20` bloquea; con exactamente 20% se permite ("mayor o igual a 20%").
  - Telemetría: `now - updatedAt > 30 000 ms` bloquea; con exactamente 30 s se permite ("no mayor a 30 segundos"). Se calcula en milisegundos y el motivo muestra un decimal (por ejemplo "30.4 s"), para que no se lea "30 s (máximo 30 s)". Una fecha futura también bloquea, porque la antigüedad no se puede calcular.
  - En curso: lo informa el ViewModel con `requestInProgress`.
- **`OperationState`** distingue los cuatro resultados que pide la consigna. `Accepted` documenta que la aceptación no demuestra la ejecución física.
- Son funciones puras, sin Android, UI ni red: se pueden explicar y probar de forma aislada.

## Paso 2: `ui/RobotViewModel.kt`

Reemplazar el archivo completo por:

```kotlin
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
```

**Qué cambió respecto del punto 3:**
- **`RobotItem`** (nuevo): cada robot llega a la pantalla con su antigüedad de telemetría, sus motivos de bloqueo, `canRequest` y el estado de su última solicitud. `RobotUiState.robots` pasa a ser `List<RobotItem>`. La pantalla ya no calcula nada: antes calculaba la antigüedad con `System.currentTimeMillis()` dentro del composable.
- **`ScreenState.operations`**: mapa `id → OperationState`, en memoria. Al estar en el ViewModel, sobrevive a la rotación y a la vuelta desde segundo plano.
- **`now`** se inyecta en el constructor (por defecto `System.currentTimeMillis()`), para poder controlar la hora en una prueba.
- **`storedFleet`**: la flota de Room como `StateFlow` con `SharingStarted.Eagerly`. `requestOperation` la lee de forma síncrona para validar, aunque la pantalla no esté observando. El `combine` usa este mismo flujo, así que hay una sola fuente.
- **`clock`**: emite la hora cada segundo y entra al `combine` (que pasa a tener cinco flujos). Con `WhileSubscribed(5_000)`, el reloj se detiene en segundo plano.
- **`requestOperation`**:
  1. Busca el robot en la flota almacenada.
  2. Calcula los motivos con la **hora actual** (`now()`), no con la del último tic del reloj.
  3. Si hay motivos, no envía nada y deja el motivo en "Última acción".
  4. Si no hay motivos, marca `InProgress` **antes** de lanzar la corrutina. Verificación y marca ocurren en el hilo principal sin suspensión entre ambas: un segundo toque encuentra `InProgress` y se rechaza. Así se evitan duplicados aunque el botón todavía no se haya deshabilitado.
  5. Hace **una sola** llamada. No hay reintentos, y ninguna otra acción (rotar, actualizar la flota, recuperar la comunicación) dispara solicitudes.
  6. Traduce la respuesta: `accepted = true` → `Accepted`, `accepted = false` → `Rejected`, excepción → `Unknown`. `CancellationException` se relanza.

## Paso 3: `ui/RobotScreen.kt`

Reemplazar el archivo completo por:

```kotlin
package ar.edu.dai.robotmonitor.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ar.edu.dai.robotmonitor.model.OperationState

/** Punto de entrada: recolecta el estado respetando el ciclo de vida y delega acciones. */
@Composable
fun RobotRoute(viewModel: RobotViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RobotScreen(
        state = state,
        onRefresh = viewModel::refresh,
        onSearchChange = viewModel::onSearchChange,
        onCriticalFilterChange = viewModel::onCriticalFilterChange,
        onOperation = viewModel::requestOperation,
        onFetchOperator = viewModel::fetchOperator
    )
}

/** Pantalla sin estado propio ni acceso a datos: dibuja el estado y comunica acciones. */
@Composable
fun RobotScreen(
    state: RobotUiState,
    onRefresh: () -> Unit,
    onSearchChange: (String) -> Unit,
    onCriticalFilterChange: (Boolean) -> Unit,
    onOperation: (String) -> Unit,
    onFetchOperator: () -> Unit
) {
    Scaffold { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text("Robot Operations Monitor", style = MaterialTheme.typography.headlineSmall)
                Text("DAI · Proyecto base", style = MaterialTheme.typography.labelMedium)
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("Operador", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = onFetchOperator, enabled = !state.operatorLoading) {
                            Text("Consultar operador")
                        }
                        if (state.operatorLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.operatorMessage, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                OutlinedTextField(value = state.search, onValueChange = onSearchChange,
                    label = { Text("Buscar por nombre o ID") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
            }
            item {
                Button(onClick = onRefresh, enabled = !state.loading,
                    modifier = Modifier.fillMaxWidth()) { Text("Actualizar") }
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(state.message, style = MaterialTheme.typography.bodyMedium)
                Text("Última acción: ${state.operationResult}", style = MaterialTheme.typography.bodyMedium)
            }
            item {
                FilterChip(
                    selected = state.onlyCritical,
                    onClick = { onCriticalFilterChange(!state.onlyCritical) },
                    label = { Text("Solo críticos (ERROR o batería < 20%)") }
                )
            }
            item {
                val count = if (state.onlyCritical) "Robots críticos: ${state.robots.size} de ${state.totalRobots}"
                else "Robots: ${state.robots.size}"
                Text(count, style = MaterialTheme.typography.titleMedium)
                if (state.onlyCritical && state.robots.isEmpty() && state.totalRobots > 0 && state.search.isEmpty()) {
                    Text("Ningún robot en condición crítica.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            items(state.robots, key = { it.robot.id }) { item ->
                RobotCard(item, onOperation = { onOperation(item.robot.id) })
            }
        }
    }
}

@Composable
private fun RobotCard(item: RobotItem, onOperation: () -> Unit) {
    val robot = item.robot
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("${robot.id} · ${robot.name}", style = MaterialTheme.typography.titleMedium)
            if (robot.isCritical) {
                Text("CONDICIÓN CRÍTICA", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge)
            }
            Text("Sector: ${robot.sector}")
            Text("Batería: ${robot.battery}% · Estado: ${robot.status}")
            LinearProgressIndicator(progress = (robot.battery / 100f).coerceIn(0f, 1f),
                modifier = Modifier.fillMaxWidth())
            Text("Antigüedad de telemetría: ${item.telemetryAgeSeconds} s",
                style = MaterialTheme.typography.bodySmall)
            item.operation?.let { OperationStatus(it) }
            Button(onClick = onOperation, enabled = item.canRequest, modifier = Modifier.fillMaxWidth()) {
                Text(if (item.operation is OperationState.InProgress) "Solicitud en curso..." else "Solicitar operación")
            }
            if (!item.canRequest) {
                Text("No se puede solicitar: ${item.blockReasons.joinToString("; ")}.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Resultado de la última solicitud del robot. Cada caso se muestra de forma distinta. */
@Composable
private fun OperationStatus(operation: OperationState) {
    val (text, color) = when (operation) {
        OperationState.InProgress ->
            "Solicitud en curso: esperando respuesta del gateway." to MaterialTheme.colorScheme.onSurfaceVariant
        is OperationState.Accepted ->
            "Aceptada: ${operation.detail}. La aceptación no confirma la ejecución física." to MaterialTheme.colorScheme.primary
        is OperationState.Rejected ->
            "Rechazada explícitamente: ${operation.detail}." to MaterialTheme.colorScheme.error
        OperationState.Unknown ->
            "Resultado desconocido por falla de comunicación. No se reenvía automáticamente: " +
                "verificar el estado del robot antes de volver a solicitar." to MaterialTheme.colorScheme.tertiary
    }
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}
```

**Qué cambió respecto del punto 3:**
- Import: `model.Robot` se reemplaza por `model.OperationState`.
- `items(...)` recorre `RobotItem` y usa `it.robot.id` como clave.
- `RobotCard` recibe un `RobotItem`:
  - "Antigüedad de telemetría: N s", calculada por el ViewModel.
  - El botón se habilita con `item.canRequest` y dice "Solicitud en curso..." mientras espera respuesta.
  - Si no se puede solicitar, muestra "No se puede solicitar: <motivos>." en color de error.
- `OperationStatus` (nuevo) muestra el resultado de la última solicitud con un texto y un color distintos para cada caso. "Aceptada" aclara que la aceptación no confirma la ejecución física. "Resultado desconocido" aclara que no se reenvía automáticamente.
- "Resultado:" pasa a llamarse "Última acción:"; ahí también aparece el motivo cuando el ViewModel rechaza una acción.

## Paso 4: compilar

```bash
./gradlew :app:assembleDebug
```

O desde Android Studio: **Build → Make Project**.

## Paso 5: probar

Cambiar el escenario igual que en las partes anteriores (macOS):

```bash
ADB=~/Library/Android/sdk/platform-tools/adb
$ADB shell "run-as ar.edu.dai.robotmonitor sh -c 'mkdir -p files && cat > files/mock_config.json'" < escenarios/normal.json
```

Para ver los POST que recibe el mock:

```bash
$ADB logcat -s RobotMock:I
```

Conviene escribir el ID en "Buscar por nombre o ID" para ver un solo robot a la vez. Antes de cada prueba, tocar "Actualizar" para que la telemetría sea reciente.

Resultados obtenidos con esta versión:

| # | Escenario | Acción | Resultado esperado |
|---|---|---|---|
| A | `normal`, R02 | Ver la tarjeta | Botón deshabilitado: "No se puede solicitar: batería 15% (se requiere 20% o más)." |
| B | `normal`, R03 | Ver la tarjeta | Botón deshabilitado: "estado ERROR (se requiere IDLE)." |
| C | `normal`, R01 | Dos toques seguidos en "Solicitar operación" | "Solicitud en curso..." y luego "Aceptada: … La aceptación no confirma la ejecución física." **Un solo POST** en el log |
| D | `normal`, R01 | Solicitar, ir a inicio (HOME) y volver | Sigue mostrando "Aceptada", con un solo POST |
| E | `operation_rejected`, R01 | Solicitar | "Rechazada explícitamente: Solicitud rechazada por el gateway." |
| F | `operation_timeout`, R01 | Solicitar | "Resultado desconocido por falla de comunicación. No se reenvía automáticamente…" |
| G | Después de F | Rotar, volver a `normal` y Actualizar | El resultado desconocido se conserva y **no hay POST nuevo** |
| H | `normal`, R01 | Esperar más de 30 s sin actualizar | El botón se deshabilita solo: "telemetría de 36.9 s (máximo 30 s)." |
| I | `stale`, R01 | Actualizar | "telemetría de 63.7 s (máximo 30 s)." |
| J | `threshold`, R02 (20%) | Actualizar | Botón habilitado: 20% cumple "mayor o igual a 20%" |
| K | `working`, R01 | Actualizar | "estado WORKING (se requiere IDLE)." |
| L | `operation_timeout`, R01 | Solicitar, `adb shell am force-stop ar.edu.dai.robotmonitor` mientras dice "en curso" y reabrir | "Última acción: Sin solicitudes", **ningún POST** después de reabrir (solo el GET de la carga inicial) |
| M | `normal`, R01 | Solicitar, ir a inicio más de 5 s y volver | "Aceptada": el resultado llegó en segundo plano y se conserva |

Los segundos exactos varían según cuánto se tarde entre pasos.

## Limitaciones para la defensa

- **Los resultados no sobreviven a la muerte del proceso.** La consigna no lo exige, y es justamente lo que garantiza que no haya reenvíos: tras reiniciar no queda ninguna solicitud pendiente.
- **La validación fuera del botón no se puede disparar desde la interfaz,** porque el botón ya está deshabilitado cuando no se cumplen las condiciones. Se justifica en el código: `requestOperation` recalcula los motivos con la flota almacenada y la hora actual antes de llamar a la red. En la prueba C, el segundo toque llega antes o después de que el botón se deshabilite, y en ambos casos hay un solo POST.
- **Después de "Resultado desconocido" se permite volver a solicitar manualmente** si se cumplen las cuatro condiciones, porque la consigna solo prohíbe el reenvío automático. La pantalla advierte que hay que verificar el estado del robot antes.
- **El servidor no valida nada:** el mock acepta o rechaza según la configuración. La consigna lo aclara.
- El proyecto no tiene tests automatizados; la verificación es manual en el emulador.
