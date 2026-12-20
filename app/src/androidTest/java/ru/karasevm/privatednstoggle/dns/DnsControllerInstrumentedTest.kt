package ru.karasevm.privatednstoggle.dns

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.karasevm.privatednstoggle.Device
import ru.karasevm.privatednstoggle.PrivateDnsSettingsRule
import ru.karasevm.privatednstoggle.app
import ru.karasevm.privatednstoggle.data.DnsServerRepository
import ru.karasevm.privatednstoggle.data.database.DnsServerRoomDatabase
import ru.karasevm.privatednstoggle.model.DnsServer
import ru.karasevm.privatednstoggle.service.AutoRevertReceiver
import ru.karasevm.privatednstoggle.service.NetworkChangeReceiver
import ru.karasevm.privatednstoggle.util.AppPreferences
import ru.karasevm.privatednstoggle.util.AutoRevert
import ru.karasevm.privatednstoggle.util.DnsSetting
import ru.karasevm.privatednstoggle.util.NetworkRule
import ru.karasevm.privatednstoggle.util.PrivateDNSUtils

/** DnsController writing the real system setting, with the real alarm scheduler */
@RunWith(AndroidJUnit4::class)
class DnsControllerInstrumentedTest {

    @get:Rule
    val settingsRule = PrivateDnsSettingsRule()

    private val database = Room.inMemoryDatabaseBuilder(Device.context, DnsServerRoomDatabase::class.java).build()
    private val preferences = object : AppPreferences {
        override var autoMode = PrivateDNSUtils.AUTO_MODE_OPTION_OFF
        override var requireUnlock = false
        override var allowExternalControl = false
        override var autoRevertEnabled = false
        override var autoRevertMinutes = AutoRevert.DEFAULT_MINUTES
        override var wifiRuleEnabled = false
        override var wifiRuleNetworks = emptySet<String>()
    }
    private val scheduler = AlarmSwitchBackScheduler(Device.context)

    // The Wi-Fi rule with the real state file; the network the device is on is made up, and
    // nothing watches the network, so the app's own receiver can't get in between
    private var ssid: String? = null
    private val ruleStore = PrefsNetworkRuleStore(Device.context)
    private val controller = DnsController(
        AndroidSystemDnsSettings(Device.context),
        DnsServerRepository(database.dnsServerDao()),
        preferences,
        scheduler,
        { ssid },
        ruleStore,
        { _, _ -> },
    )

    @Before
    fun setUp(): Unit = runBlocking {
        database.dnsServerDao().insertAllIfAbsent(
            listOf(DnsServer(server = "dns.google"), DnsServer(server = "one.one.one.one"))
        )
        Device.setPrivateDns("off", "dns.google")
        scheduler.cancel()
        ruleStore.write(NetworkRule.State())
    }

    @After
    fun tearDown() {
        scheduler.cancel()
        ruleStore.write(NetworkRule.State())
        database.close()
    }

    @Test
    fun cycleWritesTheSystemSetting(): Unit = runBlocking {
        controller.cycle()
        assertEquals("hostname", Device.privateDnsMode())
        assertEquals("dns.google", Device.privateDnsSpecifier())

        controller.cycle()
        assertEquals("one.one.one.one", Device.privateDnsSpecifier())

        controller.cycle()
        assertEquals("off", Device.privateDnsMode())
        // Android keeps the hostname while off
        assertEquals("one.one.one.one", Device.privateDnsSpecifier())
    }

    @Test
    fun unsetModeReadsAsAuto() {
        Device.setPrivateDns(null, null)
        assertEquals(PrivateDNSUtils.DNS_MODE_AUTO, controller.current().mode)
    }

    @Test
    fun turnOffForSchedulesARealAlarm() {
        Device.setPrivateDns("hostname", "dns.google")

        val change = controller.turnOffFor(5) as DnsChange.Applied

        assertEquals("off", Device.privateDnsMode())
        assertNotNull(change.switchBackAt)
        assertEquals(change.switchBackAt, controller.pendingSwitchBackAt())
        assertTrue("alarm missing", Device.shell("dumpsys alarm").contains(AutoRevertReceiver.ACTION_REVERT))

        controller.cancelSwitchBack()
        assertNull(controller.pendingSwitchBackAt())
    }

    @Test
    fun dueSwitchBackRunsThroughTheReceiver() {
        Device.setPrivateDns("off", "dns.google")
        scheduler.schedule(PendingSwitchBack(System.currentTimeMillis() - 1, "one.one.one.one"))

        // What the alarm delivers. On the foreground queue: on older Android versions the
        // background one can be held up for a while by other apps' receivers, e.g. of the
        // package broadcasts from installing the app just before the tests.
        Device.context.sendBroadcast(
            Intent(Device.context, AutoRevertReceiver::class.java)
                .setAction(AutoRevertReceiver.ACTION_REVERT)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        )

        assertTrue(Device.waitUntil(30_000) { Device.privateDnsMode() == "hostname" })
        assertEquals("one.one.one.one", Device.privateDnsSpecifier())
        assertNull(scheduler.pending())
    }

