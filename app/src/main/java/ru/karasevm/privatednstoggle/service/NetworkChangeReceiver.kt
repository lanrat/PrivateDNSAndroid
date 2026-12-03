package ru.karasevm.privatednstoggle.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.karasevm.privatednstoggle.app
import ru.karasevm.privatednstoggle.ui.showSwitchedBackToast

/**
 * Applies the Wi-Fi rule (see [ru.karasevm.privatednstoggle.dns.DnsController.reconcile]) when
 * [ru.karasevm.privatednstoggle.dns.AndroidNetworkWatcher] reports that the network may have
 * changed.
 */
class NetworkChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(TAG, "onReceive: $action")
        if (action != ACTION_RECHECK && action !in NETWORK_ACTIONS) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (action in NETWORK_ACTIONS) context.app.networkWatcher.noteDelivered(action, intent.data)
                // Also arms the watcher again
                context.app.dnsController.reconcile()?.let { context.showSwitchedBackToast(it) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "NetworkChangeReceiver"

        /** A Wi-Fi network came into use */
        const val ACTION_WIFI_AVAILABLE = "ru.karasevm.privatednstoggle.action.WIFI_AVAILABLE"

        /** Mobile data came into use */
        const val ACTION_CELLULAR_AVAILABLE = "ru.karasevm.privatednstoggle.action.CELLULAR_AVAILABLE"

        /** The periodic check while Private DNS is held off */
        const val ACTION_RECHECK = "ru.karasevm.privatednstoggle.action.NETWORK_RECHECK"

        val NETWORK_ACTIONS = listOf(ACTION_WIFI_AVAILABLE, ACTION_CELLULAR_AVAILABLE)

        /**
         * Scheme of the data of the network actions' intents: the number of the request,
         * which makes every request's intent different from the ones before it
         */
        const val REQUEST_SCHEME = "privatednstoggle-request"
    }
}
