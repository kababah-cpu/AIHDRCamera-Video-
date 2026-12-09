package com.fieldlight.aihdrvideo

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CameraCharacteristics
import android.util.Size
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.camera.core.Camera
import androidx.camera.media3.effect.Media3Effect
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.SingleColorLut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCamera2Interop::class, UnstableApi::class)
class MainActivity : ComponentActivity() {
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var camera: Camera? = null
    private lateinit var cameraExecutor: ExecutorService
    private var previewView: PreviewView? = null
    private var previewUseCase: Preview? = null
    private var exposureAnalysis: ImageAnalysis? = null
    private var media3Effect: Media3Effect? = null
    private var toneCurveLut: SingleColorLut? = null
    private val exposureControllerRef = AtomicReference<ExposureStabilityController?>(null)

    private var recordingState by mutableStateOf(false)
    private var statusText by mutableStateOf("Starting camera…")
    private var lastSavedText by mutableStateOf("Videos save to Movies / AIHDRVideo")
    private var permissionText by mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            permissionText = null
            startCamera()
        } else {
            permissionText = "Camera permission is required to use the video camera."
            statusText = "Camera permission needed"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraExecutor = Executors.newSingleThreadExecutor()
        setContent {
            MaterialTheme {
                VideoCameraScreen(
                    isRecording = recordingState,
                    status = statusText,
                    savedInfo = lastSavedText,
                    permissionMessage = permissionText,
                    onRecordClick = { toggleRecording() },
                    onPermissionClick = { requestPermissionsIfNeeded() }
                )
            }
        }
        requestPermissionsIfNeeded()
    }

    private fun requestPermissionsIfNeeded() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.CAMERA
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (missing.isEmpty()) startCamera() else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun releaseVideoEffect() {
        try { media3Effect?.close() } catch (_: Exception) {}
        media3Effect = null
        try { toneCurveLut?.release() } catch (_: Exception) {}
        toneCurveLut = null
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                // Kenya uses 50 Hz mains lighting. Request 50 Hz AE anti-banding
                // on both preview and encoded video use cases to reduce light flicker.
                val previewBuilder = Preview.Builder()
                val previewExtender = Camera2Interop.Extender(previewBuilder)
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                )
                // Avoid aggressive ISP edge enhancement that can create coloured
                // halos along rooflines, tree branches and other high-contrast edges.
                previewExtender.setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_OFF
                )
                previewExtender.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        exposureControllerRef.get()?.onCaptureResult(result)
                    }
                })
                val preview = previewBuilder.build()
                previewUseCase = preview
                val view = previewView
                if (view != null) preview.setSurfaceProvider(view.surfaceProvider)

                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.FHD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()
                val videoBuilder = VideoCapture.Builder(recorder)
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                )
                Camera2Interop.Extender(videoBuilder).setCaptureRequestOption(
                    CaptureRequest.EDGE_MODE,
                    CaptureRequest.EDGE_MODE_OFF
                )
                val capture = videoBuilder.build()
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                provider.unbindAll()
                releaseVideoEffect()
                var candidateLut: SingleColorLut? = null
                var candidateEffect: Media3Effect? = null
                var enhancementEnabled = false
                val boundCamera = try {
                    val lut = BalancedToneCurve.create()
                    candidateLut = lut
                    val effect = Media3Effect(
                        this,
                        CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
                        ContextCompat.getMainExecutor(this)
                    ) { error ->
                        runOnUiThread {
                            statusText = "Video enhancement unavailable · ${error.localizedMessage ?: "camera fallback"}"
                        }
                    }
                    candidateEffect = effect
                    effect.setEffects(listOf(lut))
                    val group = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(capture)
                        .addUseCase(analysis)
                        .addEffect(candidateEffect)
                        .build()
                    val result = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                    toneCurveLut = lut
                    media3Effect = effect
                    enhancementEnabled = true
                    result
                } catch (_: Exception) {
                    try { candidateEffect?.close() } catch (_: Exception) {}
                    try { candidateLut?.release() } catch (_: Exception) {}
                    media3Effect = null
                    toneCurveLut = null
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        capture,
                        analysis
                    )
                }
                camera = boundCamera
                videoCapture = capture
                exposureAnalysis = analysis

                val aeLockAvailable = Camera2CameraInfo.from(boundCamera.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
                val enhancementLabel = if (enhancementEnabled) "Enhanced SDR" else "Standard SDR"
                if (aeLockAvailable) {
                    val controller = ExposureStabilityController(
                        boundCamera,
                        ContextCompat.getMainExecutor(this)
                    )
                    exposureControllerRef.set(controller)
                    analysis.setAnalyzer(cameraExecutor, controller)
                    statusText = "Ready · ${enhancementLabel} · Exposure stability · 50 Hz"
                } else {
                    exposureControllerRef.set(null)
                    analysis.setAnalyzer(cameraExecutor) { image -> image.close() }
                    statusText = "Ready · ${enhancementLabel} · Auto exposure · 50 Hz"
                }
            } catch (e: Exception) {
                statusText = "Camera unavailable: ${e.localizedMessage ?: "unknown error"}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleRecording() {
        if (recordingState) {
            activeRecording?.stop()
            statusText = "Finishing video…"
            return
        }
        val capture = videoCapture
        if (capture == null) {
            statusText = "Camera is still starting. Please wait."
            return
        }
        try {
            val name = "AIHDR_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/AIHDRVideo")
            }
            val output = MediaStoreOutputOptions.Builder(
                contentResolver,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()

            var pending = capture.output.prepareRecording(this, output)
            val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (hasAudio) pending = pending.withAudioEnabled()

            activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        recordingState = true
                        statusText = "Recording · Full HD target · Enhanced SDR"
                    }
                    is VideoRecordEvent.Finalize -> {
                        recordingState = false
                        activeRecording = null
                        if (event.hasError()) {
                            statusText = "Recording failed: ${event.error}"
                            lastSavedText = "The video may not have been saved."
                        } else {
                            statusText = "Ready · Enhanced SDR · Exposure stability · 50 Hz"
                            lastSavedText = "Last video saved to Movies / AIHDRVideo"
                        }
                    }
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            recordingState = false
            statusText = "Could not start recording: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    fun setPreviewView(view: PreviewView) {
        previewView = view
        previewUseCase?.setSurfaceProvider(view.surfaceProvider)
    }

    override fun onDestroy() {
        activeRecording?.stop()
        exposureAnalysis?.clearAnalyzer()
        exposureControllerRef.set(null)
        releaseVideoEffect()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun VideoCameraScreen(
    isRecording: Boolean,
    status: String,
    savedInfo: String,
    permissionMessage: String?,
    onRecordClick: () -> Unit,
    onPermissionClick: () -> Unit
) {
    val context = LocalContext.current
    Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
        Box(Modifier.fillMaxSize()) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).also {
                        it.scaleType = PreviewView.ScaleType.FIT_CENTER
                        it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    }
                },
                update = { view ->
                    (context as? MainActivity)?.setPreviewView(view)
                },
                modifier = Modifier.fillMaxSize()
            )

            // Restrained top scrim keeps controls legible without covering the scene.
            Box(
                Modifier.fillMaxWidth().height(150.dp).align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color(0xB8000000), Color.Transparent)))
            )
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        "FIELDLIGHT",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.4.sp
                    )
                    Text(
                        "VIDEO CAMERA",
                        color = Color(0xFFD0D0D0),
                        fontSize = 9.sp,
                        letterSpacing = 2.sp
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier
                        .background(Color(0x66000000), RoundedCornerShape(22.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Box(
                        Modifier.size(7.dp).background(
                            if (isRecording) Color(0xFFFF5148) else Color(0xFF76D7A0),
                            CircleShape
                        )
                    )
                    Text(
                        if (isRecording) "RECORDING" else "READY",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp
                    )
                }
            }

            // Compact capture information, not fake controls.
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 91.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf("FHD", "30 FPS", "50 Hz").forEach { label ->
                    Text(
                        label,
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.7.sp,
                        modifier = Modifier
                            .background(Color(0x66000000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xD9000000), Color(0xF2050607))
                        )
                    )
                    .padding(start = 22.dp, end = 22.dp, top = 54.dp, bottom = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(13.dp)
            ) {
                Text(
                    if (isRecording) status else "NATURAL VIDEO  ·  AUTO EXPOSURE",
                    color = if (isRecording) Color(0xFFFF8A80) else Color(0xFFE2E2E2),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 1.1.sp
                )
                Button(
                    onClick = onRecordClick,
                    enabled = permissionMessage == null &&
                        (status.startsWith("Ready") || status.startsWith("Recording") || status.startsWith("Finishing")),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFF4F4F4),
                        contentColor = Color.Black,
                        disabledContainerColor = Color(0xFF666666)
                    ),
                    modifier = Modifier.size(78.dp)
                ) {
                    Box(
                        Modifier.size(if (isRecording) 27.dp else 58.dp)
                            .background(
                                if (isRecording) Color(0xFFE84B43) else Color(0xFFF4F4F4),
                                if (isRecording) RoundedCornerShape(7.dp) else CircleShape
                            )
                    )
                }
                Text(
                    if (isRecording) "STOP" else "TAP TO RECORD",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.8.sp
                )
                Text(
                    savedInfo,
                    color = Color(0xFFBDBDBD),
                    fontSize = 10.sp
                )
                if (permissionMessage != null) {
                    Text(
                        permissionMessage,
                        color = Color.White,
                        fontSize = 12.sp
                    )
                    Button(onClick = onPermissionClick) { Text("Grant camera permission") }
                }
            }

            if (isRecording) {
                Row(
                    Modifier.align(Alignment.TopEnd).padding(top = 145.dp, end = 20.dp)
                        .background(Color(0xAA000000), RoundedCornerShape(18.dp))
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Box(Modifier.size(7.dp).background(Color(0xFFFF5148), CircleShape))
                    Text("REC", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
