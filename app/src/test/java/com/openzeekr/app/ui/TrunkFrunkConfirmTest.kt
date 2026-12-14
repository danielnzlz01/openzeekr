package com.openzeekr.app.ui

import com.openzeekr.app.remote.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrunkFrunkConfirmTest {
    @Test
    fun `trunk and frunk commands always require confirmation`() {
        assertEquals(
            TrunkFrunkConfirmAction.TRUNK_OPEN_POWERED,
            trunkFrunkConfirmActionFor(Command.TRUNK_OPEN, poweredOrBle = false),
        )
        assertEquals(
            TrunkFrunkConfirmAction.TRUNK_OPEN_POWERED,
            trunkFrunkConfirmActionFor(Command.TRUNK_UNLOCK, poweredOrBle = true),
        )
        assertEquals(
            TrunkFrunkConfirmAction.TRUNK_UNLOCK_LATCH,
            trunkFrunkConfirmActionFor(Command.TRUNK_UNLOCK, poweredOrBle = false),
        )
        assertEquals(
            TrunkFrunkConfirmAction.TRUNK_CLOSE_POWERED,
            trunkFrunkConfirmActionFor(Command.TRUNK_LOCK, poweredOrBle = true),
        )
        assertEquals(
            TrunkFrunkConfirmAction.FRUNK_OPEN,
            trunkFrunkConfirmActionFor(Command.FRONT_TRUNK, poweredOrBle = false),
        )
    }

    @Test
    fun `non-trunk commands do not trigger trunk confirmation`() {
        assertNull(trunkFrunkConfirmActionFor(Command.LOCK, poweredOrBle = true))
        assertNull(trunkFrunkConfirmActionFor(Command.UNLOCK, poweredOrBle = true))
        assertNull(trunkFrunkConfirmActionFor(Command.AC_ON, poweredOrBle = true))
        assertNull(trunkFrunkConfirmActionFor(Command.FLASH, poweredOrBle = true))
        assertNull(trunkFrunkConfirmActionFor(Command.WINDOW_CLOSE, poweredOrBle = true))
    }
}
