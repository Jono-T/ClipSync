package com.example

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions

/**
 * Sets up Firebase before any screen, service or receiver touches Firestore.
 *
 * Builds that include google-services.json (AI Studio) are set up automatically by Firebase
 * before this runs. Builds without it (the GitHub Actions APK: the file is gitignored) would
 * crash on launch with "Default FirebaseApp is not initialized", so they get the same project
 * the Chrome extension uses (extension/src/config.js).
 */
class ClipBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (FirebaseApp.getApps(this).isEmpty()) {
            Log.i("ClipBridgeApp", "No google-services.json in this build; using the bundled Firebase project")
            FirebaseApp.initializeApp(this, FALLBACK_OPTIONS)
        }
    }

    companion object {
        val FALLBACK_OPTIONS: FirebaseOptions = FirebaseOptions.Builder()
            .setProjectId("gen-lang-client-0831085127")
            .setApiKey("AIzaSyCFKKyibrRiWPoJHQ3-4yn14uEw75ewjiY")
            .setApplicationId("1:707185044564:web:74f56f64ac122422da91c1")
            .setGcmSenderId("707185044564")
            .setStorageBucket("gen-lang-client-0831085127.firebasestorage.app")
            .build()
    }
}
