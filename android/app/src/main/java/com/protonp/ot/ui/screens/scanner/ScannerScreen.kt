package com.protonp.ot.ui.screens.scanner

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.protonp.ot.motor.DiscoveredMotor
import com.protonp.ot.motor.MotorConnectionState
import com.protonp.ot.session.RunningSubState
import com.protonp.ot.session.ScanSignal
import com.protonp.ot.session.SessionResult
import com.protonp.ot.session.SessionState
import com.protonp.ot.ui.components.CameraPermissionGate
import com.protonp.ot.ui.components.ProtonpConfirmationDialog
import com.protonp.ot.ui.components.ProtonpTopBar
import com.protonp.ot.ui.components.ScanOverlay
import com.protonp.ot.ui.components.TransferProgressBlock
import com.protonp.ot.ui.theme.ProtonpColors

/**
 * The one scanner screen.
 *
 * It reads whatever the camera sees, with no mode to pick: printed mosaics,
 * still codes, live streams and rotating masses. The motor panel is always
 * present. Connecting a motor makes the scan drive the rotation and shows the
 * face counts; without one the scan reads the code as it is.
 *
 * Layout is a `Box` with three layers:
 *  1. The CameraX `PreviewView`, hosted via `AndroidView`.
 *  2. The [ScanOverlay] drawn on a Compose `Canvas`.
 *  3. The control and progress surfaces, aligned to top and bottom.
 *
 * The camera permission gate wraps the entire content.
 */
@Composable
fun ScannerScreen(
    onFinished: (String?) -> Unit,
    onBack: () -> Unit,
    viewModel: ScannerViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val scanning = (uiState.sessionState as? SessionState.Running)?.subState as? RunningSubState.Scanning

    LaunchedEffect(uiState.terminalResult) {
        when (val result = uiState.terminalResult) {
            is SessionResult.Completed -> {
                viewModel.onResultConsumed()
                onFinished(result.transfer.outputUri.toString())
            }
            is SessionResult.TransferFailed -> {
                viewModel.onResultConsumed()
                onFinished(null)
            }
            is SessionResult.Cancelled -> {
                viewModel.onResultConsumed()
                onBack()
            }
            is SessionResult.Error -> viewModel.onResultConsumed()
            null -> Unit
        }
    }

    CameraPermissionGate {
        Box(modifier = Modifier.fillMaxSize().background(ProtonpColors.Background)) {
            AndroidView(
                factory = { context ->
                    PreviewView(context).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { offset ->
                                viewModel.focusAt(offset.x / size.width, offset.y / size.height)
                            },
                        )
                    },
                update = { previewView ->
                    // `bindCamera` is idempotent and the PreviewView is stable across recompositions.
                    viewModel.bindCamera(lifecycleOwner, previewView)
                },
            )

            ScanOverlay(showScanLine = uiState.sessionState is SessionState.Running)

            Column(modifier = Modifier.fillMaxSize()) {
                ProtonpTopBar(
                    title = "Scan",
                    onBack = onBack,
                    actions = {
                        TorchAction(
                            enabled = uiState.torchEnabled,
                            onToggle = viewModel::toggleTorch,
                        )
                    },
                )

                Spacer(Modifier.weight(1f))

                ZoomControl(
                    zoomRatio = uiState.zoomRatio,
                    onZoomChange = viewModel::setZoom,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )

                Surface(
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    color = ProtonpColors.Surface.copy(alpha = 0.94f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        MotorPanel(
                            state = uiState.motorState,
                            commandedHz = scanning?.commandedRotationHz ?: 0f,
                            onConnect = viewModel::startMotorDiscovery,
                            onDisconnect = viewModel::disconnectMotor,
                        )

                        if (scanning != null && scanning.motorConnected && scanning.tilesDetected > 0) {
                            FaceCounter(
                                detected = scanning.tilesDetected,
                                decoded = scanning.tilesDecoded,
                            )
                        }

                        uiState.progress?.let { progress ->
                            TransferProgressBlock(progress = progress)
                        }

                        SessionHint(state = uiState.sessionState)
                    }
                }
            }

            uiState.errorMessage?.let { message ->
                ErrorBanner(
                    message = message,
                    onDismiss = viewModel::dismissError,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 96.dp),
                )
            }
        }
    }

    if (uiState.showMotorPicker) {
        MotorPickerDialog(
            motors = uiState.availableMotors,
            isScanning = uiState.isScanningForMotors,
            onSelect = viewModel::connectMotor,
            onDismiss = viewModel::dismissMotorPicker,
        )
    }

    if (uiState.showCancelConfirmation) {
        ProtonpConfirmationDialog(
            title = "Stop scanning?",
            message = "Collected packets will be discarded. A connected mass keeps its current rotation.",
            confirmLabel = "Stop",
            destructive = true,
            onConfirm = viewModel::confirmCancel,
            onDismiss = viewModel::dismissCancel,
        )
    }
}

