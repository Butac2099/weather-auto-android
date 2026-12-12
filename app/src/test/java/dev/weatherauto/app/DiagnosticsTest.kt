package dev.weatherauto.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsTest {
    @Test fun oneCycleAndStopCancelPendingWork() = runTest {
        val fired = mutableListOf<Long>()
        val plans = mutableListOf<Deadline>()
        fun clock() = testScheduler.currentTime
        val cycle = RefreshCycle(backgroundScope, { 1000L + clock() }, ::clock, 100L)
        assertTrue(cycle.start({ plans += it }, { _, _ -> fired += clock() }))
        assertFalse(cycle.start({}, { _, _ -> error("Parallel cycle") }))
        runCurrent()
        assertEquals(Deadline(1100, 100), plans.single())
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(100L), fired)
        cycle.stop()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(100L), fired)
    }

    @Test fun lateWakeDoesNotReplayMissedDeadlines() = runTest {
        var jump = 0L
        val lateness = mutableListOf<Long>()
        fun clock() = testScheduler.currentTime + jump
        val cycle = RefreshCycle(backgroundScope, ::clock, ::clock, 100L)
        cycle.start({}, { _, late -> lateness += late })
        runCurrent()
        jump = 600L
        advanceTimeBy(101)
        assertEquals(listOf(600L), lateness)
        advanceTimeBy(100)
        assertEquals(listOf(600L, 0L), lateness)
        cycle.stop()
    }

    @Test fun protectionStopsOnThirdConsecutiveErrorAndResetsAfterSuccess() {
        val circuit = Protection()
        repeat(2) { assertNull(circuit.technicalError()) }
        circuit.success()
        repeat(2) { assertNull(circuit.technicalError()) }
        assertEquals(StopReason.REPEATED, circuit.technicalError())
    }

    @Test fun onlyAllowedMainFrameHttpFailuresAreProtective() {
        assertEquals(StopReason.HTTP_401, Website.httpGuard(WEATHER_URL, true, 401))
        assertEquals(StopReason.HTTP_403, Website.httpGuard(WEATHER_URL, true, 403))
        assertEquals(StopReason.HTTP_429, Website.httpGuard(WEATHER_URL, true, 429))
        assertNull(Website.httpGuard(WEATHER_URL, false, 429))
        assertNull(Website.httpGuard("https://cdn.invalid/", true, 403))
        assertNull(Website.httpGuard(WEATHER_URL, true, 500))
        assertFalse(Website.allowed("https://yandex.ru@evil.invalid/pogoda/"))
        assertFalse(Website.allowed("http://yandex.ru/pogoda/"))
        assertFalse(Website.allowed("https://yandex.ru.evil.invalid/pogoda/"))
        assertFalse(Website.allowed("file:///data/example"))
    }

    @Test fun detectsExplicitLoginNavigationWithoutGuessingFromProfile() {
        assertTrue(Website.login("https://passport.yandex.ru/auth?retpath=example"))
        assertFalse(Website.login("https://id.yandex.ru/"))
        assertFalse(Website.login(WEATHER_URL))
        assertTrue(Website.weather("https://yandex.com/weather/en/moscow"))
    }

    @Test fun offlineOrBusyDoesNotIssueAnotherRequest() {
        assertEquals(RefreshDecision.OFFLINE, refreshDecision(online = false, busy = false))
        assertEquals(RefreshDecision.OFFLINE, refreshDecision(online = false, busy = true))
        assertEquals(RefreshDecision.BUSY, refreshDecision(online = true, busy = true))
        assertEquals(RefreshDecision.REFRESH, refreshDecision(online = true, busy = false))
    }

    @Test fun exportContainsOnlyTypedDiagnostics() {
        val event = JournalEvent(time = 1234, kind = EventKind.PROTECTION, level = Level.WARNING,
            online = false, reason = StopReason.HTTP_429)
        val rows = exportCsv(listOf(event)).lineSequence().filter(String::isNotBlank).toList()
        assertEquals(2, rows.size)
        assertEquals(rows[0].split(',').size, rows[1].split(',').size)
        assertTrue(rows[1].endsWith("false,,HTTP_429,"))
        for (field in listOf("cookie", "token", "http_header", "url", "password")) {
            assertFalse(rows[0].contains(field))
        }
    }
}
