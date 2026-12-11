# Resolución — Robot Operations Monitor

## 1. Refactorización arquitectónica (MVVM y Repository)

### Problema inicial

`MainActivity.kt` concentraba todo: el composable `RobotScreen` creaba el estado con siete `remember { mutableStateOf(...) }`, llamaba directamente a Retrofit (`client.api`, `client.publicOperator`, `client.mockOperator`), decidía el origen del operador leyendo la configuración del mock y disparaba la carga inicial con `LaunchedEffect(Unit)`. El estado se perdía al rotar y la UI conocía los DTO de Retrofit.

Reorganizamos `MainActivity.kt`, donde estaba todo junto, y lo separamos en responsabilidades.

### Estructura de paquetes

```
app/src/main/java/ar/edu/dai/robotmonitor/
├── MainActivity.kt           Obtiene el ViewModel y muestra la pantalla
├── AppContainer.kt           AppContainer + RobotApplication (dependencias)
├── model/
│   └── Robot.kt              Robot, OperationResult, OperatorInfo
├── data/
│   ├── RobotRepository.kt    Flota y solicitudes operativas
│   └── OperatorRepository.kt Consulta auxiliar de operador
├── ui/
│   ├── RobotViewModel.kt     RobotUiState + RobotViewModel + Factory
│   └── RobotScreen.kt        RobotRoute, RobotScreen, RobotCard
├── local/                    Room (sin cambios; se integra en el punto 2)
├── mock/                     Mock HTTP y configuración (sin cambios)
└── remote/                   Interfaces y clientes Retrofit (sin cambios)
```

En `AndroidManifest.xml` se registró `android:name=".RobotApplication"`.

### Flujo entre capas

```
RobotScreen (Compose) ──acciones──▶ RobotViewModel ──▶ RobotRepository ──▶ RobotApi (Retrofit + mock)
        ▲                                │            OperatorRepository ──▶ OperatorApi (público o mock)
        └──── StateFlow<RobotUiState> ◀──┘
```

Cada capa conoce solo a la siguiente. La pantalla no ve repositorios, el ViewModel no ve Retrofit y los repositorios no conocen Compose.

### Responsabilidad de cada componente

**Modelo (`model/Robot.kt`)**
- `Robot`, `OperationResult` y `OperatorInfo` son los datos que consumen el ViewModel y la UI.
- Están separados de `RobotDto` (Retrofit) y de `RobotEntity` (Room), para que cambiar la fuente de datos no afecte a la UI.

**Repositorios (`data/`)**
- `RobotRepository` es el único punto de acceso a `GET /robots` y `POST /robots/{id}/operations`. Convierte `RobotDto` a `Robot` y propaga los errores de comunicación como excepciones, para que el ViewModel decida cómo representarlos.
- `OperatorRepository` contiene la lógica que antes estaba en el composable. En cada consulta lee `operatorSource` de `mock_config.json` y elige el cliente HTTPS público o el mock local, sin fallback automático. Devuelve el origen junto con la ficha.

**Contenedor de dependencias (`AppContainer.kt`)**
- Inyección manual: `RobotApplication` crea un único `AppContainer` por proceso.
- El contenedor construye `MockSettings`, `ApiClient` y los dos repositorios.
- La Activity ya no crea `ApiClient`.

**ViewModel (`ui/RobotViewModel.kt`)**
- `RobotUiState` reúne todo lo que la pantalla dibuja: robots visibles, búsqueda, carga, mensajes, resultado de la última solicitud y estado de la consulta de operador.
- El estado se expone como `uiState: StateFlow<RobotUiState>`. Se construye con `combine` entre el estado de la flota y el texto de búsqueda, y `stateIn(viewModelScope, WhileSubscribed(5_000), …)`.
- Acciones: `refresh()`, `onSearchChange()`, `requestOperation()` y `fetchOperator()`.
- La carga inicial se ejecuta una sola vez en `init`. Como el ViewModel sobrevive a la rotación y no depende de la composición, no hay consultas reiteradas.
- `refresh()` y `fetchOperator()` guardan su `Job` y se ignoran si ya hay una consulta en curso.
- `CancellationException` se relanza siempre; el resto de las excepciones se traduce a mensajes de estado.
- `RobotViewModel.Factory` usa `viewModelFactory { initializer { … } }` y obtiene los repositorios de `RobotApplication`.

**UI (`ui/RobotScreen.kt` y `MainActivity.kt`)**
- `RobotRoute` recolecta el estado con `collectAsStateWithLifecycle()`, que deja de recolectar cuando la Activity no está visible, y conecta las acciones del ViewModel.
- `RobotScreen` y `RobotCard` no tienen estado propio ni acceso a datos: reciben `RobotUiState` y funciones (`onRefresh`, `onSearchChange`, `onOperation`, `onFetchOperator`).
- `MainActivity` obtiene el ViewModel con `by viewModels { RobotViewModel.Factory }` y llama a `RobotRoute`.

### Exposición del estado con StateFlow y recolección según el ciclo de vida