/** Zoom slider; the camera clamps the ratio to what the lens supports. */
@Composable
private fun ZoomControl(
    zoomRatio: Float,
    onZoomChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = ProtonpColors.Surface.copy(alpha = 0.9f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Zoom %.1f×".format(zoomRatio),
                style = MaterialTheme.typography.labelLarge,
                color = ProtonpColors.TextPrimary,
            )
            Slider(
                value = zoomRatio,
                onValueChange = onZoomChange,
                valueRange = 1f..5f,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun TorchAction(enabled: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(
            imageVector = if (enabled) Icons.Default.FlashOn else Icons.Default.FlashOff,
            contentDescription = if (enabled) "Turn flashlight off" else "Turn flashlight on",
            tint = if (enabled) ProtonpColors.Amber else ProtonpColors.TextPrimary,
        )
    }
}

@Composable
private fun MotorPanel(
    state: MotorConnectionState,
    commandedHz: Float,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = ProtonpColors.SurfaceElevated,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val (icon, tint, label) = when (state) {
                is MotorConnectionState.Ready ->
                    Triple(Icons.Default.BluetoothConnected, ProtonpColors.Success, "Motor connected")
                is MotorConnectionState.Connecting,
                is MotorConnectionState.DiscoveringServices,
                is MotorConnectionState.Reconnecting ->
                    Triple(Icons.Default.Bluetooth, ProtonpColors.Amber, "Connecting…")
                is MotorConnectionState.Disconnected,
                is MotorConnectionState.Failed ->
                    Triple(Icons.Default.BluetoothDisabled, ProtonpColors.TextSecondary, "No motor")
                else ->
                    Triple(Icons.Default.BluetoothDisabled, ProtonpColors.TextSecondary, "No motor")
            }

            Icon(imageVector = icon, contentDescription = null, tint = tint)
            Column(modifier = Modifier.weight(1f)) {
                Text(text = label, style = MaterialTheme.typography.bodyMedium, color = ProtonpColors.TextPrimary)
                if (state is MotorConnectionState.Ready && commandedHz > 0f) {
                    Text(
                        text = "%.3f Hz · face-rate matched".format(commandedHz),
                        style = MaterialTheme.typography.labelSmall,
                        color = ProtonpColors.TextSecondary,
                    )
                }
            }

            if (state is MotorConnectionState.Ready) {
                TextButton(onClick = onDisconnect) {
                    Text("Disconnect", color = ProtonpColors.TextSecondary)
                }
            } else {
                TextButton(onClick = onConnect) {
                    Text("Connect", color = ProtonpColors.Cyan)
                }
            }
        }
    }
}

@Composable
private fun FaceCounter(detected: Int, decoded: Int) {
    val fraction = if (detected == 0) 0f else decoded.toFloat() / detected.toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Face decode rate",
                style = MaterialTheme.typography.labelSmall,
                color = ProtonpColors.TextSecondary,
            )
            Text(
                text = "${(fraction * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = if (fraction > 0.7f) ProtonpColors.Success else ProtonpColors.Warning,
            )
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            color = if (fraction > 0.7f) ProtonpColors.Success else ProtonpColors.Warning,
            trackColor = ProtonpColors.Outline,
        )
        Text(
            text = "$decoded of $detected faces decoded",
            style = MaterialTheme.typography.labelSmall,
            color = ProtonpColors.TextDisabled,
        )
    }
}

@Composable
private fun SessionHint(state: SessionState) {
    val (title, detail) = when (state) {
        SessionState.Idle, SessionState.Preparing ->
            "Starting camera" to "Hold the code steady inside the frame."
        is SessionState.Running -> {
            val sub = state.subState
            if (sub is RunningSubState.Scanning) {
                scanHint(sub)
            } else {
                "Scanning" to "Move slowly across the code."
            }
        }
        is SessionState.Stopping -> "Stopping" to state.reason
        SessionState.Finished -> "Finished" to "The file has been reconstructed."
    }
    Text(text = title, style = MaterialTheme.typography.titleLarge, color = ProtonpColors.TextPrimary)
    Text(text = detail, style = MaterialTheme.typography.bodyMedium, color = ProtonpColors.TextSecondary)
}

/** Title and detail for the scan, chosen from what the camera is seeing. */
private fun scanHint(sub: RunningSubState.Scanning): Pair<String, String> {
    val packets = "${sub.tilesDecoded} packets collected"
    if (sub.motorConnected) {
        return if (sub.tilesDetected == 0) {
            "Rotating mass" to "Waiting for the first face…"
        } else {
            "Rotating mass" to "${"%.3f".format(sub.commandedRotationHz)} Hz · $packets"
        }
    }
    return when (val signal = sub.signal) {
        ScanSignal.Searching ->
            "Searching" to "Point the camera at the code. Still codes, live streams and rotating masses are read automatically."
        ScanSignal.Settling ->
            "Reading" to "Hold steady while the code is read."
        is ScanSignal.Still ->
            "Still code" to "Held ${signal.heldMillis / 1000} s · $packets"
        is ScanSignal.Live ->
            "Live stream" to "${"%.1f".format(signal.tilesPerSecond)} tiles/s · $packets"
    }
}

@Composable
private fun MotorPickerDialog(
    motors: List<DiscoveredMotor>,
    isScanning: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select a rotating mass", style = MaterialTheme.typography.headlineMedium) },
        text = {
            if (isScanning) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(color = ProtonpColors.Cyan)
                    Text("Scanning for PROTONP motors…", color = ProtonpColors.TextSecondary)
                }
            } else if (motors.isEmpty()) {
                Text("No motors found. Make sure the mass is powered on.", color = ProtonpColors.TextSecondary)
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(motors, key = { it.macAddress }) { motor ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = ProtonpColors.SurfaceElevated,
                            onClick = { onSelect(motor.macAddress) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(
                                        text = motor.displayName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = ProtonpColors.TextPrimary,
                                    )
                                    Text(
                                        text = motor.macAddress,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ProtonpColors.TextSecondary,
                                    )
                                }
                                Text(
                                    text = "${motor.rssi} dBm",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ProtonpColors.TextDisabled,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = ProtonpColors.TextSecondary)
            }
        },
        containerColor = ProtonpColors.Surface,
    )
}

@Composable
private fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = ProtonpColors.Error.copy(alpha = 0.92f),
        modifier = modifier.padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = ProtonpColors.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = ProtonpColors.TextPrimary)
            }
        }
    }
}
