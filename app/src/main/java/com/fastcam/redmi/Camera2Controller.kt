package com.fastcam.redmi

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

class Camera2Controller(
    private val context: Context,
    private val surfaceView: AutoFitSurfaceView,
    private val listener: Listener
) {
    interface Listener {
        fun onCameraStateReady(
            cameraId: String,
            isFront: Boolean,
            minZoom: Float,
            maxZoom: Float,
            evRange: Range<Int>,
            evIndex: Int
        )
        fun onPhotoSaved(uri: Uri)
        fun onPhotoError(message: String)
        fun onVideoStarted()
        fun onVideoSaved(uri: Uri)
        fun onVideoError(message: String)
        fun onModeChanged(mode: CaptureMode)
        fun onUltraWideUnavailable()
        fun onError(message: String)
    }

    enum class CaptureMode { PHOTO, VIDEO }
    enum class FlashMode { OFF, AUTO, ON }
    enum class HdrMode(val label: String, val mtkValue: Int) {
        AUTO("HDR", 3),
        ON("HDR+", 1),
        OFF("HDR OFF", 0)
    }
    enum class VideoProfile(val label: String, val width: Int, val height: Int, val fps: Int, val bitrate: Int) {
        FHD_60("HD · 60", 1920, 1080, 60, 24_000_000),
        FHD_30("HD · 30", 1920, 1080, 30, 16_000_000),
        UHD_30("4K · 30", 3840, 2160, 30, 45_000_000)
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    // Serializa TODOS los callbacks de SessionConfiguration en cameraHandler (cero carreras entre hilos)
    private val handlerExecutor = Executor { command ->
        cameraHandler?.post(command)
    }

    private var cameraDevice: CameraDevice? = null
    private var openingCameraId: String? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null

    // Contadores de generación para ignorar callbacks obsoletos de sesiones cerradas
    private var openGeneration: Int = 0
    private var sessionGeneration: Int = 0
    private var lastFixedSurfaceSize: Size? = null

    private var mediaRecorder: MediaRecorder? = null
    private var videoPfd: ParcelFileDescriptor? = null
    private var currentVideoUri: Uri? = null
    private var recordingStartTimeMs: Long = 0L

    var activeCameraId: String = "0"
        private set
    var mode: CaptureMode = CaptureMode.PHOTO
        private set
    var flashMode: FlashMode = FlashMode.OFF
        private set
    var hdrMode: HdrMode = HdrMode.AUTO
        private set
    var hqPlusEnabled: Boolean = true
        private set
    var videoProfile: VideoProfile = VideoProfile.FHD_60
        private set
    var isRecording: Boolean = false
        private set

    private var currentZoomRatio: Float = 1.0f
    private var currentEvIndex: Int = 0
    private var deviceOrientationDegrees: Int = 0
    @Volatile private var surfaceReady: Boolean = false
    @Volatile private var isStarted: Boolean = false
    private var isCapturingPhoto: Boolean = false
    private var pendingQuickVideoStart: Boolean = false

    private var activeCharacteristics: CameraCharacteristics? = null
    private var activePhotoSize: Size = Size(4080, 3060)
    private var activePreviewSize: Size = Size(1440, 1080)
    private var activeVideoSize: Size = Size(1920, 1080)
    private var activeVideoFps: Int = 30
    private var hasOis: Boolean = false
    private var isFrontCamera: Boolean = false
    private var sensorOrientation: Int = 90
    private var minZoom: Float = 1.0f
    private var maxZoom: Float = 10.0f
    private var evRange: Range<Int> = Range(0, 0)

    private var lastAppliedSessionTags: List<String> = emptyList()
    private var lastAppliedCaptureTags: List<String> = emptyList()

    private var waitingForPrecapture: Boolean = false
    private var precaptureTimeoutRunnable: Runnable? = null

    val hasUltraWideHardware: Boolean by lazy {
        try {
            val chars = cameraManager.getCameraCharacteristics("2")
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } catch (_: Exception) {
            false
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            if (isStarted) {
                cameraHandler?.post {
                    if (isStarted && cameraDevice == null && openingCameraId == null) {
                        openCameraOnHandler(activeCameraId)
                    }
                }
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            surfaceReady = true
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            lastFixedSurfaceSize = null
            closeCameraSync()
        }
    }

    init {
        surfaceView.holder.addCallback(surfaceCallback)
    }

    fun start() {
        isStarted = true
        if (cameraThread == null) {
            cameraThread = HandlerThread("FastCam-Camera2").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        cameraHandler?.post {
            if (isStarted && surfaceReady && cameraDevice == null && openingCameraId == null) {
                openCameraOnHandler(activeCameraId)
            }
        }
    }

    fun stop() {
        isStarted = false
        if (isRecording) {
            stopVideoRecording(reopenPreview = false)
        }
        closeCameraSync()
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(600)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    fun release() {
        stop()
        ioExecutor.shutdown()
    }

    fun updateDeviceOrientation(clockwiseDegrees: Int) {
        deviceOrientationDegrees = clockwiseDegrees
    }

    fun switchLens(targetCameraId: String, initialZoom: Float = 1.0f) {
        cameraHandler?.post {
            if (isRecording) return@post
            val needReopen = targetCameraId != activeCameraId || (cameraDevice == null && openingCameraId != targetCameraId)
            currentZoomRatio = initialZoom
            currentEvIndex = 0
            if (needReopen) {
                activeCameraId = targetCameraId
                if (isStarted && surfaceReady) {
                    openCameraOnHandler(targetCameraId)
                }
            } else {
                applyZoomOnHandler(initialZoom)
            }
        }
    }

    fun setCaptureMode(newMode: CaptureMode, autoStartRecording: Boolean = false) {
        cameraHandler?.post {
            if (isRecording) return@post
            if (mode == newMode && !autoStartRecording) return@post
            mode = newMode
            pendingQuickVideoStart = autoStartRecording
            if (isStarted && surfaceReady) {
                if (cameraDevice != null) {
                    configurePreviewSizeAndSessionOnHandler()
                } else if (openingCameraId == null) {
                    openCameraOnHandler(activeCameraId)
                }
            }
        }
    }

    fun setFlashMode(newFlash: FlashMode) {
        flashMode = newFlash
        cameraHandler?.post {
            if (isRecording) {
                previewRequestBuilder?.set(
                    CaptureRequest.FLASH_MODE,
                    if (flashMode == FlashMode.ON) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            } else {
                applyPreviewAeMode(previewRequestBuilder)
            }
            updateRepeatingRequestSafe()
        }
    }

    fun setHdrMode(newHdr: HdrMode) {
        cameraHandler?.post {
            if (hdrMode == newHdr || isRecording) return@post
            hdrMode = newHdr
            if (mode == CaptureMode.PHOTO && cameraDevice != null) {
                configurePreviewSizeAndSessionOnHandler()
            }
        }
    }

    fun setHqPlusEnabled(enabled: Boolean) {
        cameraHandler?.post {
            if (hqPlusEnabled == enabled || isRecording) return@post
            hqPlusEnabled = enabled
            if (mode == CaptureMode.PHOTO && cameraDevice != null) {
                configurePreviewSizeAndSessionOnHandler()
            }
        }
    }

    fun setVideoProfile(profile: VideoProfile) {
        cameraHandler?.post {
            if (videoProfile == profile || isRecording) return@post
            videoProfile = profile
            if (mode == CaptureMode.VIDEO && cameraDevice != null) {
                configurePreviewSizeAndSessionOnHandler()
            }
        }
    }

    fun setZoomRatio(ratio: Float) {
        cameraHandler?.post {
            applyZoomOnHandler(ratio)
        }
    }

    private fun applyZoomOnHandler(ratio: Float) {
        val clamped = ratio.coerceIn(minZoom, maxZoom)
        currentZoomRatio = clamped
        val builder = previewRequestBuilder ?: return
        applyZoomToBuilder(builder, clamped)
        updateRepeatingRequestSafe()
    }

    fun getCurrentZoomRatio(): Float = currentZoomRatio

    fun setExposureCompensation(evIndex: Int) {
        cameraHandler?.post {
            val clamped = evIndex.coerceIn(evRange.lower, evRange.upper)
            currentEvIndex = clamped
            val builder = previewRequestBuilder ?: return@post
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
            updateRepeatingRequestSafe()
        }
    }

    fun triggerTapToFocus(touchX: Float, touchY: Float, viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        cameraHandler?.post {
            val session = captureSession ?: return@post
            val builder = previewRequestBuilder ?: return@post
            val chars = activeCharacteristics ?: return@post
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val previewSurface = surfaceView.holder.surface
            if (!previewSurface.isValid) return@post

            val normX = (touchX / viewWidth.toFloat()).coerceIn(0f, 1f)
            val normY = (touchY / viewHeight.toFloat()).coerceIn(0f, 1f)

            val sensorNormX: Float
            val sensorNormY: Float
            if (sensorOrientation == 270) {
                sensorNormX = 1f - normY
                sensorNormY = if (isFrontCamera) 1f - normX else normX
            } else {
                sensorNormX = normY
                sensorNormY = 1f - normX
            }

            val cx = (sensorNormX * activeArray.width()).roundToInt()
            val cy = (sensorNormY * activeArray.height()).roundToInt()
            val halfW = (activeArray.width() * 0.08f).roundToInt()
            val halfH = (activeArray.height() * 0.08f).roundToInt()

            val focusRect = Rect(
                (cx - halfW).coerceIn(0, activeArray.width() - 1),
                (cy - halfH).coerceIn(0, activeArray.height() - 1),
                (cx + halfW).coerceIn(1, activeArray.width()),
                (cy + halfH).coerceIn(1, activeArray.height())
            )

            val meteringRect = MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0

            if (maxAf > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
            if (maxAe > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            updateRepeatingRequestSafe()

            try {
                val triggerBuilder = cameraDevice?.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return@post
                triggerBuilder.addTarget(previewSurface)
                copyCommonPreviewSettings(triggerBuilder)
                if (maxAf > 0) triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(meteringRect))
                if (maxAe > 0) triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(meteringRect))
                triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                session.capture(triggerBuilder.build(), null, cameraHandler)
            } catch (_: Exception) {
            }

            cameraHandler?.removeCallbacks(resetFocusRunnable)
            cameraHandler?.postDelayed(resetFocusRunnable, 4000)
        }
    }

    private val resetFocusRunnable = Runnable {
        val builder = previewRequestBuilder ?: return@Runnable
        val chars = activeCharacteristics ?: return@Runnable
        val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val zeroRect = MeteringRectangle(0, 0, 0, 0, 0)
        if (maxAf > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(zeroRect))
        if (maxAe > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(zeroRect))
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (mode == CaptureMode.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        )
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        updateRepeatingRequestSafe()
    }

    fun takePhoto() {
        cameraHandler?.post {
            if (mode != CaptureMode.PHOTO || isRecording || isCapturingPhoto) return@post
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val reader = imageReader ?: return@post

            isCapturingPhoto = true

            val needsPrecapture = !isFrontCamera && (flashMode == FlashMode.ON || flashMode == FlashMode.AUTO)
            if (needsPrecapture) {
                runPrecaptureAndShoot(device, session, reader)
            } else {
                executeStillCapture(device, session, reader)
            }
        }
    }

    fun startVideoRecording() {
        cameraHandler?.post {
            startVideoRecordingOnHandler()
        }
    }

    private fun startVideoRecordingOnHandler() {
        if (isRecording || !isStarted || !surfaceReady) return
        val device = cameraDevice ?: return
        val previewSurface = surfaceView.holder.surface
        if (!previewSurface.isValid) return

        try {
            closeSessionOnly()
            val generation = ++sessionGeneration

            val (recorder, pfd, uri) = prepareMediaRecorder()
            mediaRecorder = recorder
            videoPfd = pfd
            currentVideoUri = uri

            val recordSurface = recorder.surface
            val outputs = listOf(OutputConfiguration(previewSurface), OutputConfiguration(recordSurface))
            val sessionTags = mutableListOf<String>()

            val sessionParams = buildSessionParameters(
                device = device,
                forVideo = true,
                enableVendorParams = true,
                appliedLog = sessionTags
            )

            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) {
                        safeCloseSession(session)
                        return
                    }
                    captureSession = session
                    lastAppliedSessionTags = sessionTags
                    try {
                        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        reqBuilder.addTarget(previewSurface)
                        reqBuilder.addTarget(recordSurface)
                        configureVideoRequest(reqBuilder, enableVendorTags = true)
                        previewRequestBuilder = reqBuilder

                        session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                        recorder.start()
                        isRecording = true
                        recordingStartTimeMs = System.currentTimeMillis()
                        listener.onVideoStarted()
                    } catch (e: IllegalStateException) {
                        cleanupFailedRecording(notifyError = false, reason = e.message ?: "")
                    } catch (e: Exception) {
                        cleanupFailedRecording(notifyError = true, reason = "Error iniciando grabación: ${e.message}")
                        configurePreviewSizeAndSessionOnHandler()
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) {
                        return
                    }
                    retryVideoSessionFallback(device, previewSurface, recordSurface, generation)
                }
            }

            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                handlerExecutor,
                callback
            )
            config.sessionParameters = sessionParams
            device.createCaptureSession(config)
        } catch (e: Exception) {
            cleanupFailedRecording(notifyError = true, reason = "Error preparando video: ${e.message}")
            configurePreviewSizeAndSessionOnHandler()
        }
    }

    private fun retryVideoSessionFallback(
        device: CameraDevice,
        previewSurface: Surface,
        recordSurface: Surface,
        generation: Int
    ) {
        try {
            val outputs = listOf(OutputConfiguration(previewSurface), OutputConfiguration(recordSurface))
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) {
                        safeCloseSession(session)
                        return
                    }
                    captureSession = session
                    lastAppliedSessionTags = listOf("Video Fallback: standard 30fps")
                    try {
                        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        reqBuilder.addTarget(previewSurface)
                        reqBuilder.addTarget(recordSurface)
                        configureVideoRequest(reqBuilder, enableVendorTags = false)
                        previewRequestBuilder = reqBuilder

                        session.setRepeatingRequest(reqBuilder.build(), null, cameraHandler)
                        mediaRecorder?.start()
                        isRecording = true
                        recordingStartTimeMs = System.currentTimeMillis()
                        listener.onVideoStarted()
                    } catch (e: IllegalStateException) {
                        cleanupFailedRecording(notifyError = false, reason = e.message ?: "")
                    } catch (e: Exception) {
                        cleanupFailedRecording(notifyError = true, reason = "Error de grabación: ${e.message}")
                        configurePreviewSizeAndSessionOnHandler()
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (generation != sessionGeneration) return
                    cleanupFailedRecording(notifyError = true, reason = "No se pudo configurar sesión de video")
                    configurePreviewSizeAndSessionOnHandler()
                }
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                handlerExecutor,
                callback
            )
            device.createCaptureSession(config)
        } catch (e: Exception) {
            cleanupFailedRecording(notifyError = true, reason = "Error de video: ${e.message}")
            configurePreviewSizeAndSessionOnHandler()
        }
    }

    fun stopQuickTake() {
        cameraHandler?.post {
            pendingQuickVideoStart = false
            if (isRecording) {
                stopRecordingInternal(reopenPreview = true, switchBackToPhoto = true)
            } else if (mode != CaptureMode.PHOTO) {
                mode = CaptureMode.PHOTO
                listener.onModeChanged(CaptureMode.PHOTO)
                if (isStarted && surfaceReady && cameraDevice != null) {
                    configurePreviewSizeAndSessionOnHandler()
                }
            }
        }
    }

    fun stopVideoRecording(reopenPreview: Boolean = true) {
        cameraHandler?.post {
            stopRecordingInternal(reopenPreview = reopenPreview, switchBackToPhoto = false)
        }
    }

    private fun stopRecordingInternal(reopenPreview: Boolean, switchBackToPhoto: Boolean) {
        if (!isRecording) return
        isRecording = false
        val elapsed = System.currentTimeMillis() - recordingStartTimeMs
        val savedUri = currentVideoUri

        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
        } catch (_: Exception) {
        }

        var stopSuccess = false
        try {
            if (elapsed >= 450) {
                mediaRecorder?.stop()
                stopSuccess = true
            }
        } catch (_: Exception) {
            stopSuccess = false
        }

        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null

        try {
            videoPfd?.close()
        } catch (_: Exception) {
        }
        videoPfd = null
        currentVideoUri = null

        if (stopSuccess && savedUri != null) {
            ioExecutor.execute {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(savedUri, values, null, null)
                    listener.onVideoSaved(savedUri)
                } catch (e: Exception) {
                    listener.onVideoError("Error finalizando video: ${e.message}")
                }
            }
        } else if (savedUri != null) {
            ioExecutor.execute {
                try {
                    context.contentResolver.delete(savedUri, null, null)
                } catch (_: Exception) {
                }
            }
            listener.onVideoError("Video muy corto")
        }

        if (switchBackToPhoto) {
            mode = CaptureMode.PHOTO
            listener.onModeChanged(CaptureMode.PHOTO)
        }

        if (reopenPreview && isStarted && surfaceReady && cameraDevice != null) {
            configurePreviewSizeAndSessionOnHandler()
        }
    }

    private fun cleanupFailedRecording(notifyError: Boolean, reason: String) {
        isRecording = false
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        try {
            videoPfd?.close()
        } catch (_: Exception) {
        }
        videoPfd = null
        val uri = currentVideoUri
        currentVideoUri = null
        if (uri != null) {
            ioExecutor.execute {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
            }
        }
        if (notifyError) {
            listener.onVideoError(reason)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnHandler(cameraId: String) {
        if (!isStarted || !surfaceReady) return
        closeCameraOnly()
        val generation = ++openGeneration
        openingCameraId = cameraId

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            cacheCharacteristics(cameraId, chars)

            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (generation != openGeneration || !isStarted) {
                            try { device.close() } catch (_: Exception) {}
                            return
                        }
                        openingCameraId = null
                        cameraDevice = device
                        configurePreviewSizeAndSessionOnHandler()
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        try { device.close() } catch (_: Exception) {}
                        if (cameraDevice == device) {
                            cameraDevice = null
                            closeSessionOnly()
                        }
                        if (openingCameraId == cameraId) openingCameraId = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        try { device.close() } catch (_: Exception) {}
                        if (cameraDevice == device) {
                            cameraDevice = null
                            closeSessionOnly()
                        }
                        if (openingCameraId == cameraId) openingCameraId = null
                        if (generation != openGeneration || !isStarted) return

                        if (cameraId == "2") {
                            activeCameraId = "0"
                            currentZoomRatio = 1.0f
                            listener.onUltraWideUnavailable()
                            openCameraOnHandler("0")
                        } else {
                            listener.onError("Error de cámara ($error)")
                        }
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            openingCameraId = null
            if (cameraId == "2") {
                activeCameraId = "0"
                currentZoomRatio = 1.0f
                listener.onUltraWideUnavailable()
                openCameraOnHandler("0")
            } else {
                listener.onError("No se pudo abrir cámara $cameraId: ${e.message}")
            }
        }
    }

    private fun cacheCharacteristics(cameraId: String, chars: CameraCharacteristics) {
        activeCharacteristics = chars
        isFrontCamera = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        hasOis = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            minZoom = zRange?.lower ?: 1.0f
            maxZoom = (zRange?.upper ?: 10.0f).coerceAtMost(10.0f)
        } else {
            minZoom = 1.0f
            maxZoom = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8.0f).coerceAtMost(10.0f)
        }
        currentZoomRatio = currentZoomRatio.coerceIn(minZoom, maxZoom)
        evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        currentEvIndex = currentEvIndex.coerceIn(evRange.lower, evRange.upper)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        activePhotoSize = jpegSizes
            .filter { abs(it.width.toFloat() / it.height.toFloat() - 4f / 3f) < 0.05f }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: jpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(4080, 3060)

        listener.onCameraStateReady(
            cameraId = cameraId,
            isFront = isFrontCamera,
            minZoom = minZoom,
            maxZoom = maxZoom,
            evRange = evRange,
            evIndex = currentEvIndex
        )
    }

    private fun configurePreviewSizeAndSessionOnHandler() {
        val device = cameraDevice ?: return
        val chars = activeCharacteristics ?: return
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        val previewSizes = map.getOutputSizes(SurfaceHolder::class.java)?.toList().orEmpty()
        val targetRatio = if (mode == CaptureMode.VIDEO) 16f / 9f else 4f / 3f
        val maxPreviewDim = if (mode == CaptureMode.VIDEO) 1920 else 1600

        activePreviewSize = previewSizes
            .filter { abs(it.width.toFloat() / it.height.toFloat() - targetRatio) < 0.06f }
            .filter { it.width <= maxPreviewDim }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: previewSizes.firstOrNull()
            ?: Size(1440, 1080)

        if (mode == CaptureMode.VIDEO) {
            val vidSizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            val desired = Size(videoProfile.width, videoProfile.height)
            activeVideoSize = if (vidSizes.any { it.width == desired.width && it.height == desired.height }) {
                desired
            } else {
                vidSizes
                    .filter { abs(it.width.toFloat() / it.height.toFloat() - 16f / 9f) < 0.06f }
                    .filter { it.width <= 1920 }
                    .maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: Size(1920, 1080)
            }
            activeVideoFps = if (activeCameraId == "0" && videoProfile == VideoProfile.FHD_60 && activeVideoSize.width == 1920) {
                60
            } else {
                30
            }
        }

        val generation = ++sessionGeneration
        val desiredSize = activePreviewSize

        if (lastFixedSurfaceSize == desiredSize) {
            createIdlePreviewSessionOnHandler(device, generation, useVendorSessionParams = true)
        } else {
            surfaceView.post {
                if (!isStarted || !surfaceReady) return@post
                surfaceView.setAspectRatio(desiredSize.height, desiredSize.width)
                surfaceView.holder.setFixedSize(desiredSize.width, desiredSize.height)
                lastFixedSurfaceSize = desiredSize
                cameraHandler?.post {
                    if (generation == sessionGeneration && cameraDevice == device && isStarted && surfaceReady) {
                        createIdlePreviewSessionOnHandler(device, generation, useVendorSessionParams = true)
                    }
                }
            }
        }
    }

    private fun createIdlePreviewSessionOnHandler(
        device: CameraDevice,
        generation: Int,
        useVendorSessionParams: Boolean
    ) {
        if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) return
        val previewSurface = surfaceView.holder.surface
        if (!previewSurface.isValid) return

        closeSessionOnly(incrementGeneration = false)

        val outputs = mutableListOf(OutputConfiguration(previewSurface))
        if (mode == CaptureMode.PHOTO) {
            imageReader?.close()
            imageReader = ImageReader.newInstance(
                activePhotoSize.width,
                activePhotoSize.height,
                ImageFormat.JPEG,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()
                    saveJpegAsync(bytes)
                }, cameraHandler)
            }
            outputs.add(OutputConfiguration(imageReader!!.surface))
        } else {
            imageReader?.close()
            imageReader = null
        }

        val sessionTags = mutableListOf<String>()
        val sessionParams = buildSessionParameters(
            device = device,
            forVideo = (mode == CaptureMode.VIDEO),
            enableVendorParams = useVendorSessionParams,
            appliedLog = sessionTags
        )

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) {
                    safeCloseSession(session)
                    return
                }
                if (!previewSurface.isValid) {
                    safeCloseSession(session)
                    return
                }

                captureSession = session
                lastAppliedSessionTags = sessionTags
                try {
                    val template = if (mode == CaptureMode.VIDEO) {
                        CameraDevice.TEMPLATE_RECORD
                    } else {
                        CameraDevice.TEMPLATE_PREVIEW
                    }
                    val builder = device.createCaptureRequest(template)
                    builder.addTarget(previewSurface)
                    copyCommonPreviewSettings(builder)
                    if (mode == CaptureMode.VIDEO && useVendorSessionParams) {
                        applyVideoPreviewVendorTags(builder)
                    }
                    previewRequestBuilder = builder
                    session.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)

                    if (pendingQuickVideoStart && mode == CaptureMode.VIDEO) {
                        pendingQuickVideoStart = false
                        startVideoRecordingOnHandler()
                    }
                } catch (_: IllegalStateException) {
                    // Sesión cerrada por transición concurrente -> se ignora limpiamente
                } catch (e: Exception) {
                    if (generation == sessionGeneration && isStarted) {
                        listener.onError("Error iniciando visor: ${e.message}")
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (generation != sessionGeneration || cameraDevice != device || !isStarted || !surfaceReady) {
                    return
                }
                if (useVendorSessionParams) {
                    createIdlePreviewSessionOnHandler(device, generation, useVendorSessionParams = false)
                } else {
                    listener.onError("No se pudo iniciar la sesión de cámara")
                }
            }
        }

        try {
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                handlerExecutor,
                callback
            )
            config.sessionParameters = sessionParams
            device.createCaptureSession(config)
        } catch (_: IllegalStateException) {
        } catch (_: Exception) {
            if (useVendorSessionParams && generation == sessionGeneration && cameraDevice == device) {
                createIdlePreviewSessionOnHandler(device, generation, useVendorSessionParams = false)
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureProgressed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            partialResult: CaptureResult
        ) {
            processPrecaptureResult(partialResult)
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            processPrecaptureResult(result)
        }
    }

    private fun processPrecaptureResult(result: CaptureResult) {
        if (!waitingForPrecapture) return
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        if (aeState == null ||
            aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
            aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
            aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
        ) {
            waitingForPrecapture = false
            precaptureTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
            val device = cameraDevice ?: return
            val session = captureSession ?: return
            val reader = imageReader ?: return
            executeStillCapture(device, session, reader)
        }
    }

    private fun runPrecaptureAndShoot(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader
    ) {
        try {
            val previewSurface = surfaceView.holder.surface
            if (!previewSurface.isValid) {
                executeStillCapture(device, session, reader)
                return
            }
            waitingForPrecapture = true
            val precap = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            precap.addTarget(previewSurface)
            copyCommonPreviewSettings(precap)
            precap.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session.capture(precap.build(), captureCallback, cameraHandler)

            val timeout = Runnable {
                if (waitingForPrecapture) {
                    waitingForPrecapture = false
                    val dev = cameraDevice ?: return@Runnable
                    val ses = captureSession ?: return@Runnable
                    val rdr = imageReader ?: return@Runnable
                    executeStillCapture(dev, ses, rdr)
                }
            }
            precaptureTimeoutRunnable = timeout
            cameraHandler?.postDelayed(timeout, 1200)
        } catch (_: Exception) {
            waitingForPrecapture = false
            executeStillCapture(device, session, reader)
        }
    }

    private fun executeStillCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader
    ) {
        try {
            val captureBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            captureBuilder.addTarget(reader.surface)

            captureBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            captureBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            captureBuilder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            applyPreviewAeMode(captureBuilder)
            captureBuilder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEvIndex)
            applyZoomToBuilder(captureBuilder, currentZoomRatio)

            captureBuilder.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            captureBuilder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())

            if (hasOis) {
                captureBuilder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }

            val appliedTags = mutableListOf<String>()
            val chars = activeCharacteristics
            if (hqPlusEnabled) {
                captureBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                captureBuilder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                captureBuilder.set(
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                    CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                )
                captureBuilder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)

                if (chars != null) {
                    val reqKeys = chars.availableCaptureRequestKeys.orEmpty().associateBy { it.name }
                    applyVendorTagSafe(captureBuilder, reqKeys, "com.mediatek.mfnrfeature.mfbmode", 255, appliedTags)
                    applyVendorTagSafe(captureBuilder, reqKeys, "com.mediatek.mfnrfeature.aismode", 1, appliedTags)
                    applyVendorTagSafe(captureBuilder, reqKeys, "com.mediatek.nrfeature.3dnrmode", 1, appliedTags)
                    applyVendorTagSafe(captureBuilder, reqKeys, "com.mediatek.control.capture.singleYuvNr.mode", 1, appliedTags)
                    applyVendorTagSafe(captureBuilder, reqKeys, "com.xiaomi.algo.depurpleEnable", 1, appliedTags)
                }
            }

            if (chars != null) {
                val reqKeys = chars.availableCaptureRequestKeys.orEmpty().associateBy { it.name }
                val validHdrVal = resolveSupportedHdrPhotoValue(chars, hdrMode)
                applyVendorTagSafe(captureBuilder, reqKeys, "com.mediatek.hdrfeature.hdrMode", validHdrVal, appliedTags)
            }

            lastAppliedCaptureTags = appliedTags

            session.capture(
                captureBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        isCapturingPhoto = false
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        isCapturingPhoto = false
                        listener.onPhotoError("Captura fallida (${failure.reason})")
                    }
                },
                cameraHandler
            )
        } catch (_: IllegalStateException) {
            isCapturingPhoto = false
        } catch (e: Exception) {
            isCapturingPhoto = false
            listener.onPhotoError("Error al disparar: ${e.message}")
        }
    }

    private fun buildSessionParameters(
        device: CameraDevice,
        forVideo: Boolean,
        enableVendorParams: Boolean,
        appliedLog: MutableList<String>
    ): CaptureRequest {
        val template = if (forVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
        val builder = device.createCaptureRequest(template)
        copyCommonPreviewSettings(builder)

        val chars = activeCharacteristics
        if (enableVendorParams && chars != null) {
            val reqKeys = chars.availableCaptureRequestKeys.orEmpty().associateBy { it.name }
            if (forVideo) {
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.eismode", 1, appliedLog)
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.previeweis", 1, appliedLog)
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.videoainrfeature.videoAinrModes", 1, appliedLog)
                if (activeVideoFps == 60) {
                    applyVendorTagSafe(builder, reqKeys, "com.mediatek.streamingfeature.hfpsMode", 1, appliedLog)
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
                } else {
                    applyVendorTagSafe(builder, reqKeys, "com.mediatek.streamingfeature.hfpsMode", 0, appliedLog)
                }
            } else {
                val validHdrVal = resolveSupportedHdrPhotoValue(chars, hdrMode)
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.hdrfeature.hdrMode", validHdrVal, appliedLog)
                if (hqPlusEnabled) {
                    applyVendorTagSafe(builder, reqKeys, "com.mediatek.control.capture.singleYuvNr.mode", 1, appliedLog)
                }
            }
        }
        return builder.build()
    }

    private fun configureVideoRequest(builder: CaptureRequest.Builder, enableVendorTags: Boolean) {
        copyCommonPreviewSettings(builder)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (flashMode == FlashMode.ON) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
        )

        val chars = activeCharacteristics
        if (chars != null) {
            val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            if (stabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            }
            if (enableVendorTags) {
                val reqKeys = chars.availableCaptureRequestKeys.orEmpty().associateBy { it.name }
                val tmp = mutableListOf<String>()
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.eismode", 1, tmp)
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.previeweis", 1, tmp)
                applyVendorTagSafe(builder, reqKeys, "com.mediatek.videoainrfeature.videoAinrModes", 1, tmp)
                if (activeVideoFps == 60) {
                    applyVendorTagSafe(builder, reqKeys, "com.mediatek.streamingfeature.hfpsMode", 1, tmp)
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
                }
            } else {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            }
        }
    }

    private fun applyVideoPreviewVendorTags(builder: CaptureRequest.Builder) {
        val chars = activeCharacteristics ?: return
        val reqKeys = chars.availableCaptureRequestKeys.orEmpty().associateBy { it.name }
        val tmp = mutableListOf<String>()
        applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.eismode", 1, tmp)
        applyVendorTagSafe(builder, reqKeys, "com.mediatek.eisfeature.previeweis", 1, tmp)
        if (activeVideoFps == 60) {
            applyVendorTagSafe(builder, reqKeys, "com.mediatek.streamingfeature.hfpsMode", 1, tmp)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(60, 60))
        }
    }

    private fun copyCommonPreviewSettings(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (mode == CaptureMode.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        )
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        applyPreviewAeMode(builder)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEvIndex)
        applyZoomToBuilder(builder, currentZoomRatio)
        if (hasOis) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
    }

    private fun applyPreviewAeMode(builder: CaptureRequest.Builder?) {
        if (builder == null) return
        val aeMode = if (isFrontCamera) {
            CaptureRequest.CONTROL_AE_MODE_ON
        } else {
            when (flashMode) {
                FlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                FlashMode.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                FlashMode.OFF -> CaptureRequest.CONTROL_AE_MODE_ON
            }
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
    }

    private fun applyZoomToBuilder(builder: CaptureRequest.Builder, zoom: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(minZoom, maxZoom))
        } else {
            val activeArray = activeCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val cropW = (activeArray.width() / zoom).roundToInt()
            val cropH = (activeArray.height() / zoom).roundToInt()
            val left = (activeArray.width() - cropW) / 2
            val top = (activeArray.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        }
    }

    private fun resolveSupportedHdrPhotoValue(chars: CameraCharacteristics, desired: HdrMode): Int {
        if (desired == HdrMode.OFF) return 0
        try {
            val availKey = chars.keys.orEmpty().firstOrNull {
                it.name == "com.mediatek.hdrfeature.availableHdrModesPhoto"
            }
            if (availKey != null) {
                val raw = chars.get(availKey)
                val modes = when (raw) {
                    is IntArray -> raw.toList()
                    is ByteArray -> raw.map { it.toInt() }
                    else -> emptyList()
                }
                if (desired.mtkValue in modes) return desired.mtkValue
                if (3 in modes) return 3
                if (1 in modes) return 1
                return 0
            }
        } catch (_: Exception) {
        }
        return desired.mtkValue
    }

    private fun applyVendorTagSafe(
        builder: CaptureRequest.Builder,
        keysByName: Map<String, CaptureRequest.Key<*>>,
        name: String,
        value: Int,
        appliedLog: MutableList<String>
    ) {
        val actualKey = keysByName[name] ?: return
        try {
            val intKey = CaptureRequest.Key(name, Int::class.javaObjectType)
            val intArrKey = CaptureRequest.Key(name, IntArray::class.java)
            val byteKey = CaptureRequest.Key(name, Byte::class.javaObjectType)
            val byteArrKey = CaptureRequest.Key(name, ByteArray::class.java)

            when (actualKey) {
                intKey -> {
                    builder.set(intKey, value)
                    appliedLog.add("$name=$value")
                }
                intArrKey -> {
                    builder.set(intArrKey, intArrayOf(value))
                    appliedLog.add("$name=[$value]")
                }
                byteKey -> {
                    builder.set(byteKey, value.toByte())
                    appliedLog.add("$name=$value")
                }
                byteArrKey -> {
                    builder.set(byteArrKey, byteArrayOf(value.toByte()))
                    appliedLog.add("$name=[$value]")
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun prepareMediaRecorder(): Triple<MediaRecorder, ParcelFileDescriptor, Uri> {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/FastCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("No se pudo crear archivo de video")
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IllegalStateException("No se pudo abrir descriptor de video")

        @Suppress("DEPRECATION")
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }

        val hasAudio = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

        recorder.apply {
            if (hasAudio) setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(pfd.fileDescriptor)
            setVideoEncodingBitRate(videoProfile.bitrate)
            setVideoFrameRate(activeVideoFps)
            setVideoSize(activeVideoSize.width, activeVideoSize.height)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (hasAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(192_000)
                setAudioSamplingRate(48_000)
            }
            setOrientationHint(computeJpegOrientation())
            prepare()
        }
        return Triple(recorder, pfd, uri)
    }

    private fun saveJpegAsync(bytes: ByteArray) {
        ioExecutor.execute {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_$timestamp")
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/FastCam")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert falló")

                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }

                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)

                listener.onPhotoSaved(uri)
            } catch (e: Exception) {
                listener.onPhotoError("Error al guardar: ${e.message}")
            }
        }
    }

    private fun computeJpegOrientation(): Int {
        val devRot = if (isFrontCamera) -deviceOrientationDegrees else deviceOrientationDegrees
        return (sensorOrientation + devRot + 360) % 360
    }

    private fun updateRepeatingRequestSafe() {
        try {
            val builder = previewRequestBuilder ?: return
            captureSession?.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        } catch (_: Exception) {
        }
    }

    private fun safeCloseSession(session: CameraCaptureSession) {
        try {
            session.close()
        } catch (_: Exception) {
        }
    }

    private fun closeSessionOnly(incrementGeneration: Boolean = true) {
        if (incrementGeneration) sessionGeneration++
        waitingForPrecapture = false
        isCapturingPhoto = false
        precaptureTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        precaptureTimeoutRunnable = null
        cameraHandler?.removeCallbacks(resetFocusRunnable)

        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        previewRequestBuilder = null
    }

    private fun closeCameraOnly() {
        openGeneration++
        openingCameraId = null
        closeSessionOnly(incrementGeneration = true)
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
    }

    private fun closeCameraSync() {
        val handler = cameraHandler
        if (handler != null && Thread.currentThread() != cameraThread) {
            val latch = CountDownLatch(1)
            handler.post {
                closeCameraOnly()
                latch.countDown()
            }
            try {
                latch.await(800, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
            }
        } else {
            closeCameraOnly()
        }
    }

    fun getActiveEngineSummary(): String = buildString {
        appendLine("--- Active Camera2 Engine ---")
        appendLine("Camera ID: $activeCameraId (${if (isFrontCamera) "FRONT" else "BACK"}) | Mode: $mode")
        appendLine("Photo: ${activePhotoSize.width}x${activePhotoSize.height} | Preview: ${activePreviewSize.width}x${activePreviewSize.height}")
        appendLine("Video Target: ${activeVideoSize.width}x${activeVideoSize.height} @ ${activeVideoFps}fps")
        appendLine("OIS: $hasOis | HDR: ${hdrMode.label} | HQ+: $hqPlusEnabled | UW HW: $hasUltraWideHardware")
        appendLine("Session Tags: ${if (lastAppliedSessionTags.isEmpty()) "(none)" else lastAppliedSessionTags.joinToString(", ")}")
        appendLine("Capture Tags: ${if (lastAppliedCaptureTags.isEmpty()) "(none)" else lastAppliedCaptureTags.joinToString(", ")}")
    }
}
