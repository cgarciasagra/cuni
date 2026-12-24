package com.memoriaos.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.memoriaos.core.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest

/**
 * Señales de contexto SIN GPS: batería, ahorro de energía, térmica y Wi-Fi.
 * "Casa" = SSID cuyo hash coincide con el marcado por el usuario (el SSID nunca se guarda en claro).
 * Leer SSID exige ACCESS_FINE_LOCATION + ubicación del sistema activa; sin eso se usa el toggle manual.
 */
class ContextSignals(private val ctx: Context, private val settings: AppSettings) {
    private val _snapshot = MutableStateFlow(ContextSnapshot())
    val snapshot: StateFlow<ContextSnapshot> = _snapshot

    private val pm = ctx.getSystemService(PowerManager::class.java)
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private var started = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = onBattery(i)
    }
    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { _snapshot.update { it.copy(powerSaveMode = pm.isPowerSaveMode) } }
    }
    private val thermalListener = PowerManager.OnThermalStatusChangedListener { st ->
        _snapshot.update { it.copy(thermalStatus = st) }
    }

    private val netCallback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= 31) object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onCaps(caps)
            override fun onLost(network: Network) = onNetLost()
        } else object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onCaps(caps)
            override fun onLost(network: Network) = onNetLost()
        }

    fun start() {
        if (started) return
        started = true
        ContextCompat.registerReceiver(ctx, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
            ?.let(::onBattery)
        ContextCompat.registerReceiver(ctx, powerSaveReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        pm.addThermalStatusListener(ContextCompat.getMainExecutor(ctx), thermalListener)
        cm.registerDefaultNetworkCallback(netCallback)
        _snapshot.update {
            it.copy(powerSaveMode = pm.isPowerSaveMode, thermalStatus = pm.currentThermalStatus, atHome = settings.manualAtHome)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { ctx.unregisterReceiver(batteryReceiver) }
        runCatching { ctx.unregisterReceiver(powerSaveReceiver) }
        runCatching { pm.removeThermalStatusListener(thermalListener) }
        runCatching { cm.unregisterNetworkCallback(netCallback) }
    }

    fun setPrivate(on: Boolean) = _snapshot.update { it.copy(privateRequested = on) }
    fun setConversationActive(on: Boolean) = _snapshot.update { it.copy(conversationActive = on) }

    private fun onBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else 100
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        _snapshot.update { it.copy(batteryPct = pct, charging = charging) }
    }

    private fun onCaps(caps: NetworkCapabilities) {
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val hash = currentSsid(caps)?.let(::hashSsid)
                if (hash == null) {
                    _snapshot.update { it.copy(atHome = settings.manualAtHome, locationBucket = "wifi") }
                } else {
                    settings.lastSeenWifiHash = hash
                    val home = hash == settings.homeWifiHash
                    _snapshot.update { it.copy(atHome = home, locationBucket = if (home) "home" else "wifi:$hash") }
                }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                _snapshot.update { it.copy(atHome = settings.manualAtHome ?: false, locationBucket = "mobile") }
        }
    }

    private fun onNetLost() = _snapshot.update { it.copy(atHome = settings.manualAtHome, locationBucket = "offline") }

    @Suppress("DEPRECATION")
    private fun currentSsid(caps: NetworkCapabilities): String? {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val raw = if (Build.VERSION.SDK_INT >= 31) (caps.transportInfo as? WifiInfo)?.ssid
        else ctx.getSystemService(WifiManager::class.java).connectionInfo?.ssid
        val ssid = raw?.trim('"')
        return if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") null else ssid
    }

    companion object {
        fun hashSsid(ssid: String): String =
            MessageDigest.getInstance("SHA-256").digest(ssid.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
    }
}
