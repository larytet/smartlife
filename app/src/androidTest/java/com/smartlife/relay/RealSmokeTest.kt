package com.smartlife.relay

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Launch check for the "real" flavor, whose startup differs from the demo build (cloud-backed container, no sign-in).
 * A startup crash there once went unnoticed because every other test runs the demo flavor. Skipped in the demo flavor.
 * Run with: ./gradlew :app:connectedRealDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.smartlife.relay.RealSmokeTest
 */
class RealSmokeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun real() = assumeTrue("only meaningful in the real flavor", BuildConfig.TUYA_CLOUD_ACCESS_ID.isNotBlank())

    @Test fun appStartsStraightIntoTheHomeScreenWithoutSigningIn() {
        real()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("tab-add")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun addScreenShowsTheSetupInstructions() {
        real()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("tab-add")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("tab-add").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("scan")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun settingsShowsTheCloudBackend() {
        real()
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("tab-settings")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("tab-settings").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("(Tuya cloud)", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }
}
