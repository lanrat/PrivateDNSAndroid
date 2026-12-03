package ru.karasevm.privatednstoggle.ui

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.children
import androidx.fragment.app.DialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.karasevm.privatednstoggle.R
import ru.karasevm.privatednstoggle.app
import ru.karasevm.privatednstoggle.databinding.DialogOptionsBinding
import ru.karasevm.privatednstoggle.util.AutoRevert
import ru.karasevm.privatednstoggle.util.PreferenceHelper
import ru.karasevm.privatednstoggle.util.PreferenceHelper.allowExternalControl
import ru.karasevm.privatednstoggle.util.PreferenceHelper.autoMode
import ru.karasevm.privatednstoggle.util.PreferenceHelper.autoRevertEnabled
import ru.karasevm.privatednstoggle.util.PreferenceHelper.autoRevertMinutes
import ru.karasevm.privatednstoggle.util.PreferenceHelper.requireUnlock
import ru.karasevm.privatednstoggle.util.PreferenceHelper.wifiRuleEnabled
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils

class OptionsDialogFragment : DialogFragment() {
    private var _binding: DialogOptionsBinding? = null
    private val binding get() = _binding!!
    private val sharedPreferences by lazy { PreferenceHelper.defaultPreference(requireContext()) }
    private val wifi by lazy { requireContext().app.wifiNetworkSource }
    private var permissionDialog: Dialog? = null

