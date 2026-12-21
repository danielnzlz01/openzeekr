package com.openzeekr.app.ui

import android.content.Context
import com.openzeekr.app.R
import java.util.Locale

/**
 * Shared UI display formatters ensuring raw internal wire keys, `SNAKE_CASE` tokens, or raw
 * numeric status codes never leak verbatim into visible OpenZeekr screens.
 */
object UiTokenFormat {

    /**
     * Converts an unmapped wire token (e.g. `PRECONDITION_CHECK_FAILED`, `error_bind`, `PARK_SNAP`)
     * into human-readable Title Case (`Precondition Check Failed`, `Error Bind`, `Park Snap`).
     * Returns [fallback] for blank strings or pure numeric/hex status codes (e.g. `"5"`, `"0x2201"`).
     */
    fun humanizeToken(raw: String?, fallback: String = "—"): String {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return fallback
        if (clean.all { it.isDigit() || it == '-' || it == '+' || it == '.' }) return fallback
        if (clean.startsWith("0x", ignoreCase = true) || clean.startsWith("#")) return fallback
        val words = clean.split('_', '-', ' ')
            .filter { it.isNotBlank() }
            .map { w ->
                w.lowercase(Locale.ROOT).replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                }
            }
        return if (words.isEmpty()) fallback else words.joinToString(" ")
    }

    /** Formats a `CarLogsStore.lastTransport` wire token (`park_snap`, `bt`, `ntfy`, `cloud`) for UI badges. */
    fun formatCarLogsTransport(context: Context, transport: String): String =
        formatCarLogsTransportPure(
            transport = transport,
            parkSnapLabel = context.getString(R.string.telemetry_pill_park_snap),
            cloudLabel = context.getString(R.string.telemetry_tag_cloud),
        )

    /** Pure formatter for unit tests. */
    internal fun formatCarLogsTransportPure(
        transport: String,
        parkSnapLabel: String = "Park snap",
        cloudLabel: String = "Cloud",
    ): String = when (transport.trim().lowercase(Locale.ROOT)) {
        "" -> "BT"
        "bt", "bluetooth" -> "BT"
        "ntfy" -> "ntfy"
        "park_snap" -> parkSnapLabel
        "cloud" -> cloudLabel
        else -> humanizeToken(transport, fallback = "BT")
    }
}
