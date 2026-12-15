package dev.weatherauto.app

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WeatherCycleTest {
    private val empty = CyclePage(Poll.ABSENT, stable = true, region = "A", forecast = "old")
    private val updated = empty.copy(region = "B", forecast = "new")
    private val poll = updated.copy(poll = Poll.FOUND, eligible = true, pollId = "id", condition = "пасмурно",
        temperature = -3.0, point = Point(59.91, 30.31))
    private val events = mutableListOf<EventKind>()
    private val actions = mutableListOf<String>()
    private val attempted = mutableSetOf<String>()

    private suspend fun cycle(
        vararg pages: CyclePage,
        observation: Evidence = Evidence.MATCH,
        problem: EventKind? = null,
        thanks: Boolean = true,
    ) {
        var index = 0
        var current = pages.first()
        WeatherCycle(
            probe = { action ->
                actions.add(action)
                when (action) {
                    "snapshot" -> pages.getOrElse(index++) { pages.last() }.also { current = it }
                    "auto", "locate" -> current.copy(action = "clicked")
                    "result" -> current.copy(action = if (thanks) "confirmed" else "pending")
                    else -> error(action)
                }
            },
            locationProblem = { problem }, verify = { observation }, reserve = { attempted.add(it) },
            log = { events.add(it) },
        ).run()
    }

    @Test fun firstPollWaitsForLoadAndNeverLocates() = runTest {
        cycle(poll)
        assertEquals(6000L, currentTime)
        assertEquals(listOf(EventKind.POLL_FOUND, EventKind.ANSWER_CLICK, EventKind.CONFIRMED), events)
        assertFalse("locate" in actions)
    }

    @Test fun waitsForBothLocationAndWeatherAndLateSurvey() = runTest {
        cycle(empty, empty, empty.copy(region = "B"), updated.copy(stable = false), updated, updated, poll, poll)
        assertEquals(listOf(EventKind.LOCATION_CLICK, EventKind.LOCATION_OK, EventKind.POLL_AFTER_LOCATION,
            EventKind.ANSWER_CLICK, EventKind.CONFIRMED), events)
        assertEquals(1, actions.count { it == "locate" })
    }

    @Test fun surveyCanAppearWhileInitialWeatherBlockIsLoading() = runTest {
        cycle(empty.copy(stable = false), empty.copy(stable = false), poll, poll)
        assertFalse("locate" in actions)
        assertEquals(EventKind.CONFIRMED, events.last())
    }

    @Test fun stableSurveyCannotBeCountedAgainOnNextAlarm() = runTest {
        cycle(poll)
        cycle(poll)
        assertEquals(1, actions.count { it == "auto" })
        assertEquals(1, events.count { it == EventKind.CONFIRMED })
        assertEquals(EventKind.PREVIOUS, events.last())
    }

    @Test fun absentAfterLocationEndsWithoutClick() = runTest {
        cycle(empty, empty, updated)
        assertEquals(EventKind.NO_POLL, events.last())
        assertFalse("auto" in actions)
    }

    @Test fun unchangedWeatherTimesOutEvenIfLocationChanged() = runTest {
        cycle(empty, empty, empty.copy(region = "B"))
        assertEquals(EventKind.LOCATION_UNKNOWN, events.last())
        assertEquals(1, actions.count { it == "locate" })
        assertTrue(currentTime < 20_000)
    }

    @Test fun unavailableAndDeniedLocationNeverRetried() = runTest {
        cycle(empty, problem = EventKind.LOCATION_NOT_ALLOWED)
        assertFalse("locate" in actions)
        cycle(empty, empty, empty.copy(siteFailed = true))
        assertEquals(EventKind.LOCATION_FAILED, events.last())
        assertEquals(1, actions.count { it == "locate" })
    }

    @Test fun existingThanksAndDuplicateAreNeverNewSuccesses() = runTest {
        cycle(poll.copy(poll = Poll.THANKS))
        cycle(poll)
        assertFalse("auto" in actions)
        assertEquals(2, events.count { it == EventKind.PREVIOUS })
        assertFalse(EventKind.CONFIRMED in events)
    }

    @Test fun missingThanksIsNotSuccessAndCannotRetry() = runTest {
        cycle(poll, thanks = false)
        cycle(poll)
        assertEquals(1, actions.count { it == "auto" })
        assertTrue(EventKind.ANSWER_FAILED in events)
        assertFalse(EventKind.CONFIRMED in events)
    }

    @Test fun missingIdOrUntrustedEvidenceCannotAnswer() = runTest {
        cycle(poll.copy(pollId = null))
        cycle(poll, observation = Evidence.UNKNOWN)
        cycle(poll, observation = Evidence.MISMATCH)
        assertFalse("auto" in actions)
        assertTrue(attempted.isEmpty())
    }

    @Test fun requiresLocalFreshUnambiguousMetarAndTemperatureMatch() {
        val header = "raw_text,station_id,observation_time,latitude,longitude,temp_c,wx_string,sky_cover"
        val report = "METAR,TEST,2026-12-13T18:00:00Z,59.91,30.31,-3,,OVC"
        val now = Instant.parse("2026-12-13T18:15:00Z")
        fun check(vararg rows: String) = Metar.compare(poll, poll.point!!, now, sequenceOf(header, *rows))
        assertEquals(Evidence.MATCH, check(report))
        assertEquals(Evidence.MISMATCH, check(report, report.replace(",,OVC", ",-SN,OVC")))
        assertEquals(Evidence.MISMATCH, check(report.replace("-3,", "1,")))
        assertEquals(Evidence.UNKNOWN, check(report.replace("18:00", "17:00")))
        assertEquals(Evidence.UNKNOWN, check(report.replace("59.91", "60.91")))
        assertEquals(Evidence.UNKNOWN, check(report.replace("OVC", "")))
        assertEquals(Evidence.UNKNOWN, check("invalid"))
    }

    @Test fun delayedAlarmRecordsContextWithoutClaimingCausality() {
        val event = JournalEvent(kind = EventKind.DELAY)
        assertEquals("UNKNOWN", event.delayContext())
        assertEquals("DOZE", event.copy(doze = true).delayContext())
        assertEquals("POWER_SAVE", event.copy(powerSave = true).delayContext())
        assertEquals("INEXACT", event.copy(alarmMode = AlarmMode.INEXACT).delayContext())
    }
}
