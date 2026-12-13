package dev.weatherauto.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.PowerManager
import android.view.Display

internal enum class LoadResult { SUCCESS, ERROR, TIMEOUT, PROTECTED, CANCELLED, NO_WAKE_LOCK }

internal data class DeviceState(
    val doze: Boolean,
    val powerSave: Boolean,
    val screenOn: Boolean,
    val location: LocationAccess,
    val batteryPercent: Int?,
) {
    companion object {
        fun read(context: Context): DeviceState {
            val power = context.getSystemService(PowerManager::class.java)
            val battery = context.getSystemService(BatteryManager::class.java)
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val screenOn = display?.state?.let { it == Display.STATE_ON || it == Display.STATE_ON_SUSPEND }
                ?: power.isInteractive
            return DeviceState(
                power.isDeviceIdleMode, power.isPowerSaveMode, screenOn,
                LocationAccess.read(context),
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 },
            )
        }
    }
}

internal fun JournalEvent.withDevice(device: DeviceState, mode: AlarmMode) = copy(
    doze = device.doze,
    powerSave = device.powerSave,
    screenOn = device.screenOn,
    locationAccess = device.location,
    batteryPercent = device.batteryPercent,
    alarmMode = mode,
)
