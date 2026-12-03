package ru.karasevm.privatednstoggle.dns

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.karasevm.privatednstoggle.FakeAppPreferences
import ru.karasevm.privatednstoggle.FakeNetworkRuleStore
import ru.karasevm.privatednstoggle.FakeNetworkWatcher
import ru.karasevm.privatednstoggle.FakeSwitchBackScheduler
import ru.karasevm.privatednstoggle.FakeSystemDnsSettings
import ru.karasevm.privatednstoggle.FakeWifiNetworkSource
import ru.karasevm.privatednstoggle.data.DnsServerRepository
import ru.karasevm.privatednstoggle.data.FakeDnsServerDao
import ru.karasevm.privatednstoggle.model.DnsServer
import ru.karasevm.privatednstoggle.util.DnsSetting
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_AUTO
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_OFF
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils.DNS_MODE_PRIVATE
import ru.karasevm.privatednstoggle.util.ShortcutActions

/**
 * The Wi-Fi rule and how it works together with the timed switch-back, through
 * [DnsController]. "Home" is the listed network.
 */
class DnsControllerWifiRuleTest {

    private val settings = FakeSystemDnsSettings(DnsSetting(DNS_MODE_PRIVATE, "a.example"))
    private val preferences = FakeAppPreferences(wifiRuleEnabled = true, wifiRuleNetworks = setOf("Home"))
    private val switchBack = FakeSwitchBackScheduler()
    private val wifi = FakeWifiNetworkSource()
    private val store = FakeNetworkRuleStore()
    private val watcher = FakeNetworkWatcher()
    private var now = 1_000_000L
    private val controller = DnsController(
        settings,
        DnsServerRepository(
            FakeDnsServerDao(listOf(DnsServer(server = "a.example"), DnsServer(server = "b.example")))
        ),
        preferences,
        switchBack,
        wifi,
        store,
        watcher,
        now = { now },
    )

    private fun private(server: String) = DnsSetting(DNS_MODE_PRIVATE, server)
    private fun off(server: String) = DnsSetting(DNS_MODE_OFF, server)
    private val minutes = 60_000L

    /** Joins the listed network and lets the rule act */
    private fun arriveHome() {
        wifi.ssid = "Home"
        controller.reconcile()
    }

    /** Leaves for mobile data and lets the rule act; returns what [DnsController.reconcile] did */
    private fun leave(): DnsSetting? {
        wifi.ssid = null
        return controller.reconcile()
    }

    @Test
    fun joiningTurnsPrivateDnsOffAndLeavingPutsItBack() {
        wifi.ssid = "Home"
        assertNull(controller.reconcile())

        assertEquals(off("a.example"), settings.setting)
        assertTrue(controller.heldOffByNetwork())
        assertEquals(true, watcher.watching)
        assertEquals(true, watcher.holding)

        assertEquals(private("a.example"), leave())

        assertEquals(private("a.example"), settings.setting)
        assertFalse(controller.heldOffByNetwork())
        assertEquals(false, watcher.holding)
    }

    @Test
    fun otherNetworksAreLeftAlone() {
        wifi.ssid = "Cafe"
        assertNull(controller.reconcile())

        assertEquals(emptyList<DnsSetting>(), settings.writes)
        assertEquals(true, watcher.watching)
    }

    @Test
    fun movingToAnotherNetworkAlsoPutsItBack() {
        arriveHome()
        wifi.ssid = "Cafe"

        assertEquals(private("a.example"), controller.reconcile())
    }

    @Test
    fun nothingHappensWhileTheRuleIsOffOrHasNoNetworks() {
        wifi.ssid = "Home"
        preferences.wifiRuleEnabled = false
        assertNull(controller.reconcile())
        assertEquals(false, watcher.watching)

        preferences.wifiRuleEnabled = true
        preferences.wifiRuleNetworks = emptySet()
        assertNull(controller.reconcile())
        assertEquals(false, watcher.watching)

        assertEquals(emptyList<DnsSetting>(), settings.writes)
    }

    @Test
    fun offAndAutoAreLeftAlone() {
        for (mode in listOf(DNS_MODE_OFF, DNS_MODE_AUTO)) {
            settings.setting = DnsSetting(mode, "a.example")
            arriveHome()
            assertNull(leave())
        }
        assertEquals(emptyList<DnsSetting>(), settings.writes)
    }

    @Test
    fun turningOffOnTheNetworkStartsNoSwitchBack() {
        preferences.autoRevertEnabled = true
        arriveHome()

        assertEquals(off("a.example"), settings.setting)
        assertNull(switchBack.stored)
    }

    @Test
    fun aRunningSwitchBackIsKeptWhenJoiningAndLeavingBeforeItIsDue() {
        controller.turnOffFor(30)
        arriveHome()
        assertFalse(controller.heldOffByNetwork())

        // Left before the time: stays off until then
        assertNull(leave())
        assertEquals(off("a.example"), settings.setting)
        assertEquals(now + 30 * minutes, controller.pendingSwitchBackAt())

        now += 30 * minutes
        assertEquals(private("a.example"), controller.reconcile())
    }

