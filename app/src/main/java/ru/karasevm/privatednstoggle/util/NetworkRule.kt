package ru.karasevm.privatednstoggle.util

/**
 * Rules for turning Private DNS off on the Wi-Fi networks the user listed, e.g. a home network
 * that filters at the gateway and resolves local names, and putting it back when leaving.
 * [ru.karasevm.privatednstoggle.dns.DnsController] applies them, together with the timed
 * switch-back ([AutoRevert]):
 *
 *  - Joining a listed network with Private DNS on turns it off and remembers the hostname;
 *    leaving puts it back, unless the setting was changed elsewhere meanwhile.
 *  - A switch-back that comes due on a listed network is not carried out there, but on leaving.
 *  - Turning Private DNS on by hand on a listed network sticks until the device is seen off it.
 *  - Off and auto are left alone, local names resolve in both.
 *
 * An unknown network name counts as not listed, so Private DNS is rather on than off.
 */
object NetworkRule {

    /**
     * What the rule remembers between checks.
     *
     * @property heldProvider the hostname to turn Private DNS back on with when leaving the
     * listed network, null while nothing is held off
     * @property heldMode the mode the setting was left in while held off. If it reads
     * differently on leaving, something else changed it, and it is left alone.
     * @property overrideSsid the listed network on which the user turned Private DNS on
     * themselves; the rule doesn't apply there until the device is seen off it
     */
    data class State(
        val heldProvider: String? = null,
        val heldMode: String? = null,
        val overrideSsid: String? = null,
    ) {
        val holding: Boolean get() = heldProvider != null

        fun withoutHold() = copy(heldProvider = null, heldMode = null)
    }

    /**
     * The outcome of [check].
     *
     * @property write the setting to apply now, null for none
     * @property dropSwitchBack whether a pending switch-back became pointless and should be
     * dropped
     */
    data class Check(val state: State, val write: DnsSetting? = null, val dropSwitchBack: Boolean = false)

    /**
     * Decides what to do when the network may have changed or a switch-back came due.
     *
     * @param ssid the current Wi-Fi name, null when not on Wi-Fi or unknown
     * @param listed whether the rule is enabled and [ssid] is one of the user's networks
     * @param current the system setting
     * @param dueProvider the hostname of a switch-back that just came due, null if none did
     */
    fun check(state: State, ssid: String?, listed: Boolean, current: DnsSetting, dueProvider: String?): Check {
        // The override ends once the device is seen off the network it was made on
        val known = if (state.overrideSsid != null && (!listed || state.overrideSsid != ssid)) {
            state.copy(overrideSsid = null)
        } else {
            state
        }
        if (listed && known.overrideSsid == null) {
            val provider = current.provider
            return when {
                isPrivate(current.mode) ->
                    if (provider.isNullOrEmpty()) {
                        Check(known.withoutHold())
                    } else {
                        Check(
                            State(heldProvider = provider, heldMode = PrivateDNSUtils.DNS_MODE_OFF),
                            write = DnsSetting(PrivateDNSUtils.DNS_MODE_OFF, provider),
                            dropSwitchBack = true
                        )
                    }
                // Not here: switch back on leaving instead
                dueProvider != null -> Check(known.copy(heldProvider = dueProvider, heldMode = current.mode))
                // Changed elsewhere, e.g. in the system settings: no longer ours to put back
                known.holding && !current.mode.equals(known.heldMode, ignoreCase = true) ->
                    Check(known.withoutHold())

                else -> Check(known)
            }
        }
        if (dueProvider != null) {
            // The switch-back as it works without the rule; it replaces anything held
            return Check(known.withoutHold(), write = privateUnlessOn(current, dueProvider))
        }
        val held = known.heldProvider
        if (held != null) {
            val untouched = current.mode.equals(known.heldMode, ignoreCase = true)
            return Check(known.withoutHold(), write = if (untouched) privateUnlessOn(current, held) else null)
        }
        return Check(known)
    }

    /**
     * The state after a change made through the app, from [previous] to [next].
     *
     * @param ssid the current Wi-Fi name, null when not on Wi-Fi or unknown
     * @param listed whether the rule is enabled and [ssid] is one of the user's networks
     * @param switchBackScheduled whether the change scheduled a switch-back, which then decides
     * when Private DNS comes back (on a listed network: at that time or on leaving, whichever
     * is later)
     * @param fromOtherApp whether another app requested the change. Like with [AutoRevert],
     * turning Private DNS off that way is not undone later.
     */
    fun afterChange(
        state: State,
        ssid: String?,
        listed: Boolean,
        previous: DnsSetting,
        next: DnsSetting,
        switchBackScheduled: Boolean,
        fromOtherApp: Boolean,
    ): State {
        val previousProvider = previous.provider
        return when {
            !listed -> State()
            isPrivate(next.mode) -> State(overrideSsid = ssid)
            fromOtherApp || switchBackScheduled -> State()
            // Turned off by hand on a listed network: the same as the rule turning it off
            isPrivate(previous.mode) ->
                if (previousProvider.isNullOrEmpty()) State()
                else State(heldProvider = previousProvider, heldMode = next.mode)
            // Still off or still auto: nothing changed. Another mode was chosen on purpose.
            state.holding && next.mode.equals(previous.mode, ignoreCase = true) ->
                state.copy(overrideSsid = null)

            else -> State()
        }
    }

    private fun privateUnlessOn(current: DnsSetting, provider: String): DnsSetting? =
        if (isPrivate(current.mode)) null else DnsSetting(PrivateDNSUtils.DNS_MODE_PRIVATE, provider)

    private fun isPrivate(mode: String?) =
        mode.equals(PrivateDNSUtils.DNS_MODE_PRIVATE, ignoreCase = true)
}

/** Wi-Fi network names (SSIDs) as the user lists them and as Android reports them */
object WifiNames {
    /** What Android reports when not connected or when the app may not know the name */
    private const val UNKNOWN_SSID = "<unknown ssid>"

    /** An SSID is at most 32 bytes */
    private const val MAX_BYTES = 32

    /**
     * The network name from WifiInfo.getSSID(): names that are text come in double quotes,
     * others as hex digits, which are kept as they are.
     *
     * @return null when there is no name or it is unknown
     */
    fun fromWifiInfo(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == UNKNOWN_SSID) return null
        val name = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            raw.substring(1, raw.length - 1)
        } else {
            raw
        }
        return name.ifEmpty { null }
    }

    /** Whether the user may add [name] to the list */
    fun isValid(name: String): Boolean =
        name.isNotEmpty() && name != UNKNOWN_SSID && name.toByteArray(Charsets.UTF_8).size <= MAX_BYTES

    /** Drops names that can't be a network name, e.g. from a hand-edited backup */
    fun valid(names: Collection<String>): Set<String> = names.filterTo(LinkedHashSet()) { isValid(it) }
}
