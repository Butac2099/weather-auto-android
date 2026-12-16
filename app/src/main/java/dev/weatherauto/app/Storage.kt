package dev.weatherauto.app

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.security.MessageDigest
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

internal data class ProbeTrace(
    val domState: String?,
    val yesCount: Int?,
    val noCount: Int?,
    val yesParent: String?,
    val noParent: String?,
    val outline: String?,
    val rejected: String?,
)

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
    val doze: Boolean? = null,
    val powerSave: Boolean? = null,
    val screenOn: Boolean? = null,
    val locationAccess: LocationAccess? = null,
    val alarmMode: AlarmMode? = null,
    val wakeLockMs: Long? = null,
    val batteryPercent: Int? = null,
    val loadResult: LoadResult? = null,
    @Embedded val trace: ProbeTrace? = null,
    val stage: String? = null,
)

internal data class DailyCounts(
    val checks: Int = 0,
    val polls: Int = 0,
    val errors: Int = 0,
    val confirmations: Int = 0,
    val planned: Int = 0,
    val requests: Int = 0,
    val located: Int = 0,
    val afterLocation: Int = 0,
    val sent: Int = 0,
    val previous: Int = 0,
    val skipped: Int = 0,
    val delayed: Int = 0,
    val lastCheck: Long? = null,
)

@Dao
internal abstract class Journal {
    @Query("SELECT * FROM events ORDER BY time DESC, id DESC")
    abstract fun observe(): Flow<List<JournalEvent>>

    @Query("SELECT * FROM events WHERE time >= :cutoff ORDER BY time DESC, id DESC")
    abstract suspend fun recent(cutoff: Long): List<JournalEvent>

