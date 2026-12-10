package com.openzeekr.app.energy

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.openzeekr.app.MainActivity

/**
 * Transparent Share-sheet receiver ("Estimate battery (OpenZeekr)") for Google Maps / Waze pins
 * and `geo:` links. Forwards the destination query into [MainActivity] -> Trackers -> Smart Range
 * & Trip Estimator without conflicting with [com.openzeekr.app.SendToCarActivity].
 */
class EstimateTripActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raw = when {
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT)
            intent?.action == Intent.ACTION_VIEW && intent.dataString?.startsWith("geo:") == true ->
                intent.dataString
            else -> null
        }?.trim().orEmpty()

        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (raw.isNotEmpty()) {
                putExtra(TripEstimateDeepLink.EXTRA_ESTIMATE_QUERY, raw)
            }
        }
        startActivity(launch)
        finish()
    }
}
