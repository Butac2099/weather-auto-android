package dev.weatherauto.app

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@Entity(tableName = "events")
internal data class JournalEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long = System.currentTimeMillis(),
    val kind: EventKind,
    val level: Level = Level.INFO,
    val planned: Long? = null,
    val actual: Long? = null,
    val delay: Long? = null,
    val load: Long? = null,
    val visible: Boolean? = null,
    val webViewVisible: Boolean? = null,
    val focused: Boolean? = null,
    val ready: Boolean? = null,
    val online: Boolean? = null,
    val poll: Poll? = null,
    val reason: StopReason? = null,
    val problem: PageProblem? = null,
)

internal data class DailyCounts(val checks: Int, val polls: Int, val errors: Int)

@Dao
internal abstract class Journal {
    @Query("SELECT * FROM events ORDER BY time DESC, id DESC")
    abstract fun observe(): Flow<List<JournalEvent>>

    @Query("SELECT * FROM events WHERE time >= :cutoff ORDER BY time DESC, id DESC")
    abstract suspend fun recent(cutoff: Long): List<JournalEvent>

    @Query("""
        SELECT COUNT(CASE WHEN kind = 'CHECK' THEN 1 END) AS checks,
            COUNT(CASE WHEN kind = 'PAGE' AND poll = 'FOUND' THEN 1 END) AS polls,
            COUNT(CASE WHEN kind = 'ERROR' THEN 1 END) AS errors
        FROM events WHERE time >= :start
    """)
    abstract fun counts(start: Long): Flow<DailyCounts>

    @Query("DELETE FROM events WHERE time < :cutoff")
    abstract suspend fun prune(cutoff: Long)

    @Query("DELETE FROM events")
    abstract suspend fun clear()

    @Insert
    protected abstract suspend fun insert(event: JournalEvent)

    @Transaction
    open suspend fun record(event: JournalEvent) {
        prune(event.time - RETENTION_MS)
        insert(event)
    }
}

@Database(entities = [JournalEvent::class], version = 1, exportSchema = true)
internal abstract class WeatherDatabase : RoomDatabase() {
    abstract fun journal(): Journal
}

private val Context.settingsStore by preferencesDataStore("weather_settings")

internal class Settings(context: Context) {
    private val store = context.settingsStore
    private val running = booleanPreferencesKey("monitor_was_running")
    private val lastStop = stringPreferencesKey("last_stop")
    private val screen = stringPreferencesKey("screen")

    val stopReason = store.data.map { state -> state[lastStop]?.let { runCatching { StopReason.valueOf(it) }.getOrNull() } }

    suspend fun wasRunning() = store.data.first()[running] == true
    suspend fun selectedScreen() = store.data.first()[screen]
    suspend fun selectScreen(name: String) {
        store.edit { it[screen] = name }
    }

    suspend fun markStarted() {
        store.edit { it[running] = true }
    }

    suspend fun markStopped(reason: StopReason) {
        store.edit {
            it[running] = false
            it[lastStop] = reason.name
        }
    }
}

class WeatherApplication : Application() {
    private val database by lazy { Room.databaseBuilder(this, WeatherDatabase::class.java, "weather-journal.db").build() }
    internal val journal by lazy { database.journal() }
    internal val settings by lazy { Settings(this) }
}

internal fun exportCsv(events: List<JournalEvent>): String = buildString {
    appendLine("time,event,level,planned,actual,delay_ms,load_ms,visible,webview_visible,focused,ready,online,poll,stop_reason,problem")
    events.forEach { event ->
        appendLine(listOf(
            Instant.ofEpochMilli(event.time), event.kind, event.level,
            event.planned?.let(Instant::ofEpochMilli), event.actual?.let(Instant::ofEpochMilli),
            event.delay, event.load, event.visible, event.webViewVisible, event.focused, event.ready, event.online,
            event.poll, event.reason, event.problem,
        ).joinToString(",") { it?.toString().orEmpty() })
    }
}
