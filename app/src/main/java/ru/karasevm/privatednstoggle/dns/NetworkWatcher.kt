package ru.karasevm.privatednstoggle.dns

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import ru.karasevm.privatednstoggle.service.NetworkChangeReceiver

/**
 * Gets the app woken when the network may have changed, so the Wi-Fi rule can be applied
 * while the app isn't running. An interface so [DnsController] can be tested with a fake.
 */
fun interface NetworkWatcher {
    /**
     * Called after every check of the rule.
     *
     * @param watching whether the rule is in use; false stops everything
     * @param holding whether Private DNS is held off right now, where missing that the
     * network was left matters most
     */
    fun update(watching: Boolean, holding: Boolean)
}

/**
 * Watches without a running service or a notification, with what Android offers for that:
 *
 *  - Two network requests with a PendingIntent, which Android delivers to
 *    [NetworkChangeReceiver] even when the app's process is gone: one for Wi-Fi, one for
 *    mobile data. Such a request is used up when it is delivered, and one that is already
 *    satisfied is delivered right away, so after every check only the request for the kind of
 *    network the device is *not* using is armed. Apps only see networks that are in use, so
 *    the mobile data request is delivered when mobile data takes over from Wi-Fi.
 *  - While Private DNS is held off, a repeating alarm that checks again about every 15
 *    minutes while the device is awake, for what the requests miss, e.g. going from one Wi-Fi
 *    network straight to another.
 *
 * The requests are lost on a reboot; the boot receiver's check arms them again. So does
 * opening the app or the quick settings.
 */
class AndroidNetworkWatcher(
    context: Context,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) : NetworkWatcher {
    private val context = context.applicationContext
    private val connectivityManager = this.context.getSystemService(ConnectivityManager::class.java)
    private val alarmManager = this.context.getSystemService(AlarmManager::class.java)

    // Unknown after a process start: null
    private var watching: Boolean? = null
    private var rechecking: Boolean? = null
    private val deliveries = mutableMapOf<String, Delivery>()

    /** How many requests were delivered since the process started, for tests */
    @Volatile
    var delivered = 0
        private set

    private class Delivery(var last: Long, var rapid: Int)

    @Synchronized
    override fun update(watching: Boolean, holding: Boolean) {
        if (watching) {
            this.watching = true
            armRequests()
        } else if (this.watching != false) {
            this.watching = false
            for (action in NetworkChangeReceiver.NETWORK_ACTIONS) {
                runCatching { connectivityManager.unregisterNetworkCallback(intent(action)) }
            }
        }
        setRecheck(watching && holding)
    }

    /**
     * Records that the request for [action] was delivered. A request that keeps being
     * delivered right after it is armed (the device has a network of that kind in use after
     * all) is left alone for a while, instead of waking the app in a loop.
     */
    @Synchronized
    fun noteDelivered(action: String) {
        delivered++
        val now = elapsed()
        val delivery = deliveries.getOrPut(action) { Delivery(now - RAPID_MS, 0) }
        delivery.rapid = if (now - delivery.last < RAPID_MS) delivery.rapid + 1 else 0
        delivery.last = now
    }

    private fun armRequests() {
        val active = runCatching {
            connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        }.getOrNull()
        arm(
            NetworkChangeReceiver.ACTION_WIFI_AVAILABLE,
            NetworkCapabilities.TRANSPORT_WIFI,
            inUse = active?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        )
        arm(
            NetworkChangeReceiver.ACTION_CELLULAR_AVAILABLE,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            inUse = active?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        )
    }

    private fun arm(action: String, transport: Int, inUse: Boolean) {
        // A request for the kind of network in use would be delivered right away. One armed
        // earlier is left in place.
        if (inUse) return
        val delivery = deliveries[action]
        if (delivery != null && delivery.rapid >= MAX_RAPID && elapsed() - delivery.last < BACKOFF_MS) {
            Log.w(TAG, "arm: $action keeps being delivered, leaving it for now")
            return
        }
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        // Replaces the request armed before with the same intent
        runCatching { connectivityManager.registerNetworkCallback(request, intent(action)) }
            .onFailure { Log.w(TAG, "arm: could not register $action", it) }
    }

    private fun setRecheck(wanted: Boolean) {
        if (rechecking == wanted) return
        rechecking = wanted
        val intent = intent(NetworkChangeReceiver.ACTION_RECHECK)
        if (wanted) {
            // Not a wakeup alarm: while the device sleeps it waits until it is awake anyway
            alarmManager.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME,
                elapsed() + AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                AlarmManager.INTERVAL_FIFTEEN_MINUTES,
                intent
            )
        } else {
            alarmManager.cancel(intent)
        }
    }

    // The system adds the network to the intent it delivers, which is not needed here, so
    // the intent can be immutable
    private fun intent(action: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, NetworkChangeReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private companion object {
        const val TAG = "NetworkWatcher"

        /** Deliveries closer together than this count as "right after arming" */
        const val RAPID_MS = 10_000L
        const val MAX_RAPID = 3
        const val BACKOFF_MS = 10 * 60_000L
    }
}