    @Test
    fun wifiRuleTurnsPrivateDnsOffOnAListedNetworkAndBackOnAfterIt() {
        preferences.wifiRuleEnabled = true
        preferences.wifiRuleNetworks = setOf("Home")
        Device.setPrivateDns("hostname", "one.one.one.one")

        ssid = "Home"
        assertNull(controller.reconcile())

        assertEquals("off", Device.privateDnsMode())
        assertTrue(controller.heldOffByNetwork())
        // Kept across process death
        assertEquals("one.one.one.one", PrefsNetworkRuleStore(Device.context).read().heldProvider)

        ssid = null
        assertEquals(DnsSetting(PrivateDNSUtils.DNS_MODE_PRIVATE, "one.one.one.one"), controller.reconcile())

        assertEquals("hostname", Device.privateDnsMode())
        assertEquals("one.one.one.one", Device.privateDnsSpecifier())
        assertFalse(controller.heldOffByNetwork())
    }

    @Test
    fun mobileDataTakingOverFromWifiWakesTheApp() {
        val connectivity = Device.context.getSystemService(ConnectivityManager::class.java)
        fun onWifi() = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        @Suppress("DEPRECATION")
        val hasMobileData = connectivity.allNetworks.any {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }
        // The emulator has both, and uses Wi-Fi once that is validated
        assumeTrue("needs mobile data", hasMobileData)
        assumeTrue("needs Wi-Fi in use", Device.waitUntil(60_000) { onWifi() })
        // The app's own watcher: the receiver reports deliveries to that one
        val watcher = Device.context.app.networkWatcher
        val action = NetworkChangeReceiver.ACTION_CELLULAR_AVAILABLE
        try {
            // Mobile data that was in use until a moment ago still counts as in use for half
            // a minute, during which the request can't be armed. In the app an alarm tries
            // again; here that would take too long.
            assertTrue(
                "the request for mobile data could not be armed while on Wi-Fi",
                Device.waitUntil(90_000) {
                    watcher.update(watching = true, holding = true)
                    watcher.isArmed(action)
                }
            )
            assertTrue(
                "re-check alarm missing",
                Device.shell("dumpsys alarm").contains(NetworkChangeReceiver.ACTION_RECHECK)
            )
            val deliveredBefore = watcher.delivered

            // Not delivered while Wi-Fi stays in use, or the app would be woken over and over
            val deliveredEarly = Device.waitUntil(3_000) { watcher.delivered > deliveredBefore }
            assertFalse("the request was delivered although Wi-Fi is still in use", deliveredEarly && onWifi())

            Device.shell("svc wifi disable")

            assertTrue(
                "mobile data taking over was not delivered",
                Device.waitUntil(90_000) { watcher.delivered > deliveredBefore }
            )
            assertFalse(watcher.isArmed(action))
        } finally {
            watcher.update(watching = false, holding = false)
            Device.shell("svc wifi enable")
            Device.waitUntil(60_000) { onWifi() }
        }
    }

    @Test
    fun networkChangeReceiverAppliesTheRule() {
        // The app's own controller: the receiver uses that one. The rule is off there, so it
        // only has to put back what is held off.
        PrefsNetworkRuleStore(Device.context)
            .write(NetworkRule.State(heldProvider = "one.one.one.one", heldMode = "off"))

        // What a delivered network request looks like
        Device.context.sendBroadcast(
            Intent(Device.context, NetworkChangeReceiver::class.java)
                .setAction(NetworkChangeReceiver.ACTION_CELLULAR_AVAILABLE)
                .setData(Uri.fromParts(NetworkChangeReceiver.REQUEST_SCHEME, "0", null))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        )

        assertTrue(Device.waitUntil(30_000) { Device.privateDnsMode() == "hostname" })
        assertEquals("one.one.one.one", Device.privateDnsSpecifier())
    }

    @Test
    fun readingTheWifiNameNeverThrows() {
        // Whatever the emulator's network and the permissions are: a name or null
        val source = AndroidWifiNetworkSource(Device.context)
        source.currentSsid()
        source.isLocationEnabled()
        source.hasPermission()
    }

    @Test
    fun selectAndSwitchBackDecision() {
        preferences.autoRevertEnabled = true
        Device.setPrivateDns("hostname", "dns.google")

        val change = controller.select(DnsSetting(PrivateDNSUtils.DNS_MODE_AUTO, null)) as DnsChange.Applied

        assertEquals("opportunistic", Device.privateDnsMode())
        assertEquals(PendingSwitchBack(change.switchBackAt!!, "dns.google"), scheduler.pending())
    }
}
