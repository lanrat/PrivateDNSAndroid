package ru.karasevm.privatednstoggle.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.karasevm.privatednstoggle.util.NetworkRule.Check
import ru.karasevm.privatednstoggle.util.NetworkRule.State
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_AUTO
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_OFF
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_PRIVATE

/** The decisions on their own; DnsControllerWifiRuleTest covers them in use */
class NetworkRuleTest {

    private val private = DnsSetting(DNS_MODE_PRIVATE, "a.example")
    private val off = DnsSetting(DNS_MODE_OFF, "a.example")
    private val auto = DnsSetting(DNS_MODE_AUTO, "a.example")
    private val held = State(heldProvider = "a.example", heldMode = DNS_MODE_OFF)

    @Test
    fun listedNetworkTurnsPrivateDnsOffAndDropsTheSwitchBack() {
        assertEquals(
            Check(held, write = off, dropSwitchBack = true),
            NetworkRule.check(State(), "Home", listed = true, private, dueProvider = null)
        )
        // The system reports the mode in lower case, but don't depend on it
        assertEquals(
            off,
            NetworkRule.check(State(), "Home", true, DnsSetting("HOSTNAME", "a.example"), null).write
        )
    }

    @Test
    fun privateModeWithoutAHostnameIsLeftAlone() {
        for (provider in listOf(null, "")) {
            assertEquals(
                Check(State()),
                NetworkRule.check(State(), "Home", true, DnsSetting(DNS_MODE_PRIVATE, provider), null)
            )
        }
    }

    @Test
    fun leavingPutsBackOnlyWhatIsUntouched() {
        assertEquals(Check(State(), write = private), NetworkRule.check(held, null, false, off, null))
        // Changed to auto elsewhere, or turned on elsewhere
        assertEquals(Check(State()), NetworkRule.check(held, null, false, auto, null))
        assertEquals(
            Check(State()),
            NetworkRule.check(held, null, false, DnsSetting(DNS_MODE_PRIVATE, "b.example"), null)
        )
    }

    @Test
    fun aChangeElsewhereWhileOnTheNetworkEndsTheHold() {
        assertEquals(Check(State()), NetworkRule.check(held, "Home", true, auto, null))
        assertEquals(Check(held), NetworkRule.check(held, "Home", true, off, null))
    }

    @Test
    fun dueSwitchBack() {
        // Away: as without the rule
        assertEquals(Check(State(), write = private), NetworkRule.check(State(), null, false, off, "a.example"))
        assertEquals(Check(State()), NetworkRule.check(State(), null, false, private, "a.example"))
        // On a listed network: held until leaving, in whatever mode it is now
        assertEquals(
            Check(State(heldProvider = "b.example", heldMode = DNS_MODE_AUTO)),
            NetworkRule.check(State(), "Home", true, auto, "b.example")
        )
    }

    @Test
    fun theOverrideOnlyLastsOnItsNetwork() {
        val overridden = State(overrideSsid = "Home")
        assertEquals(Check(overridden), NetworkRule.check(overridden, "Home", true, private, null))
        // Seen elsewhere, on no network, or on another listed network
        assertEquals(Check(State()), NetworkRule.check(overridden, "Cafe", false, private, null))
        assertEquals(Check(State()), NetworkRule.check(overridden, null, false, private, null))
        assertEquals(
            Check(held, write = off, dropSwitchBack = true),
            NetworkRule.check(overridden, "Work", true, private, null)
        )
    }

    @Test
    fun changesAwayFromListedNetworksRememberNothing() {
        for (next in listOf(private, off, auto)) {
            assertEquals(State(), NetworkRule.afterChange(held, "Cafe", false, off, next, false, false))
        }
    }

    @Test
    fun changesOnAListedNetwork() {
        fun after(state: State, previous: DnsSetting, next: DnsSetting, scheduled: Boolean = false, other: Boolean = false) =
            NetworkRule.afterChange(state, "Home", true, previous, next, scheduled, other)

        // Turned on: sticks, whoever did it
        assertEquals(State(overrideSsid = "Home"), after(held, off, private))
        assertEquals(State(overrideSsid = "Home"), after(held, off, private, other = true))
        // Turned off or to auto by hand: comes back on leaving
        assertEquals(held, after(State(overrideSsid = "Home"), private, off))
        assertEquals(
            State(heldProvider = "a.example", heldMode = DNS_MODE_AUTO),
            after(State(overrideSsid = "Home"), private, auto)
        )
        // ...unless a switch-back takes over, or another app did it
        assertEquals(State(), after(State(overrideSsid = "Home"), private, off, scheduled = true))
        assertEquals(State(), after(State(overrideSsid = "Home"), private, off, other = true))
        assertEquals(State(), after(held, off, off, scheduled = true))
        // Off chosen again changes nothing, another mode is a choice of its own
        assertEquals(held, after(held, off, off))
        assertEquals(State(), after(held, off, auto))
    }

    @Test
    fun wifiNamesFromWifiInfo() {
        assertEquals("Home", WifiNames.fromWifiInfo("\"Home\""))
        assertEquals("My \"best\" Wi-Fi", WifiNames.fromWifiInfo("\"My \"best\" Wi-Fi\""))
        // Not text: hex digits without quotes
        assertEquals("e4b8ad", WifiNames.fromWifiInfo("e4b8ad"))
        for (unknown in listOf(null, "", "\"\"", "<unknown ssid>")) {
            assertNull(unknown, WifiNames.fromWifiInfo(unknown))
        }
    }

    @Test
    fun validWifiNames() {
        assertTrue(WifiNames.isValid("Home"))
        assertTrue(WifiNames.isValid(" spaces count "))
        assertTrue(WifiNames.isValid("a".repeat(32)))
        assertFalse(WifiNames.isValid(""))
        assertFalse(WifiNames.isValid("a".repeat(33)))
        // 32 bytes, not characters
        assertFalse(WifiNames.isValid("ä".repeat(17)))
        assertFalse(WifiNames.isValid("<unknown ssid>"))
        assertEquals(setOf("Home", "Work"), WifiNames.valid(listOf("Home", "", "Work", "Home")))
    }
}
