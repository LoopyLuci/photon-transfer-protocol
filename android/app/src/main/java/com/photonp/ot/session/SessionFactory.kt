package com.photonp.ot.session

import com.photonp.ot.capture.CameraController
import com.photonp.ot.capture.PhotonpFrameAnalyzer
import com.photonp.ot.capture.RollingShutterEstimator
import com.photonp.ot.capture.ScanServiceController
import com.photonp.ot.codec.PhotonpCodec
import com.photonp.ot.codec.SessionConfig
import com.photonp.ot.data.preferences.PhotonpPreferences
import com.photonp.ot.di.CodecDispatcher
import com.photonp.ot.di.IoDispatcher
import com.photonp.ot.io.ReceivedFileStore
import com.photonp.ot.io.Sha256Verifier
import com.photonp.ot.ml.MlBridge
import com.photonp.ot.motor.FaceRateMatcher
import com.photonp.ot.motor.MotorController
import com.photonp.ot.motor.MotorPolicyLoop
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Constructs the scanner session and reads the user's preferences into it.
 *
 * Why a factory instead of Hilt injection: the session holds camera and
 * transfer state that must be scoped to a single screen. Injecting it as a
 * singleton would leak the camera between screens and break the
 * while-in-use contract. The factory is a singleton; the sessions it
 * creates are not.
 */
@Singleton
class SessionFactory @Inject constructor(
    private val cameraController: CameraController,
    private val frameAnalyzer: PhotonpFrameAnalyzer,
    private val scanService: ScanServiceController,
    private val mlBridge: MlBridge,
    private val sha256Verifier: Sha256Verifier,
    private val photonpCodec: PhotonpCodec,
    private val fileStore: ReceivedFileStore,
    private val motorController: MotorController,
    private val motorPolicyLoop: MotorPolicyLoop,
    private val faceRateMatcher: FaceRateMatcher,
    private val rollingShutter: RollingShutterEstimator,
    private val preferences: PhotonpPreferences,
    private val logger: com.photonp.ot.core.PhotonpLogger,
    @CodecDispatcher private val codecDispatcher: CoroutineDispatcher,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    suspend fun createScanner(): ScanSession {
        val config = buildSessionConfig()
        return StaticSession(
            cameraController = cameraController,
            frameAnalyzer = frameAnalyzer,
            scanService = scanService,
            mlBridge = mlBridge,
            sha256Verifier = sha256Verifier,
            logger = logger,
            codecDispatcher = codecDispatcher,
            ioDispatcher = ioDispatcher,
            photonpCodec = photonpCodec,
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

    private suspend fun buildSessionConfig(): SessionConfig {
        val faceBytes = preferences.preferredFaceBytes.first()
        return SessionConfig(
            formatVersion = com.photonp.ot.core.PhotonpConstants.FORMAT_VERSION,
            alphabetMode = com.photonp.ot.codec.AlphabetMode.DENSE_64,
            // The native core implements the LT fountain with no inner code. These
            // are the only modes it accepts (see core/src/jni/codec.rs).
            innerCodeMode = com.photonp.ot.codec.InnerCodeMode.NONE,
            outerCodeMode = com.photonp.ot.codec.OuterCodeMode.LT_FOUNTAIN,
            segmentBytes = com.photonp.ot.core.PhotonpConstants.FOUNTAIN_SEGMENT_BYTES,
            symbolBytes = faceBytes,
            targetOverhead = com.photonp.ot.core.PhotonpConstants.FOUNTAIN_TARGET_OVERHEAD,
            distributionId = 0,
            useHierarchicalPartitioning = true,
            errorCorrectionBudget = 0.35f,
        )
    }
}
