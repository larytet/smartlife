package com.smartlife.relay

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToLog
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.smartlife.relay.data.ble.BleScanner
import com.smartlife.relay.data.fake.FakeBackend
import com.smartlife.relay.data.fake.FakeWifiScanner
import com.smartlife.relay.data.tuya.wifiPermission
import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.TimerKind
import com.smartlife.relay.domain.WifiNetwork
import com.smartlife.relay.domain.WifiScanner
import com.smartlife.relay.data.google.GoogleAccount
import com.smartlife.relay.data.google.GoogleSignIn
import com.smartlife.relay.domain.PairCandidate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** L2 UI tests (UI1-UI5): the real screens running on the in-memory fake backend. */
class AppFlowsTest {
    @get:Rule(order = 0)
    val grant: GrantPermissionRule = GrantPermissionRule.grant(
        *(if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)) + wifiPermission(),
    )

    @get:Rule(order = 1)
    val rule = createEmptyComposeRule()

    private val app: SmartLifeApp
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SmartLifeApp
    private val container: AppContainer get() = app.container
    private var scenario: ActivityScenario<MainActivity>? = null

    /** Starts the app on [backend]. The shipped app starts empty; most tests use the demo fixture. */
    private fun launchWith(backend: FakeBackend, wifi: WifiScanner = FakeWifiScanner(), canEditTimers: Boolean = true) {
        scenario?.close()
        app.container = AppContainer(backend, wifi = wifi, canEditTimers = canEditTimers).also { it.backend.latencyMs = 50 }
        scenario = ActivityScenario.launch(MainActivity::class.java)
        rule.waitForIdle()
    }

    @After fun closeApp() { scenario?.close() }

    private class FakeGoogle(val result: Result<GoogleAccount>) : GoogleSignIn {
        override suspend fun signIn(context: Context) = result
    }

    private fun showSignInWith(google: GoogleSignIn?) {
        container.googleSignIn = google
        scenario!!.recreate()   // the sign-in screen reads the provider when it is composed
        rule.waitForIdle()
    }

    @Before fun startApp() = launchWith(FakeBackend.demo())

    private fun typeInto(tag: String, text: String) {
        rule.onNodeWithTag(tag).performTextClearance()
        rule.onNodeWithTag(tag).performTextInput(text)
    }

    /** Types a network name on the "Other network" screen of the Wi-Fi step, as for a hidden network. */
    private fun enterNetworkByName(name: String) {
        rule.onNodeWithTag("wifi-change").performClick()
        waitForTag("network-other")
        rule.onNodeWithTag("network-other").performClick()
        typeInto("ssid", name)
        rule.onNodeWithTag("ssid-next").performClick()
    }

    private fun signInDemo() {
        typeInto("email", FakeBackend.DEMO_EMAIL)
        typeInto("password", FakeBackend.DEMO_PASSWORD)
        rule.onNodeWithTag("submit").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("device-card-dev-relay")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun waitForTag(tag: String, timeout: Long = 5_000) {
        try {
            rule.waitUntil(timeout) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: Throwable) {
            rule.onRoot().printToLog("UIDUMP:$tag")   // shows what was on screen when the wait timed out
            throw e
        }
    }

    // ---- UI1: sign in / sign up ----
    @Test fun signInWithWrongPasswordShowsError() {
        typeInto("email", FakeBackend.DEMO_EMAIL); typeInto("password", "not-the-password")
        rule.onNodeWithTag("submit").performClick()
        waitForTag("error")
        rule.onNodeWithTag("error").assertIsDisplayed()
    }

    @Test fun signInWithDemoAccountShowsHome() {
        signInDemo()
        rule.onNodeWithText("My Home").assertIsDisplayed()
    }

    @Test fun signUpRejectsWrongCodeThenAcceptsRightOne() {
        rule.onNodeWithTag("toggleMode").performClick()
        typeInto("email", "new.user@example.com"); typeInto("password", "long-enough-pw"); typeInto("code", "000000")
        rule.onNodeWithTag("submit").performClick()
        waitForTag("error")
        typeInto("code", FakeBackend.VERIFICATION_CODE)
        rule.onNodeWithTag("submit").performClick()
        waitForTag("device-card-dev-relay")
    }

    // ---- Google sign-in ----
    @Test fun googleButtonIsHiddenWhenNotConfigured() {
        rule.onAllNodes(hasTestTag("google")).assertCountEquals(0)
    }

    @Test fun googleSignInSucceedsAndShowsHome() {
        showSignInWith(FakeGoogle(Result.success(GoogleAccount("id-token", "me@gmail.com", "Me"))))
        rule.onNodeWithTag("google").performClick()
        waitForTag("device-card-dev-relay")
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithText("Account: me@gmail.com").assertIsDisplayed()
    }

    @Test fun googleSignInFailureShowsTheMessage() {
        showSignInWith(FakeGoogle(Result.failure(IllegalStateException("No Google account is available on this device"))))
        rule.onNodeWithTag("google").performClick()
        waitForTag("error")
        rule.onNodeWithText("No Google account is available on this device").assertIsDisplayed()
    }

    // ---- password visibility and simple passwords ----
    @Test fun passwordIsHiddenUntilShownAndCanBeHiddenAgain() {
        typeInto("password", "simple")
        rule.onNodeWithTag("password").assert(!hasText("simple", substring = true))
        rule.onNodeWithTag("toggle-password").performClick()
        rule.onNodeWithTag("password").assert(hasText("simple", substring = true))
        rule.onNodeWithTag("toggle-password").performClick()
        rule.onNodeWithTag("password").assert(!hasText("simple", substring = true))
    }

    @Test fun signUpAcceptsASimplePassword() {
        rule.onNodeWithTag("toggleMode").performClick()
        typeInto("email", "simple.user@example.com"); typeInto("password", "1"); typeInto("code", FakeBackend.VERIFICATION_CODE)
        rule.onNodeWithTag("submit").performClick()
        waitForTag("tab-add")
    }

    @Test fun wifiPasswordCanBeShown() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        typeInto("wifi-password", "homewifi1")
        rule.onNodeWithTag("wifi-password").assert(!hasText("homewifi1", substring = true))
        rule.onNodeWithTag("toggle-wifi-password").performClick()
        rule.onNodeWithTag("wifi-password").assert(hasText("homewifi1", substring = true))
    }

    // ---- UI2/UI3: device list and toggle ----
    @Test fun offlineDeviceCannotBeToggled() {
        signInDemo()
        rule.onNodeWithTag("toggle-dev-garage").assertIsNotEnabled()
        rule.onNodeWithTag("device-card-dev-garage").assertIsDisplayed()
    }

    @Test fun roomFilterShowsOnlyThatRoom() {
        signInDemo()
        rule.onNodeWithTag("room-r-bed").performClick()
        waitForTag("device-card-dev-lamp")
        rule.onAllNodes(hasTestTag("device-card-dev-relay")).assertCountEquals(0)
    }

    @Test fun toggleSwitchesTheRelayAndConfirms() {
        signInDemo()
        val before = runBlocking { container.devices.state("dev-relay").first().on }
        rule.onNodeWithTag("toggle-dev-relay").performClick()
        rule.waitUntil(5_000) {
            runBlocking { container.devices.state("dev-relay").first().let { it.on != before && !it.pending } }
        }
    }

    @Test fun failedCommandShowsErrorOnTheCard() {
        signInDemo()
        container.backend.failCommands = true
        rule.onNodeWithTag("toggle-dev-lamp").performClick()
        // The card is a merged semantics node, so its error line is matched by text rather than by its inner tag.
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Cloud unreachable")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("device-card-dev-lamp").assertIsDisplayed()
    }

    // ---- UI4: timers ----
    @Test fun addAndDeleteACountdownTimer() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        rule.onNodeWithTag("section-timers-header").performClick()
        rule.onNodeWithTag("open-timers").performClick()
        rule.onNodeWithTag("add-timer").performClick()
        typeInto("minutes", "5")
        rule.onNodeWithTag("save-timer").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Countdown: 5 min")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Countdown: 5 min").assertIsDisplayed()
        val id = runBlocking { container.timers.timers("dev-relay").first().first().id }
        rule.onNodeWithTag("timer-delete-$id").performClick()
        waitForTag("no-timers")
    }

    @Test fun readOnlySchedulesAreShownWithoutEditControls() {
        val backend = FakeBackend.demo()
        runBlocking { backend.save(DeviceTimer("t1", "dev-relay", TimerKind.WEEKLY, true, minuteOfDay = 5 * 60 + 50, weekdayMask = 0b1001111)) }
        launchWith(backend, canEditTimers = false)
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        rule.onNodeWithTag("section-timers-header").performClick()
        rule.onNodeWithTag("open-timers").performClick()
        waitForTag("timer-t1")
        rule.onNodeWithTag("timers-readonly").assertIsDisplayed()
        rule.onNodeWithText("Turn on at 05:50 on Mon, Tue, Wed, Thu, Sun").assertIsDisplayed()
        rule.onAllNodes(hasTestTag("add-timer")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("timer-delete-t1")).assertCountEquals(0)
        rule.onNodeWithTag("timer-enabled-t1").assertIsNotEnabled()
    }

    private fun openNewTimerDialog() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        rule.onNodeWithTag("section-timers-header").performClick()
        rule.onNodeWithTag("open-timers").performClick()
        rule.onNodeWithTag("add-timer").performClick()
    }

    private fun chooseTimerKind(tag: String) {
        rule.onNodeWithTag("timer-kind").performClick()
        rule.onNodeWithTag(tag).performClick()
    }

    @Test fun timerTypeIsAListAndEachTypeShowsOnlyItsOwnFields() {
        openNewTimerDialog()
        // countdown (the default): just the minutes
        rule.onNodeWithTag("minutes").assertIsDisplayed()
        rule.onAllNodes(hasTestTag("timer-action")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("hour")).assertCountEquals(0)
        // daily: the on/off list and the time, no minutes, no weekdays
        chooseTimerKind("kind-DAILY")
        rule.onNodeWithTag("timer-action").assertIsDisplayed()
        rule.onNodeWithTag("hour").assertIsDisplayed()
        rule.onAllNodes(hasTestTag("minutes")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("day-0")).assertCountEquals(0)
        // weekly adds the weekdays
        chooseTimerKind("kind-WEEKLY")
        rule.onNodeWithTag("day-0").assertIsDisplayed()
        rule.onNodeWithTag("timer-action").assertIsDisplayed()
        // and back to countdown
        chooseTimerKind("kind-COUNTDOWN")
        rule.onNodeWithTag("minutes").assertIsDisplayed()
        rule.onAllNodes(hasTestTag("day-0")).assertCountEquals(0)
    }

    @Test fun aDailyTimerIsSavedWithTheChosenAction() {
        openNewTimerDialog()
        chooseTimerKind("kind-DAILY")
        rule.onNodeWithTag("timer-action").performClick()
        rule.onNodeWithTag("action-off").performClick()
        typeInto("hour", "22"); typeInto("minute", "30")
        rule.onNodeWithTag("save-timer").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Turn off every day at 22:30")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun weeklyTimerWithNoWeekdayIsRejected() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        rule.onNodeWithTag("section-timers-header").performClick()
        rule.onNodeWithTag("open-timers").performClick()
        rule.onNodeWithTag("add-timer").performClick()
        rule.onNodeWithTag("timer-kind").performClick()
        rule.onNodeWithTag("kind-WEEKLY").performClick()
        (0..4).forEach { rule.onNodeWithTag("day-$it").performClick() }   // the dialog defaults to Mon-Fri; switch them all off
        rule.onNodeWithTag("save-timer").performClick()
        waitForTag("timer-error")
    }

    // ---- UI5: pairing ----
    @Test fun pairingFlowAddsADevice() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        enterNetworkByName("HomeWifi"); typeInto("wifi-password", "correct horse")
        rule.onNodeWithTag("pair-start").performClick()
        waitForTag("pair-done", 10_000)
        rule.onNodeWithTag("pair-finish").performClick()
        waitForTag("device-card-dev-cand-1")
    }

    @Test fun theNewDeviceCanBeNamedWhenItIsAdded() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        enterNetworkByName("HomeWifi"); typeInto("wifi-password", "correct horse")
        rule.onNodeWithTag("pair-start").performClick()
        waitForTag("pair-done", 10_000)
        typeInto("pair-name", "Porch light")
        rule.onNodeWithTag("pair-finish").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Porch light")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun theSetupSectionFoldsAndUnfolds() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").assertIsDisplayed()                 // open by default: Scan needs no scrolling past anything
        rule.onNodeWithTag("fold-new").performClick()
        rule.onAllNodes(hasTestTag("scan")).assertCountEquals(0)
        rule.onNodeWithTag("fold-new").performClick()
        rule.onNodeWithTag("scan").assertIsDisplayed()
    }

    @Test fun pairingOn5GhzNetworkShowsSpecificError() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-2")
        rule.onNodeWithTag("candidate-cand-2").performClick()
        enterNetworkByName("HomeWifi-5G"); typeInto("wifi-password", "whatever")
        rule.onNodeWithTag("pair-start").performClick()
        waitForTag("pair-error", 10_000)
        rule.onNodeWithText("This network is 5 GHz; the device needs 2.4 GHz").assertIsDisplayed()
    }

    // ---- the shipped app has no seeded data ----
    private fun signInOnly() {
        typeInto("email", FakeBackend.DEMO_EMAIL)
        typeInto("password", FakeBackend.DEMO_PASSWORD)
        rule.onNodeWithTag("submit").performClick()
        waitForTag("tab-add")
    }

    @Test fun emptyAppShowsNoDevicesAndNoRooms() {
        launchWith(FakeBackend())
        signInOnly()
        waitForTag("empty")
        rule.onAllNodes(hasTestTag("device-card-dev-relay")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("room-r-living")).assertCountEquals(0)
    }

    @Test fun emptyAppListsNoFakeWifiCandidates() {
        launchWith(FakeBackend())
        signInOnly()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        Thread.sleep(2_000)   // scripted candidates would have appeared within 1 s
        rule.onAllNodes(hasTestTag("candidate-cand-1")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("candidate-cand-2")).assertCountEquals(0)
    }

    // ---- Bluetooth permission guidance ----
    /** Fakes of the platform scanner. An empty permission list makes the request return at once, with no dialog. */
    private class DeniedScanner(ctx: Context) : BleScanner(ctx) {
        override fun requiredPermissions(): Array<String> = emptyArray()
        override fun hasPermission() = false
        override fun canConnect() = false
    }

    private class ScanOnlyScanner(ctx: Context) : BleScanner(ctx) {
        override fun requiredPermissions(): Array<String> = emptyArray()
        override fun hasPermission() = true
        override fun canConnect() = false
        override fun scan() = emptyFlow<PairCandidate>()
    }

    private class FoundBleScanner(ctx: Context) : BleScanner(ctx) {
        override fun requiredPermissions(): Array<String> = emptyArray()
        override fun hasPermission() = true
        override fun canConnect() = true
        override fun scan() = kotlinx.coroutines.flow.flowOf(PairCandidate("AA:BB:CC:DD:EE:FF", "TUYA_", "Bluetooth \u00b7 -60 dBm"))
    }

    @Test fun aBluetoothFindIsInformationOnlyAndCannotBeSelected() {
        signInDemo()
        container.bleScanner = FoundBleScanner(InstrumentationRegistry.getInstrumentation().targetContext)
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("ble-AA:BB:CC:DD:EE:FF")
        rule.onAllNodes(hasTestTag("candidate-AA:BB:CC:DD:EE:FF")).assertCountEquals(0)   // not offered as something to pair
        waitForTag("candidate-cand-1")                                                      // Wi-Fi hotspots still are
    }

    private fun openAddTabWith(scanner: BleScanner) {
        signInDemo()
        container.bleScanner = scanner
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
    }

    @Test fun deniedBluetoothPermissionExplainsAndLinksToSettings() {
        openAddTabWith(DeniedScanner(InstrumentationRegistry.getInstrumentation().targetContext))
        waitForTag("permission-denied")
        rule.onNodeWithTag("open-settings").assertIsDisplayed()
    }

    @Test fun missingConnectPermissionExplainsWhatIsLost() {
        openAddTabWith(ScanOnlyScanner(InstrumentationRegistry.getInstrumentation().targetContext))
        waitForTag("names-limited")
        rule.onNodeWithTag("open-settings").assertIsDisplayed()
    }

    @Test fun grantedBluetoothPermissionShowsNoWarning() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onAllNodes(hasTestTag("permission-denied")).assertCountEquals(0)
        rule.onAllNodes(hasTestTag("names-limited")).assertCountEquals(0)
    }

    // ---- reported status, long-press rename, Wi-Fi list ----
    @Test fun openingADeviceShowsItsReportedStatus() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        rule.onNodeWithTag("section-status-header").performClick()
        waitForTag("report-cur_voltage")
        rule.onNodeWithText("230.1 V").assertIsDisplayed()
        rule.onNodeWithText("25.4 W").assertIsDisplayed()
        rule.onNodeWithText("1.234 kWh").assertIsDisplayed()
        rule.onNodeWithTag("report-updated").assertIsDisplayed()
    }

    @Test fun anOfflineDeviceExplainsWhyThereIsNoStatus() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-garage").performClick()
        rule.onNodeWithTag("section-status-header").performClick()
        waitForTag("report-error")
        rule.onNodeWithText("The device is offline").assertIsDisplayed()
    }

    @Test fun longPressingTheNameRenamesTheDevice() {
        signInDemo()
        rule.onNodeWithTag("device-card-dev-relay").performClick()
        waitForTag("device-name")
        rule.onNodeWithTag("device-name").performTouchInput { longClick() }
        waitForTag("rename-field")
        typeInto("rename-field", "Boiler")
        rule.onNodeWithTag("rename-save").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("device-name") and hasText("Boiler")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openNetworkList(scanner: WifiScanner) {
        launchWith(FakeBackend.demo(), scanner)
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        waitForTag("wifi-change")
        rule.onNodeWithTag("wifi-change").performClick()      // Change opens the full list
    }

    @Test fun wifiNetworksCanBePickedFromTheList() {
        openNetworkList(FakeWifiScanner(listOf(WifiNetwork("HomeNet", 2437, -40), WifiNetwork("Office", 2412, -55), WifiNetwork("SmartLife-AB12", 2437, -50))))
        waitForTag("network-HomeNet")
        waitForTag("network-Office")
        rule.onAllNodes(hasTestTag("network-SmartLife-AB12")).assertCountEquals(0)    // a Tuya setup hotspot is not a home network
        rule.onNodeWithTag("network-HomeNet").performClick()
        rule.onNodeWithTag("ssid-chosen").assertTextContains("HomeNet")
    }

    @Test fun theSearchBoxNarrowsALongList() {
        openNetworkList(FakeWifiScanner(listOf(WifiNetwork("HomeNet", 2437, -40), WifiNetwork("Office", 2412, -55), WifiNetwork("OfficeGuest", 2412, -60))))
        waitForTag("network-HomeNet")
        typeInto("network-search", "office")
        rule.onAllNodes(hasTestTag("network-HomeNet")).assertCountEquals(0)
        rule.onNodeWithTag("network-Office").assertIsDisplayed()
        rule.onNodeWithTag("network-OfficeGuest").assertIsDisplayed()
        typeInto("network-search", "zzz")
        waitForTag("networks-no-match")
    }

    @Test fun theNetworkThePhoneIsOnIsChosenFromTheStart() {
        launchWith(FakeBackend.demo(), FakeWifiScanner(listOf(WifiNetwork("HomeNet", 2437, -40)), current = "HomeNet"))
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("ssid-chosen") and hasText("HomeNet")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("pair-start").assertIsEnabled()
    }

    @Test fun aFiveGhzOnlyNetworkIsListedButFlagged() {
        openNetworkList(FakeWifiScanner(listOf(WifiNetwork("HomeNet5G", 5180, -35))))
        waitForTag("network-HomeNet5G")
        rule.onNodeWithTag("network-HomeNet5G").assertTextContains("5 GHz only", substring = true)
        rule.onNodeWithTag("network-HomeNet5G").performClick()
        waitForTag("only-5ghz-warning")
        rule.onNodeWithTag("pair-start").assertIsNotEnabled()
    }

    @Test fun aDualBandNetworkIsListedOnceAndNotFlagged() {
        openNetworkList(FakeWifiScanner(listOf(WifiNetwork("HomeNet", 5180, -30), WifiNetwork("HomeNet", 2447, -60))))
        waitForTag("network-HomeNet")
        rule.onAllNodes(hasText("5 GHz only", substring = true)).assertCountEquals(0)
        rule.onNodeWithTag("network-HomeNet").performClick()
        rule.onAllNodes(hasTestTag("only-5ghz-warning")).assertCountEquals(0)
    }

    @Test fun withoutAnyNetworksTheNameCanStillBeTyped() {
        signInDemo()
        rule.onNodeWithTag("tab-add").performClick()
        rule.onNodeWithTag("scan").performClick()
        waitForTag("candidate-cand-1")
        rule.onNodeWithTag("candidate-cand-1").performClick()
        waitForTag("networks-empty")
        enterNetworkByName("MyNetwork")
        rule.onNodeWithTag("pair-start").assertIsEnabled()
    }

    // ---- settings ----
    @Test fun settingsShowsAccountAndSignsOut() {
        signInDemo()
        rule.onNodeWithTag("tab-settings").performClick()
        rule.onNodeWithTag("account").assertIsDisplayed()
        rule.onNodeWithTag("sign-out").performClick()
        waitForTag("email")
    }
}
