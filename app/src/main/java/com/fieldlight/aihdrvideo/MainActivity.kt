package com.fieldlight.aihdrvideo

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        showReport()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showReport()
        } else {
            setContent { MaterialTheme { CapabilityScreen(emptyList(), "Camera permission is needed to inspect this device.") } }
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showReport() {
        val report = inspectCameras()
        setContent { MaterialTheme { CapabilityScreen(report, "Device capability inspection · no recording or image processing yet") } }
    }

    private fun inspectCameras(): List<CameraReport> {
        val manager = getSystemService(CAMERA_SERVICE) as CameraManager
        return manager.cameraIdList.mapNotNull { id ->
            runCatching {
                val c = manager.getCameraCharacteristics(id)
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(android.media.MediaRecorder::class.java)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    ?.take(12).orEmpty()
                val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.map { "${it.lower}–${it.upper} fps" }.orEmpty()
                val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "Rear"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    else -> "External / unknown"
                }
                val videoStab = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.map { if (it == CameraCharacteristics.CONTROL_VIDEO_STABILIZATION_MODE_ON) "On" else "Off" }.orEmpty()
                val opticalStab = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.map { if (it == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) "On" else "Off" }.orEmpty()
                val hdr = if (Build.VERSION.SDK_INT >= 33) {
                    runCatching {
                        val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)!!
                        profiles.supportedProfiles.map { profileName(it) }
                    }.getOrDefault(listOf("Not reported"))
                } else listOf("API 33+ required to query dynamic-range profiles")
                CameraReport(id, facing, sizes.map { "${it.width} × ${it.height}" }, fps, videoStab.distinct(), opticalStab.distinct(), hdr)
            }.getOrNull()
        }
    }

    private fun profileName(profile: Long): String = when (profile) {
        DynamicRangeProfiles.STANDARD -> "Standard SDR"
        DynamicRangeProfiles.HLG10 -> "HLG10"
        DynamicRangeProfiles.HDR10 -> "HDR10"
        DynamicRangeProfiles.HDR10_PLUS -> "HDR10+"
        else -> "Profile $profile"
    }
}

private data class CameraReport(
    val id: String, val facing: String, val sizes: List<String>, val fps: List<String>,
    val videoStabilization: List<String>, val opticalStabilization: List<String>, val dynamicRanges: List<String>
)

@Composable
private fun CapabilityScreen(cameras: List<CameraReport>, subtitle: String) {
    Scaffold(containerColor = androidx.compose.ui.graphics.Color(0xFF101010)) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Text("AIHDR VIDEO", style = MaterialTheme.typography.headlineMedium, color = androidx.compose.ui.graphics.Color.White)
                Text(subtitle, color = androidx.compose.ui.graphics.Color.LightGray)
                Spacer(Modifier.height(8.dp))
                Text("Capture capability report", style = MaterialTheme.typography.titleLarge, color = androidx.compose.ui.graphics.Color.White)
                Text("The app reads the camera's advertised capabilities. It does not assume HDR video or stabilization is supported.", color = androidx.compose.ui.graphics.Color.LightGray)
            }
            if (cameras.isEmpty()) item { Text("No camera report available. Grant camera permission and reopen the app.", color = androidx.compose.ui.graphics.Color.White) }
            items(cameras) { camera ->
                Card(colors = CardDefaults.cardColors(containerColor = androidx.compose.ui.graphics.Color(0xFF202020))) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${camera.facing} camera · ID ${camera.id}", style = MaterialTheme.typography.titleMedium, color = androidx.compose.ui.graphics.Color.White)
                        ReportLine("Video output sizes", camera.sizes.joinToString())
                        ReportLine("AE frame-rate ranges", camera.fps.joinToString())
                        ReportLine("Electronic stabilization", camera.videoStabilization.joinToString())
                        ReportLine("Optical stabilization", camera.opticalStabilization.joinToString())
                        ReportLine("Dynamic-range profiles", camera.dynamicRanges.joinToString())
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportLine(label: String, value: String) {
    Text(label, color = androidx.compose.ui.graphics.Color(0xFFBDBDBD), style = MaterialTheme.typography.labelMedium)
    Text(value.ifBlank { "Not reported by camera" }, color = androidx.compose.ui.graphics.Color.White)
}
