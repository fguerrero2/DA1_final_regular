# Cambios manuales — Parte 2: Persistencia local y manejo de fallos

Guía paso a paso para implementar el punto 2 de la consigna:

> Utilizar Room como fuente local observable de la flota. El proyecto ya contiene la entidad, el DAO y la clase de base de datos iniciales. Integrarlos y modificar lo necesario. Cada consulta HTTP exitosa devuelve una representación completa, por lo que una lista vacía válida implica una flota vacía. Los cambios del reemplazo deben ser atómicos. Un error de comunicación no debe eliminar la última información válida. Distinguir carga inicial, flota vacía confirmada, error sin datos y error con datos almacenados. Conservar los datos ante muerte del proceso y reapertura, incluso si la siguiente consulta falla.

**La idea:** Room pasa a ser la fuente de verdad de la flota. La pantalla siempre muestra lo que hay en Room. La red solo reemplaza esos datos, en una transacción, cuando una consulta termina bien. Si la consulta falla, Room no se toca.

Se modifican 5 archivos. `ui/RobotScreen.kt` no cambia.

| Paso | Archivo | Cambio |
|---|---|---|
| 1 | `local/RobotDatabase.kt` | Reemplazo completo |
| 2 | `model/Robot.kt` | Agregar `FleetSnapshot` al final |
| 3 | `data/RobotRepository.kt` | Reemplazo completo |
| 4 | `AppContainer.kt` | Un import y dos líneas |
| 5 | `ui/RobotViewModel.kt` | Reemplazo completo |

Todas las rutas son relativas a `app/src/main/java/ar/edu/dai/robotmonitor/`.

---

## Paso 0: crear una rama

```bash
git checkout -b feat/room-persistencia
```

## Paso 1: `local/RobotDatabase.kt` (entidad, DAO y base)

Reemplazar el archivo completo por:

```kotlin
package ar.edu.dai.robotmonitor.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "robots")
data class RobotEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sector: String,
    val battery: Int,
    val status: String,
    val updatedAt: Long
)

/** Fila única (id = 0) con el instante de la última consulta HTTP exitosa. */
@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = 0,
    val lastSuccessAt: Long
)

@Dao
abstract class RobotDao {
    @Query("SELECT * FROM robots ORDER BY id")
    abstract fun observarTodos(): Flow<List<RobotEntity>>

    /** null = nunca hubo una consulta exitosa (no hay datos confirmados). */
    @Query("SELECT lastSuccessAt FROM sync_state WHERE id = 0")
    abstract fun observarUltimaSincronizacion(): Flow<Long?>

    @Query("DELETE FROM robots")
    abstract suspend fun eliminarTodos()

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertarTodos(robots: List<RobotEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun guardarSincronizacion(state: SyncStateEntity)

    /** Reemplazo atómico: o se aplican los tres pasos, o no se aplica ninguno. */
    @Transaction
    open suspend fun reemplazarFlota(robots: List<RobotEntity>, syncedAt: Long) {
        eliminarTodos()
        insertarTodos(robots)
        guardarSincronizacion(SyncStateEntity(lastSuccessAt = syncedAt))
    }
}

@Database(entities = [RobotEntity::class, SyncStateEntity::class], version = 1, exportSchema = false)
abstract class RobotDatabase : RoomDatabase() {
    abstract fun robotDao(): RobotDao

    companion object {
        @Volatile private var instance: RobotDatabase? = null
        fun get(context: Context): RobotDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext,
                RobotDatabase::class.java, "robots.db").build().also { instance = it }
        }
    }
}
```

**Qué cambió y por qué:**
- **`RobotDao` pasa de `interface` a `abstract class`.** Así puede tener un método con cuerpo (`reemplazarFlota`) marcado con `@Transaction`. Por eso los demás métodos llevan `abstract` y ese lleva `open`.
- **`reemplazarFlota` hace borrar + insertar + guardar fecha en una sola transacción.** Es el "reemplazo atómico" que pide la consigna. Si algo falla en el medio (por ejemplo, un ID duplicado hace fallar el insert con `ABORT`), se deshace todo y quedan los datos anteriores.
- **Tabla nueva `sync_state`.** Con solo la tabla `robots` no se puede distinguir "flota vacía confirmada" de "nunca hubo datos", porque en los dos casos está vacía. Esta tabla guarda cuándo fue la última consulta exitosa y, como se escribe en la misma transacción, siempre coincide con los robots.
- **`version = 1` se mantiene.** La base nunca se creó en ninguna instalación, porque Room no estaba integrado. Si más adelante se cambia el esquema con la app ya instalada, hay que subir la versión o borrar los datos de la app.

## Paso 2: `model/Robot.kt`

Agregar al final del archivo:

```kotlin
/** Flota almacenada en Room y el instante de la última consulta exitosa (null = nunca). */
data class FleetSnapshot(val robots: List<Robot>, val lastSyncAt: Long?)
```

## Paso 3: `data/RobotRepository.kt`

Reemplazar el archivo completo por:

```kotlin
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
```

