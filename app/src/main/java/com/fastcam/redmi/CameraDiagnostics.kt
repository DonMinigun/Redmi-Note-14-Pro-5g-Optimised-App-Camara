package com.fastcam.redmi

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import androidx.annotation.OptIn
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager

object CameraDiagnostics {

    private val VENDOR_KEYWORDS = listOf(
        "mfnr", "ainr", "hdr", "nr", "noise", "edge", "sharp",
        "eis", "ois", "stabil", "fps", "hfps", "highspeed", "60",
        "remosaic", "super", "night", "zsl", "mivi", "xiaomi",
        "sat", "contrast", "saturation", "awb", "color", "tone",
        "multiframe", "burst", "raw", "quad", "bayer", "lens", "aux"
    )

    @OptIn(ExperimentalZeroShutterLag::class)
    fun buildReport(
        context: Context,
        extensionsManager: ExtensionsManager?,
        activeCameraInfo: CameraInfo?
    ): String {
        val sb = StringBuilder()
        sb.appendLine("=== FastCam Diagnostics v1.1 ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine()

        if (activeCameraInfo != null) {
            val zoom = activeCameraInfo.zoomState.value
            sb.appendLine("--- Active CameraX ---")
            sb.appendLine("ZSL Supported: ${activeCameraInfo.isZslSupported}")
            if (zoom != null) {
                sb.appendLine("Zoom Range: ${"%.2f".format(zoom.minZoomRatio)}x - ${"%.2f".format(zoom.maxZoomRatio)}x")
            }
            sb.appendLine()
        }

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

        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val standardIds = manager.cameraIdList.toSet()

            sb.appendLine("--- Standard Camera2 IDs ---")
            for (id in manager.cameraIdList) {
                appendCameraSummary(sb, manager, id, detailed = (id == "0"))
            }
            sb.appendLine()

            sb.appendLine("--- Hidden Camera IDs Probe (0..65) ---")
            var foundHidden = 0
            for (num in 0..65) {
                val id = num.toString()
                if (id in standardIds) continue
                try {
                    manager.getCameraCharacteristics(id)
                    appendCameraSummary(sb, manager, id, detailed = false)
                    foundHidden++
                } catch (_: Exception) {
                    // ID bloqueado o inexistente
                }
            }
            if (foundHidden == 0) {
                sb.appendLine("No hidden IDs accessible.")
            }
            sb.appendLine()

            if ("0" in standardIds) {
                appendVendorKeys(sb, manager.getCameraCharacteristics("0"))
            }
        } catch (e: Exception) {
            sb.appendLine("Camera2 error: ${e.message}")
        }

        return sb.toString()
    }

    private fun appendCameraSummary(
        sb: StringBuilder,
        manager: CameraManager,
        id: String,
        detailed: Boolean
    ) {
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

        val maxRaw = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val rawStr = if (maxRaw != null) "${maxRaw.width}x${maxRaw.height}" else "NO"

        sb.appendLine("ID $id [$facing] | $level | OIS=$hasOis")
        sb.appendLine("  MaxJPEG: $mp | RAW: $rawStr | Focal: $focalLengths")

        val physicalIds = chars.physicalCameraIds
        if (physicalIds.isNotEmpty()) {
            sb.appendLine("  Physical IDs: $physicalIds")
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.joinToString(",") { "${it.lower}-${it.upper}" } ?: "N/A"
        sb.appendLine("  FPS: $fpsRanges")

        if (detailed) {
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val capNames = caps.map { cap ->
                when (cap) {
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST"
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIV_REPROC"
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROC"
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "HIGH_SPEED"
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI"
                    16 -> "ULTRA_HIGH_RES"
                    else -> "CAP_$cap"
                }
            }
            sb.appendLine("  Capabilities: ${capNames.joinToString(", ")}")

            val hsFps = try {
                map?.highSpeedVideoFpsRanges?.joinToString(",") { "${it.lower}-${it.upper}" }
            } catch (_: Exception) {
                null
            }
            if (!hsFps.isNullOrEmpty()) {
                sb.appendLine("  HighSpeed FPS: $hsFps")
            }

            val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.joinToString(",") ?: "N/A"
            val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                ?.joinToString(",") ?: "N/A"
            val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?.joinToString(",") ?: "N/A"
            sb.appendLine("  NR modes: [$nrModes] | Edge modes: [$edgeModes]")
            sb.appendLine("  Scene modes: [$sceneModes]")
        }
    }

    private fun appendVendorKeys(sb: StringBuilder, chars: CameraCharacteristics) {
        val allReqVendor = chars.availableCaptureRequestKeys.orEmpty()
            .map { it.name }
            .filter { !it.startsWith("android.") }
            .sorted()

        val allSessionVendor = chars.availableSessionKeys.orEmpty()
            .map { it.name }
            .filter { !it.startsWith("android.") }
            .sorted()

        val filteredSession = allSessionVendor.filter { name ->
            val lower = name.lowercase()
            VENDOR_KEYWORDS.any { kw -> lower.contains(kw) }
        }

        val filteredReq = allReqVendor.filter { name ->
            val lower = name.lowercase()
            VENDOR_KEYWORDS.any { kw -> lower.contains(kw) }
        }

        val filteredChars = chars.keys.orEmpty()
            .filter { !it.name.startsWith("android.") }
            .filter { key ->
                val lower = key.name.lowercase()
                VENDOR_KEYWORDS.any { kw -> lower.contains(kw) }
            }
            .sortedBy { it.name }

        sb.appendLine("--- Vendor Session Keys (${filteredSession.size}/${allSessionVendor.size}) ---")
        if (filteredSession.isEmpty()) {
            allSessionVendor.take(20).forEach { sb.appendLine("  $it") }
        } else {
            filteredSession.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine()

        sb.appendLine("--- Vendor Request Keys (${filteredReq.size}/${allReqVendor.size}) ---")
        if (filteredReq.isEmpty()) {
            allReqVendor.take(30).forEach { sb.appendLine("  $it") }
        } else {
            filteredReq.forEach { sb.appendLine("  $it") }
        }
        sb.appendLine()

        sb.appendLine("--- Vendor Characteristics (${filteredChars.size}) ---")
        filteredChars.take(45).forEach { key ->
            val valueStr = try {
                when (val v = chars.get(key)) {
                    null -> "null"
                    is IntArray -> v.take(10).joinToString(",", "[", "]")
                    is ByteArray -> v.take(10).joinToString(",", "[", "]")
                    is FloatArray -> v.take(6).joinToString(",", "[", "]") { "%.2f".format(it) }
                    is Array<*> -> v.take(6).joinToString(",", "[", "]")
                    else -> v.toString().take(36)
                }
            } catch (_: Exception) {
                "?"
            }
            sb.appendLine("  ${key.name} = $valueStr")
        }
    }
}
