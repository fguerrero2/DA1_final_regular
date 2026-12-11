# Cambios manuales — Parte 3: Filtro reactivo de condición crítica

Guía paso a paso para implementar el punto 3 de la consigna:

> Agregar un control para alternar entre todos los robots y aquellos en condición crítica (estado ERROR **o** batería estrictamente inferior al 20%). El resultado debe actualizarse al cambiar el filtro y al cambiar la información de la flota. Conservar el filtro ante cambios de configuración (rotación). Mantener la búsqueda por nombre o ID si se conserva en el proyecto; la prueba del filtro se realiza con búsqueda vacía. La UI debe mostrar el estado y la batería de los robots.

**Punto de partida:** esta guía se aplica sobre el código con el punto 2 ya integrado (Room, `FleetStatus`, `ScreenState`). El `uiState` del ViewModel combina `robotRepository.fleet`, `screen` y `search`. No usar fragmentos de versiones anteriores del ViewModel: se perdería la integración con Room.

**La idea:** el filtro es un `MutableStateFlow<Boolean>` más en el ViewModel y se suma al `combine` que ya arma el estado. Como la flota llega desde Room como `Flow`, la lista filtrada se recalcula sola cuando cambia el filtro y cuando cambia la flota. Como el filtro vive en el ViewModel, sobrevive a la rotación.

Se modifican 3 archivos:

| Paso | Archivo | Cambio |
|---|---|---|
| 1 | `model/Robot.kt` | Regla de condición crítica (`isCritical`) |
| 2 | `ui/RobotViewModel.kt` | Estado del filtro, `combine` y acción `onCriticalFilterChange` |
| 3 | `ui/RobotScreen.kt` | Control `FilterChip`, contador y marca en la tarjeta |

Todas las rutas son relativas a `app/src/main/java/ar/edu/dai/robotmonitor/`.

---

## Paso 0: crear una rama

```bash
git checkout -b feat/filtro-critico
```

## Paso 1: `model/Robot.kt` (regla de condición crítica)

La regla se define una sola vez en el modelo, no en la UI ni repetida en el filtro. El punto 4 también va a usar el umbral del 20%.

Reemplazar la clase `Robot`:

```kotlin
data class Robot(
    val id: String,
    val name: String,
    val sector: String,
    val battery: Int,
    val status: String,
    val updatedAt: Long // Epoch milliseconds; instante de generación de la muestra.
)
```

por:

```kotlin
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
```

- Es un **o**: alcanza con una de las dos condiciones.
- `battery < 20` es estrictamente menor: un robot con exactamente 20% **no** es crítico (escenario `THRESHOLD`).

## Paso 2: `ui/RobotViewModel.kt`

### 2.1 Agregar dos campos a `RobotUiState`

Después de `val search: String = "",` agregar:

```kotlin
    val onlyCritical: Boolean = false,
    val totalRobots: Int = 0,
```

`RobotUiState` queda así (el resto de los campos no cambia):

```kotlin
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
```

- `onlyCritical`: si el filtro está activo, para que la UI dibuje el control.
- `totalRobots`: cantidad de robots almacenados sin filtrar, para mostrar "2 de 3" y para no confundir "ningún crítico" con "flota vacía".

### 2.2 Agregar el flujo del filtro

Debajo de `private val search = MutableStateFlow("")` agregar:

```kotlin
    private val onlyCritical = MutableStateFlow(false)
```

### 2.3 Sumar el filtro al `combine`

Reemplazar:

```kotlin
    /** Estado observable: combina la flota de Room, el estado de la pantalla y la búsqueda. */
    val uiState: StateFlow<RobotUiState> =
        combine(robotRepository.fleet, screen, search) { fleet, s, query ->
```

por:

```kotlin
    /** Estado observable: combina la flota de Room, el estado de la pantalla, la búsqueda y el filtro. */
    val uiState: StateFlow<RobotUiState> =
        combine(robotRepository.fleet, screen, search, onlyCritical) { fleet, s, query, critical ->
```

Y dentro del mismo bloque, reemplazar:

```kotlin
                robots = fleet.robots.filter {
                    it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
                },
                search = query,
```

por:

```kotlin
                robots = fleet.robots.filter { robot ->
                    val matchesSearch = robot.name.contains(query, ignoreCase = true) ||
                        robot.id.contains(query, ignoreCase = true)
                    matchesSearch && (!critical || robot.isCritical)
                },
                search = query,
                onlyCritical = critical,
                totalRobots = fleet.robots.size,
```

**No modificar** el cálculo de `status` ni `message`: siguen usando `fleet.robots` (la flota completa), así que "Flota vacía confirmada" depende de lo que hay en Room y no del filtro.

