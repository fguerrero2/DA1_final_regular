package ar.edu.dai.robotmonitor

import android.app.Application
import android.content.Context
import ar.edu.dai.robotmonitor.data.OperatorRepository
import ar.edu.dai.robotmonitor.data.RobotRepository
import ar.edu.dai.robotmonitor.local.RobotDatabase
import ar.edu.dai.robotmonitor.mock.MockSettings
import ar.edu.dai.robotmonitor.remote.ApiClient

/** Inyección manual de dependencias: una única instancia por proceso. */
class AppContainer(context: Context) {
    private val client = ApiClient(MockSettings(context.applicationContext))
    private val database = RobotDatabase.get(context.applicationContext)
    val robotRepository = RobotRepository(client.api, database.robotDao())
    val operatorRepository = OperatorRepository(client)
}

class RobotApplication : Application() {
    val container: AppContainer by lazy { AppContainer(this) }
}
