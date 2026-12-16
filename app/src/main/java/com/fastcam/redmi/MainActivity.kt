package com.fastcam.redmi

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.fastcam.redmi.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity(), Camera2Controller.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: Camera2Controller

    private var lastMediaUri: Uri? = null
    private var lastMediaMime: String = "image/jpeg"
    private var evRange: Range<Int> = Range(0, 0)

    private var evHideJob: Job? = null
    private var timerJob: Job? = null
    private var quickTakeActive = false
    private var quickTakeHoldJob: Job? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.CAMERA] == true) {
            controller.start()
        } else {
            Toast.makeText(this, R.string.perm_required, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when (orientation) {
                    in 45..134 -> 90
                    in 135..224 -> 180
                    in 225..314 -> 270
                    else -> 0
                }
                controller.updateDeviceOrientation(snapped)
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

        controller = Camera2Controller(this, binding.surfaceView, this)

        setupControls()
        setupTouchGestures()
        loadLatestMediaThumbnail()
        refreshAllUiStates()

        if (!hasCameraPermission()) {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener.enable()
        if (hasCameraPermission()) {
            controller.start()
        }
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        stopTimerJob()
        controller.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.release()
    }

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
        }
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.setPadding(dpToPx(18), bars.top + dpToPx(6), dpToPx(18), dpToPx(6))
            binding.topBar.layoutParams = binding.topBar.layoutParams.apply {
                height = dpToPx(52) + bars.top
            }
            binding.bottomDock.setPadding(0, dpToPx(10), 0, bars.bottom + dpToPx(16))
            insets
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        // iOS Shutter with tap-to-shoot + QuickTake (press & hold in Photo mode to record video!)
        binding.btnShutter.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    binding.shutterInner.animate().scaleX(0.86f).scaleY(0.86f).setDuration(70).start()

                    if (controller.mode == Camera2Controller.CaptureMode.PHOTO && !controller.isRecording) {
                        quickTakeActive = false
                        quickTakeHoldJob?.cancel()
                        quickTakeHoldJob = lifecycleScope.launch {
                            delay(340)
                            quickTakeActive = true
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            controller.setCaptureMode(Camera2Controller.CaptureMode.VIDEO, autoStartRecording = true)
                            updateModeTabsUI(Camera2Controller.CaptureMode.VIDEO)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    quickTakeHoldJob?.cancel()
                    binding.shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(90).start()

                    if (quickTakeActive) {
                        quickTakeActive = false
                        controller.stopQuickTake()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (controller.mode == Camera2Controller.CaptureMode.PHOTO) {
                            triggerShutterBlink()
                            controller.takePhoto()
                        } else {
                            if (controller.isRecording) {
                                controller.stopVideoRecording()
                            } else {
                                controller.startVideoRecording()
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        // iOS Mode Strip (VIDEO | FOTO)
        binding.tabPhoto.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            controller.setCaptureMode(Camera2Controller.CaptureMode.PHOTO)
            updateModeTabsUI(Camera2Controller.CaptureMode.PHOTO)
        }

        binding.tabVideo.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            controller.setCaptureMode(Camera2Controller.CaptureMode.VIDEO)
            updateModeTabsUI(Camera2Controller.CaptureMode.VIDEO)
        }

        // Flash toggle + Long-press Camera2 Diagnostics
        binding.btnFlash.setOnClickListener {
            val next = when (controller.flashMode) {
                Camera2Controller.FlashMode.OFF -> Camera2Controller.FlashMode.AUTO
                Camera2Controller.FlashMode.AUTO -> Camera2Controller.FlashMode.ON
                Camera2Controller.FlashMode.ON -> Camera2Controller.FlashMode.OFF
            }
            controller.setFlashMode(next)
            updateFlashUI()
        }

        binding.btnFlash.setOnLongClickListener {
            showDiagnosticsDialog()
            true
        }

        // HDR toggle (Auto -> Forced HDR+ -> Off)
        binding.btnHdrMode.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            val next = when (controller.hdrMode) {
                Camera2Controller.HdrMode.AUTO -> Camera2Controller.HdrMode.ON
                Camera2Controller.HdrMode.ON -> Camera2Controller.HdrMode.OFF
                Camera2Controller.HdrMode.OFF -> Camera2Controller.HdrMode.AUTO
            }
            controller.setHdrMode(next)
            updateHdrUI()
        }

        // HQ+ (MediaTek MFNR + AIS + 3DNR) toggle vs FAST
        binding.btnQualityMode.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            controller.setHqPlusEnabled(!controller.hqPlusEnabled)
            updateQualityUI()
        }

        // iOS Top-Right Video Profile Switcher (HD · 60 -> HD · 30 -> 4K · 30)
        binding.btnVideoQuality.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            val next = when (controller.videoProfile) {
                Camera2Controller.VideoProfile.FHD_60 -> Camera2Controller.VideoProfile.FHD_30
                Camera2Controller.VideoProfile.FHD_30 -> Camera2Controller.VideoProfile.UHD_30
                Camera2Controller.VideoProfile.UHD_30 -> Camera2Controller.VideoProfile.FHD_60
            }
            controller.setVideoProfile(next)
            binding.btnVideoQuality.text = next.label
        }

        // Flip Front / Rear
        binding.btnFlipCamera.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            it.animate().rotationBy(180f).setDuration(240).start()
            val targetId = if (controller.activeCameraId == "1") "0" else "1"
            controller.switchLens(targetId, initialZoom = 1.0f)
        }

        // iOS Zoom Capsule (.6 Ultra-Wide ID 2 | 1x Main ID 0 | 2x Main Zoom)
        binding.btnZoomUW.visibility = if (controller.hasUltraWideHardware) View.VISIBLE else View.GONE

        binding.btnZoomUW.setOnClickListener {
            if (controller.isRecording) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            controller.switchLens("2", initialZoom = 1.0f)
            updateZoomCapsuleUI("2", 1.0f)
        }

        binding.btnZoom1x.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (controller.activeCameraId != "0" && !controller.isRecording) {
                controller.switchLens("0", initialZoom = 1.0f)
            } else {
                controller.setZoomRatio(1.0f)
            }
            updateZoomCapsuleUI("0", 1.0f)
        }

        binding.btnZoom2x.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (controller.activeCameraId != "0" && !controller.isRecording) {
                controller.switchLens("0", initialZoom = 2.0f)
            } else {
                controller.setZoomRatio(2.0f)
            }
            updateZoomCapsuleUI("0", 2.0f)
        }

        // Gallery Thumbnail -> Open system gallery directly
        binding.btnGallery.setOnClickListener {
            openLatestMediaInGallery()
        }

        // iOS Sun Exposure Slider
        binding.evSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                controller.setExposureCompensation(evRange.lower + progress)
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
                    val target = controller.getCurrentZoomRatio() * detector.scaleFactor
                    controller.setZoomRatio(target)
                    updateZoomCapsuleUI(controller.activeCameraId, controller.getCurrentZoomRatio())
                    return true
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val w = binding.surfaceView.width
                    val h = binding.surfaceView.height
                    // Convert viewfinderContainer coordinates into surfaceView local coordinates
                    val localX = e.x - binding.surfaceView.left
                    val localY = e.y - binding.surfaceView.top
                    if (localX in 0f..w.toFloat() && localY in 0f..h.toFloat()) {
                        controller.triggerTapToFocus(localX, localY, w, h)
                        showFocusReticle(e.x, e.y)
                    }
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (controller.isRecording || e1 == null) return false
                    val dx = e2.x - e1.x
                    val dy = e2.y - e1.y
                    if (abs(dx) > dpToPx(65) && abs(dx) > abs(dy) * 1.5f) {
                        if (dx > 0 && controller.mode == Camera2Controller.CaptureMode.PHOTO) {
                            // Swipe right -> VIDEO (just like iPhone!)
                            controller.setCaptureMode(Camera2Controller.CaptureMode.VIDEO)
                            updateModeTabsUI(Camera2Controller.CaptureMode.VIDEO)
                            return true
                        } else if (dx < 0 && controller.mode == Camera2Controller.CaptureMode.VIDEO) {
                            // Swipe left -> FOTO
                            controller.setCaptureMode(Camera2Controller.CaptureMode.PHOTO)
                            updateModeTabsUI(Camera2Controller.CaptureMode.PHOTO)
                            return true
                        }
                    }
                    return false
                }
            }
        )

        binding.viewfinderContainer.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) {
                gestureDetector.onTouchEvent(event)
            }
            true
        }
    }

    private fun showFocusReticle(x: Float, y: Float) {
        val half = dpToPx(38).toFloat()
        binding.focusSquare.apply {
            animate().cancel()
            visibility = View.VISIBLE
            translationX = x - half
            translationY = y - half
            scaleX = 1.38f
            scaleY = 1.38f
            alpha = 1f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(140)
                .withEndAction {
                    animate().alpha(0.45f).setStartDelay(700).setDuration(300)
                        .withEndAction {
                            animate().alpha(0f).setStartDelay(1400).setDuration(250).start()
                        }
                        .start()
                }
                .start()
        }

        if (evRange.upper > evRange.lower) {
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

    private fun refreshAllUiStates() {
        updateFlashUI()
        updateHdrUI()
        updateQualityUI()
        updateModeTabsUI(controller.mode)
        binding.btnVideoQuality.text = controller.videoProfile.label
    }

    private fun updateFlashUI() {
        when (controller.flashMode) {
            Camera2Controller.FlashMode.OFF -> {
                binding.btnFlash.setBackgroundResource(R.drawable.bg_ios_flash_off)
                binding.btnFlash.setImageResource(R.drawable.ic_ios_flash_off)
            }
            Camera2Controller.FlashMode.AUTO -> {
                binding.btnFlash.setBackgroundResource(R.drawable.bg_ios_flash_off)
                binding.btnFlash.setImageResource(R.drawable.ic_ios_flash_auto)
            }
            Camera2Controller.FlashMode.ON -> {
                binding.btnFlash.setBackgroundResource(R.drawable.bg_ios_flash_on)
                binding.btnFlash.setImageResource(R.drawable.ic_ios_flash_on)
            }
        }
    }

    private fun updateHdrUI() {
        val hdr = controller.hdrMode
        binding.btnHdrMode.text = hdr.label
        val active = hdr != Camera2Controller.HdrMode.OFF
        binding.btnHdrMode.setBackgroundResource(
            if (active) R.drawable.bg_ios_top_pill_active else R.drawable.bg_ios_top_pill
        )
        binding.btnHdrMode.setTextColor(
            ContextCompat.getColor(this, if (active) R.color.ios_yellow else R.color.ios_text_muted)
        )
    }

    private fun updateQualityUI() {
        val hq = controller.hqPlusEnabled
        binding.btnQualityMode.text = if (hq) "HQ+" else "FAST"
        binding.btnQualityMode.setBackgroundResource(
            if (hq) R.drawable.bg_ios_top_pill_active else R.drawable.bg_ios_top_pill
        )
        binding.btnQualityMode.setTextColor(
            ContextCompat.getColor(this, if (hq) R.color.ios_yellow else R.color.ios_text_muted)
        )
    }

    private fun updateModeTabsUI(mode: Camera2Controller.CaptureMode) {
        val yellow = ContextCompat.getColor(this, R.color.ios_yellow)
        val muted = ContextCompat.getColor(this, R.color.ios_text_muted)
        val isVideo = mode == Camera2Controller.CaptureMode.VIDEO

        binding.tabVideo.setTextColor(if (isVideo) yellow else muted)
        binding.tabPhoto.setTextColor(if (isVideo) muted else yellow)

        binding.photoTopControls.visibility = if (isVideo) View.GONE else View.VISIBLE
        binding.btnVideoQuality.visibility = if (isVideo) View.VISIBLE else View.GONE

        if (!controller.isRecording) {
            morphShutterInner(
                sizeDp = 62,
                drawableRes = if (isVideo) R.drawable.bg_ios_shutter_video else R.drawable.bg_ios_shutter_photo
            )
        }
    }

    private fun updateZoomCapsuleUI(cameraId: String, zoomRatio: Float) {
        if (cameraId == "1") {
            binding.zoomCapsule.visibility = View.GONE
            return
        }
        binding.zoomCapsule.visibility = View.VISIBLE

        val yellow = ContextCompat.getColor(this, R.color.ios_yellow)
        val white = ContextCompat.getColor(this, R.color.white)

        val uwActive = cameraId == "2"
        val twoXActive = cameraId == "0" && zoomRatio >= 1.85f
        val oneXActive = cameraId == "0" && !twoXActive

        styleZoomButton(binding.btnZoomUW, active = uwActive, text = if (uwActive) "0.6x" else ".6", yellow, white)
        styleZoomButton(
            binding.btnZoom1x,
            active = oneXActive,
            text = if (oneXActive) formatZoomLabel(zoomRatio) else "1",
            yellow,
            white
        )
        styleZoomButton(
            binding.btnZoom2x,
            active = twoXActive,
            text = if (twoXActive) formatZoomLabel(zoomRatio) else "2",
            yellow,
            white
        )
    }

    private fun formatZoomLabel(zoom: Float): String {
        return if (abs(zoom - zoom.toInt()) < 0.08f) {
            "${zoom.toInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", zoom)
        }
    }

    private fun styleZoomButton(
        tv: android.widget.TextView,
        active: Boolean,
        text: String,
        yellow: Int,
        white: Int
    ) {
        val sizePx = dpToPx(if (active) 36 else 31)
        val lp = tv.layoutParams
        if (lp.width != sizePx) {
            lp.width = sizePx
            lp.height = sizePx
            tv.layoutParams = lp
        }
        tv.text = text
        tv.setTextColor(if (active) yellow else white)
        tv.setBackgroundResource(if (active) R.drawable.bg_ios_zoom_active else R.drawable.bg_ios_zoom_idle)
    }

    private fun morphShutterInner(sizeDp: Int, drawableRes: Int) {
        val px = dpToPx(sizeDp)
        binding.shutterInner.layoutParams = binding.shutterInner.layoutParams.apply {
            width = px
            height = px
        }
        binding.shutterInner.setBackgroundResource(drawableRes)
    }

    private fun setRecordingUI(recording: Boolean) {
        binding.tvRecTimer.visibility = if (recording) View.VISIBLE else View.GONE
        binding.modeStrip.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        binding.btnFlipCamera.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        binding.btnGallery.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        binding.btnVideoQuality.visibility = if (recording) View.GONE else {
            if (controller.mode == Camera2Controller.CaptureMode.VIDEO) View.VISIBLE else View.GONE
        }
        binding.photoTopControls.visibility = if (recording) View.GONE else {
            if (controller.mode == Camera2Controller.CaptureMode.PHOTO) View.VISIBLE else View.GONE
        }

        if (recording) {
            morphShutterInner(sizeDp = 28, drawableRes = R.drawable.bg_ios_shutter_stop)
            startTimerJob()
        } else {
            stopTimerJob()
            val isVideo = controller.mode == Camera2Controller.CaptureMode.VIDEO
            morphShutterInner(
                sizeDp = 62,
                drawableRes = if (isVideo) R.drawable.bg_ios_shutter_video else R.drawable.bg_ios_shutter_photo
            )
        }
    }

    private fun startTimerJob() {
        stopTimerJob()
        binding.tvRecTimer.text = "00:00"
        timerJob = lifecycleScope.launch {
            var secs = 0
            while (isActive) {
                delay(1000)
                secs++
                binding.tvRecTimer.text = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
            }
        }
    }

    private fun stopTimerJob() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun triggerShutterBlink() {
        binding.shutterFlashView.alpha = 0.65f
        binding.shutterFlashView.animate().alpha(0f).setDuration(95).start()
    }

    // --- Camera2Controller.Listener callbacks ---

    override fun onCameraStateReady(
        cameraId: String,
        isFront: Boolean,
        minZoom: Float,
        maxZoom: Float,
        evRange: Range<Int>,
        evIndex: Int
    ) {
        runOnUiThread {
            this.evRange = evRange
            if (evRange.upper > evRange.lower) {
                binding.evSeekBar.max = evRange.upper - evRange.lower
                binding.evSeekBar.progress = evIndex - evRange.lower
            }
            updateZoomCapsuleUI(cameraId, controller.getCurrentZoomRatio())
        }
    }

    override fun onPhotoSaved(uri: Uri) {
        lastMediaUri = uri
        lastMediaMime = "image/jpeg"
        updateThumbnailAsync(uri)
    }

    override fun onPhotoError(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onVideoStarted() {
        runOnUiThread { setRecordingUI(recording = true) }
    }

    override fun onVideoSaved(uri: Uri) {
        lastMediaUri = uri
        lastMediaMime = "video/mp4"
        updateThumbnailAsync(uri)
        runOnUiThread { setRecordingUI(recording = false) }
    }

    override fun onVideoError(message: String) {
        runOnUiThread {
            setRecordingUI(recording = false)
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onModeChanged(mode: Camera2Controller.CaptureMode) {
        runOnUiThread {
            updateModeTabsUI(mode)
        }
    }

    override fun onUltraWideUnavailable() {
        runOnUiThread {
            binding.btnZoomUW.visibility = View.GONE
            Toast.makeText(this, "Lente 0.6x restringido por HyperOS", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateThumbnailAsync(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = try {
                contentResolver.loadThumbnail(uri, Size(144, 144), null)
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
            Intent(Intent.ACTION_VIEW).apply { type = "image/*" }
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No se encontró una app de galería", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showDiagnosticsDialog() {
        val report = CameraDiagnostics.buildReport(this, controller.getActiveEngineSummary())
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
                if (controller.isRecording) {
                    controller.stopVideoRecording()
                } else if (controller.mode == Camera2Controller.CaptureMode.VIDEO) {
                    controller.startVideoRecording()
                } else {
                    triggerShutterBlink()
                    controller.takePhoto()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
