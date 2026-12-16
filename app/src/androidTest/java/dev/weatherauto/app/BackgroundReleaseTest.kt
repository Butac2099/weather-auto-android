package dev.weatherauto.app

import android.os.PowerManager
import android.os.SystemClock
import android.webkit.GeolocationPermissions
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@RunWith(AndroidJUnit4::class)
class BackgroundReleaseTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun alarmDeliveryAndCancellationDoNotDuplicateChecks() {
        val fired = CountDownLatch(1)
        val count = AtomicInteger()
        lateinit var scheduler: AlarmScheduler
        instrumentation.runOnMainSync {
            scheduler = AlarmScheduler(context) {
                count.incrementAndGet()
                fired.countDown()
            }
        }
        try {
            var mode = AlarmMode.FAILED
            instrumentation.runOnMainSync {
                val cancelled = Deadline.next(System.currentTimeMillis(), SystemClock.elapsedRealtime(), 60_000)
                assertNotEquals(AlarmMode.FAILED, scheduler.schedule(cancelled))
                scheduler.cancel()
                val due = Deadline.next(System.currentTimeMillis(), SystemClock.elapsedRealtime(), 750)
                mode = scheduler.schedule(due)
                assertNotEquals(AlarmMode.FAILED, mode)
                if (mode == AlarmMode.INEXACT) scheduler.cancel()
            }
            if (mode == AlarmMode.EXACT) {
                assertTrue("Android did not deliver the exact one-shot alarm", fired.await(30, TimeUnit.SECONDS))
                assertEquals(1, count.get())
            } else {
                // Inexact Android alarms have no short delivery SLA.
                assertEquals(0, count.get())
            }
        } finally {
            instrumentation.runOnMainSync { scheduler.close() }
        }
    }

    @Test fun partialWakeLockReleasesOnFailureAndRepeatedStop() {
        val wake = CheckWakeLock(context.getSystemService(PowerManager::class.java), context.packageName)
        assertTrue(wake.acquire())
        val failure = runCatching {
            try {
                assertTrue(wake.isHeld)
                error("Simulated WebView failure")
            } finally {
                assertNotNull(wake.release())
            }
        }
        assertEquals("Simulated WebView failure", failure.exceptionOrNull()?.message)
        assertFalse(wake.isHeld)
        assertNull(wake.release())
        assertTrue(wake.acquire())
        wake.release()
        assertFalse(wake.isHeld)
    }

    @Test fun oldJournalSurvivesProductionMigration() = runBlocking {
        val name = "migration-${UUID.randomUUID()}.db"
        val schema = instrumentation.context.assets.open("dev.weatherauto.app.WeatherDatabase/1.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val table = schema.getJSONArray("entities").getJSONObject(0)
        val now = System.currentTimeMillis()
        context.openOrCreateDatabase(name, 0, null).use { database ->
            database.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", table.getString("tableName")))
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) database.execSQL(setup.getString(i))
            database.execSQL("INSERT INTO events(time, kind, level) VALUES (?, 'START', 'INFO')", arrayOf(now))
            database.version = 1
        }
        val database = Room.databaseBuilder(context, WeatherDatabase::class.java, name)
            .addMigrations(JOURNAL_MIGRATION_1_2, JOURNAL_MIGRATION_2_3).build()
        try {
            val preserved = database.journal().recent(0).single()
            assertEquals(EventKind.START, preserved.kind)
            assertEquals(now, preserved.time)
            assertNull(preserved.wakeLockMs)
            database.journal().record(JournalEvent(kind = EventKind.CHECK, wakeLockMs = 12, loadResult = LoadResult.SUCCESS))
            assertEquals(12L, database.journal().recent(0).first { it.kind == EventKind.CHECK }.wakeLockMs)
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun locationConsentDenialGrantedThenRevokedAndHiddenBrowser() = runBlocking {
        val origin = "https://yandex.ru"
        val settings = Settings(context)
        settings.clearLocationDecisions()
        var access = LocationAccess.NONE
        val policyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        lateinit var policy: BrowserLocation
        withContext(Dispatchers.Main) {
            policy = BrowserLocation(context, policyScope, settings, { WEATHER_URL }) { access }
            policy.visible(true)
        }
        suspend fun request(): CompletableDeferred<Pair<Boolean, Boolean>> {
            val result = CompletableDeferred<Pair<Boolean, Boolean>>()
            withContext(Dispatchers.Main) {
                policy.request(origin, GeolocationPermissions.Callback { _, allow, retain ->
                    result.complete(allow to retain)
                })
            }
            return result
        }
        suspend fun answer(result: CompletableDeferred<Pair<Boolean, Boolean>>) =
            withTimeout(5_000) { result.await() }
        suspend fun prompt() = withTimeout(5_000) { policy.prompt.filterNotNull().first() }

        try {
            val denied = request()
            val first = prompt()
            withContext(Dispatchers.Main) { policy.decide(first.id, false) { error("Unwanted OS request") } }
            assertEquals(false to false, answer(denied))
            assertEquals(false, settings.locationDecision(origin))
            assertEquals(false to false, answer(request()))

            settings.clearLocationDecisions()
            val allowed = request()
            val accepted = prompt()
            val systemRequested = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) { policy.decide(accepted.id, true) { systemRequested.complete(Unit) } }
            withTimeout(5_000) { systemRequested.await() }
            withContext(Dispatchers.Main) {
                access = LocationAccess.APPROXIMATE
                policy.systemPermissionResult(accepted.id)
            }
            assertEquals(true to false, answer(allowed))
            assertEquals(true, settings.locationDecision(origin))

            withContext(Dispatchers.Main) { access = LocationAccess.NONE }
            val revoked = request()
            val afterRevocation = prompt()
            assertFalse(afterRevocation.askWebsiteConsent)
            withContext(Dispatchers.Main) { policy.visible(false) }
            assertEquals(false to false, answer(revoked))
            assertEquals(false to false, answer(request()))
        } finally {
            withContext(Dispatchers.Main) { policy.cancel() }
            policyScope.cancel()
            settings.clearLocationDecisions()
        }
    }
}