**Punto de partida.** En el código original no se usaban `StateFlow`, `ViewModel` ni `collectAsStateWithLifecycle`. El estado vivía en el composable con `remember { mutableStateOf(...) }`, la carga inicial se disparaba con `LaunchedEffect(Unit)` y las consultas se lanzaban con `rememberCoroutineScope()`. Como `remember` no sobrevive a la rotación, al rotar se perdía el estado y se volvía a consultar. Solo estaban declaradas, sin usar, las dependencias `lifecycle-runtime-compose:2.8.3` y `lifecycle-viewmodel-ktx:2.8.3`, por lo que no hizo falta agregar dependencias nuevas.

**1. Exposición del estado (`ui/RobotViewModel.kt`).** El estado interno vive en dos `MutableStateFlow` privados, que solo el ViewModel puede modificar:

```kotlin
private val fleet = MutableStateFlow(RobotUiState())  // flota, carga, mensajes, operador
private val search = MutableStateFlow("")             // texto de búsqueda
```

Hacia afuera se publica un único `StateFlow<RobotUiState>` de solo lectura:

```kotlin
val uiState: StateFlow<RobotUiState> = combine(fleet, search) { state, query ->
    state.copy(
        search = query,
        robots = state.robots.filter {
            it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
        }
    )
}.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RobotUiState())
```

- `StateFlow` siempre tiene un valor actual, así que la pantalla se dibuja apenas se suscribe. Además, solo emite cuando el estado cambia.
- Un único `RobotUiState` entrega a la pantalla todo el estado junto y coherente, en lugar de variables sueltas.
- `combine` recalcula la lista visible cuando cambia la flota o la búsqueda. El filtro de críticos del punto 3 se suma de la misma forma.
- `stateIn` convierte el flujo combinado en un `StateFlow` atado a `viewModelScope`, que se cancela cuando el ViewModel se destruye.
- `WhileSubscribed(5_000)` mantiene activo el `combine` solo mientras hay observadores. Los 5 segundos de margen cubren una rotación: la Activity se recrea sin que el flujo se reinicie.
- Las acciones modifican el estado con `update { it.copy(...) }`, que hace el cambio de forma atómica.

**2. Recolección compatible con el ciclo de vida (`ui/RobotScreen.kt`).**

```kotlin
@Composable
fun RobotRoute(viewModel: RobotViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    RobotScreen(state = state, onRefresh = viewModel::refresh, ...)
}
```

- `collectAsStateWithLifecycle()` recolecta solo mientras la Activity está al menos en `STARTED`, es decir, visible. En segundo plano cancela la suscripción, a diferencia de `collectAsState()`, que sigue recolectando aunque la pantalla no se vea.
- Al cancelarse la suscripción, y pasados los 5 segundos de `WhileSubscribed`, el `combine` también se detiene: no se procesa estado que nadie está viendo.
- Solo `RobotRoute` conoce el ViewModel. `RobotScreen` recibe el `RobotUiState` ya resuelto y no depende del ciclo de vida.

**Comportamiento resultante.**

| Situación | Comportamiento |
|---|---|
| Abrir la app | El `init` del ViewModel hace la carga inicial. La UI recibe primero el estado inicial y después los robots. |
| Rotar | El ViewModel sobrevive y la nueva Activity se suscribe al mismo `StateFlow`. Recibe el último estado al instante, sin consulta nueva (verificado: un solo `GET /robots` tras dos rotaciones). |
| Ir a segundo plano | Se deja de recolectar. Pasados 5 segundos, el `combine` se detiene. |
| Volver de segundo plano | Se reanuda la recolección. Los `MutableStateFlow` conservaron su valor, así que la pantalla muestra el mismo estado, incluido el resultado de la última solicitud. No se repite ninguna consulta, porque la carga está en `init` y no en el flujo. |

### Consulta manual y carga inicial controlada

**Punto de partida.** En el código original ambas consultas se lanzaban desde Compose:

```kotlin
LaunchedEffect(Unit) { actualizar() }                                     // carga inicial
Button(onClick = { scope.launch { actualizar() } }, enabled = !loading)  // consulta manual
```

- `LaunchedEffect(Unit)` no se repite en cada recomposición, pero sí cada vez que el composable entra de nuevo en la composición. Al rotar, la Activity se recrea y la consulta se repite.
- `robots` estaba en `remember`, que se pierde al rotar: cada rotación vaciaba la pantalla y volvía a pedir la flota.
- La consulta manual solo estaba protegida por `enabled = !loading` en el botón; `actualizar()` no tenía control propio.

**Carga inicial: en el `init` del ViewModel (`ui/RobotViewModel.kt`).**

```kotlin
init {
    // Carga inicial única: el ViewModel sobrevive a la rotación y a la recomposición.
    refresh()
}
```

- El ViewModel se crea una sola vez por pantalla (`by viewModels`) y sobrevive a la rotación, así que `init` corre una sola vez, sin importar cuántas veces se recomponga o se recree la Activity.
- Se eliminó el `LaunchedEffect`. Ningún composable lanza consultas: la UI solo dibuja el estado e invoca acciones.
- Si el sistema mata el proceso y el usuario vuelve, se crea un ViewModel nuevo con una nueva carga inicial, que es lo esperado para una nueva ejecución.

**Consulta manual: acción `refresh()` con control propio.**

