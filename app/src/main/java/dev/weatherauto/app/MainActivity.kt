package dev.weatherauto.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM
import android.widget.Toast
import android.provider.Settings.EXTRA_APP_PACKAGE
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

class MainActivity : ComponentActivity() {
    private var service by mutableStateOf<WeatherService?>(null)
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = (binder as WeatherService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = if (Build.VERSION.SDK_INT >= 31) {
                if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            } else {
                if (dark) darkColorScheme() else lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                WeatherApp(application as WeatherApplication, service)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, WeatherService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        service?.locationVisible(false)
        service = null
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }
}

private enum class Screen(val title: Int) {
    HOME(R.string.dashboard), BROWSER(R.string.browser), JOURNAL(R.string.journal), SETTINGS(R.string.settings),
}

@Composable
private fun WeatherApp(app: WeatherApplication, service: WeatherService?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val startError = stringResource(R.string.start_failed)
    val exportSuccess = stringResource(R.string.export_ok)
    val exportError = stringResource(R.string.export_failed)
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var restored by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!restored) {
            val saved = app.settings.selectedScreen()
            if (!restored) {
                screen = Screen.entries.firstOrNull { it.name == saved } ?: Screen.HOME
                restored = true
            }
        }
        withContext(Dispatchers.IO) { app.journal.prune(System.currentTimeMillis() - RETENTION_MS) }
    }
    fun navigate(next: Screen) {
        screen = next
        restored = true
        scope.launch { app.settings.selectScreen(next.name) }
    }
    val startMonitor: () -> Unit = {
        val result = runCatching {
            ContextCompat.startForegroundService(context, WeatherService.command(context, WeatherService.ACTION_START))
        }
        if (result.isFailure) {
            scope.launch { snackbar.showSnackbar(startError) }
        }
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { startMonitor() }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val csv = exportCsv(app.journal.recent(System.currentTimeMillis() - RETENTION_MS))
                    checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(csv) }
                }
            }
            snackbar.showSnackbar(if (result.isSuccess) exportSuccess else exportError)
        }
    }
    val state = service?.state?.collectAsStateWithLifecycle()?.value ?: MonitorState()
    val reason by app.settings.stopReason.collectAsStateWithLifecycle(initialValue = null)
    val back = {
        if (screen != Screen.BROWSER || service?.back() != true) navigate(Screen.HOME)
    }
    BackHandler(screen != Screen.HOME, onBack = back)
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, contentWindowInsets = WindowInsets.safeDrawing) { inset ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(inset).imePadding()) {
            val wide = maxWidth >= 720.dp
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(0.27f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                        Navigation(screen, ::navigate)
                    }
                    Column(Modifier.weight(0.73f).fillMaxSize().padding(horizontal = 16.dp)) {
                        Content(screen, state, reason, service, app, back, { export.launch("weather-auto-journal.csv") }) {
                            if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else startMonitor()
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    Navigation(screen, ::navigate)
                    HorizontalDivider()
                    Content(screen, state, reason, service, app, back, { export.launch("weather-auto-journal.csv") }) {
                        if (Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else startMonitor()
                    }
                }
            }
        }
    }
}

@Composable
private fun Navigation(screen: Screen, navigate: (Screen) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Screen.entries.forEach { destination ->
            FilterChip(selected = destination == screen, onClick = { navigate(destination) },
                label = { Text(stringResource(destination.title)) })
        }
    }
}

@Composable
private fun Content(
    screen: Screen,
    state: MonitorState,
    reason: StopReason?,
    service: WeatherService?,
    app: WeatherApplication,
    back: () -> Unit,
    export: () -> Unit,
    start: () -> Unit,
) {
    when (screen) {
        Screen.HOME -> Dashboard(app.journal, state, reason, service != null, start) {
            app.startService(WeatherService.command(app, WeatherService.ACTION_STOP))
        }
        Screen.BROWSER -> BrowserScreen(service, state, back)
        Screen.JOURNAL -> JournalScreen(app.journal, export)
        Screen.SETTINGS -> SettingsScreen(service, state, export)
    }
}

@Composable
private fun Heading(label: Int) {
    Text(stringResource(label), Modifier.padding(vertical = 12.dp).semantics { heading() },
        style = MaterialTheme.typography.headlineSmall)
}

