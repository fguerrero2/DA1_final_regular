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
import ar.edu.dai.robotmonitor.model.Robot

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
                Text("Resultado: ${state.operationResult}", style = MaterialTheme.typography.bodyMedium)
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
            items(state.robots, key = { it.id }) { robot ->
                RobotCard(robot, onOperation = { onOperation(robot.id) })
            }
        }
    }
}

@Composable
private fun RobotCard(robot: Robot, onOperation: () -> Unit) {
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
            val seconds = ((System.currentTimeMillis() - robot.updatedAt) / 1000L).coerceAtLeast(0)
            Text("Antigüedad al renderizar: ${seconds}s", style = MaterialTheme.typography.bodySmall)
            Button(onClick = onOperation, modifier = Modifier.fillMaxWidth()) {
                Text("Solicitar operación")
            }
        }
    }
}