**Qué cambió:**
- **`fetchRobots()` desaparece.** En su lugar hay dos piezas: `fleet`, un `Flow` que lee de Room, y `refresh()`, que trae los datos de la red y los escribe en Room.
- **El orden de `refresh()` es lo que protege los datos.** Primero la red: si falla, sale con excepción y nunca llega a tocar Room. Una lista vacía recibida con éxito sí borra la flota, porque cada respuesta es la flota completa.

## Paso 4: `AppContainer.kt`

Agregar el import:

```kotlin
import ar.edu.dai.robotmonitor.local.RobotDatabase
```

Y reemplazar la línea `val robotRepository = RobotRepository(client.api)` por estas dos:

```kotlin
    private val database = RobotDatabase.get(context.applicationContext)
    val robotRepository = RobotRepository(client.api, database.robotDao())
```

Así Room queda creado en el contenedor y solo el repositorio usa el DAO. La UI no accede a Room, como pide el punto 1.

## Paso 5: `ui/RobotViewModel.kt`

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

    /** Estado observable: combina la flota de Room, el estado de la pantalla y la búsqueda. */
    val uiState: StateFlow<RobotUiState> =
        combine(robotRepository.fleet, screen, search) { fleet, s, query ->
            val status = when {
                fleet.lastSyncAt == null && s.refreshFailed -> FleetStatus.ERROR_NO_DATA
                fleet.lastSyncAt == null -> FleetStatus.LOADING
                s.refreshFailed -> FleetStatus.ERROR_WITH_DATA
                fleet.robots.isEmpty() -> FleetStatus.EMPTY
                else -> FleetStatus.CONTENT
            }
            RobotUiState(
                robots = fleet.robots.filter {
                    it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
                },
                search = query,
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
```

**Qué cambió:**
- **El ViewModel ya no guarda la lista de robots.** El `MutableStateFlow` `fleet` del punto 1 se reemplaza por `screen` (`ScreenState`), que solo tiene lo que no viene de Room: si está cargando, si falló la última consulta, el resultado de la solicitud y el operador. Los robots llegan desde `robotRepository.fleet`.
- **El estado se decide en un `when`** con dos datos: si alguna vez hubo una consulta exitosa (`lastSyncAt`) y si falló la última (`refreshFailed`).

  | ¿Hubo alguna consulta exitosa? | ¿Falló la última? | ¿Lista vacía? | Estado |
  |---|---|---|---|
  | No | No | — | `LOADING` (carga inicial) |
  | No | Sí | — | `ERROR_NO_DATA` |
  | Sí | Sí | — | `ERROR_WITH_DATA` |
  | Sí | No | Sí | `EMPTY` (vacía confirmada) |
  | Sí | No | No | `CONTENT` |

- **`refreshFailed` se limpia recién con una consulta exitosa.** Mientras se reintenta, se sigue viendo el error anterior junto a la barra de carga.
- `RobotUiState` mantiene los campos `loading` y `message`, así que **`RobotScreen.kt` no necesita cambios**: la línea `Text(state.message)` ya muestra el estado.
- Se quitó el import sin usar `asStateFlow`.

## Paso 6: compilar

```bash
./gradlew :app:assembleDebug
```

O desde Android Studio: **Build → Make Project**.

## Paso 7: cambiar el escenario del mock en macOS

`cambiar-mock.ps1` es de PowerShell. En macOS se hace lo mismo con `adb` (ejemplo con `escenarios/http_error.json`):

```bash
ADB=~/Library/Android/sdk/platform-tools/adb
$ADB shell "run-as ar.edu.dai.robotmonitor sh -c 'mkdir -p files && cat > files/mock_config.json'" < escenarios/http_error.json
```

Simular la muerte del proceso (después, abrir la app de nuevo desde el emulador):

```bash
$ADB shell am force-stop ar.edu.dai.robotmonitor
```

Empezar sin datos (borra Room y la configuración copiada):

```bash
$ADB shell pm clear ar.edu.dai.robotmonitor
```

## Paso 8: probar

Resultados obtenidos con la versión de prueba, ejecutando los pasos en este orden:

| # | Escenario | Acción | Mensaje esperado | Robots |
|---|---|---|---|---|
| 1 | `pm clear` + `http_error.json` | Abrir la app | "Error de comunicación. No hay datos almacenados." | 0 |
| 2 | `normal.json` | Actualizar | "Flota actualizada a las HH:MM:SS" | 3 |
| 3 | `http_error.json` | Actualizar | "Error de comunicación. Se muestran los datos almacenados de las …" | 3 (se conservan) |
| 4 | `http_error.json` | `force-stop` y reabrir | El mismo mensaje del 3, con los datos guardados | 3 (sobreviven a la muerte del proceso aunque la consulta falle) |
| 5 | `empty.json` | Actualizar | "Flota vacía confirmada a las …" | 0 |
| 6 | `timeout.json` | Actualizar | "Error de comunicación. Última flota confirmada vacía a las …" | 0 |
| 7 | `low_battery.json` | `force-stop` y reabrir | "Flota actualizada…", R01 con 10% | 3 |

## Limitación para la defensa

La atomicidad no se puede provocar con el mock, porque rechaza IDs duplicados antes de responder. Se justifica por el `@Transaction` de `reemplazarFlota`: si el insert falla, el borrado también se deshace y quedan los datos anteriores.
