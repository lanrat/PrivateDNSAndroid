package ru.karasevm.privatednstoggle.dns

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import ru.karasevm.privatednstoggle.util.WifiNames

/**
 * Tells which Wi-Fi network the device is on. An interface so [DnsController] can be tested
 * with a fake.
 */
fun interface WifiNetworkSource {
    /**
     * The name (SSID) of the Wi-Fi network the device is using, null when Wi-Fi is not the
     * active network or when the name can't be read (missing permission, Location turned off).
     */
    fun currentSsid(): String?
}

/**
 * [WifiNetworkSource] backed by WifiManager. Android treats the network name as location data:
 * reading it needs the precise location permission, also in the background as the app mostly
 * isn't open when the network changes, and Location to be turned on.
 */
class AndroidWifiNetworkSource(context: Context) : WifiNetworkSource {
    private val context = context.applicationContext
    private val wifiManager = this.context.getSystemService(WifiManager::class.java)
    private val connectivityManager = this.context.getSystemService(ConnectivityManager::class.java)
    private val locationManager = this.context.getSystemService(LocationManager::class.java)

    /** Whether the app may read the network name while it is open */
    fun hasForegroundPermission() = granted(Manifest.permission.ACCESS_FINE_LOCATION)

    /** Whether the app may read the network name at any time, which the rule needs */
    fun hasPermission() = hasForegroundPermission() &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    /** Whether Location is turned on; without it Android hides the network name */
    fun isLocationEnabled() = runCatching { locationManager.isLocationEnabled }.getOrDefault(false)

    // The permission is checked in hasForegroundPermission(), which lint doesn't see
    @SuppressLint("MissingPermission")
    override fun currentSsid(): String? {
        if (!hasForegroundPermission()) return null
        return try {
            // Still connected to Wi-Fi but using mobile data (e.g. the Wi-Fi lost its internet
            // access) is not being on that network: DNS goes through mobile data then
            val active = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            if (active?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) return null
            // Deprecated in favour of network callbacks, which can't be asked at a given
            // moment; Android keeps it working for this use.
            @Suppress("DEPRECATION")
            val info = wifiManager.connectionInfo ?: return null
            if (info.supplicantState != SupplicantState.COMPLETED) return null
            WifiNames.fromWifiInfo(info.ssid)
        } catch (e: RuntimeException) {
            Log.w(TAG, "currentSsid: could not read the Wi-Fi name", e)
            null
        }
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "WifiNetworkSource"
    }
}
