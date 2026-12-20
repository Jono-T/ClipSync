package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FirebaseSetupTest {
    @Test
    fun `default Firebase app exists without google-services json`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("gen-lang-client-0831085127", FirebaseApp.getInstance().options.projectId)
        assert(context is ClipBridgeApp)
    }
}