@Composable
private fun Dashboard(
    journal: Journal, state: MonitorState, reason: StopReason?, ready: Boolean, start: () -> Unit, stop: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var tick by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var day by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(lifecycle, state.since) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                tick = SystemClock.elapsedRealtime()
                day = LocalDate.now()
                delay(if (state.since != null) 1000 else 60_000)
            }
        }
    }
    val counts = remember(day, journal) { journal.counts(day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()) }
        .collectAsStateWithLifecycle(initialValue = DailyCounts(0, 0, 0)).value
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading(R.string.app_name)
        Text(stringResource(R.string.version, BuildConfig.VERSION_NAME))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (state.since == null) R.string.monitor_off else R.string.monitor_running),
                    style = MaterialTheme.typography.titleLarge)
                val remaining = state.deadline?.let { ((it.elapsed - tick + 999) / 1000).coerceAtLeast(0) }
                if (remaining != null) Text(stringResource(R.string.countdown, remaining / 60, remaining % 60))
                else Text(stringResource(R.string.no_countdown))
                val running = state.since?.let { ((tick - it) / 1000).coerceAtLeast(0) } ?: 0
                Text(stringResource(R.string.uptime, running / 3600, running / 60 % 60))
                if (state.since != null) {
                    Text(stringResource(if (state.online) R.string.online else R.string.offline))
                    state.alarmMode?.let { Text(stringResource(it.label())) }
                }
                Button(enabled = ready && !state.clearingSession, onClick = if (state.since == null) start else stop) {
                    Text(stringResource(if (state.since == null) R.string.start else R.string.stop))
                }
            }
        }
        Text(stringResource(R.string.today, counts.checks, counts.polls, counts.errors))
        val protected = reason != null && reason !in setOf(StopReason.USER, StopReason.INTERRUPTED, StopReason.START_FAILED, StopReason.SCHEDULER_FAILED)
        Text(stringResource(if (protected && state.since == null) R.string.protection_stopped else R.string.protection_ready))
        if (reason != null) Text(stringResource(R.string.last_stop, stringResource(reason.label())))
    }
}

@Composable
private fun BrowserScreen(service: WeatherService?, state: MonitorState, back: () -> Unit) {
    val view = service?.webView?.collectAsStateWithLifecycle()?.value
    LifecycleStartEffect(service) {
        service?.locationVisible(true)
        onStopOrDispose { service?.locationVisible(false) }
    }
    LocationPrompt(service)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Heading(R.string.browser)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = back) { Text(stringResource(R.string.back)) }
            OutlinedButton(enabled = service != null && !state.loading && !state.clearingSession,
                onClick = { service?.let { if (view == null) it.openWeather() else it.refreshPage() } }) {
                Text(stringResource(if (view == null) R.string.open_weather else R.string.refresh))
            }
            OutlinedButton(enabled = service != null && !state.loading && !state.clearingSession,
                onClick = { service?.signIn() }) { Text(stringResource(R.string.sign_in)) }
        }
        Text(stringResource(if (state.authRequired) R.string.auth_required else R.string.auth_unknown))
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.problem?.let { Text(stringResource(it.label()), color = MaterialTheme.colorScheme.error) }
        state.pageGuard?.takeUnless { it == StopReason.AUTH }?.let {
            Text(stringResource(it.label()), color = MaterialTheme.colorScheme.error)
        }
        state.sample?.let { Text(stringResource(it.poll.label())) }
        AndroidView(
            factory = { FrameLayout(it) }, modifier = Modifier.weight(1f).fillMaxWidth(),
            onRelease = { it.removeAllViews() },
            update = { container ->
                if (view == null) {
                    container.removeAllViews()
                } else if (view.parent !== container) {
                    (view.parent as? ViewGroup)?.removeView(view)
                    container.removeAllViews()
                    container.addView(view, FrameLayout.LayoutParams(-1, -1))
                }
            },
        )
    }
}

