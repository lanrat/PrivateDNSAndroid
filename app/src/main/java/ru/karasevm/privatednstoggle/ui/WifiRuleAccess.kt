package ru.karasevm.privatednstoggle.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import ru.karasevm.privatednstoggle.R
import ru.karasevm.privatednstoggle.app

/** What keeps the Wi-Fi rule from reading the name of the Wi-Fi network */
enum class WifiRuleProblem {
    /** The location permission is missing, or only granted while the app is in use */
    PERMISSION,

    /** Location is turned off */
    LOCATION,
}

/**
 * Tells the user when "turn off on chosen Wi-Fi networks" is on but can't work, and where to
 * fix it. Without the network's name every network counts as not listed, so the option then
 * silently does nothing; see [ru.karasevm.privatednstoggle.dns.AndroidWifiNetworkSource].
 */
object WifiRuleAccess {
    private const val TAG = "WifiRuleAccess"

    /** "Allow all the time" is a choice of its own from Android 10 */
    private val hasBackgroundChoice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** What is missing while the option is on; null if nothing is, or the option is off */
    fun problem(context: Context): WifiRuleProblem? {
        val app = context.app
        return when {
            !app.preferences.wifiRuleEnabled -> null
            !app.wifiNetworkSource.hasPermission() -> WifiRuleProblem.PERMISSION
            !app.wifiNetworkSource.isLocationEnabled() -> WifiRuleProblem.LOCATION
            else -> null
        }
    }

    /** The warning next to the option itself */
    @StringRes
    fun optionWarning(problem: WifiRuleProblem): Int = when (problem) {
        WifiRuleProblem.PERMISSION ->
            if (hasBackgroundChoice) R.string.wifi_rule_warning_permission
            else R.string.wifi_rule_warning_permission_legacy

        WifiRuleProblem.LOCATION -> R.string.wifi_rule_warning_location
    }

    /** The warning on the main screen, which also says what doesn't work */
    @StringRes
    fun bannerWarning(problem: WifiRuleProblem): Int = when (problem) {
        WifiRuleProblem.PERMISSION ->
            if (hasBackgroundChoice) R.string.wifi_rule_banner_permission
            else R.string.wifi_rule_banner_permission_legacy

        WifiRuleProblem.LOCATION -> R.string.wifi_rule_banner_location
    }

    /** Opens the system settings where [problem] can be fixed */
    fun openSettings(context: Context, problem: WifiRuleProblem) {
        val intent = when (problem) {
            WifiRuleProblem.PERMISSION -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )

            WifiRuleProblem.LOCATION -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "openSettings: no settings screen for $intent", it) }
    }
}
