package ru.karasevm.privatednstoggle.ui

import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.karasevm.privatednstoggle.PrivateDNSApp
import ru.karasevm.privatednstoggle.R
import ru.karasevm.privatednstoggle.app
import ru.karasevm.privatednstoggle.databinding.DialogWifiNetworksBinding
import ru.karasevm.privatednstoggle.util.WifiNames

/**
 * The list of Wi-Fi networks on which Private DNS is turned off (see
 * [ru.karasevm.privatednstoggle.util.NetworkRule]): add the network the device is on or one by
 * name, and remove networks. Changes are saved and applied right away.
 */
class WifiNetworksDialogFragment : DialogFragment() {
    private var _binding: DialogWifiNetworksBinding? = null
    private val binding get() = _binding!!
    private val app: PrivateDNSApp by lazy { requireContext().app }

    /** The network the device is on, if it could be read and isn't listed yet */
    private var currentNetwork: String? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = DialogWifiNetworksBinding.inflate(requireActivity().layoutInflater)
        binding.addButton.setOnClickListener { addTyped() }
        binding.nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) addTyped()
            actionId == EditorInfo.IME_ACTION_DONE
        }
        binding.addCurrentButton.setOnClickListener { currentNetwork?.let { add(it) } }
        showNetworks()
        return MaterialAlertDialogBuilder(requireActivity())
            .setTitle(R.string.wifi_rule_networks_title)
            .setView(binding.root)
            .setPositiveButton(R.string.done, null)
            .create()
    }

    override fun onResume() {
        super.onResume()
        // Also after returning from the settings, where the permission may have been granted
        refreshCurrentNetwork()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun addTyped() {
        val name = binding.nameInput.text?.toString().orEmpty()
        if (!WifiNames.isValid(name)) {
            binding.nameInputLayout.error = getString(R.string.wifi_rule_name_error)
            return
        }
        binding.nameInputLayout.error = null
        binding.nameInput.setText("")
        add(name)
    }

    private fun add(name: String) = save(app.preferences.wifiRuleNetworks + name)

    private fun save(networks: Set<String>) {
        app.preferences.wifiRuleNetworks = networks
        showNetworks()
        refreshCurrentNetwork()
        app.reconcileSoon()
    }

    /** Shows a chip per network, with a button to remove it */
    private fun showNetworks() {
        val networks = app.preferences.wifiRuleNetworks.sortedWith(String.CASE_INSENSITIVE_ORDER)
        val group = binding.networkGroup
        group.removeAllViews()
        // Not the fragment's layoutInflater, which isn't available inside onCreateDialog
        val inflater = requireActivity().layoutInflater
        for (name in networks) {
            val chip = inflater.inflate(R.layout.item_network_chip, group, false) as Chip
            chip.id = View.generateViewId()
            chip.text = name
            chip.closeIconContentDescription = getString(R.string.wifi_rule_remove, name)
            chip.setOnCloseIconClickListener { save(app.preferences.wifiRuleNetworks - name) }
            group.addView(chip)
        }
        binding.emptyText.visibility = if (networks.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Offers to add the network the device is on, when its name can be read */
    private fun refreshCurrentNetwork() {
        lifecycleScope.launch {
            val ssid = withContext(Dispatchers.IO) { app.wifiNetworkSource.currentSsid() }
            val binding = _binding ?: return@launch
            val listed = ssid != null && ssid in app.preferences.wifiRuleNetworks
            currentNetwork = ssid.takeUnless { listed }
            binding.addCurrentButton.isEnabled = currentNetwork != null
            binding.addCurrentButton.text = when {
                ssid != null -> getString(R.string.wifi_rule_add_named, ssid)
                else -> getString(R.string.wifi_rule_add_current)
            }
        }
    }

    companion object {
        const val TAG = "wifi_networks"
    }
}