```kotlin
private var refreshJob: Job? = null

fun refresh() {
    if (refreshJob?.isActive == true) return   // ya hay una consulta en curso
    refreshJob = viewModelScope.launch {
        fleet.update { it.copy(loading = true) }
        try { ... } finally { fleet.update { it.copy(loading = false) } }
    }
}
```

```kotlin
Button(onClick = onRefresh, enabled = !state.loading) { Text("Actualizar") }
```

- El botón "Actualizar" solo invoca `onRefresh` (`viewModel::refresh`).
- El control está en dos lugares: el botón se deshabilita mientras `loading` es verdadero, y `refresh()` se ignora si hay un `Job` activo. Así no se duplican consultas aunque la acción llegue por otro camino, por ejemplo con dos toques rápidos antes de que se actualice el estado.
- La consulta corre en `viewModelScope`, no en el scope de la composición. Si la Activity rota durante una consulta, la consulta sigue y el resultado llega a la nueva pantalla.
- `fetchOperator()` usa el mismo patrón, con su propio `operatorJob`.

**Verificación en el emulador.**

| Acción | Log del mock (`RobotMock`) |
|---|---|
| Abrir la app | `GET /robots #1` |
| Rotar dos veces | Ninguna consulta nueva |
| Tocar "Actualizar" | `GET /robots #2` |

### Conservación de la configuración externa del mock

El mecanismo no se modificó: `mock/` y `remote/ApiClient.kt` quedaron igual que en el código original. Solo cambió quién crea esos objetos, y se cuidó que ninguna capa nueva guarde la configuración en memoria.

**Cómo funciona el mecanismo (sin cambios).**
- `MockSettings.read()` lee la configuración en cada petición: primero `files/mock_config.json` si existe; si no, el asset `app/src/main/assets/mock_config.json`.
- `ApiClient` crea el interceptor con `MockHttpInterceptor(settings::read)`. Recibe la función de lectura, no un valor ya leído, así que cada `GET /robots` y cada `POST` toman la configuración vigente.
- `cambiar-mock.ps1` escribe `files/mock_config.json` en el dispositivo con `adb run-as`, lo que permite cambiar de escenario sin recompilar, reiniciar, rotar ni borrar datos.

**Qué se cuidó en el refactor.**

1. **Solo cambió dónde se crean los objetos.** Antes `MainActivity.onCreate` hacía `ApiClient(MockSettings(applicationContext))`. Ahora lo hace `AppContainer` con el contexto de la aplicación:

   ```kotlin
   class AppContainer(context: Context) {
       private val client = ApiClient(MockSettings(context.applicationContext))
       val robotRepository = RobotRepository(client.api)
       val operatorRepository = OperatorRepository(client)
   }
   ```

   Que `ApiClient` sea único por proceso no congela la configuración, porque el interceptor la vuelve a leer en cada llamada.

2. **Ninguna capa nueva guarda la configuración en memoria.**
   - `RobotRepository` llama a `api.obtenerRobots()` y `api.solicitarOperacion()`; el escenario lo aplica el interceptor en cada llamada.
   - `OperatorRepository` llama a `client.operatorSource()` en cada consulta, no una sola vez al crearse, así que un cambio de `operatorSource` entre PUBLIC y MOCK se refleja en la consulta siguiente:

     ```kotlin
     suspend fun fetchOperator(): OperatorInfo {
         val public = client.operatorSource() == OperatorSource.PUBLIC   // se lee en cada consulta
         ...
     }
     ```

   - `operatorSource()` ya leía en `Dispatchers.IO`, por lo que la lectura del archivo no ocurre en el hilo de la UI.

3. **La UI no tiene controles de escenarios.** No se exigen, y la pantalla no conoce `MockSettings` ni los modos del mock. Los escenarios se eligen solo desde afuera, por JSON.

4. **No hay fallback automático.** Si falla el GET público, el ViewModel muestra "No se pudo consultar el operador." sin cambiar al mock. La pantalla siempre muestra el origen de la respuesta ("HTTPS público" o "Mock local").

**Verificación en el emulador** (sin reiniciar la app entre pasos):

| Configuración | Resultado de "Consultar operador" |
|---|---|
| Asset por defecto (`operatorSource: PUBLIC`) | `HTTPS público: Leanne Graham (Bret)` |
| `escenarios/operator_mock.json` copiado a `files/mock_config.json` | `Mock local: Operador de laboratorio (demo)` |
| `files/mock_config.json` borrado | Vuelve a `HTTPS público: Leanne Graham (Bret)` |

La configuración se copió con `adb shell run-as`, el mismo mecanismo que usa `cambiar-mock.ps1`. El script en sí no se ejecutó, porque es de PowerShell y la prueba se hizo en macOS.

### Cumplimiento de la consigna

