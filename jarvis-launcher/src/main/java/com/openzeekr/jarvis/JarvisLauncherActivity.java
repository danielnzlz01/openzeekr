package com.openzeekr.jarvis;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Ultra-lightweight standalone launcher ("Jarvis", package {@code com.openzeekr.jarvis}) so
 * "Hey Google, open Jarvis" / "Hey Google, abre Jarvis" routes straight into OpenZeekr's
 * instant-listen {@code VoiceTriggerActivity} instead of OpenZeekr's main screen.
 */
public final class JarvisLauncherActivity extends Activity {

    private static final String ACTION_JARVIS_VOICE = "com.openzeekr.app.ACTION_JARVIS_VOICE";
    private static final String OPENZEEKR_PKG = "com.openzeekr.app";
    private static final String VOICE_ACTIVITY = "com.openzeekr.app.voice.VoiceTriggerActivity";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent target = new Intent(ACTION_JARVIS_VOICE);
        target.setClassName(OPENZEEKR_PKG, VOICE_ACTIVITY);
        target.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(target);
            overridePendingTransition(0, 0);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.openzeekr_missing, Toast.LENGTH_LONG).show();
        }
        finish();
    }
}
