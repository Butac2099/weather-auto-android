package dev.weatherauto.app

internal fun StopReason.label(): Int = when (this) {
    StopReason.USER -> R.string.user
    StopReason.INTERRUPTED -> R.string.interrupted
    StopReason.CAPTCHA -> R.string.captcha
    StopReason.AUTH -> R.string.auth
    StopReason.RESTRICTED -> R.string.restricted
    StopReason.HTTP_401 -> R.string.http_401
    StopReason.HTTP_403 -> R.string.http_403
    StopReason.HTTP_429 -> R.string.http_429
    StopReason.REPEATED -> R.string.repeated
    StopReason.START_FAILED -> R.string.start_failed
}

internal fun PageProblem.label(): Int = when (this) {
    PageProblem.NETWORK -> R.string.network
    PageProblem.LOAD -> R.string.load
    PageProblem.HTTP -> R.string.http
    PageProblem.TIMEOUT -> R.string.timeout
    PageProblem.RENDERER -> R.string.renderer
    PageProblem.TLS -> R.string.tls
}

internal fun Poll.label(): Int = when (this) {
    Poll.ABSENT -> R.string.absent
    Poll.FOUND -> R.string.found
    Poll.THANKS -> R.string.thanks
}

internal fun Level.label(): Int = when (this) {
    Level.INFO -> R.string.info
    Level.WARNING -> R.string.warning
    Level.ERROR -> R.string.error
}

internal fun EventKind.label(): Int = when (this) {
    EventKind.START -> R.string.event_start
    EventKind.STOP -> R.string.event_stop
    EventKind.PLANNED -> R.string.event_planned
    EventKind.CHECK -> R.string.event_check
    EventKind.PAGE -> R.string.event_page
    EventKind.OFFLINE -> R.string.event_offline
    EventKind.ERROR -> R.string.event_error
    EventKind.DELAY -> R.string.event_delay
    EventKind.PROTECTION -> R.string.event_protection
    EventKind.CONNECTED -> R.string.event_connected
    EventKind.DISCONNECTED -> R.string.event_disconnected
    EventKind.SESSION_CLEARED -> R.string.event_session_cleared
    EventKind.BUSY -> R.string.event_busy
}
