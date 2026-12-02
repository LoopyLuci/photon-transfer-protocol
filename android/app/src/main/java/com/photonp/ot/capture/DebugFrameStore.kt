package com.photonp.ot.capture

import android.content.Context
import android.graphics.Bitmap
import com.photonp.ot.BuildConfig
import com.photonp.ot.core.PhotonpLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the camera frames that a photo read succeeded on, so a real read can be
 * reproduced offline on a PC with `protonp decode-photo`.
 *
 * Debug builds only: in a release build [saveReadFrame] does nothing. Frames go to
 * the app's private `debug_frames/` folder and are pulled with `adb` (`run-as`).
 * Frames from an earlier app run are removed when this store is created, so the
 * folder holds the current run's reads only.
 */
@Singleton
class DebugFrameStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val logger: PhotonpLogger,
) {

    private val directory: File = File(context.filesDir, DIRECTORY_NAME)
    private var saved = 0

    init {
        if (BuildConfig.DEBUG) {
            directory.listFiles()?.forEach { it.delete() }
        }
    }

    /**
     * Logs each analysed frame's outcome and how long the read took, and saves [frame]
     * as `read-<capturedAtEpochMs>-<ok|miss>-<elapsedMs>ms.png`, up to [MAX_FRAMES] per
     * run. Misses are kept too, so a frame the phone did not read can be checked on a
     * PC. Debug builds only. A failed write is logged and otherwise ignored; saving
     * never affects the read.
     */
    fun saveReadFrame(frame: Bitmap, capturedAtEpochMs: Long, read: Boolean, elapsedMs: Long) {
        if (!BuildConfig.DEBUG) return
        val outcome = if (read) "ok" else "miss"
        logger.i(TAG, "Frame $outcome after $elapsedMs ms")
        if (saved >= MAX_FRAMES) return
        try {
            directory.mkdirs()
            val file = File(directory, "read-$capturedAtEpochMs-$outcome-${elapsedMs}ms.png")
            file.outputStream().use { out -> frame.compress(Bitmap.CompressFormat.PNG, 100, out) }
            saved++
        } catch (error: IOException) {
            logger.w(TAG, "Could not save a read frame: ${error.message}", error)
        }
    }

    private companion object {
        const val TAG = "DebugFrameStore"
        const val DIRECTORY_NAME = "debug_frames"
        const val MAX_FRAMES = 40
    }
}
