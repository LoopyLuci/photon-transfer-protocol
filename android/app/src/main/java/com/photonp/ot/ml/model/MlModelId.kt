package com.photonp.ot.ml.model

/**
 * Canonical identifiers for every model in the PHOTONP cognitive plane.
 * Used for asset lookup, status reporting, and error attribution.
 */
enum class MlModelId(val assetName: String, val displayName: String) {
    M01_DECODABILITY("m01_decodability_int8.tflite", "Decodability Oracle"),
    M02_LOCALISER("m02_localiser_int8.tflite", "Tile Localiser"),
    M03_SUPER_RESOLUTION("m03_sr_int8.tflite", "Super-Resolution Restorer"),
    M04_CALIBRATOR("m04_calibrator.bin", "Chromatic Calibrator"),
    M05_CLASSIFIER("m05_classifier_f32.bin", "Shape-Colour Classifier"),
    M06_NEURAL_LDPC("m06_neural_ldpc.bin", "Neural Inner Decoder"),
    M07_FOUNTAIN_POLICY("m07_fountain_policy.bin", "Fountain Degree Optimiser"),
    M08_FACE_TRACKER("m08_face_tracker_int8.tflite", "Face Tracker"),
    M09_DEBLURRER("m09_deblurrer_int8.tflite", "Motion Deblurrer"),
    M10_MOTOR_POLICY("m10_motor_policy.bin", "Motor Synchroniser"),
    M11_CHANNEL_TRANSFORMER("m11_channel_state.bin", "Channel State Estimator"),
    M12_DEFECT_INSPECTOR("m12_defect_inspector_int8.tflite", "Print Defect Inspector"),
    /**
     * Training and QA only: channel.py in python/ml is the generator. It has no on-device
     * asset, so it is excluded from the device model list and the missing-asset banner.
     */
    M13_CHANNEL_GENERATOR("", "Synthetic Channel Generator"),
    ;

    /** False for models that ship no on-device asset. */
    val isOnDevice: Boolean
        get() = this != M13_CHANNEL_GENERATOR

    val isZeroOverhead: Boolean
        get() = this == M04_CALIBRATOR ||
            this == M05_CLASSIFIER ||
            this == M06_NEURAL_LDPC ||
            this == M10_MOTOR_POLICY

    val isLatencyCritical: Boolean
        get() = this == M01_DECODABILITY ||
            this == M05_CLASSIFIER ||
            this == M06_NEURAL_LDPC ||
            this == M11_CHANNEL_TRANSFORMER
}
