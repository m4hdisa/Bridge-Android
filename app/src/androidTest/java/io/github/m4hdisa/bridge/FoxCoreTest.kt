package io.github.m4hdisa.bridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Arman VPN's core is a Linux program built for servers; this shows it runs on Android as it is:
 * it starts from the app's library folder, opens its control API, and answers with no account.
 * Signing in needs a real Mozilla account, so that part is tested by hand.
 */
@RunWith(AndroidJUnit4::class)
class FoxCoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theCoreStartsAndAnswersOnAndroid() {
        assertTrue("libfox.so is in the APK", FoxCore.isAvailable(context))
        val core = FoxCore.get(context)
        assertEquals(emptyList<Fox.Account>(), core.accounts())
        // A second call finds the running core.
        assertEquals(emptyList<Fox.Account>(), core.accounts())
    }
}
