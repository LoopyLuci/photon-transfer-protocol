package com.photonp.ot.capture

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Remembers when the native decoder last read a tile in this app run. It is
 * held in memory only, so the home screen's "Last read" statistic starts
 * empty after a restart. The frame analyser writes it; the home view model
 * reads it.
 */
@Singleton
class LastReadStore @Inject constructor() {

    private val mutableLastRead = MutableStateFlow<Long?>(null)

    /** Epoch milliseconds of the latest successful tile read, or null if there has been none. */
    val lastReadEpochMs: StateFlow<Long?> = mutableLastRead.asStateFlow()

    fun markRead(epochMs: Long) {
        mutableLastRead.value = epochMs
    }
}