    @Query("""
        SELECT COUNT(CASE WHEN kind = 'CHECK' THEN 1 END) AS checks,
            COUNT(CASE WHEN kind IN ('POLL_FOUND','POLL_AFTER_LOCATION') THEN 1 END) AS polls,
            COUNT(CASE WHEN level = 'ERROR' AND (kind != 'CHECK' OR loadResult = 'NO_WAKE_LOCK') THEN 1 END) AS errors,
            COUNT(CASE WHEN kind = 'CONFIRMED' THEN 1 END) AS confirmations,
            COUNT(CASE WHEN kind = 'PLANNED' THEN 1 END) AS planned,
            COUNT(CASE WHEN kind = 'LOCATION_CLICK' THEN 1 END) AS requests,
            COUNT(CASE WHEN kind = 'LOCATION_OK' THEN 1 END) AS located,
            COUNT(CASE WHEN kind = 'POLL_AFTER_LOCATION' THEN 1 END) AS afterLocation,
            COUNT(CASE WHEN kind = 'ANSWER_CLICK' THEN 1 END) AS sent,
            COUNT(CASE WHEN kind = 'PREVIOUS' THEN 1 END) AS previous,
            COUNT(CASE WHEN kind IN ('OFFLINE','BUSY','NO_POLL','NO_POLL_ID','UNVERIFIED','MISMATCH',
                'LOCATION_OFF','LOCATION_RESTRICTED','LOCATION_MISSING','LOCATION_UNKNOWN','LOCATION_FAILED',
                'PAGE_CHANGED','CYCLE_TIMEOUT','LOCATION_NOT_ALLOWED') THEN 1 END) AS skipped,
            COUNT(CASE WHEN kind = 'DELAY' THEN 1 END) AS delayed,
            MAX(CASE WHEN kind = 'CHECK' THEN actual END) AS lastCheck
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

@Database(entities = [JournalEvent::class], version = 3, exportSchema = true)
internal abstract class WeatherDatabase : RoomDatabase() {
    abstract fun journal(): Journal
}

internal val JOURNAL_MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE events ADD COLUMN doze INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN powerSave INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN screenOn INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN locationAccess TEXT")
        db.execSQL("ALTER TABLE events ADD COLUMN alarmMode TEXT")
        db.execSQL("ALTER TABLE events ADD COLUMN wakeLockMs INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN batteryPercent INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN loadResult TEXT")
    }
}

internal val JOURNAL_MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (column in listOf("domState", "yesParent", "noParent", "outline", "rejected", "stage")) {
            db.execSQL("ALTER TABLE events ADD COLUMN $column TEXT")
        }
        db.execSQL("ALTER TABLE events ADD COLUMN yesCount INTEGER")
        db.execSQL("ALTER TABLE events ADD COLUMN noCount INTEGER")
    }
}

private val Context.settingsStore by preferencesDataStore("weather_settings")

internal class Settings(context: Context) {
    private val store = context.settingsStore
    private val running = booleanPreferencesKey("monitor_was_running")
    private val lastStop = stringPreferencesKey("last_stop")
    private val screen = stringPreferencesKey("screen")

    private val setup = booleanPreferencesKey("initial_permissions_checked")

    suspend fun needsSetup() = store.data.first()[setup] != true

    suspend fun finishSetup() {
        store.edit { it[setup] = true }
    }

    private val attempted = stringSetPreferencesKey("attempted_polls")

    // Commit the reservation before touching the page, including for uncertain outcomes.
    suspend fun reservePoll(id: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        var added = false
        store.edit {
            val existing = it[attempted].orEmpty()
            if (digest !in existing) {
                it[attempted] = existing + digest
                added = true
            }
        }
        return added
    }

    val stopReason = store.data.map { state -> state[lastStop]?.let { runCatching { StopReason.valueOf(it) }.getOrNull() } }

    private val locationPrefix = "weather_geolocation_"
    // A grant for a visible page in 0.2.0 did not cover monitoring.
    private fun locationKey(origin: String) = booleanPreferencesKey(locationPrefix + "monitor_" + origin)

    suspend fun locationDecision(origin: String): Boolean? {
        val values = store.data.first()
        return values[locationKey(origin)] ?: values[booleanPreferencesKey(locationPrefix + origin)]?.takeIf { !it }
    }

    suspend fun setLocationDecision(origin: String, allowed: Boolean) {
        store.edit { it[locationKey(origin)] = allowed }
    }

    suspend fun clearLocationDecisions() {
        store.edit { values ->
            values.asMap().keys.filter { it.name.startsWith(locationPrefix) }.forEach {
                values.remove(booleanPreferencesKey(it.name))
            }
        }
    }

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
    private val database by lazy { Room.databaseBuilder(this, WeatherDatabase::class.java, "weather-journal.db")
        .addMigrations(JOURNAL_MIGRATION_1_2, JOURNAL_MIGRATION_2_3).build() }
    internal val journal by lazy { database.journal() }
    internal val widgets by lazy { WeatherWidgets(this) }
    internal val settings by lazy { Settings(this) }
}

internal fun exportCsv(events: List<JournalEvent>): String = buildString {
    appendLine("time,event,level,planned,actual,delay_ms,load_ms,visible,webview_visible,focused,ready,online,poll,stop_reason,problem,doze,power_save,screen_on,location_access,alarm_mode,wake_lock_ms,battery_percent,load_result,delay_context,document_ready_state,yes_count,no_count,yes_parent,no_parent,poll_structure,pair_rejection,cycle_stage")
    events.forEach { event ->
        appendLine(listOf(
            Instant.ofEpochMilli(event.time), event.kind, event.level,
            event.planned?.let(Instant::ofEpochMilli), event.actual?.let(Instant::ofEpochMilli),
            event.delay, event.load, event.visible, event.webViewVisible, event.focused, event.ready, event.online,
            event.poll, event.reason, event.problem, event.doze, event.powerSave, event.screenOn,
            event.locationAccess, event.alarmMode, event.wakeLockMs, event.batteryPercent, event.loadResult, event.delayContext(),
            event.trace?.domState, event.trace?.yesCount, event.trace?.noCount, event.trace?.yesParent,
            event.trace?.noParent, event.trace?.outline, event.trace?.rejected, event.stage,
        ).joinToString(",") { it?.toString().orEmpty() })
    }
}

// Android reports the state at delivery, not the exact cause of a late alarm.
internal fun JournalEvent.delayContext(): String? = when {
    kind != EventKind.DELAY -> null
    doze == true -> "DOZE"
    powerSave == true -> "POWER_SAVE"
    alarmMode == AlarmMode.INEXACT -> "INEXACT"
    else -> "UNKNOWN"
}
