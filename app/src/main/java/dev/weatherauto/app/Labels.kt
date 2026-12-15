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
    StopReason.SCHEDULER_FAILED -> R.string.scheduler_failed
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
    EventKind.LOCATION_CLICK -> R.string.location_click
    EventKind.LOCATION_OK -> R.string.location_ok
    EventKind.LOCATION_FAILED -> R.string.location_failed
    EventKind.LOCATION_DENIED -> R.string.location_denied
    EventKind.LOCATION_UNKNOWN -> R.string.location_unknown
    EventKind.POLL_FOUND -> R.string.poll_found
    EventKind.POLL_AFTER_LOCATION -> R.string.poll_after_location
    EventKind.PREVIOUS -> R.string.previous
    EventKind.NO_POLL -> R.string.no_poll
    EventKind.BLOCK_MISSING -> R.string.block_missing
    EventKind.UNRELATED_PAIR -> R.string.unrelated_pair
    EventKind.INCOMPLETE_PAIR -> R.string.incomplete_pair
    EventKind.AMBIGUOUS_POLL -> R.string.ambiguous_poll
    EventKind.NO_POLL_ID -> R.string.no_poll_id
    EventKind.UNVERIFIED -> R.string.unverified
    EventKind.MISMATCH -> R.string.mismatch
    EventKind.LOCATION_NOT_ALLOWED -> R.string.location_not_allowed
    EventKind.LOCATION_OFF -> R.string.location_off
    EventKind.LOCATION_RESTRICTED -> R.string.location_restricted
    EventKind.LOCATION_MISSING -> R.string.location_missing
    EventKind.PAGE_CHANGED -> R.string.page_changed
    EventKind.CYCLE_TIMEOUT -> R.string.cycle_timeout
    EventKind.ATTESTED -> R.string.attested
    EventKind.ANSWER_CLICK -> R.string.answer_click
    EventKind.CONFIRMED -> R.string.confirmed
    EventKind.ANSWER_FAILED -> R.string.answer_failed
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

internal fun AlarmMode.label(): Int = when (this) {
    AlarmMode.IMMEDIATE -> R.string.immediate
    AlarmMode.EXACT -> R.string.alarm_exact
    AlarmMode.INEXACT -> R.string.alarm_inexact
    AlarmMode.FAILED -> R.string.alarm_failed
}

internal fun LocationAccess.label(): Int = when (this) {
    LocationAccess.NONE -> R.string.location_none
    LocationAccess.APPROXIMATE -> R.string.location_approximate
    LocationAccess.PRECISE -> R.string.location_precise
}

internal fun LoadResult.label(): Int = when (this) {
    LoadResult.SUCCESS -> R.string.load_success
    LoadResult.ERROR -> R.string.load_error
    LoadResult.TIMEOUT -> R.string.load_timeout
    LoadResult.PROTECTED -> R.string.load_protected
    LoadResult.CANCELLED -> R.string.load_cancelled
    LoadResult.NO_WAKE_LOCK -> R.string.load_no_wake_lock
}
