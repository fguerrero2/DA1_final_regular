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
