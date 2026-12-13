package dev.weatherauto.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal fun Deadline.remainingSeconds() = ((elapsed - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)

class TimerWidget : WeatherWidget()
class SummaryWidget : WeatherWidget()

open class WeatherWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        (context.applicationContext as WeatherApplication).widgets.update { pending.finish() }
    }
}

internal class WeatherWidgets(private val app: WeatherApplication) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var deadline: Deadline? = null
    private var running = false
    private var revision = 0

    fun schedule(active: Boolean, next: Deadline?) {
        running = active
        deadline = next
        update()
    }

    fun update(finished: () -> Unit = {}) {
        val request = ++revision
        scope.launch {
            try {
                val manager = AppWidgetManager.getInstance(app)
                val small = manager.getAppWidgetIds(ComponentName(app, TimerWidget::class.java))
                val large = manager.getAppWidgetIds(ComponentName(app, SummaryWidget::class.java))
                if (small.isEmpty() && large.isEmpty()) return@launch
                val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val counts = app.journal.counts(midnight).first()
                val reason = app.settings.stopReason.first()
                if (request != revision) return@launch
                val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                fun render(ids: IntArray, expanded: Boolean) {
                    if (ids.isEmpty()) return
                    val views = RemoteViews(app.packageName, R.layout.widget)
                    val next = deadline
                    val label = when {
                        running -> R.string.monitor_running
                        reason != null && reason != StopReason.USER -> reason.label()
                        else -> R.string.monitor_off
                    }
                    views.setOnClickPendingIntent(R.id.widget_body, open)
                    views.setTextViewText(R.id.widget_status, app.getString(label))
                    views.setViewVisibility(R.id.widget_timer, if (next != null) View.VISIBLE else View.GONE)
                    views.setChronometerCountDown(R.id.widget_timer, true)
                    views.setChronometer(R.id.widget_timer, next?.elapsed ?: 0L, null, next != null)
                    views.setViewVisibility(R.id.widget_stats, if (expanded) View.VISIBLE else View.GONE)
                    val summary = app.getString(R.string.widget_counts,
                        counts.checks, counts.polls, counts.confirmations, counts.errors)
                    val lastCheck = counts.lastCheck?.let {
                        val time = android.text.format.DateFormat.getTimeFormat(app).format(java.util.Date(it))
                        app.getString(R.string.last_check, time)
                    }
                    views.setTextViewText(R.id.widget_stats, listOfNotNull(summary, lastCheck).joinToString("\n"))
                    manager.updateAppWidget(ids, views)
                }
                render(small, false)
                render(large, true)
            } finally {
                finished()
            }
        }
    }
}
