package com.photonp.ot.capture

import android.content.Context
import com.photonp.ot.BuildConfig
import com.photonp.ot.core.PhotonpLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The time a photo read may take, in milliseconds, for the classifier and for the
 * whole search. A value of [DEFAULT_MS] keeps the core's budget.
 *
 * Debug builds only: when `files/debug_budget.txt` exists and holds two whole numbers,
 * `<classifier_ms> <search_ms>`, those budgets are used. That lets a read be timed with
 * longer budgets on a device without a rebuild. Release builds ignore the file.
 */
@Singleton
class PhotoReadBudget @Inject constructor(
    @ApplicationContext context: Context,
    private val logger: PhotonpLogger,
) {

    val classifierMs: Long
    val searchMs: Long

    init {
        val override = if (BuildConfig.DEBUG) readOverride(File(context.filesDir, FILE_NAME)) else null
        classifierMs = override?.first ?: DEFAULT_MS
        searchMs = override?.second ?: DEFAULT_MS
        if (override != null) {
            logger.i(TAG, "Photo read budget from $FILE_NAME: classifier $classifierMs ms, search $searchMs ms")
        }
    }

    private fun readOverride(file: File): Pair<Long, Long>? {
        if (!file.exists()) return null
        return try {
            val numbers = file.readText().trim().split(Regex("\\s+")).map { it.toLong() }
            if (numbers.size == 2 && numbers.all { it >= 0 }) {
                numbers[0] to numbers[1]
            } else {
                logger.w(TAG, "Ignoring $FILE_NAME: expected two whole numbers")
                null
            }
        } catch (error: IOException) {
            logger.w(TAG, "Ignoring $FILE_NAME: ${error.message}", error)
            null
        } catch (error: NumberFormatException) {
            logger.w(TAG, "Ignoring $FILE_NAME: ${error.message}", error)
            null
        }
    }

    companion object {
        /** Keeps the core's default budget. */
        const val DEFAULT_MS = -1L

        /** Debug override, relative to the app's private files folder. */
        const val FILE_NAME = "debug_budget.txt"

        private const val TAG = "PhotoReadBudget"
    }
}