    @Test
    fun aSwitchBackThatComesDueOnTheNetworkWaitsUntilLeaving() {
        controller.turnOffFor(30)
        arriveHome()

        now += 30 * minutes
        assertNull(controller.reconcile())
        assertEquals(off("a.example"), settings.setting)
        assertNull(controller.pendingSwitchBackAt())
        assertTrue(controller.heldOffByNetwork())

        assertEquals(private("a.example"), leave())
    }

    @Test
    fun turningOnByHandSticksUntilLeaving() {
        arriveHome()

        controller.select(private("b.example"))
        assertNull(controller.reconcile())
        assertEquals(private("b.example"), settings.setting)
        assertFalse(controller.heldOffByNetwork())

        // Away it simply stays on; back on the network the rule applies again
        assertNull(leave())
        assertEquals(private("b.example"), settings.setting)
        arriveHome()
        assertEquals(off("b.example"), settings.setting)
        assertEquals(private("b.example"), leave())
    }

    @Test
    fun turningOnByHandCancelsARunningSwitchBack() {
        controller.turnOffFor(30)
        arriveHome()

        controller.select(private("a.example"))

        assertNull(controller.pendingSwitchBackAt())
        now += 30 * minutes
        assertNull(controller.reconcile())
        assertEquals(private("a.example"), settings.setting)
    }

    @Test
    fun turningOffByHandOnTheNetworkComesBackOnLeaving() {
        arriveHome()
        controller.select(private("b.example"))

        controller.select(DnsSetting(DNS_MODE_OFF, null))

        assertTrue(controller.heldOffByNetwork())
        assertNull(switchBack.stored)
        assertEquals(private("b.example"), leave())
    }

    @Test
    fun turningOffByHandWithTheSwitchBackEnabledComesBackAtItsTimeOrOnLeaving() = runTest {
        preferences.autoRevertEnabled = true
        preferences.autoRevertMinutes = 15
        arriveHome()
        controller.select(private("b.example"))

        controller.cycle() // b is the last server: off

        assertEquals(off("b.example"), settings.setting)
        assertEquals(now + 15 * minutes, controller.pendingSwitchBackAt())
        // Due while still on the network: on leaving
        now += 15 * minutes
        assertNull(controller.reconcile())
        assertEquals(private("b.example"), leave())
    }

    @Test
    fun offForOnTheNetworkComesBackAtItsTimeWhenLeftBefore() {
        arriveHome()

        controller.turnOffFor(30)

        assertFalse(controller.heldOffByNetwork())
        assertNull(leave())
        assertEquals(off("a.example"), settings.setting)
        now += 30 * minutes
        assertEquals(private("a.example"), controller.reconcile())
    }

    @Test
    fun offForOnTheNetworkComesBackOnLeavingWhenItsTimePassedThere() {
        arriveHome()
        controller.turnOffFor(30)

        now += 30 * minutes
        assertNull(controller.reconcile())

        assertEquals(off("a.example"), settings.setting)
        assertEquals(private("a.example"), leave())
    }

    @Test
    fun aSettingChangedElsewhereWhileHeldOffIsKept() {
        arriveHome()
        // e.g. in the system settings
        settings.setting = DnsSetting(DNS_MODE_AUTO, "a.example")

        assertNull(leave())

        assertEquals(DnsSetting(DNS_MODE_AUTO, "a.example"), settings.setting)
        assertFalse(controller.heldOffByNetwork())
    }

    @Test
    fun turningTheRuleOffPutsPrivateDnsBack() {
        arriveHome()
        preferences.wifiRuleEnabled = false

        assertEquals(private("a.example"), controller.reconcile())
        assertEquals(false, watcher.watching)
        assertEquals(false, watcher.holding)
    }

    @Test
    fun removingTheNetworkPutsPrivateDnsBack() {
        arriveHome()
        preferences.wifiRuleNetworks = setOf("Elsewhere")

        assertEquals(private("a.example"), controller.reconcile())
    }

    @Test
    fun otherAppsTurningPrivateDnsOffAreNotUndone() = runTest {
        arriveHome()
        controller.select(private("b.example"))

        controller.performShortcut(ShortcutActions.ACTION_TURN_OFF, fromOtherApp = true)

        assertFalse(controller.heldOffByNetwork())
        assertNull(leave())
        assertEquals(off("b.example"), settings.setting)
    }

    @Test
    fun whatIsHeldOffIsRememberedWhileThePermissionIsMissing() {
        arriveHome()
        settings.permission = false

        assertNull(leave())
        assertTrue(controller.heldOffByNetwork())

        settings.permission = true
        assertEquals(private("a.example"), controller.reconcile())
    }

    @Test
    fun aChangeMadeAwayForgetsWhatWasHeldOff() {
        arriveHome()
        // The device left, but nothing told the app yet
        wifi.ssid = null

        controller.select(DnsSetting(DNS_MODE_OFF, null))

        // Turned off by hand while away: stays off
        assertNull(controller.reconcile())
        assertEquals(off("a.example"), settings.setting)
    }
}
