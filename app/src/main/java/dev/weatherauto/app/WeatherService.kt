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
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
    val online: Boolean = false,
    val loading: Boolean = false,
    val sample: PageSample? = null,
    val problem: PageProblem? = null,
    val authRequired: Boolean = false,
    val pageGuard: StopReason? = null,
    val clearingSession: Boolean = false,
)

class WeatherService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cycle = RefreshCycle(scope, System::currentTimeMillis, SystemClock::elapsedRealtime)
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
    private var pending: CompletableDeferred<Unit>? = null
    private var callbackRegistered = false

    private val browser by lazy {
        WeatherBrowser(this, { view, loading ->
            browserView.value = view
            status.update { it.copy(loading = loading) }
            if (loading && pending == null) armManualTimeout()
        }, ::recordPage, ::recordError, ::protect)
    }

    inner class LocalBinder : Binder() {
        internal val service get() = this@WeatherService
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        initialized = scope.launch {
            if (settings.wasRunning()) {
                journal.record(JournalEvent(kind = EventKind.STOP, level = Level.WARNING, reason = StopReason.INTERRUPTED))
                settings.markStopped(StopReason.INTERRUPTED)
            }
            journal.prune(System.currentTimeMillis() - RETENTION_MS)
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
            cycle.start(onPlan = { next ->
                status.update { it.copy(deadline = next) }
                journal.record(JournalEvent(kind = EventKind.PLANNED, planned = next.wall))
            }, onDue = ::scheduled)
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

    private suspend fun scheduled(deadline: Deadline, lateness: Long) {
        val eventTime = System.currentTimeMillis()
        val connected = online()
        updateConnection(connected)
        if (lateness > SUSPENSION_THRESHOLD_MS) {
            journal.record(JournalEvent(time = eventTime, kind = EventKind.DELAY, level = Level.WARNING, planned = deadline.wall, delay = lateness))
        }
        when (refreshDecision(connected, browser.loading || pending != null)) {
            RefreshDecision.OFFLINE -> {
                journal.record(JournalEvent(time = eventTime, kind = EventKind.OFFLINE, level = Level.WARNING, planned = deadline.wall, online = false))
                return
            }
            RefreshDecision.BUSY -> {
                journal.record(JournalEvent(time = eventTime, kind = EventKind.BUSY, level = Level.WARNING, planned = deadline.wall, online = true))
                return
            }
            RefreshDecision.REFRESH -> Unit
        }
        val completion = CompletableDeferred<Unit>()
        pending = completion
        val actual = System.currentTimeMillis()
        try {
            val actualDelay = (SystemClock.elapsedRealtime() - deadline.elapsed).coerceAtLeast(0)
            try {
                browser.refresh()
            } catch (_: RuntimeException) {
                recordError(PageProblem.LOAD)
                return
            }
            journal.record(JournalEvent(
                time = actual, kind = EventKind.CHECK, planned = deadline.wall, actual = actual,
                delay = actualDelay, online = true,
            ))
            if (withTimeoutOrNull(LOAD_TIMEOUT) { completion.await() } == null) {
                browser.cancelLoad()
                recordError(PageProblem.TIMEOUT)
            }
        } finally {
            if (pending === completion) pending = null
        }
    }

    internal fun openWeather() = manual { browser.open() }

    internal fun refreshPage() = manual { browser.refresh() }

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
            if (browser.loading) {
                browser.cancelLoad()
                recordError(PageProblem.TIMEOUT)
            }
        }
    }

    internal fun clearSession() {
        if (state.value.clearingSession) return
        stopMonitor(StopReason.USER)
        status.update { it.copy(clearingSession = true) }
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
        if (duration != null) {
            manualTimeout?.cancel()
            pending?.complete(Unit)
        }
        if (sample.ready && duration != null) protection.success()
        status.update {
            it.copy(sample = sample, problem = null, pageGuard = null, authRequired = Website.login(browser.view?.url))
        }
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
        pending?.complete(Unit)
        status.update { it.copy(problem = problem) }
        record(JournalEvent(kind = EventKind.ERROR, level = Level.ERROR, online = online(), problem = problem))
        if (state.value.since != null) protection.technicalError()?.let(::protect)
    }

    private fun protect(reason: StopReason) {
        status.update {
            it.copy(pageGuard = reason, authRequired = it.authRequired || reason == StopReason.AUTH || reason == StopReason.HTTP_401)
        }
        if (state.value.since == null) return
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
        val stopped = ++generation
        status.update { it.copy(since = null, deadline = null) }
        val inFlight = pending
        cycle.stop()
        observation?.cancel()
        observation = null
        if (inFlight != null) browser.cancelLoad()
        inFlight?.cancel()
        pending = null
        unregisterNetwork()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val protected = reason != StopReason.USER
        scope.launch {
            initialized.join()
            settings.markStopped(reason)
            journal.record(JournalEvent(
                kind = if (protected) EventKind.PROTECTION else EventKind.STOP,
                level = if (protected) Level.WARNING else Level.INFO, reason = reason,
            ))
            if (generation == stopped) stopSelf()
        }
    }

    private fun record(event: JournalEvent) {
        scope.launch {
            initialized.join()
            journal.record(event)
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
        cycle.stop()
        unregisterNetwork()
        scope.cancel()
        browser.close()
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
