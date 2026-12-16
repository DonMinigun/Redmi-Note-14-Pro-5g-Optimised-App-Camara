package com.fastcam.redmi

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build

object CameraDiagnostics {

    private val VENDOR_KEYWORDS = listOf(
        "mfnr", "ainr", "hdr", "nr", "eis", "hfps", "zsl", "depurple"
    )

    fun buildReport(context: Context, activeEngineSummary: String): String {
        val sb = StringBuilder()
        sb.appendLine("=== FastCam v2.0 (Pure Camera2) ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine()
        sb.appendLine(activeEngineSummary.trim())
        sb.appendLine()

        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val standardIds = manager.cameraIdList.toSet()

            sb.appendLine("--- Standard Camera2 IDs ---")
            for (id in manager.cameraIdList) {
                appendCameraSummary(sb, manager, id)
            }
            sb.appendLine()

            sb.appendLine("--- Hidden Camera2 IDs (0..10) ---")
            var hiddenCount = 0
            for (num in 0..10) {
                val id = num.toString()
                if (id in standardIds) continue
                try {
                    manager.getCameraCharacteristics(id)
                    appendCameraSummary(sb, manager, id)
                    hiddenCount++
                } catch (_: Exception) {
                }
            }
            if (hiddenCount == 0) sb.appendLine("None accessible")
            sb.appendLine()

            if ("0" in standardIds) {
                val chars = manager.getCameraCharacteristics("0")
                sb.appendLine("--- Key MediaTek Characteristics (ID 0) ---")
                chars.keys.orEmpty()
                    .filter { !it.name.startsWith("android.") }
                    .filter { key ->
                        val low = key.name.lowercase()
                        VENDOR_KEYWORDS.any { low.contains(it) }
                    }
                    .sortedBy { it.name }
                    .forEach { key ->
                        val v = try {
                            when (val raw = chars.get(key)) {
                                is IntArray -> raw.joinToString(",", "[", "]")
                                is ByteArray -> raw.joinToString(",", "[", "]")
                                else -> raw?.toString()?.take(40) ?: "null"
                            }
                        } catch (_: Exception) {
                            "?"
                        }
                        sb.appendLine("  ${key.name} = $v")
                    }
            }
        } catch (e: Exception) {
            sb.appendLine("Camera2 error: ${e.message}")
        }

        return sb.toString()
    }

    private fun appendCameraSummary(sb: StringBuilder, manager: CameraManager, id: String) {
        val chars = manager.getCameraCharacteristics(id)
        val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
            else -> "EXT"
        }
        val level = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            else -> "OTHER"
        }
        val ois = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.joinToString(",") { "%.1fmm".format(it) } ?: "N/A"
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val maxJpeg = map?.getOutputSizes(ImageFormat.JPEG)
            ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        val mp = if (maxJpeg != null) {
            "%.1fMP (%dx%d)".format((maxJpeg.width * maxJpeg.height) / 1e6, maxJpeg.width, maxJpeg.height)
        } else "N/A"

        sb.appendLine("ID $id [$facing] | $level | OIS=$ois | $mp | Focal=$focal")
    }
}
