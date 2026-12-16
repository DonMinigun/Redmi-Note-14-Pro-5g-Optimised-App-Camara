package com.fastcam.redmi

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.fastcam.redmi.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var extensionsManager: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashMode = ImageCapture.FLASH_MODE_AUTO
    private var useHdrQualityMode = false
    private var videoProfile = VideoProfile.FHD_60

    // Tracks whether Preview + ImageCapture + VideoCapture are bound together for 0ms video start
    private var isVideoBoundSimultaneously = false
    private var isRecording = false
    private var needsPhotoRestoreAfterVideo = false

    private var lastMediaUri: Uri? = null
    private var lastMediaMime: String = "image/jpeg"
    private var currentRotation = Surface.ROTATION_0
    private var evHideJob: Job? = null

    enum class VideoProfile(val label: String, val quality: Quality, val fps: Int) {
        FHD_60("1080p 60", Quality.FHD, 60),
        FHD_30("1080p 30", Quality.FHD, 30),
        UHD_30("4K 30", Quality.UHD, 30)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            initializeCamera()
        } else {
            Toast.makeText(this, R.string.perm_required, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation != currentRotation) {
                    currentRotation = rotation
                    imageCapture?.targetRotation = rotation
                    videoCapture?.targetRotation = rotation
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestHighestRefreshRate()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySystemBarInsets()
        cameraExecutor = Executors.newSingleThreadExecutor()

        setupControls()
        setupTouchGestures()
        loadLatestMediaThumbnail()

        if (hasCameraPermission()) {
            initializeCamera()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    override fun onStart() {
        super.onStart()
        orientationListener.enable()
    }

    override fun onStop() {
        super.onStop()
        orientationListener.disable()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeRecording?.stop()
        cameraExecutor.shutdown()
    }

    /**
     * Prevents HyperOS from throttling unknown camera apps down to 60 Hz.
     */
    @Suppress("DEPRECATION")
    private fun requestHighestRefreshRate() {
        try {
            val modes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.supportedModes
            } else {
                windowManager.defaultDisplay?.supportedModes
            }
            val highest = modes?.maxByOrNull { it.refreshRate } ?: return
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = highest.modeId
            }
        } catch (_: Exception) {
            // Safe fallback to default refresh rate
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(
                dpToPx(16),
                bars.top + dpToPx(8),
                dpToPx(16),
                dpToPx(8)
            )
            binding.topBar.layoutParams = binding.topBar.layoutParams.apply {
                height = dpToPx(56) + bars.top
            }
            binding.bottomDock.setPadding(
                dpToPx(20),
                0,
                dpToPx(20),
                bars.bottom + dpToPx(8)
            )
            binding.bottomDock.layoutParams = binding.bottomDock.layoutParams.apply {
                height = dpToPx(132) + bars.bottom
            }
            insets
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun initializeCamera() {
        lifecycleScope.launch {
            try {
                cameraProvider = ProcessCameraProvider.getInstance(this@MainActivity).await()
                extensionsManager = try {
                    ExtensionsManager.getInstanceAsync(this@MainActivity, cameraProvider!!).await()
                } catch (_: Exception) {
                    null
                }
                bindCameraUseCases(videoOnlyMode = false)
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "Error al iniciar cámara: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class, ExperimentalZeroShutterLag::class)
    private fun bindCameraUseCases(videoOnlyMode: Boolean, onBound: (() -> Unit)? = null) {
        val provider = cameraProvider ?: return
        val baseSelector = CameraSelector.Builder()
            .requireLensFacing(lensFacing)
            .build()

        // Use Vendor HDR Extension when requested and exposed by HyperOS HAL (only outside video-only mode)
        val extMgr = extensionsManager
        val useVendorHdr = useHdrQualityMode && !videoOnlyMode &&
            extMgr != null &&
            try {
                extMgr.isExtensionAvailable(baseSelector, ExtensionMode.HDR)
            } catch (_: Exception) {
                false
            }

        val activeSelector = if (useVendorHdr) {
            extMgr!!.getExtensionEnabledCameraSelector(baseSelector, ExtensionMode.HDR)
        } else {
            baseSelector
        }

        // Full 4:3 sensor resolution for photos (12.5MP pixel-binned without crop)
        val photoResSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()

        // Preview UseCase with OIS enabled via Camera2Interop
        val previewBuilder = Preview.Builder()
            .setTargetRotation(currentRotation)
        if (!videoOnlyMode) {
            previewBuilder.setResolutionSelector(photoResSelector)
        }
        Camera2Interop.Extender(previewBuilder).apply {
            setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }
        val preview = previewBuilder.build().also {
            it.surfaceProvider = binding.previewView.surfaceProvider
        }

        // ImageCapture UseCase tuned for native stock quality without AI overhead
        val captureMode = if (useHdrQualityMode) {
            ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        } else {
            ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
        }
        val imageCaptureBuilder = ImageCapture.Builder()
            .setCaptureMode(captureMode)
            .setFlashMode(flashMode)
            .setJpegQuality(97)
            .setTargetRotation(currentRotation)
            .setResolutionSelector(photoResSelector)

        Camera2Interop.Extender(imageCaptureBuilder).apply {
            setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
            setCaptureRequestOption(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            )
            setCaptureRequestOption(
                CaptureRequest.EDGE_MODE,
                CaptureRequest.EDGE_MODE_HIGH_QUALITY
            )
            setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
            )
        }
        val imgCap = imageCaptureBuilder.build()

        // VideoCapture UseCase with Recorder + EIS/OIS stabilization
        val qualitySelector = QualitySelector.from(
            videoProfile.quality,
            FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
        )
        val recorder = Recorder.Builder()
            .setQualitySelector(qualitySelector)
            .build()

        val vidCap = buildVideoCapture(recorder, applyFpsRange = true)

        provider.unbindAll()

        if (videoOnlyMode) {
            isVideoBoundSimultaneously = false
            imageCapture = null
            videoCapture = vidCap
            camera = try {
                provider.bindToLifecycle(this, baseSelector, preview, vidCap)
            } catch (_: IllegalArgumentException) {
                val safeVid = buildVideoCapture(recorder, applyFpsRange = false)
                videoCapture = safeVid
                provider.bindToLifecycle(this, baseSelector, preview, safeVid)
            }
        } else if (useVendorHdr) {
            // Vendor Extensions only support Preview + ImageCapture simultaneously
            isVideoBoundSimultaneously = false
            imageCapture = imgCap
            videoCapture = null
            camera = provider.bindToLifecycle(this, activeSelector, preview, imgCap)
        } else {
            // Try binding all 3 streams together so Quick Video starts in 0ms!
            camera = try {
                val bound = provider.bindToLifecycle(this, activeSelector, preview, imgCap, vidCap)
                imageCapture = imgCap
                videoCapture = vidCap
                isVideoBoundSimultaneously = true
                bound
            } catch (_: IllegalArgumentException) {
                // Fallback if HAL rejects ZSL + VideoCapture simultaneously
                try {
                    val safeVid = buildVideoCapture(recorder, applyFpsRange = false)
                    val bound = provider.bindToLifecycle(this, activeSelector, preview, imgCap, safeVid)
                    imageCapture = imgCap
                    videoCapture = safeVid
                    isVideoBoundSimultaneously = true
                    bound
                } catch (_: IllegalArgumentException) {
                    isVideoBoundSimultaneously = false
                    imageCapture = imgCap
                    videoCapture = null
                    provider.bindToLifecycle(this, activeSelector, preview, imgCap)
                }
            }
        }

        updateQualityPillUI(useVendorHdr)
        observeCameraZoomAndEv()
        onBound?.invoke()
    }

    private fun buildVideoCapture(recorder: Recorder, applyFpsRange: Boolean): VideoCapture<Recorder> {
        val builder = VideoCapture.Builder(recorder)
            .setTargetRotation(currentRotation)
            .setVideoStabilizationEnabled(true)

        if (applyFpsRange && lensFacing == CameraSelector.LENS_FACING_BACK && videoProfile == VideoProfile.FHD_60) {
            builder.setTargetFrameRate(Range(60, 60))
        }
        return builder.build()
    }

    private fun observeCameraZoomAndEv() {
        val cam = camera ?: return
        cam.cameraInfo.zoomState.observe(this) { state ->
            val hasUltrawide = state.minZoomRatio < 0.95f && lensFacing == CameraSelector.LENS_FACING_BACK
            binding.btnZoomUW.visibility = if (hasUltrawide) View.VISIBLE else View.GONE
            if (hasUltrawide) {
                binding.btnZoomUW.text = "${"%.1f".format(state.minZoomRatio)}x"
            }
            highlightZoomPill(state.zoomRatio)
        }

        val evState = cam.cameraInfo.exposureState
        if (evState.isExposureCompensationSupported) {
            val range = evState.exposureCompensationRange
            binding.evSeekBar.max = range.upper - range.lower
            binding.evSeekBar.progress = evState.exposureCompensationIndex - range.lower
        }
    }

    private fun setupControls() {
        // Photo Shutter
        binding.btnShutter.setOnClickListener {
            if (isRecording && imageCapture == null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            animateShutterButton()
            takePhoto()
        }

        // Quick Video Record Button
        binding.btnQuickVideo.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (isRecording) {
                stopVideoRecording()
            } else {
                startQuickVideoRecording()
            }
        }

        // Flash toggle + Long-press Hardware Diagnostics
        binding.btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
                else -> ImageCapture.FLASH_MODE_AUTO
            }
            imageCapture?.flashMode = flashMode
            updateFlashIcon()
            if (isRecording) {
                camera?.cameraControl?.enableTorch(flashMode == ImageCapture.FLASH_MODE_ON)
            }
        }

        binding.btnFlash.setOnLongClickListener {
            showDiagnosticsDialog()
            true
        }

        // Quality Mode Toggle (ZSL instant vs HDR/HQ max detail)
        binding.btnQualityMode.setOnClickListener {
            if (isRecording) return@setOnClickListener
            useHdrQualityMode = !useHdrQualityMode
            bindCameraUseCases(videoOnlyMode = false)
        }

        // Video Profile Toggle (1080p 60 -> 1080p 30 -> 4K 30)
        binding.btnVideoQuality.setOnClickListener {
            if (isRecording) return@setOnClickListener
            videoProfile = when (videoProfile) {
                VideoProfile.FHD_60 -> VideoProfile.FHD_30
                VideoProfile.FHD_30 -> VideoProfile.UHD_30
                VideoProfile.UHD_30 -> VideoProfile.FHD_60
            }
            binding.btnVideoQuality.text = videoProfile.label
            bindCameraUseCases(videoOnlyMode = false)
        }

        // Flip Front / Rear Camera
        binding.btnFlipCamera.setOnClickListener {
            if (isRecording) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            it.animate().rotationBy(180f).setDuration(220).start()
            bindCameraUseCases(videoOnlyMode = false)
        }

        // Zoom Pills
        binding.btnZoomUW.setOnClickListener {
            val minZ = camera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 0.6f
            camera?.cameraControl?.setZoomRatio(minZ)
        }
        binding.btnZoom1x.setOnClickListener {
            camera?.cameraControl?.setZoomRatio(1.0f)
        }
        binding.btnZoom2x.setOnClickListener {
            val maxZ = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 2.0f
            camera?.cameraControl?.setZoomRatio(2.0f.coerceAtMost(maxZ))
        }

        // Gallery Thumbnail -> Open directly in system Gallery app
        binding.btnGallery.setOnClickListener {
            openLatestMediaInGallery()
        }

        // Exposure Slider
        binding.evSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cam = camera ?: return
                val evState = cam.cameraInfo.exposureState
                if (evState.isExposureCompensationSupported) {
                    val targetIndex = evState.exposureCompensationRange.lower + progress
                    cam.cameraControl.setExposureCompensationIndex(targetIndex)
                }
                scheduleHideEvBar()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                evHideJob?.cancel()
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleHideEvBar()
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return false
                    val current = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                    val min = cam.cameraInfo.zoomState.value?.minZoomRatio ?: 1f
                    val max = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 5f
                    val target = (current * detector.scaleFactor).coerceIn(min, max)
                    cam.cameraControl.setZoomRatio(target)
                    return true
                }
            }
        )

        binding.previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                triggerTapToFocus(event.x, event.y)
            }
            true
        }
    }

    private fun triggerTapToFocus(x: Float, y: Float) {
        val cam = camera ?: return
        val point = binding.previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)

        // Animate focus ring cleanly even on first tap
        val halfRing = dpToPx(34).toFloat()
        binding.focusRing.apply {
            animate().cancel()
            visibility = View.VISIBLE
            translationX = x - halfRing
            translationY = y - halfRing
            scaleX = 1.35f
            scaleY = 1.35f
            alpha = 1f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140)
                .withEndAction {
                    animate().alpha(0f).setStartDelay(900).setDuration(250).start()
                }
                .start()
        }

        if (cam.cameraInfo.exposureState.isExposureCompensationSupported) {
            binding.evContainer.visibility = View.VISIBLE
            scheduleHideEvBar()
        }
    }

    private fun scheduleHideEvBar() {
        evHideJob?.cancel()
        evHideJob = lifecycleScope.launch {
            delay(3200)
            binding.evContainer.visibility = View.GONE
        }
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        triggerShutterFlash()

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/FastCam")
        }

        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).build()

        // Runs asynchronously on background executor so UI stays locked at 120Hz
        capture.takePicture(
            outputOptions,
            cameraExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val savedUri = output.savedUri ?: return
                    lastMediaUri = savedUri
                    lastMediaMime = "image/jpeg"
                    updateThumbnailAsync(savedUri)
                }

                override fun onError(exc: ImageCaptureException) {
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "Error al guardar foto: ${exc.message}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        )
    }

    private fun startQuickVideoRecording() {
        if (isVideoBoundSimultaneously && videoCapture != null) {
            needsPhotoRestoreAfterVideo = false
            beginRecorderSession()
        } else {
            // Rebind quickly to Preview + VideoCapture when HDR extension or HAL limits prevented simultaneous binding
            needsPhotoRestoreAfterVideo = true
            bindCameraUseCases(videoOnlyMode = true) {
                beginRecorderSession()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginRecorderSession() {
        val vidCap = videoCapture ?: return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_$timestamp")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/FastCam")
        }

        val mediaStoreOutput = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        var pending = vidCap.output.prepareRecording(this, mediaStoreOutput)
        val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            pending = pending.withAudioEnabled()
        }

        if (flashMode == ImageCapture.FLASH_MODE_ON) {
            camera?.cameraControl?.enableTorch(true)
        }

        isRecording = true
        updateRecordingUI(recording = true)

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Status -> {
                    val seconds = TimeUnit.NANOSECONDS.toSeconds(event.recordingStats.recordedDurationNanos)
                    val mins = seconds / 60
                    val secs = seconds % 60
                    binding.tvRecTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
                }
                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    activeRecording = null
                    camera?.cameraControl?.enableTorch(false)
                    updateRecordingUI(recording = false)

                    if (!event.hasError()) {
                        val savedUri = event.outputResults.outputUri
                        lastMediaUri = savedUri
                        lastMediaMime = "video/mp4"
                        updateThumbnailAsync(savedUri)
                    } else {
                        Toast.makeText(
                            this,
                            "Error al grabar video (${event.error})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }

                    if (needsPhotoRestoreAfterVideo) {
                        needsPhotoRestoreAfterVideo = false
                        bindCameraUseCases(videoOnlyMode = false)
                    }
                }
            }
        }
    }

    private fun stopVideoRecording() {
        activeRecording?.stop()
    }

    private fun updateRecordingUI(recording: Boolean) {
        binding.tvRecTimer.visibility = if (recording) View.VISIBLE else View.GONE
        if (recording) binding.tvRecTimer.text = "00:00"

        binding.videoBtnCore.setBackgroundResource(
            if (recording) R.drawable.bg_video_stop else R.drawable.bg_video_dot
        )
        binding.btnFlipCamera.alpha = if (recording) 0.35f else 1f
        binding.btnQualityMode.alpha = if (recording) 0.35f else 1f
        binding.btnVideoQuality.alpha = if (recording) 0.35f else 1f
        binding.btnShutter.alpha = if (recording && imageCapture == null) 0.35f else 1f
    }

    private fun updateFlashIcon() {
        val icon = when (flashMode) {
            ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash_on
            ImageCapture.FLASH_MODE_OFF -> R.drawable.ic_flash_off
            else -> R.drawable.ic_flash_auto
        }
        binding.btnFlash.setImageResource(icon)
    }

    private fun updateQualityPillUI(vendorHdrActive: Boolean) {
        if (useHdrQualityMode) {
            binding.btnQualityMode.text = if (vendorHdrActive) "HDR" else "HQ"
            binding.btnQualityMode.setBackgroundResource(R.drawable.bg_pill_active)
            binding.btnQualityMode.setTextColor(ContextCompat.getColor(this, R.color.accent_gold))
        } else {
            binding.btnQualityMode.text = "ZSL"
            binding.btnQualityMode.setBackgroundResource(R.drawable.bg_pill)
            binding.btnQualityMode.setTextColor(ContextCompat.getColor(this, R.color.white))
        }
    }

    private fun highlightZoomPill(zoomRatio: Float) {
        val gold = ContextCompat.getColor(this, R.color.accent_gold)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)

        val uwActive = zoomRatio < 0.95f
        val oneXActive = zoomRatio in 0.95f..1.6f
        val twoXActive = zoomRatio > 1.6f

        binding.btnZoomUW.setBackgroundResource(if (uwActive) R.drawable.bg_pill_active else 0)
        binding.btnZoomUW.setTextColor(if (uwActive) gold else muted)

        binding.btnZoom1x.setBackgroundResource(if (oneXActive) R.drawable.bg_pill_active else 0)
        binding.btnZoom1x.setTextColor(if (oneXActive) gold else muted)

        binding.btnZoom2x.setBackgroundResource(if (twoXActive) R.drawable.bg_pill_active else 0)
        binding.btnZoom2x.setTextColor(if (twoXActive) gold else muted)
    }

    private fun animateShutterButton() {
        binding.shutterInner.animate()
            .scaleX(0.84f)
            .scaleY(0.84f)
            .setDuration(65)
            .withEndAction {
                binding.shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
            }
            .start()
    }

    private fun triggerShutterFlash() {
        binding.shutterFlashView.alpha = 0.55f
        binding.shutterFlashView.animate().alpha(0f).setDuration(90).start()
    }

    private fun updateThumbnailAsync(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                contentResolver.loadThumbnail(uri, Size(128, 128), null)
            } catch (_: Exception) {
                null
            }
            if (bitmap != null) {
                withContext(Dispatchers.Main) {
                    binding.btnGallery.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun loadLatestMediaThumbnail() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val projection = arrayOf(MediaStore.Images.Media._ID)
                val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                    arrayOf("%FastCam%"),
                    sortOrder
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                        lastMediaUri = uri
                        lastMediaMime = "image/jpeg"
                        updateThumbnailAsync(uri)
                    }
                }
            } catch (_: Exception) {
                // Ignore if no previous media exists
            }
        }
    }

    private fun openLatestMediaInGallery() {
        val uri = lastMediaUri
        val intent = if (uri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, lastMediaMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
            }
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No se encontró una app de galería", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDiagnosticsDialog() {
        val report = CameraDiagnostics.buildReport(
            context = this,
            extensionsManager = extensionsManager,
            activeCameraInfo = camera?.cameraInfo
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.diag_title)
            .setMessage(report)
            .setPositiveButton(R.string.diag_copy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("FastCam Diagnostics", report))
                Toast.makeText(this, R.string.diag_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.diag_close, null)
            .show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (isRecording) {
                    stopVideoRecording()
                } else {
                    animateShutterButton()
                    takePhoto()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
