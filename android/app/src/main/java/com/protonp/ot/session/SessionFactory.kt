package com.protonp.ot.session

import com.protonp.ot.capture.CameraController
import com.protonp.ot.capture.ProtonpFrameAnalyzer
import com.protonp.ot.capture.ScanServiceController
import com.protonp.ot.codec.ProtonpCodec
import com.protonp.ot.codec.SessionConfig
import com.protonp.ot.data.model.TransferMode
import com.protonp.ot.data.preferences.ProtonpPreferences
import com.protonp.ot.di.CodecDispatcher
import com.protonp.ot.di.IoDispatcher
import com.protonp.ot.io.ReceivedFileStore
import com.protonp.ot.io.Sha256Verifier
import com.protonp.ot.ml.MlBridge
import com.protonp.ot.motor.FaceRateMatcher
import com.protonp.ot.motor.MotorController
import com.protonp.ot.motor.MotorPolicyLoop
import com.protonp.ot.capture.RollingShutterEstimator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Constructs the correct [ScanSession] for a given mode and user
 * preferences.
 *
 * Why a factory instead of Hilt injection: sessions hold camera and
 * transfer state that must be scoped to a single screen. Injecting them
 * as singletons would leak the camera between screens and break the
 * while-in-use contract. The factory is a singleton; the sessions it
 * creates are not.
 */
@Singleton
class SessionFactory @Inject constructor(
    private val cameraController: CameraController,
    private val frameAnalyzer: ProtonpFrameAnalyzer,
    private val scanService: ScanServiceController,
    private val mlBridge: MlBridge,
    private val sha256Verifier: Sha256Verifier,
    private val protonpCodec: ProtonpCodec,
    private val fileStore: ReceivedFileStore,
    private val motorController: MotorController,
    private val motorPolicyLoop: MotorPolicyLoop,
    private val faceRateMatcher: FaceRateMatcher,
    private val rollingShutter: RollingShutterEstimator,
    private val preferences: ProtonpPreferences,
    private val logger: com.protonp.ot.core.ProtonpLogger,
    @CodecDispatcher private val codecDispatcher: CoroutineDispatcher,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend fun create(mode: TransferMode): ScanSession {
        val config = buildSessionConfig()
        return when (mode) {
            TransferMode.STATIC, TransferMode.FALLBACK -> StaticSession(
                cameraController = cameraController,
                frameAnalyzer = frameAnalyzer,
                scanService = scanService,
                mlBridge = mlBridge,
                sha256Verifier = sha256Verifier,
                logger = logger,
                codecDispatcher = codecDispatcher,
                ioDispatcher = ioDispatcher,
                protonpCodec = protonpCodec,
                fileStore = fileStore,
                sessionConfig = config,
            )
            TransferMode.KINETIC -> KineticSession(
                cameraController = cameraController,
                frameAnalyzer = frameAnalyzer,
                scanService = scanService,
                mlBridge = mlBridge,
                sha256Verifier = sha256Verifier,
                logger = logger,
                codecDispatcher = codecDispatcher,
                ioDispatcher = ioDispatcher,
                protonpCodec = protonpCodec,
                fileStore = fileStore,
                motorController = motorController,
                motorPolicyLoop = motorPolicyLoop,
                faceRateMatcher = faceRateMatcher,
                rollingShutter = rollingShutter,
                sessionConfig = config,
                faceCount = preferences.preferredFacesPerMass.first(),
                preferredRotationHz = preferences.preferredRotationHz.first(),
            )
        }
    }

    private suspend fun buildSessionConfig(): SessionConfig {
        val faceBytes = preferences.preferredFaceBytes.first()
        return SessionConfig(
            formatVersion = com.protonp.ot.core.ProtonpConstants.FORMAT_VERSION,
            alphabetMode = com.protonp.ot.codec.AlphabetMode.DENSE_64,
            innerCodeMode = com.protonp.ot.codec.InnerCodeMode.NB_LDPC_GF64,
            outerCodeMode = com.protonp.ot.codec.OuterCodeMode.RAPTORQ,
            segmentBytes = com.protonp.ot.core.ProtonpConstants.FOUNTAIN_SEGMENT_BYTES,
            symbolBytes = faceBytes,
            targetOverhead = com.protonp.ot.core.ProtonpConstants.FOUNTAIN_TARGET_OVERHEAD,
            distributionId = 0,
            useHierarchicalPartitioning = true,
            errorCorrectionBudget = 0.35f,
        )
    }
}
