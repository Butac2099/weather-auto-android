package dev.weatherauto.app

import kotlinx.coroutines.delay

/** A short-lived snapshot. Text, coordinates and site identifiers must never reach the journal. */
internal data class CyclePage(
    val poll: Poll,
    val diagnostic: EventKind? = null,
    val refreshed: Boolean = false,
    val stable: Boolean = false,
    val region: String = "",
    val forecast: String = "",
    val siteLocated: Boolean = false,
    val siteFailed: Boolean = false,
    val eligible: Boolean = false,
    val pollId: String? = null,
    val condition: String = "",
    val temperature: Double? = null,
    val point: Point? = null,
    val action: String = "skipped",
)

internal enum class Evidence { MATCH, MISMATCH, UNKNOWN }

/** Called only inside the service's single scheduled check and wake-lock deadline. */
internal class WeatherCycle(
    private val probe: suspend (String) -> CyclePage?,
    private val locationProblem: suspend () -> EventKind?,
    private val verify: suspend (CyclePage) -> Evidence,
    private val reserve: suspend (String) -> Boolean,
    private val log: (EventKind) -> Unit,
) {
    suspend fun run() {
        delay(5_000)
        var last: CyclePage? = null
        repeat(12) {
            val page = probe("snapshot")
            if (page != null && page == last && (page.stable || page.poll == Poll.THANKS)) {
                page.diagnostic?.let(log)
                when (page.poll) {
                    Poll.THANKS -> {
                        previous(page)
                        locate(alreadyAcknowledged = true)
                    }
                    Poll.FOUND -> handle(page, afterLocation = false)
                    Poll.ABSENT -> locate()
                }
                return
            }
            last = page
            delay(500)
        }
        last?.diagnostic?.let(log)
        when (last?.poll) {
            Poll.ABSENT -> locate()
            Poll.THANKS -> previous(checkNotNull(last))
            Poll.FOUND -> handle(checkNotNull(last).copy(eligible = false), afterLocation = false)
            else -> log(EventKind.PAGE_CHANGED)
        }
    }

    private suspend fun previous(page: CyclePage) {
        page.pollId?.let { reserve(it) }
        log(EventKind.PREVIOUS)
    }

    private suspend fun locate(alreadyAcknowledged: Boolean = false) {
        locationProblem()?.let { return log(it) }
        // Capture the baseline in the same execution as the single button press.
        val before = probe("locate") ?: return log(EventKind.PAGE_CHANGED)
        if (before.action != "clicked") {
            when (before.poll) {
                Poll.ABSENT -> log(EventKind.LOCATION_MISSING)
                Poll.THANKS -> if (alreadyAcknowledged) log(EventKind.LOCATION_MISSING) else previous(before)
                Poll.FOUND -> probe("snapshot")?.takeIf { it.poll == Poll.FOUND }
                    ?.let { handle(it, afterLocation = false) } ?: log(EventKind.PAGE_CHANGED)
            }
            return
        }
        log(EventKind.LOCATION_CLICK)
        var last: CyclePage? = null
        var stableReads = 0
        repeat(24) {
            delay(500)
            val page = probe("snapshot")
            if (page?.siteFailed == true) return log(EventKind.LOCATION_FAILED)
            val moved = page != null && (page.region.isNotBlank() && page.region != before.region || page.siteLocated && !before.siteLocated)
            if (page == null || !page.stable || !moved || (!page.refreshed && page.forecast == before.forecast)) {
                last = null
                stableReads = 0
            } else if (page == last) {
                // Allow the survey to hydrate after the conditions, even if the block looks complete.
                if (++stableReads < 6 && page.poll == Poll.ABSENT) return@repeat
                page.diagnostic?.let(log)
                log(EventKind.LOCATION_OK)
                when (page.poll) {
                    Poll.FOUND -> handle(page, afterLocation = true)
                    Poll.THANKS -> if (!alreadyAcknowledged) previous(page)
                    Poll.ABSENT -> log(EventKind.NO_POLL)
                }
                return
            } else {
                stableReads = 0
                last = page
            }
        }
        log(EventKind.LOCATION_UNKNOWN)
    }

    private suspend fun handle(page: CyclePage, afterLocation: Boolean) {
        log(if (afterLocation) EventKind.POLL_AFTER_LOCATION else EventKind.POLL_FOUND)
        if (page.pollId == null) return log(EventKind.NO_POLL_ID)
        if (!page.eligible) return log(EventKind.UNVERIFIED)
        locationProblem()?.let { return log(it) }
        when (verify(page)) {
            Evidence.UNKNOWN -> return log(EventKind.UNVERIFIED)
            Evidence.MISMATCH -> return log(EventKind.MISMATCH)
            Evidence.MATCH -> Unit
        }
        locationProblem()?.let { return log(it) }
        if (!reserve(page.pollId)) return log(EventKind.PREVIOUS)
        // The script rechecks node identity, question, forecast, URL and absence of thanks.
        if (probe("auto")?.action != "clicked") return log(EventKind.PAGE_CHANGED)
        log(EventKind.ANSWER_CLICK)
        repeat(12) {
            delay(500)
            if (probe("result")?.action == "confirmed") return log(EventKind.CONFIRMED)
        }
        log(EventKind.ANSWER_FAILED)
    }
}
