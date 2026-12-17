package dev.weatherauto.app

import kotlinx.coroutines.delay

/** A short-lived snapshot. Text and site identifiers must never reach the journal. */
internal data class CyclePage(
    val poll: Poll,
    val diagnostic: EventKind? = null,
    val trace: ProbeTrace? = null,
    val refreshed: Boolean = false,
    val stable: Boolean = false,
    val region: String = "",
    val forecast: String = "",
    val siteLocated: Boolean = false,
    val siteFailed: Boolean = false,
    val pollId: String? = null,
    val action: String = "skipped",
)

// A page-finished callback may precede DOM readiness. Retry only read-only probes.
internal suspend fun awaitDom(ready: () -> Boolean, observe: () -> Unit): Boolean {
    repeat(24) { attempt ->
        if (ready()) return true
        delay(500)
        if (attempt < 23 && !ready()) observe()
    }
    return ready()
}

/** Called only inside the service's single scheduled check and wake-lock deadline. */
internal class WeatherCycle(
    private val probe: suspend (String) -> CyclePage?,
    private val locationProblem: suspend () -> EventKind?,
    private val reserve: suspend (String) -> Boolean,
    private val log: (EventKind) -> Unit,
) {
    suspend fun run() {
        delay(5_000)
        var snapshot = probe("snapshot")
        for (attempt in 1..12) {
            if (snapshot?.stable == true || snapshot?.poll == Poll.THANKS) break
            delay(500)
            snapshot = probe("snapshot")
        }
        val page = snapshot ?: return log(EventKind.PAGE_CHANGED)
        page.diagnostic?.let(log)
        when (page.poll) {
            Poll.FOUND -> handle(page, afterLocation = false)
            Poll.THANKS -> {
                previous(page)
                locate(alreadyAcknowledged = true)
            }
            Poll.ABSENT -> locate()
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
            val moved = page != null && (page.region.isNotBlank() && page.region != before.region ||
                page.siteLocated && !before.siteLocated)
            val updated = page != null && (page.refreshed || page.forecast != before.forecast)
            // The site can render a survey without changing the displayed district.
            if (page?.poll == Poll.FOUND && page.stable) {
                if (moved && updated) log(EventKind.LOCATION_OK)
                return handle(page, afterLocation = true)
            }
            if (page?.siteFailed == true) return log(EventKind.LOCATION_FAILED)
            if (page == null || !page.stable || !moved || !updated) {
                last = null
                stableReads = 0
            } else if (page == last) {
                // Allow the survey to hydrate after the conditions, even if the block looks complete.
                if (++stableReads < 6 && page.poll == Poll.ABSENT) return@repeat
                page.diagnostic?.let(log)
                log(EventKind.LOCATION_OK)
                when (page.poll) {
                    Poll.FOUND -> return handle(page, afterLocation = true)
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
        if (page.pollId != null && !reserve(page.pollId)) return log(EventKind.PREVIOUS)
        if (probe("auto")?.action != "clicked") return log(EventKind.PAGE_CHANGED)
        log(EventKind.ANSWER_CLICK)
        repeat(12) {
            delay(500)
            if (probe("result")?.action == "confirmed") return log(EventKind.CONFIRMED)
        }
        log(EventKind.ANSWER_FAILED)
    }
}