| Requisito | Resolución |
|---|---|
| Implementar MVVM y Repository | `RobotViewModel` + `RobotRepository` y `OperatorRepository`. |
| La UI representa un estado observable y comunica acciones | `RobotScreen` recibe `RobotUiState` y solo invoca callbacks. |
| La UI no accede a Retrofit | `ui/` y `MainActivity` no importan `remote/`, `mock/`, `local/` ni `data/`; las llamadas a Retrofit están solo en `data/`. |
| La UI no accede a Room ni ejecuta persistencia | Desde el punto 2, `RobotDatabase` se crea en `AppContainer` y el DAO se usa solo dentro de `RobotRepository`; la UI recibe `Robot`, nunca entidades de Room. |
| Estado expuesto mediante `StateFlow` | `RobotViewModel.uiState`. |
| Recolección compatible con el ciclo de vida | `collectAsStateWithLifecycle()` en `RobotRoute`. |
| Consulta manual | Botón "Actualizar" → `refresh()`, sin duplicar consultas en curso. |
| Carga inicial controlada, sin consultas por recomposición | `init` del ViewModel; se eliminó el `LaunchedEffect`. |
| Conservar la configuración externa del mock | `mock/` sin cambios: `files/mock_config.json` sigue teniendo prioridad sobre el asset. |
| Consulta de operador fuera de Compose | `OperatorRepository`, invocado desde el ViewModel. |
| Controles de escenarios, persistir el directorio, GET público sin red | No se exigen; no se implementaron. |

### Cambios de comportamiento

Además de la reorganización, se corrigieron dos comportamientos del código base:
- Un error de comunicación ya no vacía la lista de robots. Antes asignaba una lista vacía y mostraba "Sin robots", lo que confundía un error con una flota vacía.
- El resultado de una solicitud distingue aceptada, rechazada y "resultado desconocido por falla de comunicación". Antes un timeout se mostraba como "rechazada" y una aceptación como "Operación completada", aunque aceptar no demuestra ejecución física.

### Verificación

Probado en emulador con la build Debug:
- Al abrir la app hay un único `GET /robots #1` en el log `RobotMock`. Rotar dos veces no genera nuevas consultas.
- "Actualizar" genera `GET /robots #2`.
- Consulta de operador con la configuración por defecto: "HTTPS público: Leanne Graham (Bret)".
- Con `escenarios/operator_mock.json` copiado a `files/mock_config.json`: "Mock local: Operador de laboratorio (demo)".
- La build Release (con minificación) no fue probada.

## 2. Persistencia local y manejo de fallos

### Problema inicial

`local/RobotDatabase.kt` tenía la entidad `RobotEntity`, el DAO y la base, pero nada los usaba: la flota vivía solo en memoria y se perdía al cerrar la app. Además, un error de comunicación vaciaba la lista y mostraba "Sin robots", lo que confundía un error con una flota vacía.

### Idea de la solución

Room pasa a ser la **fuente de verdad** de la flota. La pantalla siempre muestra lo que hay en Room. La red solo reemplaza esos datos, en una transacción, cuando una consulta termina bien. Si la consulta falla, Room no se toca.

```
             refresh(): GET /robots ──éxito──▶ reemplazarFlota() en una transacción
                    │                                   │
                  error                                 ▼
                    │                          Room (robots + sync_state)
                    ▼                                   │ Flow
   ViewModel: refreshFailed = true ◀── combine ◀── RobotRepository.fleet
                    │
                    ▼
        StateFlow<RobotUiState> ──▶ RobotScreen
```

### Cambios por archivo

**`local/RobotDatabase.kt`**
- **Tabla nueva `sync_state`** (`SyncStateEntity`), con una única fila (`id = 0`) que guarda `lastSuccessAt`, el instante de la última consulta exitosa. Con solo la tabla `robots` no se puede distinguir "flota vacía confirmada" de "nunca hubo datos", porque en los dos casos está vacía.
- **`RobotDao` pasa de `interface` a `abstract class`**, para poder tener un método con cuerpo marcado con `@Transaction`.
- **`observarUltimaSincronizacion(): Flow<Long?>`**: devuelve `null` si nunca hubo una consulta exitosa.
- **`reemplazarFlota(robots, syncedAt)`** con `@Transaction`: borra los robots, inserta los nuevos y guarda la fecha, todo en una sola transacción.

  ```kotlin
  @Transaction
  open suspend fun reemplazarFlota(robots: List<RobotEntity>, syncedAt: Long) {
      eliminarTodos()
      insertarTodos(robots)
      guardarSincronizacion(SyncStateEntity(lastSuccessAt = syncedAt))
  }
  ```

- La base registra las dos entidades. Se mantiene `version = 1`, porque la base no se había creado en ninguna instalación.

**`model/Robot.kt`**
- `FleetSnapshot(robots, lastSyncAt)`: la flota almacenada junto con la fecha de la última consulta exitosa (`null` = nunca).

**`data/RobotRepository.kt`**
- Recibe el DAO además de la API. `fetchRobots()` se reemplaza por dos piezas:
  - `fleet: Flow<FleetSnapshot>`: combina `observarTodos()` y `observarUltimaSincronizacion()`. Emite cada vez que cambia la base.
  - `refresh()`: primero consulta la red y después llama a `reemplazarFlota`. Si la red falla, sale con excepción antes de tocar Room.

  ```kotlin
  suspend fun refresh() {
      val robots = api.obtenerRobots()
      dao.reemplazarFlota(robots.map { it.toEntity() }, now())
  }
  ```

- Las conversiones `RobotDto → RobotEntity → Robot` quedan dentro del repositorio.

**`AppContainer.kt`**
- Crea `RobotDatabase.get(context.applicationContext)` y le pasa `robotDao()` a `RobotRepository`. Ninguna otra clase conoce Room.

