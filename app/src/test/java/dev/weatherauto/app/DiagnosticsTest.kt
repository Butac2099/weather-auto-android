package dev.weatherauto.app

import org.junit.Assert.*
import org.junit.Test

class DiagnosticsTest {
    @Test fun alarmGateConsumesOnlyCurrentDueTicketOnce() {
        val gate = CheckGate()
        val check = ScheduledCheck("current", Deadline(1100, 100), AlarmMode.INEXACT)
        gate.arm(check)
        assertNull(gate.consume("old", 100))
        assertNull(gate.consume("current", 99))
        assertEquals(check, gate.consume("current", 100))
        assertNull(gate.consume("current", 900))
        gate.arm(check.copy(id = "next"))
        gate.cancel()
        assertNull(gate.consume("next", 900))
    }

    @Test fun nextAlarmIsBasedOnLateDeliveryRatherThanMissedDeadlines() {
        val missed = Deadline(1100, 100)
        val delivered = Deadline(1700, 700)
        val next = Deadline.afterDelivery(delivered, Deadline(1710, 710), 100)
        assertEquals(Deadline(1800, 800), next)
        assertTrue(next.elapsed > missed.elapsed + 100)
        assertEquals(Deadline(2000, 1000), Deadline.afterDelivery(delivered, Deadline(1900, 900), 100))
    }

    @Test fun onlyWeatherHttpsOriginOfCurrentTopPageCanReceiveLocation() {
        val page = "https://yandex.ru/pogoda/moscow"
        assertEquals("https://yandex.ru", Website.weatherOrigin("https://yandex.ru:443/", page))
        assertNull(Website.weatherOrigin("http://yandex.ru", page))
        assertNull(Website.weatherOrigin("https://yandex.ru:8443", page))
        assertNull(Website.weatherOrigin("https://yandex.ru@evil.invalid", page))
        assertNull(Website.weatherOrigin("https://yandex.ru/?query=x", page))
        assertNull(Website.weatherOrigin("https://weather.yandex.ru", page))
        assertNull(Website.weatherOrigin("https://passport.yandex.ru", "https://passport.yandex.ru/auth"))
        assertNull(Website.weatherOrigin("https://yandex.ru", "https://yandex.ru/search?text=pogoda"))
        assertNull(Website.weatherOrigin("https://yandex.ru", "https://yandex.ru/search/pogoda"))
        assertNull(Website.weatherOrigin("https://yandex.ru", "https://yandex.ru/pogoda/../search"))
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

    @Test fun protectIntermediateLoginStepsWithoutTreatingWeatherAsLogin() {
        assertTrue(Website.loginPage("https://passport.yandex.ru/auth"))
        assertTrue(Website.loginPage("https://id.yandex.ru/challenge/step"))
        assertTrue(Website.loginPage("https://passport.yandex.com/verify#next"))
        assertFalse(Website.loginPage(WEATHER_URL))
        assertFalse(Website.loginPage(null))
        assertFalse(Website.loginPage("https://id.yandex.ru.example.org/auth"))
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
        assertEquals("HTTP_429", rows[1].split(',')[13])
        for (field in listOf("cookie", "token", "http_header", "url", "password")) {
            assertFalse(rows[0].contains(field))
        }
    }
}
