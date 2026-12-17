package dev.weatherauto.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.webkit.GeolocationPermissions
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class LocationAccess {
    NONE, APPROXIMATE, PRECISE;

    companion object {
        fun read(context: Context): LocationAccess = when {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED -> PRECISE
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED -> APPROXIMATE
            else -> NONE
        }
    }
}

internal data class LocationRequest(val id: String, val origin: String, val askWebsiteConsent: Boolean)

internal class BrowserLocation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val document: () -> String?,
    private val onDecision: (Boolean) -> Unit = {},
    private val access: () -> LocationAccess = { LocationAccess.read(context) },
) {
    private data class Pending(val id: String, val rawOrigin: String, val origin: String, val callback: GeolocationPermissions.Callback)

    private val display = MutableStateFlow<LocationRequest?>(null)
    val prompt = display.asStateFlow()
    private var visible = false
    private var scheduledOrigin: String? = null

    fun scheduled(origin: String?) {
        scheduledOrigin = origin
        if (!visible && origin == null) cancel()
    }
    private var pending: Pending? = null

    fun visible(value: Boolean) {
        visible = value
        if (!value && (scheduledOrigin == null || display.value != null)) cancel()
    }

    fun request(origin: String, callback: GeolocationPermissions.Callback) {
        val allowed = Website.weatherOrigin(origin, document())
        if (allowed == null || (!visible && allowed != scheduledOrigin) || pending != null) {
            callback.invoke(origin, false, false)
            return
        }
        val request = Pending(UUID.randomUUID().toString(), origin, allowed, callback)
        pending = request
        scope.launch {
            val consent = try {
                settings.locationDecision(allowed)
            } catch (_: java.io.IOException) {
                if (pending === request) finish(false)
                return@launch
            }
            if (pending !== request) return@launch
            when {
                consent == false -> finish(false)
                consent == true && access() != LocationAccess.NONE -> finish(true)
                !visible -> finish(false)
                else -> display.value = LocationRequest(request.id, allowed, consent == null)
            }
        }
    }

    fun decide(id: String, allow: Boolean, requestSystemPermission: () -> Unit) {
        val request = pending?.takeIf { it.id == id } ?: return
        val showing = display.value ?: return
        display.value = null
        scope.launch {
            if (showing.askWebsiteConsent) {
                try {
                    settings.setLocationDecision(request.origin, allow)
                } catch (_: java.io.IOException) {
                    if (pending === request) finish(false)
                    return@launch
                }
            }
            if (pending !== request) return@launch
            when {
                !allow -> finish(false)
                access() != LocationAccess.NONE -> finish(true)
                else -> requestSystemPermission()
            }
        }
    }

    fun systemPermissionResult(id: String) {
        if (pending?.id == id) finish(access() != LocationAccess.NONE)
    }

    fun cancel() = finish(false)

    private fun finish(allow: Boolean) {
        val request = pending ?: return
        pending = null
        display.value = null
        val valid = (visible || scheduledOrigin == request.origin) && Website.weatherOrigin(request.rawOrigin, document()) == request.origin
        onDecision(allow && valid)
        request.callback.invoke(request.rawOrigin, allow && valid, false)
    }
}
