package com.openzeekr.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.openzeekr.app.R
import com.openzeekr.app.remote.Command
import com.openzeekr.app.ui.theme.Brand

/**
 * Safety confirmation actions for trunk/tailgate and frunk/hood actuation so an accidental single
 * tap (or unlocked pocket press) cannot swing the powered tailgate into a low ceiling, wall, or
 * nearby car, or pop the manual-close frunk latch unexpectedly.
 */
enum class TrunkFrunkConfirmAction {
    TRUNK_OPEN_POWERED,
    TRUNK_CLOSE_POWERED,
    TRUNK_UNLOCK_LATCH,
    FRUNK_OPEN,
}

/** Snapshot of a user-initiated trunk/frunk action awaiting explicit confirmation. */
internal data class PendingClosureConfirm(
    val action: TrunkFrunkConfirmAction,
    val onConfirm: () -> Unit,
)

/**
 * Maps a [Command] to the confirmation prompt it requires, or `null` if the command does not
 * actuate the trunk or frunk.
 *
 * [poweredOrBle] is true when a powered tailgate (`caps.tailgate`) or live BLE digital-key session
 * will physically motor/pop the tailgate open on [Command.TRUNK_UNLOCK].
 */
fun trunkFrunkConfirmActionFor(cmd: Command, poweredOrBle: Boolean): TrunkFrunkConfirmAction? = when (cmd) {
    Command.TRUNK_OPEN -> TrunkFrunkConfirmAction.TRUNK_OPEN_POWERED
    Command.TRUNK_LOCK -> TrunkFrunkConfirmAction.TRUNK_CLOSE_POWERED
    Command.TRUNK_UNLOCK -> if (poweredOrBle) {
        TrunkFrunkConfirmAction.TRUNK_OPEN_POWERED
    } else {
        TrunkFrunkConfirmAction.TRUNK_UNLOCK_LATCH
    }
    Command.FRONT_TRUNK -> TrunkFrunkConfirmAction.FRUNK_OPEN
    else -> null
}

@Composable
internal fun TrunkFrunkConfirmDialog(
    action: TrunkFrunkConfirmAction,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val (titleRes, bodyRes, confirmRes) = when (action) {
        TrunkFrunkConfirmAction.TRUNK_OPEN_POWERED -> Triple(
            R.string.confirm_trunk_open_title,
            R.string.confirm_trunk_open_body,
            R.string.vehicle_label_open,
        )
        TrunkFrunkConfirmAction.TRUNK_CLOSE_POWERED -> Triple(
            R.string.confirm_trunk_close_title,
            R.string.confirm_trunk_close_body,
            R.string.vehicle_label_close,
        )
        TrunkFrunkConfirmAction.TRUNK_UNLOCK_LATCH -> Triple(
            R.string.confirm_trunk_unlock_title,
            R.string.confirm_trunk_unlock_body,
            R.string.vehicle_unlock,
        )
        TrunkFrunkConfirmAction.FRUNK_OPEN -> Triple(
            R.string.confirm_frunk_open_title,
            R.string.confirm_frunk_open_body,
            R.string.vehicle_label_open,
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = Brand.energy) },
        title = { Text(stringResource(titleRes)) },
        text = { Text(stringResource(bodyRes)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Brand.energy,
                    contentColor = Brand.onEnergy,
                ),
            ) {
                Text(stringResource(confirmRes))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_cancel))
            }
        },
    )
}
