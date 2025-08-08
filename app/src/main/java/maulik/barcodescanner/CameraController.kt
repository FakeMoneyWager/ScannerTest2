package maulik.barcodescanner.ui
import androidx.camera.camera2.interop.Camera2CameraInfo
import maulik.barcodescanner.R
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.AudioManager
import android.media.MediaActionSound
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import android.view.View
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import maulik.barcodescanner.database.AppDatabase
import maulik.barcodescanner.database.Photo
import maulik.barcodescanner.databinding.ActivityBarcodeScanningBinding
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt

/* ─────────────────────────  constants  ───────────────────────── */

private const val ZOOM_RATIO_STANDARD = 1.0f
private const val MACRO_CROP_FACTOR = 1.25f
private const val ZOOM_RATIO_WIDE = 0.6f

private const val LOCKED_WHITE_BALANCE = android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
private const val CUSTOM_PHOTO_ALBUM = "MyBusinessApp"

enum class CameraMode { STANDARD, MACRO, WIDE }

/* ─────────────────────────  class  ───────────────────────── */

@ExperimentalCamera2Interop
@OptIn(androidx.camera.core.ExperimentalZeroShutterLag::class)
class CameraController(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val binding: ActivityBarcodeScanningBinding,
    private val scanCtrl: ScanController,
    private val scannerSDK: BarcodeScanningActivity.ScannerSDK
) : SensorEventListener { // Implement the listener interface

    /* -------- state -------- */

    private val TAG = "CameraController"
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var mediaActionSound: MediaActionSound? = null

    /* camera behaviour */
    private var currentMode: CameraMode = CameraMode.STANDARD
    private var isPortraitMode = true
    private var manualRotation = Surface.ROTATION_0
    private var ultrawideCameraId: String? = null
    private var ultrawideActiveArraySize: Rect? = null
    private var captureInProgress = 0

    /* --- Motion/Focus Gating State (NEW) --- */
    private var sensorManager: SensorManager? = null
    private var accelCurrent = 0f
    private var accelLast = 0f
    private var gyroCurrent = 0f
    private var gyroLast = 0f
    private var shakeScore = 0f
    private var lastShakeTimestamp = 0L

    @Volatile private var isAfLocked = false
    @Volatile private var isDeviceStable = false
    @Volatile private var isGating = false // True while waiting for stability/focus
    @Volatile private var isFocusNudgePending = false
    private var uiGracePeriodJob: Job? = null
    private var stabilityCheckJob: Job? = null

    /**
     * Adjustable parameters for blur prevention.
     *  - SHAKE_THRESHOLD: Weighted motion score above which the camera is considered moving.
     *    Lower values make the system stricter (longer wait), higher values are looser.
     *  - STABILITY_HOLD_MILLIS: How long the device must remain below the threshold (in ms)
     *    before it's considered stable.
     *  - MAX_WAIT_FOR_STABILITY_MILLIS: Maximum time to wait for stability/focus before giving up.
     *  - MOTION_WEIGHTS: Relative weights for linear acceleration vs. angular velocity.
     *  - OIS_ENABLED: Enable or disable optical image stabilization.
     */
    private val SHAKE_THRESHOLD: Float = 1.6f
    private val STABILITY_HOLD_MILLIS: Long = 100L
    private val MAX_WAIT_FOR_STABILITY_MILLIS: Long = 10000L
    private val MOTION_WEIGHTS: Pair<Float, Float> = 1.0f to 0.05f
    private val AUTOFOCUS_RETRIGGER_DELAY_MS: Long = 500L
    private val UI_RED_TRANSITION_DELAY_MS: Long = 350L
    private val OIS_ENABLED: Boolean = true


    /* ─────────────────────────  lifecycle  ───────────────────────── */

    fun startCamera(initialMode: CameraMode = CameraMode.STANDARD) {
        currentMode = initialMode
        initShakeDetection() // NEW: begin accelerometer/gyro monitoring

        if (mediaActionSound == null) {
            mediaActionSound = MediaActionSound()
            mediaActionSound?.load(MediaActionSound.SHUTTER_CLICK)
        }

        resolvePhysicalIds()
        ProcessCameraProvider.getInstance(ctx).also { future ->
            future.addListener(
                {
                    cameraProvider = future.get()
                    bindUseCases()
                },
                ContextCompat.getMainExecutor(ctx)
            )
        }
    }

    /**
     * MODIFIED: This function now initiates the focus/stability check (gating).
     * The actual photo is taken by waitForReadyAndCapture().
     */
    fun takePhotoForCurrentItem() {
        if (scanCtrl.lastScannedValue == null || captureInProgress > 0 || isGating) return
        waitForReadyAndCapture()
    }

    fun release() {
        stopShakeDetection() // NEW: unregister sensors
        cameraExecutor.shutdown()
        mediaActionSound?.release()
    }

    fun toggleOrientation() {
        if (currentMode == CameraMode.WIDE) return
        isPortraitMode = !isPortraitMode
        manualRotation = if (isPortraitMode) Surface.ROTATION_0 else Surface.ROTATION_90
        val newRotation = if (isPortraitMode) 0f else 90f
        binding.btnOrientationToggle.animate().rotation(newRotation).setDuration(300).start()
        binding.tvInvSuffix.animate().rotation(newRotation).setDuration(300).start()
        bindUseCases()
    }

    /* ─────────────────────────  use‑case binding  ───────────────────────── */

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        provider.unbindAll()

        /* --- preview view constraints ------------------------------------ */
        val lp = binding.cameraPreview.layoutParams as ConstraintLayout.LayoutParams
        val streamRatio: Int
        val rotation: Int

        when (currentMode) {
            CameraMode.WIDE -> {
                streamRatio = AspectRatio.RATIO_16_9
                rotation = Surface.ROTATION_90
                lp.width = 0
                lp.height = 0
                lp.dimensionRatio = null
                lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                binding.cameraPreview.scaleType = PreviewView.ScaleType.FIT_CENTER
                lp.topMargin = 0
                binding.btnOrientationToggle.animate().rotation(90f).setDuration(300).start()
                binding.tvInvSuffix.animate().rotation(90f).setDuration(300).start()
                binding.btnOrientationToggle.isEnabled = false
                binding.btnOrientationToggle.alpha = 0.4f
            }
            else -> {
                lp.dimensionRatio = "1:1"
                streamRatio = AspectRatio.RATIO_4_3
                rotation = manualRotation
                binding.cameraPreview.scaleType = PreviewView.ScaleType.FILL_CENTER
                lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
                lp.topToTop = ConstraintLayout.LayoutParams.UNSET
                lp.topToBottom = R.id.orientationControlContainer
                val topMarginInDp = 16
                lp.topMargin = (topMarginInDp * ctx.resources.displayMetrics.density).toInt()
                val newRotation = if (isPortraitMode) 0f else 90f
                binding.btnOrientationToggle.animate().rotation(newRotation).setDuration(300).start()
                binding.tvInvSuffix.animate().rotation(newRotation).setDuration(300).start()
                binding.btnOrientationToggle.isEnabled = true
                binding.btnOrientationToggle.alpha = 1.0f
            }
        }
        binding.cameraPreview.layoutParams = lp

        /* --- create use‑cases -------------------------------------------- */
        binding.cameraPreview.post {
            val selector = CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .build()

            val previewBuilder = Preview.Builder()
                .setTargetAspectRatio(streamRatio)
                .setTargetRotation(rotation)

            val captureBuilder = ImageCapture.Builder()
                // MODIFIED: Use ZERO_SHOT_LAG for fastest capture, reducing motion blur.
                .setCaptureMode(ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG)
                .setTargetAspectRatio(streamRatio)
                .setTargetRotation(rotation)

            val previewExt = Camera2Interop.Extender(previewBuilder)
            val captureExt = Camera2Interop.Extender(captureBuilder)

            val sessionCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    super.onCaptureCompleted(session, request, result)
                    val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                    val lensState = result.get(CaptureResult.LENS_STATE)
                    val focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                    val minFocusDistance = camera?.cameraInfo
                        ?.let { Camera2CameraInfo.from(it) }
                        ?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

                    // ✅ Hardened AF lock logic
                    isAfLocked =
                        (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                         afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED) &&
                        (lensState == CaptureResult.LENS_STATE_STATIONARY) &&
                        (focusDistance < (minFocusDistance * 0.99f))

                    // The 'isDeviceStable' flag is updated by the sensor listener.
                    // Now, update UI based on combined state, but only if not actively gating.
                    if (!isGating) {
                        owner.lifecycleScope.launch(Dispatchers.Main) {
                            updateFocusRing()
                        }
                    }
                }
            }
            previewExt.setSessionCaptureCallback(sessionCaptureCallback)

            previewExt.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, LOCKED_WHITE_BALANCE)
            captureExt.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, LOCKED_WHITE_BALANCE)
            captureExt.setCaptureRequestOption(CaptureRequest.JPEG_QUALITY, 92.toByte())

            // NEW: Enable Optical Image Stabilization and disable conflicting Video Stabilization.
            if (OIS_ENABLED) {
                previewExt.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                captureExt.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                previewExt.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                captureExt.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            }

            if (currentMode == CameraMode.MACRO && ultrawideCameraId != null) {
                Log.d(TAG, "Binding MACRO mode to ultrawide lens ID: $ultrawideCameraId")
                previewExt.setPhysicalCameraId(ultrawideCameraId!!)
                captureExt.setPhysicalCameraId(ultrawideCameraId!!)

                ultrawideActiveArraySize?.let { activeArray ->
                    val cropWidth = (activeArray.width() / MACRO_CROP_FACTOR).toInt()
                    val cropHeight = (activeArray.height() / MACRO_CROP_FACTOR).toInt()
                    val left = (activeArray.width() - cropWidth) / 2
                    val top = (activeArray.height() - cropHeight) / 2
                    val cropRect = Rect(left, top, left + cropWidth, top + cropHeight)

                    Log.d(TAG, "Applying custom crop region for MACRO: $cropRect from active array: $activeArray")
                    previewExt.setCaptureRequestOption(CaptureRequest.SCALER_CROP_REGION, cropRect)
                    captureExt.setCaptureRequestOption(CaptureRequest.SCALER_CROP_REGION, cropRect)
                }
            }

            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(binding.cameraPreview.surfaceProvider)
            }
            imageCapture = captureBuilder.build()

            val group = UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(imageCapture!!)
                .apply {
                    // QR Scanner is unaffected by gating, as it's a separate use case.
                    if (currentMode != CameraMode.MACRO) {
                        addUseCase(buildAnalyzer(streamRatio, rotation))
                    }
                    binding.cameraPreview.viewPort?.let { setViewPort(it) }
                }
                .build()

            try {
                camera = provider.bindToLifecycle(owner, selector, group)
                if (currentMode == CameraMode.MACRO) {
                    camera?.cameraControl?.setZoomRatio(1.0f)
                } else {
                    val zoom = when (currentMode) {
                        CameraMode.WIDE -> ZOOM_RATIO_WIDE
                        else -> ZOOM_RATIO_STANDARD
                    }
                    camera?.cameraControl?.setZoomRatio(zoom)
                }
                startAfMetering()
            } catch (e: Exception) {
                Log.e(TAG, "Bind failed", e)
            }
        }
    }

    private fun updateModeButtonStates() {
        binding.btnModeStandard.alpha = if (currentMode == CameraMode.STANDARD) 1.0f else 0.4f
        binding.btnModeMacro.alpha    = if (currentMode == CameraMode.MACRO) 1.0f else 0.4f
        binding.btnModeWide.alpha     = if (currentMode == CameraMode.WIDE) 1.0f else 0.4f
    }

    private fun buildAnalyzer(ratio: Int, rotation: Int): ImageAnalysis {
        val analysis = ImageAnalysis.Builder()
            .setTargetAspectRatio(ratio)
            .setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(cameraExecutor, scanCtrl.createAnalyzer(scannerSDK))
        return analysis
    }

    /* ─────────────────────────  focus helpers  ───────────────────────── */
    /**
     * Adjustable central focus/metering area.
     * - 0.05f (~5% of view) = very tight “spot focus”
     * - 0.25f (~25% of view) = wider central zone
     */
    private val FOCUS_AREA_SIZE = 0.08f // starting at 8%

    private fun startAfMetering() {
        val ctrl = camera?.cameraControl ?: return
        binding.cameraPreview.post {
            val factory = binding.cameraPreview.meteringPointFactory
            val p = factory.createPoint(
                binding.cameraPreview.width / 2f,
                binding.cameraPreview.height / 2f,
                FOCUS_AREA_SIZE // adjustable focus zone
            )
            val action = FocusMeteringAction.Builder(
                p,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            )
                .setAutoCancelDuration(5, TimeUnit.SECONDS) // TODO: may need to remove auto-cancel if focus-lock is desired
                .build()
            ctrl.startFocusAndMetering(action)
        }
    }

    /**
     * Waits for both autofocus lock and device stability. If not achieved
     * within the timeout, the capture is CANCELED. The shutter sound
     * is played only upon successful capture.
     */
    private fun waitForReadyAndCapture() {
        // If already ready, capture immediately.
        if (isAfLocked && isDeviceStable) {
            mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK)
            takePhotoInternal()
            return
        }

        stabilityCheckJob?.cancel()
        stabilityCheckJob = owner.lifecycleScope.launch {
            isGating = true
            playAckBeep() // Play a small beep to acknowledge the press
            binding.focusBox.setBackgroundResource(R.drawable.focus_ring_error) // Show red ring while waiting

            val startTime = System.currentTimeMillis()
            while (System.currentTimeMillis() - startTime < MAX_WAIT_FOR_STABILITY_MILLIS) {
                if (isAfLocked && isDeviceStable) {
                    // Ready to shoot
                    binding.focusBox.setBackgroundResource(R.drawable.focus_ring_focused)
                    mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK)
                    takePhotoInternal()
                    isGating = false
                    updateFocusRing() // Restore normal UI updates
                    return@launch
                }
                delay(50) // Check every 50ms
            }

            // If we reach here, we timed out; CANCEL the capture.
            Log.w(TAG, "Capture CANCELED after waiting for focus/stability.")
            isGating = false
            tripleBeep() // Play error sound to notify user of cancellation
            updateFocusRing() // Restore normal UI updates
        }
    }

    /**
     * Centralized logic to update the focus ring based on current state.
     */
    private fun updateFocusRing() {
        if (currentMode == CameraMode.WIDE) {
            binding.focusBox.visibility = View.GONE
            return
        }
        binding.focusBox.visibility = View.VISIBLE

        if (isAfLocked && isDeviceStable) {
            // ---- CONDITION: READY ----
            // We are stable, so cancel any pending job that would have turned the ring red.
            uiGracePeriodJob?.cancel()
            uiGracePeriodJob = null

            // Set the ring to Green.
            binding.focusBox.setBackgroundResource(R.drawable.focus_ring_focused)
        } else {
            // ---- CONDITION: NOT READY ----
            // Only start a new "turn red" job IF one isn't already scheduled and running.
            if (uiGracePeriodJob?.isActive != true) {
                uiGracePeriodJob = owner.lifecycleScope.launch {
                    // Wait for our grace period.
                    delay(UI_RED_TRANSITION_DELAY_MS)

                    // After the delay, if we are STILL not ready, turn the ring red.
                    // This check is important in case we became ready during the delay.
                    if (!isAfLocked || !isDeviceStable) {
                        binding.focusBox.setBackgroundResource(R.drawable.focus_ring_error)
                    }
                }
            }

            // The separate focus nudging logic remains untouched and works as before.
            if (!isAfLocked && !isFocusNudgePending) {
                isFocusNudgePending = true
                binding.focusBox.postDelayed({
                    startAfMetering()
                    isFocusNudgePending = false
                }, AUTOFOCUS_RETRIGGER_DELAY_MS)
            }
        }
        scanCtrl.updateUiState()
    }


    /* ─────────────────── SENSOR HANDLING (NEW) ─────────────────── */

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) { /* No-op */ }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        when (event.sensor.type) {
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val aMag = sqrt(event.values[0] * event.values[0] + event.values[1] * event.values[1] + event.values[2] * event.values[2]).toFloat()
                accelLast = accelCurrent
                accelCurrent = aMag
            }
            Sensor.TYPE_GYROSCOPE -> {
                val gMag = sqrt(event.values[0] * event.values[0] + event.values[1] * event.values[1] + event.values[2] * event.values[2]).toFloat()
                gyroLast = gyroCurrent
                gyroCurrent = gMag
            }
        }
        // Compute deltas and exponentially smooth the motion score
        val deltaA = abs(accelCurrent - accelLast)
        val deltaG = abs(gyroCurrent - gyroLast)
        shakeScore = shakeScore * 0.9f + (MOTION_WEIGHTS.first * deltaA + MOTION_WEIGHTS.second * deltaG)

        // Update stability flag based on score and time
        if (shakeScore > SHAKE_THRESHOLD) {
            lastShakeTimestamp = System.currentTimeMillis()
            if (isDeviceStable) {
                isDeviceStable = false
                if (!isGating) owner.lifecycleScope.launch(Dispatchers.Main) { updateFocusRing() }
            }
        } else {
            if (!isDeviceStable && System.currentTimeMillis() - lastShakeTimestamp >= STABILITY_HOLD_MILLIS) {
                isDeviceStable = true
                if (!isGating) owner.lifecycleScope.launch(Dispatchers.Main) { updateFocusRing() }
            }
        }
    }

    private fun initShakeDetection() {
        if (sensorManager != null) return // Already initialized
        sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        lastShakeTimestamp = System.currentTimeMillis()
        shakeScore = 0f
        accelCurrent = 0f
        gyroCurrent = 0f
        isDeviceStable = false

        sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun stopShakeDetection() {
        stabilityCheckJob?.cancel()
        sensorManager?.unregisterListener(this)
        sensorManager = null
    }

    /* ─────────────────────────  photo capture  ───────────────────────── */

    private fun takePhotoInternal() {
        val ic = imageCapture ?: return
        val qr = scanCtrl.lastScannedValue ?: return

        binding.processingIndicator.visibility = View.VISIBLE
        binding.btnShutter.isEnabled = false

        val cleanQr = qr.removeSuffix("-")
        val suffix = scanCtrl.photoHistory.size + 1
        val name = "$cleanQr-$suffix"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$CUSTOM_PHOTO_ALBUM")
        }
        captureInProgress++
        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(
                ctx.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ).build(),
            ContextCompat.getMainExecutor(ctx),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                    val savedUri = res.savedUri
                    if (savedUri == null) {
                        Log.e(TAG, "Image save failed, resulted in a null URI.")
                        captureInProgress--
                        finishCapture()
                        return
                    }

                    // Launch a coroutine for simple post-processing.
                    owner.lifecycleScope.launch {
                        try {
                            // If not in WIDE mode, perform the self-contained crop operation.
                            if (currentMode != CameraMode.WIDE) {
                                cropCenterSquare(savedUri)
                            }

                            // The sharpness check is removed. We now save every photo.
                            withContext(Dispatchers.IO) {
                                AppDatabase.getInstance(ctx)
                                    .photoDao()
                                    .insert(
                                        Photo(
                                            inventoryId = scanCtrl.lastScannedValue ?: return@withContext,
                                            uri         = savedUri.toString(),
                                            takenAt     = System.currentTimeMillis()
                                        )
                                    )
                            }

                        } catch (e: Exception) {
                            Log.e(TAG, "Post-capture processing failed for URI: $savedUri", e)
                        } finally {
                            // This 'finally' block ensures that no matter what happens,
                            // we clean up the capture state and re-enable the UI.
                            withContext(Dispatchers.Main) {
                                captureInProgress--
                                finishCapture()
                            }
                        }
                    }
                }

                override fun onError(e: ImageCaptureException) {
                    captureInProgress--
                    Log.e(TAG, "Capture error", e)
                    finishCapture()
                }
            }
        )
    }

    private fun finishCapture() {
        binding.processingIndicator.visibility = View.GONE
        scanCtrl.updateUiState()
        val camCtrl = camera?.let { Camera2CameraControl.from(it.cameraControl) } ?: return
        camCtrl.setCaptureRequestOptions(
            CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, false)
                .build()
        )
    }

    /* ─────────────────────────  physical lens helpers  ───────────────────────── */

    private fun resolvePhysicalIds() {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val mainLogical = mgr.cameraIdList.firstOrNull { id ->
                val c = mgr.getCameraCharacteristics(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                        caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
            } ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val list = mutableListOf<Pair<String, Float>>()
                val phys = mgr.getCameraCharacteristics(mainLogical).physicalCameraIds
                for (id in phys) {
                    val focal = mgr.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.firstOrNull() ?: continue
                    list.add(id to focal)
                }
                list.sortBy { it.second }
                ultrawideCameraId = list.firstOrNull()?.first

                ultrawideCameraId?.let { id ->
                    val characteristics = mgr.getCameraCharacteristics(id)
                    ultrawideActiveArraySize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    Log.i(TAG, "Resolved ultrawide lens for macro mode: $id with active array size: $ultrawideActiveArraySize")
                } ?: Log.w(TAG, "Could not resolve ultrawide camera ID.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "resolvePhysicalIds failed", e)
        }
    }

    /* ─────────────────────────  crop helper  ───────────────────────── */

    private suspend fun cropCenterSquare(uri: Uri) = withContext(Dispatchers.IO) {
        try {
            val bytes: ByteArray =
                ctx.contentResolver.openInputStream(uri)?.use(InputStream::readBytes) ?: return@withContext
            val exif = ExifInterface(bytes.inputStream())
            val rot = when (
                exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }

            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext
            if (rot != 0) {
                val originalBmp = bmp
                bmp = Bitmap.createBitmap(
                    originalBmp, 0, 0, originalBmp.width, originalBmp.height,
                    Matrix().apply { postRotate(rot.toFloat()) },
                    true
                )
                originalBmp.recycle()
            }

            val side = minOf(bmp.width, bmp.height)
            val x = (bmp.width - side) / 2
            val y = (bmp.height - side) / 2
            var sq = Bitmap.createBitmap(bmp, x, y, side, side)

            // ✅ Scale down to 2750×2750 instead of 3000×3000
            if (sq.width > 2750) {
                val originalSq = sq
                sq = Bitmap.createScaledBitmap(originalSq, 2750, 2750, true)
                originalSq.recycle()
            }

            ctx.contentResolver.openOutputStream(uri, "w")?.use {
                sq.compress(Bitmap.CompressFormat.JPEG, 92, it)
            }

            ctx.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val finalExif = ExifInterface(pfd.fileDescriptor)
                finalExif.setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL.toString()
                )
                finalExif.saveAttributes()
            }
            bmp.recycle()
            sq.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "cropCenterSquare failed", e)
        }
    }


    private suspend fun tripleBeep() {
        val volume = 100 // ToneGenerator.MAX_VOLUME
        val toneType = android.media.ToneGenerator.TONE_CDMA_SOFT_ERROR_LITE
        val pauseBetweenTonesMs = 250L
        val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, volume)
        try {
            repeat(3) {
                tg.startTone(toneType, -1)
                kotlinx.coroutines.delay(pauseBetweenTonesMs)
            }
        } catch (e: Exception) {
            Log.e(TAG, "tripleBeep failed", e)
        } finally {
            tg.release()
        }
    }

    /* ─────────────────────────  Image Analysis & Feedback  ───────────────────────── */


    /**
     * NEW: Plays a short, single beep to acknowledge a gated shutter press.
     */
    private fun playAckBeep() {
        try {
            // Using ToneGenerator for a simple, non-shutter sound
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            // No need to release immediately, it's handled by the system
        } catch (e: Exception) {
            Log.e(TAG, "playAckBeep failed", e)
        }
    }
}