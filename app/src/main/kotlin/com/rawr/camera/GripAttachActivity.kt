package com.rawr.camera

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Rawr 17U fork: opened by the system when the Photography Kit grip is attached and Rawr is chosen for it. Choosing
 * it (with "always") keeps the USB permission for the grip; this only brings Rawr's viewfinder to the front, where
 * GripUsbReader reads the grip.
 */
class GripAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.rawr.camera.integration.GripSettings.markSeen(this)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
