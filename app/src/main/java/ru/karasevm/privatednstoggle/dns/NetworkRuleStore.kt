package ru.karasevm.privatednstoggle.dns

import android.content.Context
import androidx.core.content.edit
import ru.karasevm.privatednstoggle.util.NetworkRule

/**
 * Keeps what the Wi-Fi rule remembers ([NetworkRule.State]) across process death and reboots.
 * An interface so [DnsController] can be tested with a fake. Not thread-safe, [DnsController]
 * serializes calls.
 */
interface NetworkRuleStore {
    fun read(): NetworkRule.State
    fun write(state: NetworkRule.State)
}

/**
 * [NetworkRuleStore] in its own preferences file, which is excluded from backups: what is held
 * off on this device's current network means nothing on another device.
 */
class PrefsNetworkRuleStore(context: Context) : NetworkRuleStore {
    private val prefs = context.applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    override fun read() = NetworkRule.State(
        heldProvider = prefs.getString(KEY_HELD_PROVIDER, null)?.ifEmpty { null },
        heldMode = prefs.getString(KEY_HELD_MODE, null),
        overrideSsid = prefs.getString(KEY_OVERRIDE_SSID, null),
    )

    override fun write(state: NetworkRule.State) = prefs.edit {
        putOrRemove(KEY_HELD_PROVIDER, state.heldProvider)
        putOrRemove(KEY_HELD_MODE, state.heldMode)
        putOrRemove(KEY_OVERRIDE_SSID, state.overrideSsid)
    }

    private fun android.content.SharedPreferences.Editor.putOrRemove(key: String, value: String?) {
        if (value == null) remove(key) else putString(key, value)
    }

    companion object {
        // Excluded from backups in res/xml/backup_rules.xml and data_extraction_rules.xml
        const val STATE_PREFS = "network_rule_state"
        private const val KEY_HELD_PROVIDER = "held_provider"
        private const val KEY_HELD_MODE = "held_mode"
        private const val KEY_OVERRIDE_SSID = "override_ssid"
    }
}
