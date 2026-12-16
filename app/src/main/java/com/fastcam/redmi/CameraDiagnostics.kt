package com.fastcam.redmi

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.annotation.OptIn
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager

object CameraDiagnostics {

    @OptIn(ExperimentalZeroShutterLag::class)
    fun buildReport(
        context: Context,
        extensionsManager: ExtensionsManager?,
        activeCameraInfo: CameraInfo?
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== FastCam Diagnostics ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine()

        // Active CameraX state
        if (activeCameraInfo != null) {
            val zoom = activeCameraInfo.zoomState.value
            sb.appendLine("--- Active CameraX ---")
            sb.appendLine("ZSL Supported: ${activeCameraInfo.isZslSupported}")
            if (zoom != null) {
                sb.appendLine("Zoom Range: ${"%.2f".format(zoom.minZoomRatio)}x - ${"%.2f".format(zoom.maxZoomRatio)}x")
            }
            sb.appendLine()
        }

        // CameraX Vendor Extensions
        sb.appendLine("--- Vendor Extensions (Rear) ---")
        if (extensionsManager != null) {
            val modes = listOf(
                "AUTO" to ExtensionMode.AUTO,
                "HDR" to ExtensionMode.HDR,
                "NIGHT" to ExtensionMode.NIGHT,
                "BOKEH" to ExtensionMode.BOKEH,
                "FACE_RETOUCH" to ExtensionMode.FACE_RETOUCH
            )
            for ((name, mode) in modes) {
                val available = try {
                    extensionsManager.isExtensionAvailable(CameraSelector.DEFAULT_BACK_CAMERA, mode)
                } catch (_: Exception) {
                    false
                }
                sb.appendLine("$name: ${if (available) "YES" else "NO"}")
            }
        } else {
            sb.appendLine("ExtensionsManager unavailable")
        }
        sb.appendLine()

        // Camera2 HAL Inspection
        sb.appendLine("--- Camera2 HAL IDs ---")
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    else -> "EXT"
                }
                val level = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    else -> "OTHER"
                }
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                val hasOis = oisModes?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

                val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.joinToString(",") { "%.1fmm".format(it) } ?: "N/A"

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxJpeg = map?.getOutputSizes(ImageFormat.JPEG)
                    ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
                val mp = if (maxJpeg != null) {
                    "%.1fMP (%dx%d)".format((maxJpeg.width * maxJpeg.height) / 1_000_000.0, maxJpeg.width, maxJpeg.height)
                } else {
                    "N/A"
                }

                val physicalIds = chars.physicalCameraIds
                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.joinToString(",") { "${it.lower}-${it.upper}" } ?: "N/A"

                sb.appendLine("ID $id [$facing] | $level | OIS=$hasOis")
                sb.appendLine("  MaxJPEG: $mp | Focal: $focalLengths")
                if (physicalIds.isNotEmpty()) {
                    sb.appendLine("  Physical IDs: $physicalIds")
                }
                sb.appendLine("  FPS: $fpsRanges")
            }
        } catch (e: Exception) {
            sb.appendLine("Camera2 error: ${e.message}")
        }

        return sb.toString()
    }
}