**`ui/RobotViewModel.kt`**
- El ViewModel ya no guarda la lista de robots. El `MutableStateFlow` `fleet` del punto 1 se reemplaza por `screen` (`ScreenState`), que solo tiene lo que no viene de Room: si está cargando, si falló la última consulta (`refreshFailed`), el resultado de la solicitud y el operador.
- `uiState` combina `robotRepository.fleet`, `screen` y `search`.
- `enum class FleetStatus` con los estados que pide la consigna, más el de contenido normal. `RobotUiState` incorpora `status` y `lastSyncAt`, y mantiene `loading` y `message`, por lo que `RobotScreen.kt` no necesitó cambios.
- Al fallar `refresh()` solo se marca `refreshFailed = true`; los datos de Room no se modifican. La marca se limpia recién con una consulta exitosa.

### Cómo se distinguen los estados

| ¿Hubo alguna consulta exitosa? | ¿Falló la última? | ¿Lista vacía? | Estado | Mensaje |
|---|---|---|---|---|
| No | No | — | `LOADING` | "Cargando flota..." |
| No | Sí | — | `ERROR_NO_DATA` | "Error de comunicación. No hay datos almacenados." |
| Sí | Sí | No | `ERROR_WITH_DATA` | "Error de comunicación. Se muestran los datos almacenados de las HH:MM:SS." |
| Sí | Sí | Sí | `ERROR_WITH_DATA` | "Error de comunicación. Última flota confirmada vacía a las HH:MM:SS." |
| Sí | No | Sí | `EMPTY` | "Flota vacía confirmada a las HH:MM:SS" |
| Sí | No | No | `CONTENT` | "Flota actualizada a las HH:MM:SS" |

"¿Hubo alguna consulta exitosa?" se responde con `lastSyncAt != null`, que viene de Room y por eso sobrevive a la muerte del proceso.

### Cumplimiento de la consigna

| Requisito | Resolución |
|---|---|
| Room como fuente local observable de la flota | `RobotRepository.fleet` es un `Flow` de Room; la UI muestra siempre lo almacenado. |
| Integrar la entidad, el DAO y la base existentes | Se usan `RobotEntity`, `RobotDao` y `RobotDatabase`; se agregaron `SyncStateEntity` y `reemplazarFlota`. |
| Una lista vacía válida implica una flota vacía | Una respuesta exitosa vacía llama a `reemplazarFlota(emptyList(), …)`: borra los robots y registra la fecha. |
| Reemplazo atómico | `@Transaction` en `reemplazarFlota`: borrar, insertar y guardar la fecha se aplican juntos o no se aplica ninguno. |
| Un error no elimina la última información válida | `refresh()` consulta la red antes de tocar Room; si falla, lanza la excepción sin escribir. |
| Distinguir carga inicial, flota vacía confirmada, error sin datos y error con datos | `FleetStatus`: `LOADING`, `EMPTY`, `ERROR_NO_DATA` y `ERROR_WITH_DATA`, más `CONTENT`. |
| Conservar los datos ante muerte del proceso, aunque la siguiente consulta falle | Los robots y `lastSyncAt` están en Room. Al reabrir, se muestran los datos guardados y, si la consulta falla, el estado es `ERROR_WITH_DATA`. |

### Verificación

Probado en emulador con la build Debug, usando los JSON de `escenarios/` en este orden:

| # | Escenario | Acción | Resultado | Robots |
|---|---|---|---|---|
| 1 | Datos borrados + `http_error` | Abrir la app | "Error de comunicación. No hay datos almacenados." | 0 |
| 2 | `normal` | Actualizar | "Flota actualizada a las 22:38:42" | 3 |
| 3 | `http_error` | Actualizar | "Error de comunicación. Se muestran los datos almacenados de las 22:38:42." | 3 |
| 4 | `http_error` | Terminar el proceso y reabrir | El mismo mensaje del 3 | 3 |
| 5 | `empty` | Actualizar | "Flota vacía confirmada a las 22:39:03" | 0 |
| 6 | `timeout` | Actualizar | "Error de comunicación. Última flota confirmada vacía a las 22:39:03." | 0 |
| 7 | `low_battery` | Terminar el proceso y reabrir | "Flota actualizada a las 22:39:16", R01 con 10% | 3 |

La configuración se cambió con `adb shell run-as` (equivalente a `cambiar-mock.ps1`) y la muerte del proceso se simuló con `adb shell am force-stop`. La guía paso a paso está en `cambiosManualesParte2.md`.

### Limitación

La atomicidad no se puede provocar con el mock, porque rechaza IDs duplicados antes de responder. Se justifica por el `@Transaction` de `reemplazarFlota`: si el insert falla, el borrado también se deshace y quedan los datos anteriores.

## 3. Filtro reactivo

### Problema inicial

La pantalla solo tenía la búsqueda por nombre o ID. No había forma de ver únicamente los robots que requieren atención, y la regla de "condición crítica" no estaba definida en ningún lugar del código.

### Idea de la solución

