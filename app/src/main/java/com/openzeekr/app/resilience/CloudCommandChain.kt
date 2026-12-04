package com.openzeekr.app.resilience

import com.openzeekr.app.net.model.ServiceParameter
import com.openzeekr.app.net.model.VehicleStatusBean
import com.openzeekr.app.remote.CallResult
import com.openzeekr.app.remote.Command
import com.openzeekr.app.remote.RemoteControlRepository
import com.openzeekr.app.util.Logx
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes chained & concurrent Zeekr Cloud remote commands so a second command never collides
 * with a previous command still executing on the car's T-Box/BCM.
 *
 * - Process-wide [Mutex] prevents cross-worker races (e.g., Overheat + SmartClimate + SecureAll).
 * - Enforces a minimum inter-command spacing ([minGapMs]) since the last cloud command completed.
 * - Retries transient T-Box busy / settling rejections (`037005`, "busy", "in progress",
 *   "executing", "try again", or `requiresLocked` immediately following a LOCK) with bounded backoff.
 */
object CloudCommandChain {

    const val DEFAULT_MIN_GAP_MS = 2_500L
    private val RETRY_DELAYS_MS = longArrayOf(3_000L, 5_000L)

    private val mutex = Mutex()
    @Volatile
    private var lastCommandAtMs: Long = 0L

    /**
     * Pure classifier for transient Zeekr TSP / T-Box "previous command still in progress" errors
     * where waiting a few seconds and retrying succeeds cleanly.
     */
    fun isTransientBusyError(message: String?): Boolean {
        val m = message?.trim()?.lowercase().orEmpty()
        if (m.isEmpty()) return false
        return m.contains("037005") ||
            m.contains("busy") ||
            m.contains("in progress") ||
            m.contains("executing") ||
            m.contains("processing") ||
            m.contains("try again") ||
            m.contains("conflict") ||
            m.contains("too frequent") ||
            m.contains("rate") ||
            m.contains("must be locked")
    }

    /**
     * Executes a single remote cloud command through the serialized chain mutex, waiting at least
     * [minGapMs] after the previous command and retrying up to 2× on transient T-Box busy errors.
     */
    suspend fun <T> sendSerialized(
        label: String,
        minGapMs: Long = DEFAULT_MIN_GAP_MS,
        maxRetries: Int = RETRY_DELAYS_MS.size,
        retryDelaysMs: LongArray = RETRY_DELAYS_MS,
        block: suspend () -> CallResult<T>,
    ): CallResult<T> = mutex.withLock {
        val sinceLast = System.currentTimeMillis() - lastCommandAtMs
        if (lastCommandAtMs > 0L && sinceLast in 0L until minGapMs) {
            delay(minGapMs - sinceLast)
        }
        var attempt = 0
        while (true) {
            val res = block()
            lastCommandAtMs = System.currentTimeMillis()
            if (res is CallResult.Ok) return@withLock res
            val err = res as CallResult.Err
            if (attempt >= maxRetries || retryDelaysMs.isEmpty() || !isTransientBusyError(err.message)) {
                return@withLock res
            }
            val backoff = retryDelaysMs[attempt.coerceAtMost(retryDelaysMs.lastIndex)]
            runCatching {
                Logx.d("chain", "$label got busy/settling error (${err.message}) -> retrying in ${backoff}ms (attempt ${attempt + 1}/$maxRetries)")
            }
            attempt++
            delay(backoff)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    /** Convenience overload for [RemoteControlRepository.send]. */
    suspend fun sendCommand(
        control: RemoteControlRepository,
        cmd: Command,
        extraParams: List<ServiceParameter> = emptyList(),
        minGapMs: Long = DEFAULT_MIN_GAP_MS,
        maxRetries: Int = RETRY_DELAYS_MS.size,
    ) = sendSerialized(
        label = cmd.name,
        minGapMs = minGapMs,
        maxRetries = maxRetries,
    ) {
        control.send(cmd, extraParams)
    }

    /**
     * Polls `control.status()` up to [maxWaitMs] until [predicate] returns `true` (used when step N+1
     * physically depends on step N finishing — e.g. tailgate closed before LOCK, or LOCK confirmed
     * before SENTINEL_ON). Returns the latest [VehicleStatusBean] observed (or `null` if status failed).
     */
    suspend fun awaitStatusCondition(
        control: RemoteControlRepository,
        initialDelayMs: Long = 2_500L,
        pollIntervalMs: Long = 3_000L,
        maxWaitMs: Long = 12_000L,
        predicate: (VehicleStatusBean) -> Boolean,
    ): Pair<Boolean, VehicleStatusBean?> {
        val deadline = System.currentTimeMillis() + maxWaitMs
        if (initialDelayMs > 0L) delay(initialDelayMs)
        var lastBean: VehicleStatusBean? = null
        while (true) {
            when (val st = control.status()) {
                is CallResult.Ok -> {
                    lastBean = st.value
                    if (predicate(st.value)) {
                        return true to lastBean
                    }
                }
                is CallResult.Err -> Unit
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) return false to lastBean
            delay(minOf(pollIntervalMs, remaining))
        }
    }
}