### 2.4 Agregar la acción

Debajo de `onSearchChange` agregar:

```kotlin
    /** Alterna entre todos los robots y solo los que están en condición crítica. */
    fun onCriticalFilterChange(enabled: Boolean) {
        onlyCritical.value = enabled
    }
```

## Paso 3: `ui/RobotScreen.kt`

### 3.1 Conectar la acción en `RobotRoute`

Después de `onSearchChange = viewModel::onSearchChange,` agregar:

```kotlin
        onCriticalFilterChange = viewModel::onCriticalFilterChange,
```

### 3.2 Agregar el parámetro a `RobotScreen`

Después de `onSearchChange: (String) -> Unit,` agregar:

```kotlin
    onCriticalFilterChange: (Boolean) -> Unit,
```

### 3.3 Agregar el control y el contador

Reemplazar la línea:

```kotlin
            item { Text("Robots: ${state.robots.size}", style = MaterialTheme.typography.titleMedium) }
```

por:

```kotlin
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
```

- `FilterChip` es de Material 3 y ya está importado con `androidx.compose.material3.*`. Con el BOM 2024.06.00 no necesita `@OptIn`.
- El chip solo muestra `state.onlyCritical` e invoca la acción; no guarda estado propio.
- El aviso "Ningún robot en condición crítica." evita confundir un filtro sin resultados con una flota vacía.

### 3.4 Marcar los robots críticos en `RobotCard`

Después de la línea del título:

```kotlin
            Text("${robot.id} · ${robot.name}", style = MaterialTheme.typography.titleMedium)
```

agregar:

```kotlin
            if (robot.isCritical) {
                Text("CONDICIÓN CRÍTICA", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge)
            }
```

La tarjeta ya muestra el estado y la batería (`"Batería: ${robot.battery}% · Estado: ${robot.status}"` y la barra de progreso). No hace falta cambiarla.

## Paso 4: compilar

```bash
./gradlew :app:assembleDebug
```

O desde Android Studio: **Build → Make Project**.

## Paso 5: probar

Cambiar el escenario igual que en la parte 2 (macOS):

```bash
ADB=~/Library/Android/sdk/platform-tools/adb
$ADB shell "run-as ar.edu.dai.robotmonitor sh -c 'mkdir -p files && cat > files/mock_config.json'" < escenarios/normal.json
```

Resultados obtenidos con la versión de prueba, con búsqueda vacía y en este orden:

| # | Escenario | Acción | Resultado esperado |
|---|---|---|---|
| 1 | `normal` | Abrir la app, filtro apagado | "Robots: 3". R02 (15%) y R03 (ERROR) marcados "CONDICIÓN CRÍTICA" |
| 2 | `normal` | Tocar "Solo críticos" | "Robots críticos: 2 de 3": R02 y R03 |
| 3 | `normal` | Rotar a horizontal y volver a vertical | El filtro sigue activo: "Robots críticos: 2 de 3" |
| 4 | `threshold` | Actualizar | "Robots críticos: 1 de 3": solo R03 (R02 con 20% no es crítico) |
| 5 | `low_battery` | Actualizar | "Robots críticos: 3 de 3": R01 (10%), R02 (15%), R03 (ERROR) |
| 6 | `recovered` | Actualizar | "Robots críticos: 2 de 3": R01 y R02 (R03 volvió a IDLE con 80%) |
| 7 | `recovered` | Tocar "Solo críticos" para apagarlo | "Robots: 3" |

Los pasos 4 a 6 muestran que la lista filtrada se actualiza cuando cambia la flota, sin tocar el filtro. Los pasos 2 y 7, que se actualiza cuando cambia el filtro.

## Cambios respecto de la versión anterior de esta guía

- Los fragmentos del ViewModel ahora parten del código con Room. La versión anterior combinaba `fleet` y usaba `state.copy(...)` con `message = "Sin información"`, que son del punto 1 y desharían la integración del punto 2.
- La regla de condición crítica pasó al modelo (`Robot.isCritical`) en lugar de escribirse dentro del filtro, para no repetirla en la UI ni en el punto 4.
- Se agregaron `totalRobots`, el contador "N de M", el aviso "Ningún robot en condición crítica." y la marca en la tarjeta.
- El estado y el mensaje de la flota (`FleetStatus`) se siguen calculando con la flota completa, no con la lista filtrada.

## Limitación

El filtro se conserva ante rotación porque vive en el ViewModel. No se conserva si el sistema mata el proceso: al reabrir arranca apagado. La consigna solo pide conservarlo ante cambios de configuración. Si se quisiera mantener también tras la muerte del proceso, se podría guardar en un `SavedStateHandle`.