El filtro es un `MutableStateFlow<Boolean>` más en el ViewModel y se suma al `combine` que ya arma el estado. Como la flota llega desde Room como `Flow`, la lista filtrada se recalcula sola tanto cuando cambia el filtro como cuando cambia la flota. Como el filtro vive en el ViewModel, sobrevive a la rotación.

```
 Room (fleet) ──┐
 screen ────────┤
 search ────────┼──▶ combine ──▶ filtro: búsqueda && (!onlyCritical || isCritical) ──▶ StateFlow<RobotUiState>
 onlyCritical ──┘                                                                         │
        ▲                                                                                 ▼
        └──────────── onCriticalFilterChange() ◀──── FilterChip "Solo críticos" ◀── RobotScreen
```

### Cambios por archivo

**`model/Robot.kt`**
- La regla de condición crítica se define una sola vez, en el modelo:

  ```kotlin
  val isCritical: Boolean get() = status == "ERROR" || battery < CRITICAL_BATTERY

  companion object {
      const val CRITICAL_BATTERY = 20
  }
  ```

- Es un **o**: alcanza con una de las dos condiciones. `battery < 20` es estrictamente menor, por lo que un robot con exactamente 20% no es crítico.
- Al estar en el modelo, la UI y el filtro no repiten la regla, y el punto 4 puede reusar el umbral del 20%.

**`ui/RobotViewModel.kt`**
- Nuevo `private val onlyCritical = MutableStateFlow(false)`.
- El `combine` pasa de tres a cuatro flujos: `robotRepository.fleet`, `screen`, `search` y `onlyCritical`. El filtro aplica la búsqueda y el filtro crítico juntos:

  ```kotlin
  robots = fleet.robots.filter { robot ->
      val matchesSearch = robot.name.contains(query, ignoreCase = true) ||
          robot.id.contains(query, ignoreCase = true)
      matchesSearch && (!critical || robot.isCritical)
  },
  ```

- `RobotUiState` incorpora `onlyCritical`, para que la UI dibuje el control, y `totalRobots`, la cantidad almacenada sin filtrar.
- Nueva acción `onCriticalFilterChange(enabled: Boolean)`.
- `FleetStatus` y el mensaje de la flota se siguen calculando con la flota completa (`fleet.robots`), no con la lista filtrada. Así "Flota vacía confirmada" depende de lo que hay en Room y no del filtro.

**`ui/RobotScreen.kt`**
- `RobotRoute` conecta `onCriticalFilterChange = viewModel::onCriticalFilterChange`, y `RobotScreen` recibe el parámetro nuevo.
- `FilterChip` "Solo críticos (ERROR o batería < 20%)": muestra `state.onlyCritical` e invoca la acción. No guarda estado propio.
- Contador: "Robots: N" con el filtro apagado y "Robots críticos: N de M" con el filtro encendido.
- Aviso "Ningún robot en condición crítica." cuando el filtro no encuentra resultados, para no confundirlo con una flota vacía.
- `RobotCard` agrega la marca "CONDICIÓN CRÍTICA" en color de error. La tarjeta ya mostraba el estado, la batería y la barra de progreso.

### Cumplimiento de la consigna

| Requisito | Resolución |
|---|---|
| Control para alternar entre todos y críticos | `FilterChip` "Solo críticos", que invoca `onCriticalFilterChange`. |
| Condición crítica: ERROR **o** batería < 20% | `Robot.isCritical = status == "ERROR" \|\| battery < 20`. |
| Se actualiza al cambiar el filtro | `onlyCritical` es un flujo dentro del `combine`. |
| Se actualiza al cambiar la flota | La flota es el `Flow` de Room dentro del mismo `combine`; cada `refresh()` exitoso emite la flota nueva ya filtrada. |
| Conservar el filtro ante rotación | El filtro vive en el ViewModel, que sobrevive a los cambios de configuración. |
| Mantener la búsqueda por nombre o ID | Se combina con el filtro (búsqueda **y** criticidad); la prueba se hace con búsqueda vacía. |
| La UI muestra estado y batería | `RobotCard`: "Batería: N% · Estado: X" y barra de progreso. |

### Verificación

Probado en emulador con la build Debug, con búsqueda vacía y en este orden:

| # | Escenario | Acción | Resultado |
|---|---|---|---|
| 1 | `normal` | Filtro apagado | "Robots: 3"; R02 (15%) y R03 (ERROR) marcados como críticos |
| 2 | `normal` | Activar el filtro | "Robots críticos: 2 de 3": R02 y R03 |
| 3 | `normal` | Rotar a horizontal y volver a vertical | El filtro sigue activo: "Robots críticos: 2 de 3" en ambas orientaciones |
| 4 | `threshold` | Actualizar | "Robots críticos: 1 de 3": solo R03 (R02 con 20% no es crítico) |
| 5 | `low_battery` | Actualizar | "Robots críticos: 3 de 3": R01 (10%), R02 (15%), R03 (ERROR) |
| 6 | `recovered` | Actualizar | "Robots críticos: 2 de 3": R01 y R02 (R03 volvió a IDLE con 80%) |
| 7 | `recovered` | Apagar el filtro | "Robots: 3" |

Los pasos 4 a 6 muestran que la lista filtrada se actualiza cuando cambia la flota sin tocar el filtro; los pasos 2 y 7, que se actualiza cuando cambia el filtro. El proyecto no tiene tests automatizados, por lo que la verificación fue manual. La guía paso a paso está en `cambiosManualesParte3.md`.

