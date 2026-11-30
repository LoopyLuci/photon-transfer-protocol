package com.photonp.ot.transfer

import com.photonp.ot.data.model.TransferResult
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Transfers completed in this app run, by the id their result screen is opened with (the
 * output URI). Kept in memory only; a history that survives a restart is not built yet.
 */
@Singleton
class CompletedTransfers @Inject constructor() {

    private val byId = ConcurrentHashMap<String, TransferResult.Success>()

    fun put(result: TransferResult.Success) {
        byId[result.outputUri.toString()] = result
    }

    fun get(id: String): TransferResult.Success? = byId[id]
}
