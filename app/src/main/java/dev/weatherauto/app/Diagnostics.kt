package dev.weatherauto.app

import java.net.URI
internal const val WEATHER_URL = "https://yandex.ru/pogoda/"
internal const val INTERVAL_MS = 10 * 60 * 1000L
internal const val DAY_MS = 24 * 60 * 60 * 1000L
internal const val RETENTION_MS = 7 * DAY_MS
internal const val SUSPENSION_THRESHOLD_MS = 30_000L

internal enum class StopReason { USER, INTERRUPTED, CAPTCHA, AUTH, RESTRICTED, HTTP_401, HTTP_403, HTTP_429, REPEATED, START_FAILED, SCHEDULER_FAILED }
internal enum class PageProblem { NETWORK, LOAD, HTTP, TIMEOUT, RENDERER, TLS }
internal enum class Poll { ABSENT, FOUND, THANKS }
internal enum class Level { INFO, WARNING, ERROR }
internal enum class EventKind {
    LOCATION_CLICK, LOCATION_OK, LOCATION_FAILED, LOCATION_DENIED, LOCATION_UNKNOWN,
    POLL_FOUND, POLL_AFTER_LOCATION, PREVIOUS, NO_POLL, NO_POLL_ID, UNVERIFIED, MISMATCH,
    BLOCK_MISSING, UNRELATED_PAIR, INCOMPLETE_PAIR, AMBIGUOUS_POLL,
    LOCATION_NOT_ALLOWED, LOCATION_OFF, LOCATION_RESTRICTED, LOCATION_MISSING, PAGE_CHANGED, CYCLE_TIMEOUT,
    ATTESTED, ANSWER_CLICK, CONFIRMED, ANSWER_FAILED,
    START, STOP, PLANNED, CHECK, PAGE, OFFLINE, ERROR, DELAY, PROTECTION, CONNECTED, DISCONNECTED, SESSION_CLEARED, BUSY,
}

internal data class PageSample(
    val poll: Poll = Poll.ABSENT,
    val ready: Boolean = false,
    val visible: Boolean = false,
    val webViewVisible: Boolean = false,
    val focused: Boolean = false,
    val guard: StopReason? = null,
    val diagnostic: EventKind? = null,
    val trace: ProbeTrace? = null,
)

internal object Website {
    private val weatherHosts = setOf("yandex.ru", "www.yandex.ru", "yandex.com", "www.yandex.com", "pogoda.yandex.ru", "weather.yandex.ru")
    private val loginHosts = setOf("passport.yandex.ru", "passport.yandex.com", "id.yandex.ru", "id.yandex.com")
    private val loginPath = Regex("^/(auth|login|passport)(/|$)", RegexOption.IGNORE_CASE)

    private fun parse(url: String?): URI? = runCatching { URI(url ?: return null) }.getOrNull()
        ?.takeIf { it.scheme.equals("https", true) && it.host != null && it.rawUserInfo == null && it.port in listOf(-1, 443) }

    fun allowed(url: String?): Boolean = parse(url)?.let {
        it.host.lowercase() in weatherHosts || it.host.lowercase() in loginHosts
    } == true

    fun weather(url: String?): Boolean = parse(url)?.let {
        it.host.lowercase() in weatherHosts &&
            (it.host.lowercase() in setOf("pogoda.yandex.ru", "weather.yandex.ru") ||
                it.path.split('/').any { part -> part == "pogoda" || part == "weather" })
    } == true

    fun weatherOrigin(origin: String, document: String?): String? {
        if (!weather(document)) return null
        val request = parse(origin) ?: return null
        val top = parse(document) ?: return null
        if (!request.path.isNullOrEmpty() && request.path != "/") return null
        if (request.rawQuery != null || request.rawFragment != null || !request.host.equals(top.host, true)) return null
        val host = request.host.lowercase(java.util.Locale.ROOT)
        val route = top.normalize().path.trimStart('/').substringBefore('/')
        if (host !in setOf("pogoda.yandex.ru", "weather.yandex.ru") && route !in setOf("pogoda", "weather")) return null
        return "https://$host"
    }

    fun origin(url: String?): String? = parse(url)?.let { weatherOrigin("https://" + it.host, url) }

    // Intermediate ID challenges do not necessarily use an /auth path.
    fun loginPage(url: String?): Boolean = login(url) || parse(url)?.host?.lowercase() in loginHosts

    fun login(url: String?): Boolean = parse(url)?.let {
        val path = it.path.orEmpty()
        (it.host.lowercase() in loginHosts || it.host.lowercase() in weatherHosts) &&
            (loginPath.containsMatchIn(path) || (path in listOf("", "/") && it.host.lowercase().startsWith("passport.")))
    } == true

    fun httpGuard(url: String?, mainFrame: Boolean, status: Int): StopReason? {
        if (!mainFrame || !allowed(url)) return null
        return when (status) {
            401 -> StopReason.HTTP_401
            403 -> StopReason.HTTP_403
            429 -> StopReason.HTTP_429
            else -> null
        }
    }
}

internal class Protection {
    private var consecutiveErrors = 0

    fun success() {
        consecutiveErrors = 0
    }

    fun technicalError(): StopReason? {
        consecutiveErrors++
        return StopReason.REPEATED.takeIf { consecutiveErrors >= 3 }
    }
}

internal data class Deadline(val wall: Long, val elapsed: Long) {
    companion object {
        fun next(wall: Long, elapsed: Long, interval: Long) = Deadline(wall + interval, elapsed + interval)

        fun afterDelivery(delivered: Deadline?, now: Deadline, interval: Long): Deadline {
            val base = delivered?.takeIf { it.elapsed + interval > now.elapsed } ?: now
            return next(base.wall, base.elapsed, interval)
        }
    }
}

internal enum class RefreshDecision { OFFLINE, BUSY, REFRESH }

internal fun refreshDecision(online: Boolean, busy: Boolean): RefreshDecision = when {
    !online -> RefreshDecision.OFFLINE
    busy -> RefreshDecision.BUSY
    else -> RefreshDecision.REFRESH
}
