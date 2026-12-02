package com.openzeekr.app.resilience

import android.content.Context
import com.openzeekr.app.R
import java.util.Locale

/**
 * Classifies cloud / network command errors across all background automations so transient
 * signal drops and sleeping-car errors (`088028`, socket/DNS timeouts, `5xx`) retry automatically
 * with bounded backoff while permanent state/auth errors stop cleanly.
 */
object CloudRetryPolicy {

    enum class FailureKind {
        TRANSIENT_NETWORK_OR_OFFLINE,
        PERMANENT,
    }

    /** Auto Sunshade retry schedule: 30s -> 90s -> 3m. */
    val SUNSHADE_BACKOFF_SEC = intArrayOf(30, 90, 180)

    /** Smart Climate initial wake/start retry schedule: 15s -> 45s -> 90s. */
    val CLIMATE_START_BACKOFF_SEC = intArrayOf(15, 45, 90)

    /** Smart Climate 2nd-tap Hard-Stop (`AC=false`) retry schedule: 15s -> 30s -> 60s -> 2m. */
    val CLIMATE_STOP_BACKOFF_SEC = intArrayOf(15, 30, 60, 120)

    /** Urgent Rain-Guard Window Close retry schedule: 30s -> 1m -> 2m -> 3m -> 5m. */
    val URGENT_WINDOW_CLOSE_BACKOFF_SEC = intArrayOf(30, 60, 120, 180, 300)

    /** Sentry `ntfy` on-demand snapshot download retry schedule: 15s -> 45s -> 90s. */
    val NTFY_SNAPSHOT_BACKOFF_SEC = intArrayOf(15, 45, 90)

    /** Sentry `ntfy` Flash + Horn retry schedule: 10s -> 25s. */
    val FLASH_HORN_BACKOFF_SEC = intArrayOf(10, 25)

    private val HTTP_5XX_RE = Regex("""\b(?:http\s*)?(500|502|503|504)\b""")

    fun classify(rawMessage: String?, requireLocked: Boolean = true): FailureKind {
        val msg = rawMessage?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (msg.isEmpty()) return FailureKind.TRANSIENT_NETWORK_OR_OFFLINE

        // Permanent auth, region, capability, or (optionally) car-unlocked rejections that retrying won't fix.
        val permanentTokens = buildList {
            add("079020")
            add("036708")
            add("http 400")
            add("http 401")
            add("http 403")
            add("http 404")
            add("unauthorized")
            add("invalid token")
            add("token expired")
            add("session expired")
            add("not signed in")
            add("no vin")
            add("sign in")
            add("unavailable in region")
            add("not supported")
            if (requireLocked) {
                add("not locked")
                add("unlocked")
            }
        }
        if (permanentTokens.any { it in msg }) {
            return FailureKind.PERMANENT
        }
        return FailureKind.TRANSIENT_NETWORK_OR_OFFLINE
    }

    fun isTransient(rawMessage: String?, requireLocked: Boolean = true): Boolean =
        classify(rawMessage, requireLocked) == FailureKind.TRANSIENT_NETWORK_OR_OFFLINE

    /**
     * Returns the delay in seconds before retry [attemptIndex] (`0` = 1st retry after initial
     * failure), or `null` once all retries in [scheduleSec] have been exhausted.
     */
    fun nextDelaySeconds(attemptIndex: Int, scheduleSec: IntArray): Int? =
        if (attemptIndex in scheduleSec.indices) scheduleSec[attemptIndex] else null

    /** Friendly short reason for notification banners (avoids raw TSP codes/Java class names). */
    fun friendlyReason(context: Context, rawMessage: String?): String {
        val msg = rawMessage?.trim().orEmpty()
        val lower = msg.lowercase(Locale.ROOT)
        return when {
            "088028" in lower || "offline" in lower || "queue" in lower ->
                context.getString(R.string.resilience_err_car_offline)
            "unable to resolve host" in lower || "unknownhost" in lower ||
                "enetunreach" in lower || "network is unreachable" in lower ||
                "failed to connect" in lower || "no address" in lower ->
                context.getString(R.string.resilience_err_no_signal)
            "timeout" in lower || "timed out" in lower || "sockettimeout" in lower ->
                context.getString(R.string.resilience_err_timeout)
            HTTP_5XX_RE.containsMatchIn(lower) ->
                context.getString(R.string.resilience_err_server)
            msg.isBlank() -> context.getString(R.string.resilience_err_no_signal)
            msg.length > 48 -> msg.take(45) + "…"
            else -> msg
        }
    }
}