    // The Wi-Fi rule needs the location permission, in two steps: Android only offers
    // "Allow all the time" (background location) once the app has the permission while in use
    private val locationRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (wifi.hasForegroundPermission()) requestBackgroundLocation() else onLocationAccessChanged()
        }
    private val backgroundLocationRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { onLocationAccessChanged() }

    override fun onCreateDialog(
        savedInstanceState: Bundle?
    ): Dialog {
        return activity?.let {
            val builder = MaterialAlertDialogBuilder(it)
            val inflater = requireActivity().layoutInflater
            _binding = DialogOptionsBinding.inflate(inflater)
            setUpDelayChips()

            val view = binding.root
            builder.setTitle(R.string.options)
                .setView(view)
                .setPositiveButton(R.string.ok, null)
            builder.create()

        } ?: throw IllegalStateException("Activity cannot be null")
    }

    /**
     * Adds a chip for each preset delay, checks the saved one and saves the choice right away
     */
    private fun setUpDelayChips() {
        val group = binding.autoRevertDelayGroup
        // Not the fragment's layoutInflater, which isn't available inside onCreateDialog
        val inflater = requireActivity().layoutInflater
        val selected = sharedPreferences.autoRevertMinutes
        for (minutes in AutoRevert.PRESET_MINUTES) {
            val chip = inflater.inflate(R.layout.item_duration_chip, group, false) as Chip
            chip.id = View.generateViewId()
            chip.text = AutoRevert.formatDuration(minutes)
            chip.tag = minutes
            group.addView(chip)
            if (minutes == selected) group.check(chip.id)
        }
        group.setOnCheckedStateChangeListener { chipGroup, checkedIds ->
            val minutes = checkedIds.firstOrNull()?.let { chipGroup.findViewById<Chip>(it).tag as Int }
            if (minutes != null) sharedPreferences.autoRevertMinutes = minutes
        }
    }

    private fun setDelayChipsEnabled(enabled: Boolean) {
        binding.autoRevertDelayLabel.isEnabled = enabled
        binding.autoRevertDelayGroup.children.forEach { it.isEnabled = enabled }
    }

    override fun onStart() {
        super.onStart()
        val autoModeOption = sharedPreferences.autoMode
        when (autoModeOption) {
            PrivateDNSUtils.AUTO_MODE_OPTION_OFF -> binding.autoOptionRadioGroup.check(R.id.autoOptionOff)
            PrivateDNSUtils.AUTO_MODE_OPTION_AUTO -> binding.autoOptionRadioGroup.check(R.id.autoOptionAuto)
            PrivateDNSUtils.AUTO_MODE_OPTION_OFF_AUTO -> binding.autoOptionRadioGroup.check(R.id.autoOptionOffAuto)
            PrivateDNSUtils.AUTO_MODE_OPTION_PRIVATE -> binding.autoOptionRadioGroup.check(R.id.autoOptionPrivate)
        }
        binding.autoOptionRadioGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.autoOptionOff -> sharedPreferences.autoMode = PrivateDNSUtils.AUTO_MODE_OPTION_OFF
                R.id.autoOptionAuto -> sharedPreferences.autoMode = PrivateDNSUtils.AUTO_MODE_OPTION_AUTO
                R.id.autoOptionOffAuto -> sharedPreferences.autoMode =
                    PrivateDNSUtils.AUTO_MODE_OPTION_OFF_AUTO

                R.id.autoOptionPrivate -> sharedPreferences.autoMode =
                    PrivateDNSUtils.AUTO_MODE_OPTION_PRIVATE
            }
        }

        val requireUnlock = sharedPreferences.requireUnlock
        binding.requireUnlockSwitch.isChecked = requireUnlock
        binding.requireUnlockSwitch.setOnCheckedChangeListener { _, isChecked ->
            sharedPreferences.requireUnlock = isChecked
        }

        binding.allowExternalControlSwitch.isChecked = sharedPreferences.allowExternalControl
        binding.allowExternalControlSwitch.setOnCheckedChangeListener { _, isChecked ->
            sharedPreferences.allowExternalControl = isChecked
        }

        binding.autoRevertSwitch.isChecked = sharedPreferences.autoRevertEnabled
        setDelayChipsEnabled(sharedPreferences.autoRevertEnabled)
        binding.autoRevertSwitch.setOnCheckedChangeListener { _, isChecked ->
            sharedPreferences.autoRevertEnabled = isChecked
            setDelayChipsEnabled(isChecked)
            if (!isChecked) requireContext().app.dnsController.cancelSwitchBack()
        }

        binding.wifiRuleSwitch.isChecked = sharedPreferences.wifiRuleEnabled
        binding.wifiRuleSwitch.setOnCheckedChangeListener { _, isChecked ->
            sharedPreferences.wifiRuleEnabled = isChecked
            if (isChecked && !wifi.hasPermission()) explainLocationPermission()
            onLocationAccessChanged()
        }
        binding.wifiRuleNetworksButton.setOnClickListener {
            if (parentFragmentManager.findFragmentByTag(WifiNetworksDialogFragment.TAG) == null) {
                WifiNetworksDialogFragment().show(parentFragmentManager, WifiNetworksDialogFragment.TAG)
            }
        }
        binding.wifiRuleWarning.setOnClickListener { openSettingsForWifiRule() }
    }

    override fun onResume() {
        super.onResume()
        // Also after returning from the settings, where the permission may have been granted
        updateWifiRuleWarning()
    }

    override fun onDestroyView() {
        permissionDialog?.dismiss()
        permissionDialog = null
        super.onDestroyView()
    }

    /** Says why the location permission is needed, then asks for it */
    private fun explainLocationPermission() {
        permissionDialog?.dismiss()
        permissionDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.wifi_rule_permission_title)
            .setMessage(R.string.wifi_rule_permission_message)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (wifi.hasForegroundPermission()) {
                    requestBackgroundLocation()
                } else {
                    locationRequest.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !wifi.hasPermission()) {
            backgroundLocationRequest.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            onLocationAccessChanged()
        }
    }

    /** Shows what is still missing and applies the rule with what the app may know now */
    private fun onLocationAccessChanged() {
        updateWifiRuleWarning()
        context?.app?.reconcileSoon()
    }

    /** While the rule is on but can't work, says what is missing */
    private fun updateWifiRuleWarning() {
        val binding = _binding ?: return
        val warning = when {
            !sharedPreferences.wifiRuleEnabled -> null
            !wifi.hasPermission() -> R.string.wifi_rule_warning_permission
            !wifi.isLocationEnabled() -> R.string.wifi_rule_warning_location
            else -> null
        }
        binding.wifiRuleWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
        if (warning != null) binding.wifiRuleWarning.setText(warning)
    }

    /** Opens the system settings where what [updateWifiRuleWarning] reports can be fixed */
    private fun openSettingsForWifiRule() {
        val intent = if (!wifi.hasPermission()) {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", requireContext().packageName, null)
            )
        } else {
            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "openSettingsForWifiRule: no settings screen for $intent", it) }
    }

    private companion object {
        const val TAG = "OptionsDialogFragment"
    }
}
