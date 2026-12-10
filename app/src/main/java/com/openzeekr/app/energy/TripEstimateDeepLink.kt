package com.openzeekr.app.energy

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

data class TripEstimateRequest(
    val token: Long,
    val queryText: String,
    val openTrackersTab: Boolean = true,
)

/**
 * In-process deep-link bus for sharing a Google Maps / Waze destination or `geo:` pin straight
 * into Trackers -> Smart Range & Trip Estimator.
 */
object TripEstimateDeepLink {
    const val EXTRA_ESTIMATE_QUERY = "com.openzeekr.EXTRA_ESTIMATE_QUERY"

    private val seq = AtomicLong(1L)
    private val _pending = MutableStateFlow<TripEstimateRequest?>(null)
    val pending: StateFlow<TripEstimateRequest?> = _pending.asStateFlow()

    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val raw = when {
            intent.hasExtra(EXTRA_ESTIMATE_QUERY) -> intent.getStringExtra(EXTRA_ESTIMATE_QUERY)
            intent.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT)
            intent.action == Intent.ACTION_VIEW && intent.dataString?.startsWith("geo:") == true ->
                intent.dataString
            else -> null
        }?.trim().orEmpty()
        if (raw.isEmpty()) return
        _pending.value = TripEstimateRequest(
            token = seq.incrementAndGet(),
            queryText = raw,
            openTrackersTab = true,
        )
    }

    fun markTrackersOpened(token: Long) {
        val cur = _pending.value ?: return
        if (cur.token == token) {
            _pending.value = cur.copy(openTrackersTab = false)
        }
    }

    fun consume(token: Long) {
        val cur = _pending.value ?: return
        if (cur.token == token) {
            _pending.value = null
        }
    }
}
