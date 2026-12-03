package ru.karasevm.privatednstoggle.dns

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
 *  - A network the device just stopped using still counts as in use for about half a minute.
 *    A request that can't be armed for that reason is tried again by an alarm.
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

    /** When the alarm that tries arming again is due (elapsed time), null if none is set */
    private var retryAt: Long? = null
    private var retries = 0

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
            setRetry(false)
        }
        setRecheck(watching && holding)
    }

    /** Whether the request for [action] is armed and wasn't delivered yet, for tests */
    @Synchronized
    fun isArmed(action: String) = action in armed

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
        var retry = false
        for ((action, transport) in REQUESTS) {
            // One this process armed that wasn't delivered yet is left in place
            if (action in armed) continue
            if (inUse(transport)) {
                // Would be delivered right away. If it is the kind of network the device is
                // on, the request isn't needed now. Otherwise the network was in use until a
                // moment ago, or another app keeps it in use: try again later.
                if (active?.hasTransport(transport) != true) retry = true
                continue
            }
            val delivery = deliveries[action]
            if (delivery != null && delivery.rapid >= MAX_RAPID && elapsed() - delivery.last < BACKOFF_MS) {
                Log.w(TAG, "arm: $action keeps being delivered, leaving it for now")
                retry = true
                continue
            }
            arm(action, transport)
        }
        setRetry(retry)
    }

    /** Whether a network that the request for [transport] would match is in use right now */
    private fun inUse(transport: Int): Boolean = runCatching {
        // Deprecated in favour of callbacks, which can't be asked at a given moment
        @Suppress("DEPRECATION")
        connectivityManager.allNetworks.any { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network)
            capabilities != null && capabilities.hasTransport(transport) &&
                REQUIRED.all { capabilities.hasCapability(it) }
        }
    }.getOrDefault(false)

    private fun request(transport: Int): NetworkRequest {
        val builder = NetworkRequest.Builder().addTransportType(transport)
        // The builder already asks for all but the first two of these
        REQUIRED.forEach { builder.addCapability(it) }
        return builder.build()
    }

    private fun arm(action: String, transport: Int) {
        val previous = numbers.getLong(action, 0L)
        val number = previous + 1
        try {
            connectivityManager.registerNetworkCallback(request(transport), requestIntent(action, number))
        } catch (e: RuntimeException) {
            Log.w(TAG, "arm: could not register $action", e)
            return
        }
        numbers.edit { putLong(action, number) }
        armed += action
        release(action, previous)
    }

    /**
     * Sets or cancels the alarm that tries to arm the requests again: soon the first time, as
     * a network usually only counts as in use for half a minute longer, then at long intervals.
     */
    private fun setRetry(wanted: Boolean) {
        val intent = PendingIntent.getBroadcast(
            context,
            REQUEST_RETRY,
            receiverIntent(NetworkChangeReceiver.ACTION_RECHECK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        if (!wanted) {
            if (retryAt != null) alarmManager.cancel(intent)
            retryAt = null
            retries = 0
            return
        }
        val now = elapsed()
        val pendingAt = retryAt
        if (pendingAt != null && now < pendingAt) return
        val first = retries == 0
        retries++
        val at = now + if (first) FIRST_RETRY_MS else AlarmManager.INTERVAL_FIFTEEN_MINUTES
        retryAt = at
        // The first one may wake the device: leaving right after arriving should be noticed.
        // Android may deliver either several minutes late.
        alarmManager.setWindow(
            if (first) AlarmManager.ELAPSED_REALTIME_WAKEUP else AlarmManager.ELAPSED_REALTIME,
            at,
            RETRY_WINDOW_MS,
            intent
        )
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
            REQUEST_RECHECK,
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

        /** What a network must have to satisfy a request */
        private val REQUIRED = listOf(
            NET_CAPABILITY_FOREGROUND,
            NetworkCapabilities.NET_CAPABILITY_INTERNET,
            NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED,
            NetworkCapabilities.NET_CAPABILITY_TRUSTED,
            NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
        )

        /** The requests: the action each is delivered with and the kind of network it is for */
        private val REQUESTS = listOf(
            NetworkChangeReceiver.ACTION_WIFI_AVAILABLE to NetworkCapabilities.TRANSPORT_WIFI,
            NetworkChangeReceiver.ACTION_CELLULAR_AVAILABLE to NetworkCapabilities.TRANSPORT_CELLULAR,
        )

        // Excluded from backups in res/xml/backup_rules.xml and data_extraction_rules.xml
        private const val STATE_PREFS = "network_watch_state"

        // Request codes of the two alarms, which share the receiver and the action
        private const val REQUEST_RECHECK = 0
        private const val REQUEST_RETRY = 1

        /** A little longer than a network counts as in use after the device stopped using it */
        private const val FIRST_RETRY_MS = 40_000L
        private const val RETRY_WINDOW_MS = 60_000L

        /** Deliveries closer together than this count as "right after arming" */
        private const val RAPID_MS = 10_000L
        private const val MAX_RAPID = 3
        private const val BACKOFF_MS = 10 * 60_000L
    }
}
