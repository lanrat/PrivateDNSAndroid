package ru.karasevm.privatednstoggle.dns

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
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
 *    mobile data, each only for a network that is in use (see [NET_CAPABILITY_FOREGROUND]).
 *    A request that is already satisfied is delivered right away, so after every check only
 *    the request for the kind of network the device is *not* using is armed: on Wi-Fi the one
 *    for mobile data, which is delivered when mobile data takes over.
 *  - While Private DNS is held off, a repeating alarm that checks again about every 15
 *    minutes while the device is awake, for what the requests miss, e.g. going from one Wi-Fi
 *    network straight to another.
 *
 * A request is used up when it is delivered: a few seconds later Android releases whatever
 * request is registered with an equal intent. So every request gets an intent of its own, with
 * a running number as its data, or a request armed again within those seconds would be lost.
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

    /** The number of the last request per action, kept to release it after a restart */
    private val numbers = this.context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    // Unknown after a process start: null
    private var watching: Boolean? = null
    private var rechecking: Boolean? = null

    /** Actions whose last request this process armed and hasn't seen delivered */
    private val armed = mutableSetOf<String>()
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
                release(action, numbers.getLong(action, 0L))
                armed -= action
            }
        }
        setRecheck(watching && holding)
    }

    /**
     * Records that the request with the intent [action] and [data] was delivered. A request
     * that keeps being delivered right after it is armed (the device has a network of that
     * kind in use after all) is left alone for a while, instead of waking the app in a loop.
     */
    @Synchronized
    fun noteDelivered(action: String, data: Uri?) {
        delivered++
        // Used up. Its intent is cancelled when the next request for this action is armed.
        val number = data?.schemeSpecificPart?.toLongOrNull()
        if (number == numbers.getLong(action, 0L)) armed -= action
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

    // NET_CAPABILITY_FOREGROUND is not in the public SDK's list of capabilities
    @SuppressLint("WrongConstant")
    private fun arm(action: String, transport: Int, inUse: Boolean) {
        // A request for the kind of network in use would be delivered right away. One armed
        // earlier is left in place, as is one this process armed that wasn't delivered yet.
        if (inUse || action in armed) return
        val delivery = deliveries[action]
        if (delivery != null && delivery.rapid >= MAX_RAPID && elapsed() - delivery.last < BACKOFF_MS) {
            Log.w(TAG, "arm: $action keeps being delivered, leaving it for now")
            return
        }
        val previous = numbers.getLong(action, 0L)
        val number = previous + 1
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NET_CAPABILITY_FOREGROUND)
            .build()
        try {
            connectivityManager.registerNetworkCallback(request, requestIntent(action, number))
        } catch (e: RuntimeException) {
            Log.w(TAG, "arm: could not register $action", e)
            return
        }
        numbers.edit { putLong(action, number) }
        armed += action
        release(action, previous)
    }

    /** Releases the request with this number, if there still is one, and its intent */
    private fun release(action: String, number: Long) {
        if (number <= 0L) return
        val intent = existingIntent(action, number) ?: return
        runCatching { connectivityManager.unregisterNetworkCallback(intent) }
        intent.cancel()
    }

    private fun setRecheck(wanted: Boolean) {
        if (rechecking == wanted) return
        rechecking = wanted
        val intent = PendingIntent.getBroadcast(
            context,
            0,
            receiverIntent(NetworkChangeReceiver.ACTION_RECHECK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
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
    // the intents can be immutable
    private fun requestIntent(action: String, number: Long): PendingIntent = PendingIntent.getBroadcast(
        context, 0, numberedIntent(action, number), PendingIntent.FLAG_IMMUTABLE
    )

    /** The intent of the request with this number, null if it doesn't exist (any more) */
    private fun existingIntent(action: String, number: Long): PendingIntent? = PendingIntent.getBroadcast(
        context, 0, numberedIntent(action, number), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
    )

    private fun numberedIntent(action: String, number: Long) =
        receiverIntent(action).setData(Uri.fromParts(NetworkChangeReceiver.REQUEST_SCHEME, number.toString(), null))

    private fun receiverIntent(action: String) =
        Intent(context, NetworkChangeReceiver::class.java).setAction(action)

    companion object {
        private const val TAG = "NetworkWatcher"

        /**
         * NetworkCapabilities.NET_CAPABILITY_FOREGROUND, a system constant since Android 8:
         * the network is in use, rather than only kept connected in the background like
         * mobile data usually is while the device is on Wi-Fi. Android adds it to the
         * requests apps register with a callback, but not to those with a PendingIntent.
         */
        private const val NET_CAPABILITY_FOREGROUND = 19

        // Excluded from backups in res/xml/backup_rules.xml and data_extraction_rules.xml
        private const val STATE_PREFS = "network_watch_state"

        /** Deliveries closer together than this count as "right after arming" */
        private const val RAPID_MS = 10_000L
        private const val MAX_RAPID = 3
        private const val BACKOFF_MS = 10 * 60_000L
    }
}
