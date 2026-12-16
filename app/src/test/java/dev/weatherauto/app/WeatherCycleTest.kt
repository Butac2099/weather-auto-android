package dev.weatherauto.app

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WeatherCycleTest {
    private val empty = CyclePage(Poll.ABSENT, stable = true, region = "A", forecast = "old")
    private val updated = empty.copy(region = "B", forecast = "new")
    private val poll = updated.copy(poll = Poll.FOUND, pollId = "id")
    private val events = mutableListOf<EventKind>()
    private val actions = mutableListOf<String>()
    private val attempted = mutableSetOf<String>()

    private suspend fun cycle(
        vararg pages: CyclePage,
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
            locationProblem = { problem }, reserve = { attempted.add(it) },
            log = { events.add(it) },
        ).run()
    }

    @Test fun incompleteDomReachesLocationAndNewSurvey() = runTest {
        var samples = 0
        assertTrue(awaitDom({ samples == 3 }) { samples++ })
        assertEquals(1500L, currentTime)
        cycle(empty, updated, poll)
        assertEquals(1, actions.count { it == "locate" })
        assertEquals(EventKind.CONFIRMED, events.last())
    }

    @Test fun permanentlyIncompleteDomStopsWithoutActions() = runTest {
        assertFalse(awaitDom({ false }) {})
        assertEquals(12000L, currentTime)
        assertTrue(actions.isEmpty())
    }

    @Test fun csvIncludesAnonymousStructureAndFinalStage() {
        val trace = ProbeTrace("interactive", 1, 1, "DIV.c0", "DIV.c0", "BUTTON>DIV.c0|BUTTON>DIV.c0", "OTHER_QUESTION")
        val csv = exportCsv(listOf(JournalEvent(kind = EventKind.CHECK, trace = trace, stage = "DOM_WAIT")))
        assertTrue(csv.trim().endsWith("interactive,1,1,DIV.c0,DIV.c0,BUTTON>DIV.c0|BUTTON>DIV.c0,OTHER_QUESTION,DOM_WAIT"))
    }

    @Test fun firstPollWaitsForLoadAndNeverLocates() = runTest {
        cycle(poll)
        assertEquals(5500L, currentTime)
        assertEquals(listOf(EventKind.POLL_FOUND, EventKind.ANSWER_CLICK, EventKind.CONFIRMED), events)
        assertFalse("locate" in actions)
    }

    @Test fun waitsForBothLocationAndWeatherAndLateSurvey() = runTest {
        cycle(empty, empty.copy(region = "B"), updated.copy(stable = false), updated, updated, poll, poll)
        assertEquals(listOf(EventKind.LOCATION_CLICK, EventKind.LOCATION_OK, EventKind.POLL_AFTER_LOCATION,
            EventKind.ANSWER_CLICK, EventKind.CONFIRMED), events)
        assertEquals(1, actions.count { it == "locate" })
    }

    @Test fun surveyCanAppearWhileInitialWeatherBlockIsLoading() = runTest {
        cycle(empty.copy(stable = false), poll.copy(stable = false), poll)
        assertEquals(6500L, currentTime)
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

    @Test fun surveyNeedsNeitherLocationAccessNorAnIdentifier() = runTest {
        cycle(CyclePage(Poll.FOUND, stable = true), problem = EventKind.LOCATION_NOT_ALLOWED)
        assertEquals(listOf("snapshot", "auto", "result"), actions)
        assertEquals(EventKind.CONFIRMED, events.last())
    }

    @Test fun newSurveyInSameDistrictIsAnsweredAfterLocation() = runTest {
        cycle(empty, empty, empty.copy(poll = Poll.FOUND))
        assertEquals(listOf(EventKind.LOCATION_CLICK, EventKind.POLL_AFTER_LOCATION,
            EventKind.ANSWER_CLICK, EventKind.CONFIRMED), events)
        assertTrue(currentTime >= 6500)
    }

    @Test fun delayedAlarmRecordsContextWithoutClaimingCausality() {
        val event = JournalEvent(kind = EventKind.DELAY)
        assertEquals("UNKNOWN", event.delayContext())
        assertEquals("DOZE", event.copy(doze = true).delayContext())
        assertEquals("POWER_SAVE", event.copy(powerSave = true).delayContext())
        assertEquals("INEXACT", event.copy(alarmMode = AlarmMode.INEXACT).delayContext())
    }
}
