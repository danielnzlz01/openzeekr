package com.openzeekr.app.foldable

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FoldableLayoutTest {

    @Test
    fun computeLayoutState_keepsCoverScreenAndSplitScreenInPhoneMode() {
        val cover = FoldableMetrics.computeLayoutState(screenWidthDp = 384, userEnabled = true)
        assertFalse(cover.useExpandedChrome)
        assertFalse(cover.useDualPaneVehicle)
        assertEquals(384, cover.contentWidthEstimateDp)

        val narrowSplit = FoldableMetrics.computeLayoutState(screenWidthDp = 420, userEnabled = true)
        assertFalse(narrowSplit.useExpandedChrome)
        assertFalse(narrowSplit.useDualPaneVehicle)
    }

    @Test
    fun computeLayoutState_enablesNavRailAndDualPaneOnUnfoldedZFold() {
        // Typical Galaxy Z Fold unfolded inner display (~680–760 dp)
        val fold = FoldableMetrics.computeLayoutState(screenWidthDp = 700, userEnabled = true)
        assertTrue(fold.useExpandedChrome)
        assertTrue(fold.useDualPaneVehicle)
        assertEquals(700 - FoldableMetrics.RAIL_WIDTH_DP, fold.contentWidthEstimateDp)

        // Medium wide (~610 dp): uses Nav Rail, but keeps single-pane Vehicle until >= 560 dp content
        val medium = FoldableMetrics.computeLayoutState(screenWidthDp = 610, userEnabled = true)
        assertTrue(medium.useExpandedChrome)
        assertFalse(medium.useDualPaneVehicle)
    }

    @Test
    fun computeLayoutState_respectsUserOptOutToggle() {
        val disabled = FoldableMetrics.computeLayoutState(screenWidthDp = 740, userEnabled = false)
        assertFalse(disabled.useExpandedChrome)
        assertFalse(disabled.useDualPaneVehicle)
    }

    @Test
    fun shouldUseTwoColumns_adaptsToLocalPaneWidthSoCompanionPaneNeverSquishes() {
        // Right companion pane inside Dual-Pane Cockpit (~310 dp) -> 1 column!
        assertFalse(FoldableMetrics.shouldUseTwoColumns(paneWidthDp = 310, userEnabled = true))
        // Cover screen (~384 dp) -> 1 column!
        assertFalse(FoldableMetrics.shouldUseTwoColumns(paneWidthDp = 384, userEnabled = true))
        // Full-width Telemetry / Automations / Security pane (~618 dp) -> 2 columns!
        assertTrue(FoldableMetrics.shouldUseTwoColumns(paneWidthDp = 618, userEnabled = true))
        // Disabled by user -> always 1 column
        assertFalse(FoldableMetrics.shouldUseTwoColumns(paneWidthDp = 700, userEnabled = false))
    }

    @Test
    fun companionPaneWireRoundTripAndFullWidthTabRules() {
        assertEquals(CompanionPane.TELEMETRY, CompanionPane.fromWire(null))
        assertEquals(CompanionPane.TELEMETRY, CompanionPane.fromWire("unknown"))
        assertEquals(CompanionPane.SECURITY, CompanionPane.fromWire("security"))
        assertEquals(CompanionPane.PARKING, CompanionPane.fromWire("PARKING"))
        assertEquals(CompanionPane.AUTOMATIONS, CompanionPane.fromWire("automations"))

        assertTrue(FoldableMetrics.usesFullWidthPane("VEHICLE"))
        assertTrue(FoldableMetrics.usesFullWidthPane("TELEMETRY"))
        assertTrue(FoldableMetrics.usesFullWidthPane("PARKING"))
        assertTrue(FoldableMetrics.usesFullWidthPane("SECURITY"))
        assertTrue(FoldableMetrics.usesFullWidthPane("AUTOMATIONS"))
        assertFalse(FoldableMetrics.usesFullWidthPane("SETTINGS"))
        assertFalse(FoldableMetrics.usesFullWidthPane("SCHEDULE"))
        assertFalse(FoldableMetrics.usesFullWidthPane("KEY"))
    }
}