@Composable
private fun LocationPrompt(service: WeatherService?) {
    val provider = service ?: return
    val prompt = provider.locationPrompt.collectAsStateWithLifecycle().value
    var requesting by rememberSaveable { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        requesting?.let { provider.locationPermissionResult(it) }
        requesting = null
    }
    if (prompt != null) {
        AlertDialog(
            onDismissRequest = { provider.cancelLocationRequest() },
            text = {
                Text(stringResource(if (prompt.askWebsiteConsent) R.string.location_consent else R.string.location_system, prompt.origin))
            },
            confirmButton = {
                TextButton(onClick = {
                    provider.decideLocation(prompt.id, true) {
                        requesting = prompt.id
                        permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                }) { Text(stringResource(R.string.location_allow)) }
            },
            dismissButton = {
                TextButton(onClick = { provider.decideLocation(prompt.id, false) {} }) {
                    Text(stringResource(R.string.location_deny))
                }
            },
        )
    }
}

@Composable
private fun JournalScreen(journal: Journal, export: () -> Unit) {
    val scope = rememberCoroutineScope()
    var filter by rememberSaveable { mutableStateOf<Level?>(null) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val all by remember(journal) { journal.observe() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val entries = remember(all, filter) {
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        all.filter { it.time >= cutoff && (filter == null || it.level == filter) }
    }
    Column(Modifier.fillMaxSize()) {
        Heading(R.string.journal)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (listOf(null) + Level.entries).forEach { level ->
                FilterChip(filter == level, { filter = level }, { Text(stringResource(level?.label() ?: R.string.all)) })
            }
            TextButton(onClick = export) { Text(stringResource(R.string.export)) }
            TextButton(onClick = { confirm = true }, enabled = all.isNotEmpty()) { Text(stringResource(R.string.clear)) }
        }
        if (entries.isEmpty()) Text(stringResource(R.string.no_events))
        LazyColumn(Modifier.weight(1f)) {
            items(entries, key = { it.id }) { event ->
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Text(stringResource(R.string.event_header, stringResource(event.level.label()), stringResource(event.kind.label())),
                        style = MaterialTheme.typography.titleMedium)
                    Text(formatTime(event.time), style = MaterialTheme.typography.bodySmall)
                    event.reason?.let { Text(stringResource(it.label())) }
                    event.problem?.let { Text(stringResource(it.label())) }
                    event.planned?.let { Text(stringResource(R.string.planned, formatTime(it))) }
                    event.actual?.let { Text(stringResource(R.string.actual, formatTime(it))) }
                    event.delay?.let { Text(stringResource(R.string.lag, it)) }
                    event.load?.let { Text(stringResource(R.string.load_time, it)) }
                    event.online?.let { Text(stringResource(if (it) R.string.online else R.string.offline)) }
                    event.ready?.let { Text(stringResource(if (it) R.string.page_ready else R.string.page_loading)) }
                    event.visible?.let { Text(stringResource(if (it) R.string.page_visible else R.string.page_hidden)) }
                    event.webViewVisible?.let { Text(stringResource(if (it) R.string.webview_visible else R.string.webview_hidden)) }
                    event.focused?.let { Text(stringResource(if (it) R.string.page_focused else R.string.page_blurred)) }
                    event.poll?.let { Text(stringResource(it.label())) }
                    event.doze?.let { Text(stringResource(if (it) R.string.doze_on else R.string.doze_off)) }
                    event.powerSave?.let { Text(stringResource(if (it) R.string.save_on else R.string.save_off)) }
                    event.screenOn?.let { Text(stringResource(if (it) R.string.screen_on else R.string.screen_off)) }
                    event.locationAccess?.let { Text(stringResource(it.label())) }
                    event.alarmMode?.let { Text(stringResource(it.label())) }
                    event.wakeLockMs?.let { Text(stringResource(R.string.wake_time, it)) }
                    event.batteryPercent?.let { Text(stringResource(R.string.battery_percent, it)) }
                    event.loadResult?.let { Text(stringResource(it.label())) }
                }
                HorizontalDivider()
            }
        }
    }
    if (confirm) Confirm(R.string.confirm_clear, cancel = { confirm = false }) {
        confirm = false
        scope.launch { journal.clear() }
    }
}

@Composable
private fun SettingsScreen(service: WeatherService?, state: MonitorState, export: () -> Unit) {
    val context = LocalContext.current
    var confirm by rememberSaveable { mutableStateOf(false) }
    val settingsError = stringResource(R.string.system_settings_failed)
    fun systemSettings(action: String) {
        val intent = Intent(action, Uri.fromParts("package", context.packageName, null))
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(context, settingsError, Toast.LENGTH_SHORT).show()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Heading(R.string.settings)
        Text(stringResource(R.string.interval))
        Text(stringResource(R.string.background_info))
        OutlinedButton(onClick = {
            context.startActivity(Intent(ACTION_APP_NOTIFICATION_SETTINGS).putExtra(EXTRA_APP_PACKAGE, context.packageName))
        }) { Text(stringResource(R.string.notifications)) }
        if (Build.VERSION.SDK_INT >= 31) {
            OutlinedButton(onClick = { systemSettings(ACTION_REQUEST_SCHEDULE_EXACT_ALARM) }) {
                Text(stringResource(R.string.alarm_settings))
            }
        }
        OutlinedButton(onClick = { systemSettings(ACTION_APPLICATION_DETAILS_SETTINGS) }) {
            Text(stringResource(R.string.location_settings))
        }
        OutlinedButton(onClick = { service?.clearLocationChoices() }, enabled = service != null) {
            Text(stringResource(R.string.location_reset))
        }
        OutlinedButton(onClick = export) { Text(stringResource(R.string.export)) }
        OutlinedButton(enabled = service != null && !state.clearingSession, onClick = { confirm = true }) {
            Text(stringResource(R.string.clear_session))
        }
        Text(stringResource(R.string.version, BuildConfig.VERSION_NAME))
    }
    if (confirm) Confirm(R.string.confirm_session, cancel = { confirm = false }) {
        confirm = false
        service?.clearSession()
    }
}

@Composable
private fun Confirm(message: Int, cancel: () -> Unit, accept: () -> Unit) {
    AlertDialog(
        onDismissRequest = cancel,
        text = { Text(stringResource(message)) },
        confirmButton = { TextButton(onClick = accept) { Text(stringResource(R.string.confirm)) } },
        dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun formatTime(millis: Long): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))
