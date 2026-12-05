package com.openzeekr.app.sentryntfy

import android.content.Context
import android.content.Intent
import com.openzeekr.app.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Isolated deep-link coordinator for tapping a Sentry camera alert notification:
 * routes [MainActivity] / [com.openzeekr.app.ui.AppRoot] directly to the **Security** tab and
 * auto-opens the specific [SentryNtfyEvent] inside the zoomable full-screen photo viewer.
 */
object SentryDeepLink {

    const val EXTRA_OPEN_SECURITY_TAB = "openzeekr.extra.OPEN_SECURITY_TAB"
    const val EXTRA_OPEN_SENTRY_EVENT_ID = "openzeekr.extra.OPEN_SENTRY_EVENT_ID"

    data class Request(
        val eventId: String?,
        val openSecurityTab: Boolean,
        val token: Long,
    )

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending.asStateFlow()

    @Volatile
    private var nextToken: Long = 1L

    fun buildEventLaunchIntent(context: Context, eventId: String): Intent =
        Intent(context.applicationContext, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_OPEN_SECURITY_TAB, true)
            putExtra(EXTRA_OPEN_SENTRY_EVENT_ID, eventId)
        }

    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val openTab = intent.getBooleanExtra(EXTRA_OPEN_SECURITY_TAB, false)
        val eventId = intent.getStringExtra(EXTRA_OPEN_SENTRY_EVENT_ID)?.trim()?.takeIf { it.isNotEmpty() }
        if (!openTab && eventId == null) return
        // Remove extras so configuration changes / activity recreations do not replay an already-handled tap.
        intent.removeExtra(EXTRA_OPEN_SECURITY_TAB)
        intent.removeExtra(EXTRA_OPEN_SENTRY_EVENT_ID)
        _pending.value = Request(
            eventId = eventId,
            openSecurityTab = true,
            token = nextToken++,
        )
    }

    /** Clears the tab-navigation flag while preserving `eventId` until [SentryNtfySection] opens the viewer. */
    fun markSecurityTabOpened(token: Long) {
        val cur = _pending.value ?: return
        if (cur.token != token) return
        if (cur.eventId == null) {
            _pending.value = null
        } else {
            _pending.value = cur.copy(openSecurityTab = false)
        }
    }

    /** Consumes the pending photo-viewer open request once [SentryNtfySection] has opened the dialog. */
    fun consumeEvent(token: Long) {
        val cur = _pending.value ?: return
        if (cur.token == token) {
            _pending.value = null
        }
    }

    internal fun postForTest(eventId: String?): Long {
        val tok = nextToken++
        _pending.value = Request(
            eventId = eventId?.trim()?.takeIf { it.isNotEmpty() },
            openSecurityTab = true,
            token = tok,
        )
        return tok
    }

    internal fun resetForTest() {
        _pending.value = null
    }
}
