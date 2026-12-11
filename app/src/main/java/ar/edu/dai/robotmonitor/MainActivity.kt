package ar.edu.dai.robotmonitor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ar.edu.dai.robotmonitor.mock.MockSettings
import ar.edu.dai.robotmonitor.remote.ApiClient
import ar.edu.dai.robotmonitor.remote.RobotDto
import ar.edu.dai.robotmonitor.mock.OperatorSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = MockSettings(applicationContext)
        val client = ApiClient(settings)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF174C72))) {
                RobotScreen(client)
            }
        }
    }
}

// Implementación inicial deliberadamente incompleta. Refactorizar sin alterar el mock.
@Composable
fun RobotScreen(client: ApiClient) {
    var robots by remember { mutableStateOf(emptyList<RobotDto>()) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Sin información") }
    var result by remember { mutableStateOf("Sin solicitudes") }
    var search by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var operatorLoading by remember { mutableStateOf(false) }
    var operatorMessage by remember { mutableStateOf("Sin consulta") }

    // GET auxiliar. Al refactorizar, mover el acceso a datos fuera de Compose.
    fun consultarOperador() {
        if (operatorLoading) return
        operatorLoading = true
        scope.launch {
            operatorMessage = "Consultando operador..."
            try {
                val publico = client.operatorSource() == OperatorSource.PUBLIC
                val origen = if (publico) "HTTPS público" else "Mock local"
                val api = if (publico) client.publicOperator else client.mockOperator
                val ficha = api.consultarOperador()
                operatorMessage = "$origen: ${ficha.name} (${ficha.username})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                operatorMessage = "No se pudo consultar el operador."
            } finally {
                operatorLoading = false
            }
        }
    }

    suspend fun actualizar() {
        loading = true
        try {
            robots = client.api.obtenerRobots()
            message = "Consulta finalizada"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            robots = emptyList()
            message = "Sin robots"
        } finally {
            loading = false
        }
    }

    fun solicitar(id: String) {
        scope.launch {
            result = "Enviando solicitud..."
            try {
                val reply = client.api.solicitarOperacion(id)
                result = if (reply.accepted) "Operación completada" else "Solicitud rechazada"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = "Solicitud rechazada"
            }
        }
    }

    LaunchedEffect(Unit) { actualizar() }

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
                        OutlinedButton(onClick = { consultarOperador() },
                            enabled = !operatorLoading) { Text("Consultar operador") }
                        if (operatorLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(operatorMessage, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                OutlinedTextField(value = search, onValueChange = { search = it },
                    label = { Text("Buscar por nombre o ID") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
            }
            item {
                Button(onClick = { scope.launch { actualizar() } }, enabled = !loading,
                    modifier = Modifier.fillMaxWidth()) { Text("Actualizar") }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(message, style = MaterialTheme.typography.bodyMedium)
                Text("Resultado: $result", style = MaterialTheme.typography.bodyMedium)
            }
            val visible = robots.filter { it.name.contains(search, ignoreCase = true) || it.id.contains(search, ignoreCase = true) }
            item { Text("Robots: ${visible.size}", style = MaterialTheme.typography.titleMedium) }
            items(visible, key = { it.id }) { robot ->
                RobotCard(robot, onOperation = { solicitar(robot.id) })
            }
        }
    }
}

@Composable
private fun RobotCard(robot: RobotDto, onOperation: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("${robot.id} · ${robot.name}", style = MaterialTheme.typography.titleMedium)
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
