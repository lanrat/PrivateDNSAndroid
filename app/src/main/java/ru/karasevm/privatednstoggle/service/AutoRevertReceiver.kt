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
 * Carries out the pending switch-back (see [ru.karasevm.privatednstoggle.dns.DnsController.reconcile])
 * when its alarm fires, and after a reboot or app update, which clear alarms and network
 * requests, restores the alarm and what watches the network for the Wi-Fi rule.
 */
class AutoRevertReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "onReceive: ${intent.action}")
        val action = intent.action
        if (action != ACTION_REVERT &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Checks the deadline, so an outdated alarm just re-arms the current one
                context.app.dnsController.reconcile()?.let { context.showSwitchedBackToast(it) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AutoRevertReceiver"
        const val ACTION_REVERT = "ru.karasevm.privatednstoggle.action.AUTO_REVERT"
    }
}