### Limitación

El filtro se conserva ante rotación porque vive en el ViewModel, pero no tras la muerte del proceso: al reabrir arranca apagado. La consigna solo pide conservarlo ante cambios de configuración. Si se quisiera mantenerlo también tras la muerte del proceso, se podría guardar en un `SavedStateHandle`.

## 4. Validación de solicitudes y feedback

### Problema inicial

El botón "Solicitar operación" estaba siempre habilitado y enviaba la solicitud sin validar nada. No había control de solicitudes en curso, así que varios toques generaban varios POST. El resultado era un único texto global. Después del punto 1 ya distinguía aceptada, rechazada y desconocida, pero no mostraba "en curso" por robot ni explicaba por qué no se podía solicitar. La antigüedad de la telemetría se calculaba dentro del composable con `System.currentTimeMillis()` y solo se actualizaba al recomponer.

### Idea de la solución

- Las cuatro condiciones son una **función pura** (`OperationRules.blockReasons`) que devuelve la lista de motivos por los que no se puede solicitar. Lista vacía = se puede.
- El ViewModel usa esa misma función en dos lugares: al **armar el estado** (para habilitar el botón y mostrar el motivo) y al **procesar la acción** en `requestOperation` (validación fuera del botón).
- El resultado de cada robot es un `OperationState` guardado en memoria en el ViewModel. Sobrevive a la rotación y a la vuelta desde segundo plano. No se persiste, así que tras la muerte del proceso no queda nada pendiente que reenviar.
- Un **reloj** de un segundo en el ViewModel hace avanzar la antigüedad de la telemetría aunque no cambien los datos.

```
 storedFleet (Room) ─┐
 screen.operations ──┤
 search, filtro ─────┼──▶ combine ──▶ RobotItem(robot, antigüedad, blockReasons, operation) ──▶ RobotCard
 clock (1 s) ────────┘                         ▲
                                               │ OperationRules.blockReasons(robot, hora, enCurso)
                                               ▼
 RobotCard ──toque──▶ requestOperation(id) ──▶ ¿motivos? ──sí──▶ "no se envió (motivo)"
                                               │ no
                                               ▼
                                 operations[id] = InProgress  (sin suspensión entre verificar y marcar)
                                               │
                                               ▼
                         POST único ──▶ Accepted / Rejected / Unknown
```

### Cambios por archivo

**`model/Operation.kt` (nuevo)**
- `OperationRules.blockReasons(robot, now, requestInProgress)` evalúa las cuatro condiciones y devuelve **todos** los motivos que fallan:

  | Condición | Bloquea si | Límite permitido |
  |---|---|---|
  | Estado IDLE | `status != "IDLE"` | — |
  | Batería ≥ 20% | `battery < 20` | 20% se permite |
  | Telemetría ≤ 30 s | `now - updatedAt > 30 000 ms` (o fecha futura) | 30 s exactos se permiten |
  | Sin solicitud en curso | `requestInProgress` | — |

- El motivo de telemetría muestra un decimal (por ejemplo "30.4 s"), para que no se lea "30 s (máximo 30 s)".
- `OperationState`: `InProgress`, `Accepted(detail)`, `Rejected(detail)` y `Unknown`. `Accepted` documenta que la aceptación no demuestra la ejecución física.
- No depende de Android, de la UI ni de la red.

**`ui/RobotViewModel.kt`**
- **`RobotItem`** (nuevo): cada robot llega a la pantalla con `telemetryAgeSeconds`, `blockReasons`, `canRequest` y `operation`. `RobotUiState.robots` pasa a ser `List<RobotItem>`.
- **`ScreenState.operations`**: mapa `id → OperationState`, en memoria.
- **`storedFleet`**: la flota de Room como `StateFlow` con `SharingStarted.Eagerly`. `requestOperation` la lee de forma síncrona y el `combine` usa el mismo flujo, así que hay una sola fuente.
- **`clock`**: emite la hora cada segundo y entra al `combine`, que pasa a tener cinco flujos. Con `WhileSubscribed(5_000)` se detiene en segundo plano.
- **`now`** se inyecta en el constructor (por defecto `System.currentTimeMillis()`).
- **`requestOperation(id)`**:
  1. Busca el robot en la flota almacenada.
  2. Calcula los motivos con la hora actual (`now()`).
  3. Si hay motivos, no envía nada y deja el motivo en "Última acción".
  4. Si no hay motivos, marca `InProgress` antes de lanzar la corrutina. Verificar y marcar ocurren en el hilo principal sin suspensión entre ambos, así que un segundo toque encuentra `InProgress` y se rechaza.
  5. Hace una sola llamada, sin reintentos.
  6. Traduce la respuesta: `accepted = true` → `Accepted`, `accepted = false` → `Rejected`, excepción → `Unknown`. `CancellationException` se relanza.

**`ui/RobotScreen.kt`**
- `RobotCard` recibe un `RobotItem`.
  - Muestra "Antigüedad de telemetría: N s", calculada por el ViewModel.
  - El botón se habilita con `canRequest` y dice "Solicitud en curso..." mientras espera respuesta.
  - Si no se puede solicitar, muestra "No se puede solicitar: <motivos>." en color de error.
