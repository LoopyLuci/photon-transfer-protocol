package com.protonp.ot.data.preferences

import androidx.datastore.core.DataStoreFactory
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files

/**
 * DataStore tests using a real file in a temp directory.
 *
 * DataStore is best tested against a real store rather than a mock: the
 * interesting behaviour (atomic writes, flow re-emission, clamping) lives
 * in the library, and a mock would test only the call forwarding.
 */
class ProtonpPreferencesTest : FreeSpec({

    lateinit var scope: CoroutineScope
    lateinit var tempDir: File
    lateinit var store: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>
    lateinit var preferences: ProtonpPreferences

    beforeEach {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        tempDir = Files.createTempDirectory("protonp-prefs").toFile()
        store = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempDir, "test.preferences_pb") },
        )
        preferences = ProtonpPreferences(store)
    }

    afterEach {
        scope.cancel()
        tempDir.deleteRecursively()
    }

    "defaults are sensible" {
        runTest {
            preferences.preferredFacesPerMass.first() shouldBe 16
            preferences.preferredFaceBytes.first() shouldBe 7_500
            preferences.autoDetectMode.first() shouldBe true
        }
    }

    "face bytes are clamped to the valid range" {
        runTest {
            preferences.setPreferredFaceBytes(1)
            preferences.preferredFaceBytes.first() shouldBe 4_096
            preferences.setPreferredFaceBytes(99_999)
            preferences.preferredFaceBytes.first() shouldBe 24_576
        }
    }

    "session completion accumulates bytes and count" {
        runTest {
            preferences.recordSessionCompletion(1_000)
            preferences.recordSessionCompletion(2_000)
            preferences.totalBytesTransferred.first() shouldBe 3_000L
            preferences.totalSessionsCompleted.first() shouldBe 2
        }
    }
})
