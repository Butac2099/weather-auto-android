package dev.weatherauto.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class MonitorState(
    val since: Long? = null,
    val deadline: Deadline? = null,
    val alarmMode: AlarmMode? = null,
    val online: Boolean = false,
    val loading: Boolean = false,
    val sample: PageSample? = null,
    val problem: PageProblem? = null,
    val authRequired: Boolean = false,
    val pageGuard: StopReason? = null,
    val canAttest: Boolean = false,
    val clearingSession: Boolean = false,
)

class WeatherService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scheduler: AlarmScheduler? = null
    private var checkJob: Job? = null
    private val applicationStore get() = application as WeatherApplication
    private val journal get() = applicationStore.journal
    private val settings get() = applicationStore.settings
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val protection = Protection()
    private val status = MutableStateFlow(MonitorState())
    internal val state = status.asStateFlow()
    private val browserView = MutableStateFlow<WebView?>(null)
    internal val webView = browserView.asStateFlow()
    private lateinit var initialized: Job
    private var generation = 0L
    private var observation: Job? = null
    private var manualTimeout: Job? = null
    private var pending: CheckLoad? = null
    private var callbackRegistered = false

    private var observationExpires = 0L
    private var autoAnswer = false
    private var verifying = false
    private var locating = false
    private val location: BrowserLocation by lazy {
        BrowserLocation(this, scope, settings, document = { browser.view?.url }, onDecision = { granted ->
            if (!granted) record(JournalEvent(kind = EventKind.LOCATION_DENIED, level = Level.WARNING))
        })
    }
    internal val locationPrompt get() = location.prompt

    internal fun locationVisible(value: Boolean) {
        browser.setLocationVisible(value)
        if (value) browser.view?.post { if (browser.visibleWeather) browser.observe() }
    }

    private fun tryLocation() {
        if (locating || verifying || !browser.canTryLocation) return
        val origin = Website.origin(browser.view?.url) ?: return
        scope.launch {
            val consent = try {
                settings.locationDecision(origin)
            } catch (_: java.io.IOException) {
                record(JournalEvent(kind = EventKind.LOCATION_FAILED, level = Level.ERROR))
                false
            }
            if (consent != true || locating || verifying || !browser.canTryLocation ||
                Website.origin(browser.view?.url) != origin ||
                LocationAccess.read(this@WeatherService) == LocationAccess.NONE || state.value.pageGuard != null
            ) return@launch
            locating = true
            status.update { it.copy(canAttest = false) }
            browser.act("locate") { result ->
                if (result == "clicked") {
                    record(JournalEvent(kind = EventKind.LOCATION_CLICK))
                    verifyAction(location = true)
                } else {
                    locating = false
                    status.update { it.copy(canAttest = canAttest(it.sample) && it.pageGuard == null) }
                }
            }
        }
    }

    private fun canAttest(sample: PageSample?) = autoAnswer && !verifying && !locating && sample != null &&
        (sample.eligible || (state.value.since != null && sample.canObserve && observationExpires == 0L))

    internal fun attestCurrentWeather() {
        if (!state.value.canAttest || !autoAnswer || verifying || locating || !browser.visibleWeather) return
        verifying = true
        status.update { it.copy(canAttest = false) }
        record(JournalEvent(kind = EventKind.ATTESTED))
        if (state.value.sample?.eligible == true) {
            sendAnswer("confirm")
        } else {
            val run = generation
            browser.act("attest") { result ->
                verifying = false
                if (result == "armed" && generation == run && autoAnswer && state.value.since != null) {
                    observationExpires = SystemClock.elapsedRealtime() + INTERVAL_MS
                } else {
                    record(JournalEvent(kind = EventKind.ANSWER_FAILED, level = Level.WARNING))
                }
            }
        }
    }

    private fun sendAnswer(action: String) {
        observationExpires = 0L
        browser.act(action) { result ->
            if (result == "clicked") {
                record(JournalEvent(kind = EventKind.ANSWER_CLICK))
                verifyAction(location = false)
            } else {
                verifying = false
                record(JournalEvent(kind = EventKind.ANSWER_FAILED, level = Level.ERROR))
            }
        }
    }

    // Only read the outcome. A timeout never sends another click.
    private fun verifyAction(location: Boolean, attempts: Int = 12) {
        scope.launch {
            delay(500)
            browser.act(if (location) "locationResult" else "result") { result ->
                if (result == "pending" && attempts > 1) {
                    verifyAction(location, attempts - 1)
                    return@act
                }
                val kind = when {
                    !location -> if (result == "confirmed") EventKind.CONFIRMED else EventKind.ANSWER_FAILED
                    result == "located" -> EventKind.LOCATION_OK
                    result == "failed" -> EventKind.LOCATION_FAILED
                    else -> EventKind.LOCATION_UNKNOWN
                }
                val level = when (kind) {
                    EventKind.ANSWER_FAILED, EventKind.LOCATION_FAILED -> Level.ERROR
                    EventKind.LOCATION_UNKNOWN -> Level.WARNING
                    else -> Level.INFO
                }
                record(JournalEvent(kind = kind, level = level))
                if (location) locating = false else verifying = false
                if (browser.visibleWeather && state.value.pageGuard == null) browser.observe()
            }
        }
    }

    internal fun decideLocation(id: String, allow: Boolean, requestSystemPermission: () -> Unit) =
        location.decide(id, allow, requestSystemPermission)

    internal fun cancelLocationRequest() = location.cancel()

    internal fun locationPermissionResult(id: String) = location.systemPermissionResult(id)

    internal fun clearLocationChoices() {
        location.cancel()
        android.webkit.GeolocationPermissions.getInstance().clearAll()
        scope.launch { settings.clearLocationDecisions() }
    }

    internal val browser: WeatherBrowser by lazy {
        WeatherBrowser(this, { view, loading ->
            if (loading) observationExpires = 0L
            browserView.value = view
            status.update { it.copy(loading = loading, canAttest = false, sample = if (loading) null else it.sample) }
            if (loading && pending == null) armManualTimeout()
        }, ::recordPage, ::recordError, ::protect, location)
    }

    inner class LocalBinder : Binder() {
        internal val service get() = this@WeatherService
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        scope.launch {
            settings.autoAnswer.collect { enabled ->
                if (!enabled) observationExpires = 0L
                autoAnswer = enabled
                status.update { it.copy(canAttest = canAttest(it.sample) && it.pageGuard == null) }
            }
        }
        initialized = scope.launch {
            if (settings.wasRunning()) {
                journal.record(JournalEvent(kind = EventKind.STOP, level = Level.WARNING, reason = StopReason.INTERRUPTED))
                settings.markStopped(StopReason.INTERRUPTED)
            }
            journal.prune(System.currentTimeMillis() - RETENTION_MS)
        }
        scope.launch {
            var previous: MonitorState? = null
            state.collect { current ->
                if (previous?.deadline != current.deadline || previous?.since != current.since) {
                    applicationStore.widgets.schedule(current.since != null, current.deadline)
                }
                previous = current
            }
        }
        status.update { it.copy(online = online()) }
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMonitor()
            ACTION_STOP -> stopMonitor(StopReason.USER)
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startMonitor() {
        if (state.value.since != null) return
        if (state.value.clearingSession) {
            stopSelf()
            return
        }
        try {
            val notification = runningNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(RUNNING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(RUNNING_ID, notification)
            }
        } catch (_: IllegalStateException) {
            finishStartFailure()
            return
        } catch (_: SecurityException) {
            finishStartFailure()
            return
        }
        val run = ++generation
        protection.success()
        status.update { it.copy(since = SystemClock.elapsedRealtime(), online = online(), problem = null) }
        scope.launch {
            initialized.join()
            settings.markStarted()
            if (generation != run) return@launch
            journal.record(JournalEvent(kind = EventKind.START, online = state.value.online))
            if (generation != run) return@launch
            registerNetwork()
            if (state.value.authRequired || Website.login(browser.view?.url)) {
                protect(StopReason.AUTH)
                return@launch
            }
            notifications.cancel(PROTECTION_ID)
            try {
                scheduler = AlarmScheduler(this@WeatherService, ::alarmDelivered)
            } catch (_: RuntimeException) {
                schedulerFailure()
                return@launch
            }
            if (!scheduleNext()) return@launch
            observation = scope.launch {
                while (isActive) {
                    delay(30_000)
                    if (!browser.loading && pending == null) browser.observe()
                }
            }
        }
    }

    private fun finishStartFailure() {
        scope.launch {
            initialized.join()
            settings.markStopped(StopReason.START_FAILED)
            journal.record(JournalEvent(kind = EventKind.STOP, level = Level.ERROR, reason = StopReason.START_FAILED))
            stopSelf()
        }
    }

    private fun scheduleNext(previous: Deadline? = null): Boolean {
        val now = Deadline(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        val deadline = Deadline.afterDelivery(previous, now, INTERVAL_MS)
        val mode = scheduler?.schedule(deadline) ?: AlarmMode.FAILED
        status.update { it.copy(deadline = deadline.takeUnless { mode == AlarmMode.FAILED }, alarmMode = mode) }
        record(JournalEvent(
            kind = EventKind.PLANNED, planned = deadline.wall,
            level = if (mode == AlarmMode.EXACT) Level.INFO else Level.WARNING,
        ).withDevice(DeviceState.read(this), mode))
        if (mode == AlarmMode.FAILED) schedulerFailure()
        return mode != AlarmMode.FAILED
    }

    private fun schedulerFailure() {
        stopMonitor(StopReason.SCHEDULER_FAILED)
    }

    private fun alarmDelivered(check: ScheduledCheck) {
        if (state.value.since == null || checkJob?.isActive == true) return
        val dispatch = Deadline(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        val run = generation
        status.update { it.copy(deadline = null) }
        checkJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                scheduled(check, dispatch)
            } finally {
                if (generation == run) {
                    checkJob = null
                    if (state.value.since != null) scheduleNext(dispatch)
                }
            }
        }
        checkJob?.start()
    }

    private suspend fun scheduled(check: ScheduledCheck, dispatch: Deadline) {
        val device = DeviceState.read(this)
        val lateness = (dispatch.elapsed - check.deadline.elapsed).coerceAtLeast(0)
        val connected = online()
        updateConnection(connected)
        val event = JournalEvent(time = dispatch.wall, kind = EventKind.CHECK, planned = check.deadline.wall,
            actual = dispatch.wall, delay = lateness, online = connected).withDevice(device, check.mode)
        if (lateness > SUSPENSION_THRESHOLD_MS) record(event.copy(kind = EventKind.DELAY, level = Level.WARNING))
        val busy = browser.loading || pending != null || browser.manualPage ||
            verifying || locating || state.value.authRequired
        when (refreshDecision(connected, busy)) {
            RefreshDecision.OFFLINE -> {
                record(event.copy(kind = EventKind.OFFLINE, level = Level.WARNING, wakeLockMs = 0))
                return
            }
            RefreshDecision.BUSY -> {
                record(event.copy(kind = EventKind.BUSY, level = Level.WARNING, wakeLockMs = 0))
                return
            }
            RefreshDecision.REFRESH -> Unit
        }
        val wake = CheckWakeLock(getSystemService(PowerManager::class.java), packageName)
        if (!wake.acquire()) {
            record(event.copy(kind = EventKind.ERROR, level = Level.ERROR, wakeLockMs = 0, loadResult = LoadResult.NO_WAKE_LOCK))
            schedulerFailure()
            return
        }
        val load = CheckLoad(wake)
        pending = load
        var result = LoadResult.CANCELLED
        val actual = System.currentTimeMillis()
        val actualDelay = (SystemClock.elapsedRealtime() - check.deadline.elapsed).coerceAtLeast(0)
        try {
            try {
                browser.allowLocationAttempt()
                browser.refresh()
            } catch (_: RuntimeException) {
                result = LoadResult.ERROR
                browser.cancelLoad()
                recordError(PageProblem.LOAD)
                return
            }
            result = withTimeoutOrNull(LOAD_TIMEOUT) { load.completion.await() } ?: LoadResult.TIMEOUT
            if (result == LoadResult.TIMEOUT) {
                browser.cancelLoad()
                recordError(PageProblem.TIMEOUT)
            }
        } finally {
            if (result == LoadResult.CANCELLED) result = load.result ?: result
            load.release()
            if (pending === load) pending = null
            record(event.copy(
                actual = actual, delay = actualDelay, loadResult = result, wakeLockMs = load.heldMs,
                level = when (result) {
                    LoadResult.SUCCESS -> Level.INFO
                    LoadResult.CANCELLED, LoadResult.PROTECTED -> Level.WARNING
                    else -> Level.ERROR
                },
            ))
        }
    }

    private class CheckLoad(private val wake: CheckWakeLock) {
        val completion = CompletableDeferred<LoadResult>()
        var result: LoadResult? = null
            private set
        var heldMs: Long? = null
            private set

        fun finish(outcome: LoadResult) {
            if (result != null) return
            result = outcome
            completion.complete(outcome)
        }

        fun release() {
            wake.release()?.let { heldMs = it }
        }
    }

    private fun finishLoad(result: LoadResult) {
        pending?.finish(result)
    }

    internal fun openWeather() = manual {
        // The UI can still be catching up with the retained browser after a rotation.
        if (browser.view != null) return@manual
        browser.allowLocationAttempt()
        browser.open()
    }

    internal fun refreshPage() = manual {
        browser.allowLocationAttempt()
        // Only an explicit user action can leave a non-weather page for Weather.
        if (browser.manualPage) browser.open() else browser.refresh()
    }

    internal fun signIn() = manual {
        browser.open("https://passport.yandex.ru/auth?retpath=https%3A%2F%2Fyandex.ru%2Fpogoda%2F")
    }

    internal fun back(): Boolean {
        if (browser.loading || pending != null || state.value.clearingSession) return false
        return browser.goBack()
    }

    private fun manual(operation: () -> Unit) {
        if (state.value.clearingSession || browser.loading || pending != null) return
        status.update { it.copy(problem = null, online = online()) }
        try {
            operation()
        } catch (_: RuntimeException) {
            browser.cancelLoad()
            recordError(PageProblem.LOAD)
        }
    }

    private fun armManualTimeout() {
        manualTimeout?.cancel()
        manualTimeout = scope.launch {
            delay(LOAD_TIMEOUT)
            if (browser.loading && !browser.manualPage && !state.value.authRequired) {
                browser.cancelLoad()
                recordError(PageProblem.TIMEOUT)
            }
        }
    }

    internal fun clearSession() {
        if (state.value.clearingSession) return
        stopMonitor(StopReason.USER)
        status.update { it.copy(clearingSession = true) }
        verifying = false
        locating = false
        browser.close()
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            status.update { it.copy(clearingSession = false, sample = null, authRequired = false, pageGuard = null, problem = null) }
            record(JournalEvent(kind = EventKind.SESSION_CLEARED))
        }
    }

    private fun recordPage(sample: PageSample, duration: Long?) {
        val previous = state.value.sample
        if (!sample.matches || observationExpires <= SystemClock.elapsedRealtime()) observationExpires = 0L
        if (observationExpires > 0 && sample.eligible && sample.visible && sample.focused &&
            browser.visibleWeather && autoAnswer && !verifying && !locating && state.value.since != null
        ) {
            verifying = true
            sendAnswer("auto")
        }
        if (duration != null) {
            manualTimeout?.cancel()
            finishLoad(if (sample.ready) LoadResult.SUCCESS else LoadResult.ERROR)
        }
        if (sample.ready && duration != null) protection.success()
        status.update {
            it.copy(sample = sample, problem = null, pageGuard = null, authRequired = Website.login(browser.view?.url),
                canAttest = canAttest(sample))
        }
        if (sample.ready && sample.visible && sample.guard == null) tryLocation()
        if (duration != null || previous != sample) {
            record(JournalEvent(
                kind = EventKind.PAGE, load = duration, visible = sample.visible, webViewVisible = sample.webViewVisible,
                focused = sample.focused,
                ready = sample.ready, online = online(),
                poll = sample.poll.takeUnless { duration == null && previous?.poll == sample.poll },
            ))
        }
    }

    private fun recordError(problem: PageProblem) {
        manualTimeout?.cancel()
        finishLoad(LoadResult.ERROR)
        status.update { it.copy(problem = problem) }
        record(JournalEvent(kind = EventKind.ERROR, level = Level.ERROR, online = online(), problem = problem))
        if (state.value.since != null) protection.technicalError()?.let(::protect)
    }

    private fun protect(reason: StopReason) {
        observationExpires = 0L
        status.update {
            it.copy(canAttest = false, pageGuard = reason, authRequired = it.authRequired || reason == StopReason.AUTH || reason == StopReason.HTTP_401)
        }
        if (state.value.since == null) return
        if (reason != StopReason.REPEATED) finishLoad(LoadResult.PROTECTED)
        stopMonitor(reason)
        try {
            notifications.notify(PROTECTION_ID, Notification.Builder(this, ALERT_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(getString(R.string.protection_notification))
                .setContentText(getString(reason.label()))
                .setContentIntent(openApp()).setAutoCancel(true).build())
        } catch (_: SecurityException) {
            // The stop is still recorded and displayed when notifications are denied.
        }
    }

    private fun stopMonitor(reason: StopReason) {
        if (state.value.since == null) {
            stopSelf()
            return
        }
        observationExpires = 0L
        val stopped = ++generation
        status.update { it.copy(since = null, deadline = null, canAttest = false) }
        val inFlight = pending
        scheduler?.close()
        scheduler = null
        inFlight?.release()
        checkJob?.cancel()
        checkJob = null
        observation?.cancel()
        observation = null
        if (inFlight != null && reason != StopReason.AUTH) browser.cancelLoad()
        pending = null
        unregisterNetwork()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val protected = reason != StopReason.USER
        scope.launch {
            initialized.join()
            settings.markStopped(reason)
            journal.record(JournalEvent(
                kind = if (protected && reason != StopReason.SCHEDULER_FAILED) EventKind.PROTECTION else EventKind.STOP,
                level = when {
                    reason == StopReason.SCHEDULER_FAILED -> Level.ERROR
                    protected -> Level.WARNING
                    else -> Level.INFO
                }, reason = reason,
            ))
            applicationStore.widgets.update()
            if (generation == stopped) stopSelf()
        }
    }

    private fun record(event: JournalEvent) {
        scope.launch {
            initialized.join()
            journal.record(event)
            applicationStore.widgets.update()
        }
    }

    private fun online(): Boolean {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun updateConnection(connected: Boolean) {
        if (state.value.online == connected) return
        status.update { it.copy(online = connected) }
        if (state.value.since != null) {
            record(JournalEvent(kind = if (connected) EventKind.CONNECTED else EventKind.DISCONNECTED, online = connected))
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private fun refresh() {
            scope.launch { updateConnection(online()) }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLost(network: Network) = refresh()
    }

    private fun registerNetwork() {
        if (!callbackRegistered) {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            callbackRegistered = true
        }
    }

    private fun unregisterNetwork() {
        if (callbackRegistered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            callbackRegistered = false
        }
    }

    private fun createChannels() {
        notifications.createNotificationChannels(listOf(
            NotificationChannel(RUNNING_CHANNEL, getString(R.string.running_channel), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ALERT_CHANNEL, getString(R.string.alert_channel), NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    @Suppress("DEPRECATION")
    private fun runningNotification(): Notification = Notification.Builder(this, RUNNING_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_popup_sync)
        .setContentTitle(getString(R.string.monitor_running))
        .setContentText(getString(R.string.notification_description))
        .setContentIntent(openApp())
        .setOngoing(true)
        .addAction(0, getString(R.string.open_app), openApp())
        .addAction(0, getString(R.string.stop), PendingIntent.getService(
            this, 1, Intent(this, WeatherService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ))
        .build()

    override fun onDestroy() {
        scheduler?.close()
        scheduler = null
        pending?.release()
        unregisterNetwork()
        scope.cancel()
        browser.close()
        applicationStore.widgets.schedule(false, null)
        super.onDestroy()
    }

    companion object {
        internal const val ACTION_START = "dev.weatherauto.app.START"
        internal const val ACTION_STOP = "dev.weatherauto.app.STOP"
        private const val RUNNING_ID = 1
        private const val PROTECTION_ID = 2
        private const val RUNNING_CHANNEL = "monitor"
        private const val ALERT_CHANNEL = "protection"
        private const val LOAD_TIMEOUT = 45_000L
        internal fun command(context: Context, action: String) = Intent(context, WeatherService::class.java).setAction(action)
    }
}
