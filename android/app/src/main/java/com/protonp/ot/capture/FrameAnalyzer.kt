package com.protonp.ot.capture

import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.ml.ChannelFeatureVector
import com.protonp.ot.data.model.DecodedTile
import com.protonp.ot.data.model.FrameData
import com.protonp.ot.ml.model.DecodabilityScore

/**
 * Turns one camera frame into zero or more decoded fountain packets.
 *
 * Implementations must be safe to call from a single analyzer thread.
 * Parallelism across tiles is the implementation's responsibility; the
 * caller does not fan out frames.
 */
interface FrameAnalyzer {
    suspend fun analyze(frame: FrameData): ProtonpResult<FrameAnalysisResult>
}

data class FrameAnalysisResult(
    val decodedTiles: List<DecodedTile>,
    val channelFeatures: ChannelFeatureVector,
    val decodability: DecodabilityScore,
    val detections: Int,
)

/**
 * Callback invoked for each successfully decoded tile. The session layer
 * (Batch 8) wires this to the codec's fountain decoder.
 */
fun interface TileSink {
    suspend fun onTileDecoded(tile: DecodedTile)
}
