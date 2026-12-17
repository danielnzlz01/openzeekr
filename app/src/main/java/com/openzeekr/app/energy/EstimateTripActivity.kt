package com.openzeekr.app.energy

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.openzeekr.app.MainActivity

/**
 * Transparent Share-sheet receiver ("Estimate battery (OpenZeekr)") for Google Maps shared places,
 * `maps.app.goo.gl` short links, and `geo:` links. Forwards the destination payload into
 * [MainActivity] -> Trackers -> Smart Range & Trip Estimator without conflicting with
 * [com.openzeekr.app.SendToCarActivity].
 */
class EstimateTripActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val parts = buildList {
            if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
                intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()?.takeIf(String::isNotBlank)?.let { add(it) }
                intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf(String::isNotBlank)?.let { add(it) }
                intent.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount) {
                        cd.getItemAt(i)?.coerceToText(this@EstimateTripActivity)?.toString()?.trim()
                            ?.takeIf(String::isNotBlank)?.let { add(it) }
                    }
                }
            } else if (intent?.action == Intent.ACTION_VIEW && intent.dataString?.startsWith("geo:") == true) {
                intent.dataString?.trim()?.takeIf(String::isNotBlank)?.let { add(it) }
            }
        }.distinct()
        val raw = parts.joinToString("\n").trim()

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