- `OperationStatus` (nuevo) muestra el resultado con un texto y un color distintos para cada caso:

  | Estado | Texto |
  |---|---|
  | En curso | "Solicitud en curso: esperando respuesta del gateway." |
  | Aceptada | "Aceptada: … La aceptación no confirma la ejecución física." |
  | Rechazada | "Rechazada explícitamente: …" |
  | Desconocida | "Resultado desconocido por falla de comunicación. No se reenvía automáticamente: verificar el estado del robot antes de volver a solicitar." |

- "Resultado:" pasa a llamarse "Última acción:"; ahí también aparece el motivo cuando el ViewModel rechaza una acción.

### Cumplimiento de la consigna

| Requisito | Resolución |
|---|---|
| Cuatro condiciones simultáneas | `OperationRules.blockReasons`: se puede solicitar solo si la lista de motivos está vacía. |
| Antigüedad calculada desde `updatedAt` | `telemetryAgeMs = now - robot.updatedAt`, en milisegundos; el reloj la hace avanzar cada segundo. |
| Validación también fuera del botón | `requestOperation` recalcula los motivos con la flota almacenada y la hora actual antes de llamar a la red. |
| Evitar duplicados mientras hay una en curso | Marca `InProgress` antes de lanzar la corrutina, sin suspensión entre verificar y marcar; la cuarta condición bloquea el resto. |
| Mostrar el motivo | "No se puede solicitar: <motivos>." en la tarjeta, y en "Última acción" si el ViewModel rechaza la acción. |
| Distinguir en curso, aceptada, rechazada y desconocida | `OperationState` con cuatro casos, cada uno con texto y color propios. |
| La aceptación no demuestra ejecución física | El texto de "Aceptada" y de "Última acción" lo aclaran. |
| No reenviar al rotar, reiniciar o recuperar la comunicación | Una sola llamada por acción, sin reintentos. Ninguna otra acción dispara solicitudes, y el estado no se persiste. |
| Resultados disponibles al volver de segundo plano | `operations` vive en el ViewModel; la corrutina termina en `viewModelScope` aunque la pantalla no esté visible. |
| No se exige persistir solicitudes, parada de emergencia ni validación del servidor | No se implementaron. |

### Verificación

Probado en emulador con la build Debug. Se usó la búsqueda por ID para ver un robot a la vez y se contaron los POST en el log `RobotMock`:

| # | Escenario | Acción | Resultado |
|---|---|---|---|
| A | `normal`, R02 | Ver la tarjeta | Deshabilitado: "batería 15% (se requiere 20% o más)" |
| B | `normal`, R03 | Ver la tarjeta | Deshabilitado: "estado ERROR (se requiere IDLE)" |
| C | `normal`, R01 | Dos toques seguidos | "Solicitud en curso…" y luego "Aceptada…"; **un solo POST** |
| D | `normal`, R01 | Solicitar, HOME 4 s y volver | Sigue "Aceptada"; un solo POST |
| E | `operation_rejected`, R01 | Solicitar | "Rechazada explícitamente: Solicitud rechazada por el gateway." |
| F | `operation_timeout`, R01 | Solicitar | "Resultado desconocido por falla de comunicación…" |
| G | Después de F | Rotar, volver a `normal` y Actualizar | El resultado desconocido se conserva; **ningún POST nuevo** |
| H | `normal`, R01 | Esperar más de 30 s sin actualizar | Se deshabilita solo: "telemetría de 36.9 s (máximo 30 s)" |
| I | `stale`, R01 | Actualizar | "telemetría de 63.7 s (máximo 30 s)" |
| J | `threshold`, R02 (20%) | Actualizar | Habilitado |
| K | `working`, R01 | Actualizar | "estado WORKING (se requiere IDLE)" |
| L | `operation_timeout`, R01 | Solicitar, `force-stop` con la solicitud en curso y reabrir | "Última acción: Sin solicitudes"; **ningún POST** al reabrir (solo el GET de la carga inicial) |
| M | `normal`, R01 | Solicitar, HOME más de 5 s y volver | "Aceptada": el resultado llegó en segundo plano y se conserva |

El proyecto no tiene tests automatizados, por lo que la verificación fue manual. La guía paso a paso está en `cambiosManualesParte4.md`.

### Limitaciones

- **Los resultados no sobreviven a la muerte del proceso.** La consigna no lo exige, y es lo que garantiza que no haya reenvíos: tras reiniciar no queda ninguna solicitud pendiente.
- **La validación fuera del botón no se puede disparar desde la interfaz,** porque el botón ya está deshabilitado cuando no se cumplen las condiciones. Se justifica en el código de `requestOperation`. En la prueba C, el segundo toque llega antes o después de que el botón se deshabilite, y en ambos casos hay un solo POST.
- **Después de un resultado desconocido se permite volver a solicitar manualmente** si se cumplen las cuatro condiciones, porque la consigna solo prohíbe el reenvío automático. La pantalla advierte que hay que verificar el estado del robot antes.
- **El servidor no valida nada:** el mock acepta o rechaza según la configuración, como aclara la consigna.
