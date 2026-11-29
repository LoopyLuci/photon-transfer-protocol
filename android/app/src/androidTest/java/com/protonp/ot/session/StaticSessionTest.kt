package com.protonp.ot.session

import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.protonp.ot.HiltTestActivity
import com.protonp.ot.core.ProtonpResult
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * Instrumented scanner session lifecycle test.
 *
 * Verifies that the scanner session can be started, and then cancelled or
 * stopped, without a real camera. `FakeCameraModule` supplies a deterministic
 * camera controller; it binds successfully but produces no tiles, so the
 * tests assert lifecycle transitions only, not decoding.
 *
 * `start` needs a [androidx.lifecycle.LifecycleOwner] and a [PreviewView], so
 * the session is started inside a real activity launched by [ActivityScenario].
 *
 * `HiltAndroidRule` must be ordered before any rule that triggers injection.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class StaticSessionTest {

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @Inject lateinit var sessionFactory: SessionFactory

    @Before
    fun inject() {
        hiltRule.inject()
    }

    @Test
    fun sessionStartsAndThenCancels() = runBlocking {
        ActivityScenario.launch(HiltTestActivity::class.java).use { scenario ->
            lateinit var activity: HiltTestActivity
            lateinit var previewView: PreviewView
            scenario.onActivity { host ->
                activity = host
                previewView = PreviewView(host)
            }

            val session = sessionFactory.createScanner()
            val started = withTimeout(TIMEOUT_MS) { session.start(activity, previewView) }
            assertTrue("start failed: $started", started is ProtonpResult.Success)
            assertTrue(session.state.value is SessionState.Running)

            withTimeout(TIMEOUT_MS) { session.cancel("test") }

            assertEquals(SessionState.Finished, session.state.value)
            assertTrue(session.result.value is SessionResult.Cancelled)
        }
    }

    @Test
    fun sessionCanBeStoppedWithoutACancel() = runBlocking {
        ActivityScenario.launch(HiltTestActivity::class.java).use { scenario ->
            lateinit var activity: HiltTestActivity
            lateinit var previewView: PreviewView
            scenario.onActivity { host ->
                activity = host
                previewView = PreviewView(host)
            }

            val session = sessionFactory.createScanner()
            val started = withTimeout(TIMEOUT_MS) { session.start(activity, previewView) }
            assertTrue("start failed: $started", started is ProtonpResult.Success)

            withTimeout(TIMEOUT_MS) { session.stop() }

            assertEquals(SessionState.Finished, session.state.value)
            assertNull(session.result.value)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
