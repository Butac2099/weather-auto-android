package dev.weatherauto.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import java.net.URL
import java.time.Instant
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.math.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class Point(val lat: Double, val lon: Double) {
    fun valid() = lat in -90.0..90.0 && lon in -180.0..180.0

    fun metresTo(other: Point): Double {
        val a = sin(Math.toRadians(other.lat - lat) / 2).pow(2) +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) *
            sin(Math.toRadians(other.lon - lon) / 2).pow(2)
        return 12_742_000 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}

/** Only unambiguous observations, never a forecast checked against itself. */
internal object Metar {
    private val weather = mapOf(
        "слабый снег" to "-SN", "снег" to "SN", "сильный снег" to "+SN",
        "слабый дождь" to "-RA", "небольшой дождь" to "-RA", "дождь" to "RA",
        "сильный дождь" to "+RA", "морось" to "DZ", "туман" to "FG",
        "ясно" to "CLR", "пасмурно" to "OVC",
    )

    fun compare(page: CyclePage, device: Point, now: Instant, lines: Sequence<String>): Evidence {
        val site = page.point ?: return Evidence.UNKNOWN
        val expected = weather[page.condition] ?: return Evidence.UNKNOWN
        val temperature = page.temperature ?: return Evidence.UNKNOWN
        if (!device.valid() || !site.valid() || site.metresTo(device) > 2_000 ||
            temperature !in -90.0..60.0) return Evidence.UNKNOWN
        val rows = lines.iterator()
        val header = rows.asSequence().take(12).firstOrNull { it.startsWith("raw_text,station_id,") }
            ?.split(',') ?: return Evidence.UNKNOWN
        val fields = listOf("observation_time", "latitude", "longitude", "temp_c", "wx_string", "sky_cover")
            .map { header.indexOf(it) }
        if (fields.any { it < 0 }) return Evidence.UNKNOWN
        var match = false
        for (row in rows) {
            // Skip quoted or malformed reports instead of guessing column offsets.
            if ('"' in row) continue
            val cells = row.split(',')
            if (cells.size != header.size) continue
            val lat = cells[fields[1]].toDoubleOrNull() ?: continue
            val lon = cells[fields[2]].toDoubleOrNull() ?: continue
            if (abs(lat - device.lat) > 0.1) continue
            val station = Point(lat, lon)
            if (!station.valid() || station.metresTo(device) > 10_000 || station.metresTo(site) > 10_000) continue
            val observed = runCatching { Instant.parse(cells[fields[0]]) }.getOrNull() ?: continue
            if (observed > now || observed < now.minusSeconds(1_200)) continue
            val measured = cells[fields[3]].toDoubleOrNull() ?: return Evidence.UNKNOWN
            if (measured !in -90.0..60.0) return Evidence.UNKNOWN
            val actual = cells[fields[4]].ifEmpty {
                when (val cloud = cells[fields[5]]) {
                    "SKC", "CLR" -> "CLR"
                    "OVC" -> cloud
                    else -> return Evidence.UNKNOWN
                }
            }
            if (actual != expected || abs(measured - temperature) > 1.0) return Evidence.MISMATCH
            match = true
        }
        return if (match) Evidence.MATCH else Evidence.UNKNOWN
    }
}

internal class WeatherEvidence(private val context: Context) {
    private val manager get() = context.getSystemService(LocationManager::class.java)

    @SuppressLint("MissingPermission")
    private suspend fun position(): Point? {
        if (LocationAccess.read(context) == LocationAccess.NONE || !manager.isLocationEnabled) return null
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { manager.isProviderEnabled(it) }
        val cached = providers.mapNotNull { manager.getLastKnownLocation(it) }
            .sortedByDescending { it.elapsedRealtimeNanos }.firstNotNullOfOrNull { it.usablePoint() }
        if (cached != null || Build.VERSION.SDK_INT < 30) return cached
        val provider = providers.firstOrNull() ?: return null
        return withTimeoutOrNull(4_000) {
            suspendCancellableCoroutine { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                manager.getCurrentLocation(provider, signal, context.mainExecutor) {
                    continuation.resume(it?.usablePoint())
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun Location.usablePoint(): Point? {
        val mock = if (Build.VERSION.SDK_INT >= 31) isMock else isFromMockProvider
        if (mock || !hasAccuracy() || accuracy !in 0f..1_000f ||
            SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos !in 0L..120_000_000_000L) return null
        return Point(latitude, longitude).takeIf { it.valid() }
    }

    suspend fun check(page: CyclePage): Evidence {
        val site = page.point ?: return Evidence.UNKNOWN
        val device = position() ?: return Evidence.UNKNOWN
        if (!site.valid() || site.metresTo(device) > 2_000) return Evidence.UNKNOWN
        return withContext(Dispatchers.IO) {
            // Bulk station observations. No device position, account or page data in the request.
            val connection = URL("https://aviationweather.gov/data/cache/metars.cache.csv.gz")
                .openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 3_000
                connection.readTimeout = 4_000
                connection.setRequestProperty("User-Agent", "WeatherAuto/" + BuildConfig.VERSION_NAME)
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (connection.responseCode != 200) return@withContext Evidence.UNKNOWN
                GZIPInputStream(connection.inputStream).bufferedReader().use { reader ->
                    val started = SystemClock.elapsedRealtime()
                    val rows = reader.lineSequence().onEach {
                        ensureActive()
                        if (SystemClock.elapsedRealtime() - started > 6_000) throw java.io.IOException()
                    }
                    Metar.compare(page, device, Instant.now(), rows)
                }
            } catch (_: java.io.IOException) {
                Evidence.UNKNOWN
            } finally {
                connection.disconnect()
            }
        }
    }
}
