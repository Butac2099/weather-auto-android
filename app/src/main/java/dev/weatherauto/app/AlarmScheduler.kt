package dev.weatherauto.app

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.UUID

internal enum class AlarmMode { IMMEDIATE, EXACT, INEXACT, FAILED }

internal data class ScheduledCheck(val id: String, val deadline: Deadline, val mode: AlarmMode)

internal class CheckGate {
    private var expected: ScheduledCheck? = null

    fun arm(check: ScheduledCheck) {
        expected = check
    }

    fun consume(id: String?, elapsed: Long): ScheduledCheck? {
        val check = expected ?: return null
        if (id != check.id || elapsed < check.deadline.elapsed) return null
        expected = null
        return check
    }

    fun cancel() {
        expected = null
    }
}

internal class AlarmScheduler(
    private val context: Context,
    private val onDue: (ScheduledCheck) -> Unit,
) : AutoCloseable {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private var alarm: PendingIntent? = null
    private val gate = CheckGate()
    private val action = "${context.packageName}.CHECK_ALARM"
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != action) return
            val check = gate.consume(intent.identifier, SystemClock.elapsedRealtime()) ?: return
            alarm = null
            onDue(check)
        }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    @SuppressLint("ScheduleExactAlarm")
    fun schedule(deadline: Deadline): AlarmMode {
        cancel()
        val id = UUID.randomUUID().toString()
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName).setIdentifier(id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        val mode = try {
            if (canScheduleExact(context)) {
                try {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline.elapsed, pending)
                    AlarmMode.EXACT
                } catch (_: SecurityException) {
                    setInexact(deadline, pending)
                }
            } else {
                setInexact(deadline, pending)
            }
        } catch (_: RuntimeException) {
            pending.cancel()
            return AlarmMode.FAILED
        }
        alarm = pending
        gate.arm(ScheduledCheck(id, deadline, mode))
        return mode
    }

    private fun setInexact(deadline: Deadline, pending: PendingIntent): AlarmMode {
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline.elapsed, pending)
        return AlarmMode.INEXACT
    }

    fun cancel() {
        gate.cancel()
        alarm?.let {
            alarms.cancel(it)
            it.cancel()
        }
        alarm = null
    }

    override fun close() {
        cancel()
        context.unregisterReceiver(receiver)
    }

    companion object {
        fun canScheduleExact(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }
}

internal class CheckWakeLock(power: PowerManager, packageName: String) {
    private val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:scheduled-check")
        .apply { setReferenceCounted(false) }
    private var acquiredAt: Long? = null
    val isHeld: Boolean get() = lock.isHeld

    fun acquire(): Boolean {
        check(acquiredAt == null)
        return try {
            lock.acquire(MAX_MS)
            acquiredAt = SystemClock.elapsedRealtime()
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun release(): Long? {
        val start = acquiredAt ?: return null
        acquiredAt = null
        // The platform does not report when its timeout released an expired lock.
        if (!lock.isHeld) return null
        lock.release()
        return (SystemClock.elapsedRealtime() - start).coerceAtLeast(0)
    }

    private companion object {
        const val MAX_MS = 60_000L
    }
}
