package io.github.dopoil.antipeeppro.xposed.aon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.FaceDetector
import android.media.Image
import android.media.ImageReader
import android.os.Binder
import android.os.Handler
import android.os.SystemClock
import android.util.Size
import android.view.Display
import android.view.Surface
import io.github.dopoil.antipeeppro.xposed.ModuleLog
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

sealed class MultiFaceResult {
    data class SingleOrNoFace(val faceCount: Int) : MultiFaceResult()
    data class MultiFaceDetected(val faceCount: Int) : MultiFaceResult()
    data class Unavailable(val reason: String, val isPermissionError: Boolean = false) : MultiFaceResult()
}

interface MultiFaceProbe {
    fun isSupported(): Boolean
    fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle
}

/**
 * Pure-JVM geometry, rotation, contrast LUT, and cross-detector fusion helpers for Phase 4
 * multi-face detection (100% unit-testable without Android framework mocks).
 */
internal object MultiFaceGeometry {
    data class Dim(val width: Int, val height: Int)

    data class NormPoint(val x: Float, val y: Float)

    data class NormRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
    }

    /** Shadow-lifting gamma LUT (gamma = 0.62) to reveal dimmer distant bystanders behind a screen-lit owner. */
    val SHADOW_LIFT_LUT: IntArray = IntArray(256) { i ->
        (255.0 * (i / 255.0).pow(0.62)).roundToInt().coerceIn(0, 255)
    }

    /**
     * Selects an optimal full-FoV stream dimension matching the sensor's native aspect ratio
     * (e.g. 4:3 1280x960) so distant/side bystanders stay large and inside the FoV.
     */
    fun selectPreviewDim(
        candidates: List<Dim>,
        activeWidth: Int,
        activeHeight: Int,
    ): Dim {
        if (candidates.isEmpty()) return Dim(1280, 960)
        val sensorRatio = if (activeWidth > 0 && activeHeight > 0) {
            activeWidth.toDouble() / activeHeight.toDouble()
        } else {
            4.0 / 3.0
        }

        val nativeFullFov = candidates.filter { dim ->
            if (dim.width !in 640..1280 || dim.height < 480) return@filter false
            if (dim.width % 2 != 0 || dim.height % 2 != 0) return@filter false
            val ratio = dim.width.toDouble() / dim.height.toDouble()
            abs(ratio - sensorRatio) <= 0.06
        }
        if (nativeFullFov.isNotEmpty()) {
            return nativeFullFov.maxByOrNull { it.width * it.height } ?: nativeFullFov.first()
        }

        val medium = candidates.filter { it.width >= 640 && it.height >= 480 && it.width % 2 == 0 }
        if (medium.isNotEmpty()) {
            return medium.minByOrNull { abs(it.width * it.height - 960 * 720) } ?: medium.first()
        }

        return candidates.maxByOrNull { it.width * it.height } ?: Dim(640, 480)
    }

    /**
     * Computes target even dimensions for software FaceDetector while keeping portrait width high
     * enough (~768px for 1280x960) so a distant bystander at 1.5m-2.0m still exceeds FaceDetector's
     * ~20px minimum inter-ocular distance.
     */
    fun computeSwTargetDim(srcW: Int, srcH: Int, maxLongEdge: Int = 1024): Dim {
        if (srcW < 64 || srcH < 64) return Dim(0, 0)
        val longEdge = maxOf(srcW, srcH)
        val scale = if (longEdge > maxLongEdge) maxLongEdge.toDouble() / longEdge.toDouble() else 1.0
        val w = ((srcW * scale).roundToInt() / 2) * 2
        val h = ((srcH * scale).roundToInt() / 2) * 2
        return if (w >= 64 && h >= 64) Dim(w, h) else Dim(0, 0)
    }

    /**
     * Computes clockwise rotation (0/90/180/270) to orient a FRONT camera sensor frame upright
     * for {@link android.media.FaceDetector}.
     */
    fun frontCameraUprightRotationCw(sensorOrientation: Int, displayRotation: Int): Int {
        val displayDegrees = when (displayRotation) {
            1 -> 90   // Surface.ROTATION_90
            2 -> 180  // Surface.ROTATION_180
            3 -> 270  // Surface.ROTATION_270
            else -> 0 // Surface.ROTATION_0
        }
        return ((sensorOrientation + displayDegrees) % 360 + 360) % 360
    }

    /**
     * Maps a hardware ISP face rect (in active sensor array coordinates) into normalized [0..1]
     * upright bitmap coordinates matching [frontCameraUprightRotationCw].
     */
    fun rotateSensorRectToUpright(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        activeWidth: Int,
        activeHeight: Int,
        rotationCw: Int,
    ): NormRect? {
        if (activeWidth <= 0 || activeHeight <= 0) return null
        val nx1 = (left.toFloat() / activeWidth.toFloat()).coerceIn(0f, 1f)
        val ny1 = (top.toFloat() / activeHeight.toFloat()).coerceIn(0f, 1f)
        val nx2 = (right.toFloat() / activeWidth.toFloat()).coerceIn(0f, 1f)
        val ny2 = (bottom.toFloat() / activeHeight.toFloat()).coerceIn(0f, 1f)

        val corners = listOf(
            rotateNormPoint(nx1, ny1, rotationCw),
            rotateNormPoint(nx2, ny1, rotationCw),
            rotateNormPoint(nx1, ny2, rotationCw),
            rotateNormPoint(nx2, ny2, rotationCw),
        )
        return NormRect(
            left = corners.minOf { it.x },
            top = corners.minOf { it.y },
            right = corners.maxOf { it.x },
            bottom = corners.maxOf { it.y },
        )
    }

    private fun rotateNormPoint(nx: Float, ny: Float, rotationCw: Int): NormPoint {
        return when (rotationCw) {
            90 -> NormPoint(1f - ny, nx)
            180 -> NormPoint(1f - nx, 1f - ny)
            270 -> NormPoint(ny, 1f - nx)
            else -> NormPoint(nx, ny)
        }
    }

    /**
     * Returns true iff [point] lies clearly outside every hardware ISP face bounding box
     * (after expanding each box by 35% of its size, minimum 0.06 normalized margin), indicating
     * a distinct second person (e.g. distant bystander detected by SW while ISP locked onto a
     * close/tilted owner).
     */
    fun isPointDisjointFromAny(point: NormPoint, ispBoxes: List<NormRect>): Boolean {
        if (ispBoxes.isEmpty()) return false
        for (box in ispBoxes) {
            val padX = maxOf(box.width * 0.35f, 0.06f)
            val padY = maxOf(box.height * 0.35f, 0.06f)
            val insideX = point.x >= (box.left - padX) && point.x <= (box.right + padX)
            val insideY = point.y >= (box.top - padY) && point.y <= (box.bottom + padY)
            if (insideX && insideY) return false
        }
        return true
    }
}

/**
 * Phase 4 v2 time-sliced Camera2 hybrid multi-face counter running inside {@code system_server}.
 *
 * Designed specifically for real-world shoulder-surfing (including a close screen-lit owner with
 * a distant dimmer bystander behind them):
 * 1. Full-FoV native-aspect-ratio (e.g. 4:3 1280x960) Camera2 stream with
 *    {@code CONTROL_SCENE_MODE_FACE_PRIORITY} + hardware ISP {@code STATISTICS_FACE_DETECT_MODE}.
 * 2. AE-convergence gate + patient observation window so distant bystanders have time to expose
 *    and lock on (never early-exiting while 0 faces are seen).
 * 3. Two complementary full-width (~768x1024) software {@link FaceDetector} checks (Pass 1: normal
 *    luma; Pass 2: shadow-lifted gamma LUT) plus cross-detector disjoint-location fusion when ISP
 *    tracks a close owner and software spots a distant frontal bystander.
 */
class Camera2MultiFaceProbe(
    private val context: Context,
    private val handler: Handler,
) : MultiFaceProbe {

    private data class FrontCameraSpec(
        val cameraId: String,
        val faceDetectMode: Int,
        val supportsFacePriorityScene: Boolean,
        val sensorOrientation: Int,
        val activeWidth: Int,
        val activeHeight: Int,
        val maxFaceCount: Int,
        val previewSize: Size,
    )

    private data class SwFaceHit(
        val center: MultiFaceGeometry.NormPoint,
        val confidence: Float,
    )

    private data class SwScanResult(
        val highConfCount: Int,
        val softConfCount: Int,
        val hits: List<SwFaceHit>,
    )

    @Volatile
    private var cachedSpec: FrontCameraSpec? = null

    @Volatile
    private var specResolved: Boolean = false

    @Volatile
    private var loggedFirstProbe: Boolean = false

    private val handlerExecutor = Executor { command -> handler.post(command) }

    private inline fun <T> withSystemIdentity(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveSpec(): FrontCameraSpec? {
        if (specResolved) return cachedSpec
        return withSystemIdentity {
            val resolved = runCatching {
                val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                    ?: return@runCatching null
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT) {
                        continue
                    }
                    val modes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
                        ?: IntArray(0)
                    val maxFaces = chars.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0
                    val chosenMode = when {
                        modes.any { it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL } ->
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
                        modes.any { it == CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE } ->
                            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
                        else -> null
                    }
                    if (chosenMode == null || maxFaces < 2) continue

                    val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                        ?: IntArray(0)
                    val supportsFacePriority = sceneModes.any {
                        it == CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY
                    }
                    val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
                    val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    val activeW = activeArray?.width() ?: 0
                    val activeH = activeArray?.height() ?: 0
                    val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)
                    val previewDim = MultiFaceGeometry.selectPreviewDim(
                        candidates = yuvSizes?.map { MultiFaceGeometry.Dim(it.width, it.height) }.orEmpty(),
                        activeWidth = activeW,
                        activeHeight = activeH,
                    )
                    val previewSize = Size(previewDim.width, previewDim.height)

                    ModuleLog.i(
                        "Camera2 multi-face probe ready: frontCameraId=$id mode=$chosenMode " +
                            "facePriority=$supportsFacePriority sensorOri=$sensorOrientation " +
                            "active=${activeW}x${activeH} maxFaces=$maxFaces " +
                            "size=${previewSize.width}x${previewSize.height}"
                    )
                    return@runCatching FrontCameraSpec(
                        cameraId = id,
                        faceDetectMode = chosenMode,
                        supportsFacePriorityScene = supportsFacePriority,
                        sensorOrientation = sensorOrientation,
                        activeWidth = activeW,
                        activeHeight = activeH,
                        maxFaceCount = maxFaces,
                        previewSize = previewSize,
                    )
                }
                null
            }.onFailure { tr ->
                ModuleLog.w("Failed to resolve front camera ISP face-detect spec", tr)
            }.getOrNull()

            cachedSpec = resolved
            specResolved = true
            resolved
        }
    }

    private fun currentDisplayRotation(): Int {
        return runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        }.getOrDefault(Surface.ROTATION_0)
    }

    override fun isSupported(): Boolean = resolveSpec() != null

    override fun probe(onResult: (MultiFaceResult) -> Unit): CancelHandle {
        val spec = resolveSpec()
        if (spec == null) {
            handler.post { onResult(MultiFaceResult.Unavailable("no_front_camera_face_detect")) }
            return object : CancelHandle {
                override val isCanceled: Boolean = true
                override fun cancel() = Unit
            }
        }

        val probeOpenAtMs = SystemClock.elapsedRealtime()
        var captureStartAtMs = 0L
        val finished = AtomicBoolean(false)
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null

        var framesSeen = 0
        var aeConverged = false
        var lastAeState = -1
        var ispMaxFaces = 0
        var swHighMaxFaces = 0
        var swSoftMultiConfirmCount = 0
        var disjointSoftConfirmCount = 0
        var swChecksDone = 0
        var framesSinceFirstFace = 0
        var latestIspRects: List<MultiFaceGeometry.NormRect> = emptyList()

        // Single-slot luma snapshot populated only when a software check is requested.
        var wantLumaSnapshot = false
        var latestLuma: ByteArray? = null
        var latestLumaWidth = 0
        var latestLumaHeight = 0

        val rotationCw = MultiFaceGeometry.frontCameraUprightRotationCw(
            sensorOrientation = spec.sensorOrientation,
            displayRotation = currentDisplayRotation(),
        )

        lateinit var timeoutRunnable: Runnable

        fun closeResources() {
            handler.removeCallbacks(timeoutRunnable)
            val s = captureSession
            captureSession = null
            if (s != null) {
                runCatching { s.stopRepeating() }
                runCatching { s.abortCaptures() }
                runCatching { s.close() }
            }
            val cam = cameraDevice
            cameraDevice = null
            if (cam != null) {
                runCatching { cam.close() }
            }
            val reader = imageReader
            imageReader = null
            if (reader != null) {
                runCatching { reader.close() }
            }
            latestLuma = null
        }

        /**
         * Evaluates the captured luma snapshot via Android's built-in FaceDetector.
         * Pass 1 uses normal luma; Pass 2 uses shadow-lifted gamma LUT for darker distant faces.
         * Returns detected multi-face count (>= 2) if confirmed, or 0/1 otherwise.
         */
        fun evaluateSoftwareSnapshot(shadowLift: Boolean): Int {
            val luma = latestLuma ?: return 0
            val w = latestLumaWidth
            val h = latestLumaHeight
            latestLuma = null
            if (w <= 0 || h <= 0) return 0

            val scan = scanFacesFromLuma(
                luma = luma,
                srcW = w,
                srcH = h,
                rotationCw = rotationCw,
                shadowLift = shadowLift,
            )
            swChecksDone++
            if (scan.highConfCount > swHighMaxFaces) swHighMaxFaces = scan.highConfCount
            if (scan.softConfCount >= 2) swSoftMultiConfirmCount++

            // Rule A: Single-frame high-confidence multi-face (>= 0.40f)
            if (scan.highConfCount >= 2) {
                return scan.highConfCount
            }

            // Rule B: Two-frame consistent soft-confidence multi-face (>= 0.34f across both passes)
            if (swSoftMultiConfirmCount >= 2) {
                return maxOf(scan.softConfCount, 2)
            }

            // Rule C: Cross-detector disjoint-location fusion (ISP locked close owner + SW spotted distant bystander)
            if (latestIspRects.isNotEmpty() && scan.hits.isNotEmpty()) {
                val disjointHigh = scan.hits.count { hit ->
                    hit.confidence >= SW_DISJOINT_HIGH_CONFIDENCE &&
                        MultiFaceGeometry.isPointDisjointFromAny(hit.center, latestIspRects)
                }
                if (disjointHigh >= 1) {
                    return latestIspRects.size + disjointHigh
                }
                val disjointSoft = scan.hits.count { hit ->
                    hit.confidence >= SW_DISJOINT_SOFT_CONFIDENCE &&
                        MultiFaceGeometry.isPointDisjointFromAny(hit.center, latestIspRects)
                }
                if (disjointSoft >= 1) {
                    disjointSoftConfirmCount++
                    if (disjointSoftConfirmCount >= 2) {
                        return latestIspRects.size + disjointSoft
                    }
                }
            }

            return scan.highConfCount
        }

        fun finish(result: MultiFaceResult?) {
            if (!finished.compareAndSet(false, true)) return
            val elapsed = SystemClock.elapsedRealtime() - probeOpenAtMs
            closeResources()
            if (result != null) {
                val summary = "MultiFace probe done (${elapsed}ms): size=${spec.previewSize.width}x${spec.previewSize.height} " +
                    "frames=$framesSeen ae=$lastAeState(conv=$aeConverged) " +
                    "ispMax=$ispMaxFaces swHigh=$swHighMaxFaces swSoft2=$swSoftMultiConfirmCount " +
                    "disjoint2=$disjointSoftConfirmCount checks=$swChecksDone -> $result"
                if (!loggedFirstProbe) {
                    loggedFirstProbe = true
                    ModuleLog.i(summary)
                } else {
                    ModuleLog.d(summary)
                }
                onResult(result)
            }
        }

        timeoutRunnable = Runnable {
            if (finished.get()) return@Runnable
            var multiFacesFromTimeout = 0
            if (swChecksDone < MAX_SW_CHECKS && latestLuma != null) {
                val count = evaluateSoftwareSnapshot(shadowLift = true)
                if (count >= 2) multiFacesFromTimeout = count
            }
            val bestFaces = maxOf(ispMaxFaces, swHighMaxFaces, multiFacesFromTimeout)
            val result = when {
                bestFaces >= 2 -> MultiFaceResult.MultiFaceDetected(bestFaces)
                framesSeen > 0 -> MultiFaceResult.SingleOrNoFace(bestFaces)
                else -> MultiFaceResult.Unavailable("probe_timeout")
            }
            finish(result)
        }

        handler.postDelayed(timeoutRunnable, PROBE_TIMEOUT_MS)

        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (finished.get()) return
                val now = SystemClock.elapsedRealtime()
                if (captureStartAtMs == 0L) captureStartAtMs = now
                framesSeen++

                val aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1
                lastAeState = aeState
                if (!aeConverged) {
                    val stateReady = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                    if ((stateReady && framesSeen >= MIN_AE_FRAMES) || framesSeen >= AE_WARMUP_FALLBACK_FRAMES) {
                        aeConverged = true
                        wantLumaSnapshot = true
                    }
                }

                val ispFaces = result.get(CaptureResult.STATISTICS_FACES)
                val ispCount = ispFaces?.size ?: 0
                if (ispCount > ispMaxFaces) ispMaxFaces = ispCount
                if (ispFaces != null && ispFaces.isNotEmpty() && spec.activeWidth > 0 && spec.activeHeight > 0) {
                    latestIspRects = ispFaces.mapNotNull { face ->
                        val b = face.bounds ?: return@mapNotNull null
                        MultiFaceGeometry.rotateSensorRectToUpright(
                            left = b.left,
                            top = b.top,
                            right = b.right,
                            bottom = b.bottom,
                            activeWidth = spec.activeWidth,
                            activeHeight = spec.activeHeight,
                            rotationCw = rotationCw,
                        )
                    }
                }

                // 1. Instant hide as soon as hardware ISP sees 2+ faces.
                if (ispMaxFaces >= 2) {
                    finish(MultiFaceResult.MultiFaceDetected(ispMaxFaces))
                    return
                }

                // 2. Schedule second snapshot midway through the post-AE scan window for shadow-lifted check.
                if (aeConverged &&
                    swChecksDone == 1 &&
                    framesSeen >= SECOND_SW_CHECK_FRAME &&
                    latestLuma == null &&
                    !wantLumaSnapshot
                ) {
                    wantLumaSnapshot = true
                }

                // 3. Run software FaceDetector on the captured upright full-FoV luma frame.
                //    Pass 1 (swChecksDone == 0): standard luma.
                //    Pass 2 (swChecksDone == 1): shadow-lifted gamma LUT for darker distant bystanders.
                if (aeConverged && latestLuma != null && swChecksDone < MAX_SW_CHECKS) {
                    val swMultiOrCount = evaluateSoftwareSnapshot(shadowLift = swChecksDone >= 1)
                    if (swMultiOrCount >= 2) {
                        finish(MultiFaceResult.MultiFaceDetected(swMultiOrCount))
                        return
                    }
                }

                val bestFaces = maxOf(ispMaxFaces, swHighMaxFaces)
                if (bestFaces >= 1) {
                    framesSinceFirstFace++
                }

                // 4. Only conclude "single person alone" after AE converged, at least 1 face was
                //    actually seen, enough frames/time elapsed for a distant bystander to expose
                //    and lock on, and both normal + shadow-lifted software checks confirmed <= 1 face.
                val captureElapsed = now - captureStartAtMs
                if (aeConverged &&
                    bestFaces >= 1 &&
                    swChecksDone >= MAX_SW_CHECKS &&
                    framesSinceFirstFace >= POST_FACE_CONFIRM_FRAMES &&
                    framesSeen >= MIN_TOTAL_CONFIRM_FRAMES &&
                    captureElapsed >= MIN_ACTIVE_CAPTURE_MS
                ) {
                    finish(MultiFaceResult.SingleOrNoFace(bestFaces))
                }
            }
        }

        val stateCallback = object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (finished.get()) {
                    runCatching { camera.close() }
                    return
                }
                cameraDevice = camera
                try {
                    val reader = ImageReader.newInstance(
                        spec.previewSize.width,
                        spec.previewSize.height,
                        ImageFormat.YUV_420_888,
                        2,
                    ).apply {
                        setOnImageAvailableListener(
                            { r ->
                                runCatching {
                                    r.acquireLatestImage()?.use { img ->
                                        if (wantLumaSnapshot && !finished.get()) {
                                            wantLumaSnapshot = false
                                            val extracted = extractPackedLuma(img)
                                            if (extracted != null) {
                                                latestLuma = extracted
                                                latestLumaWidth = img.width
                                                latestLumaHeight = img.height
                                            }
                                        }
                                    }
                                }
                            },
                            handler,
                        )
                    }
                    imageReader = reader
                    val surface = reader.surface

                    val sessionCallback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (finished.get()) {
                                runCatching { session.close() }
                                return
                            }
                            captureSession = session
                            try {
                                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    if (spec.supportsFacePriorityScene) {
                                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
                                        set(
                                            CaptureRequest.CONTROL_SCENE_MODE,
                                            CameraMetadata.CONTROL_SCENE_MODE_FACE_PRIORITY,
                                        )
                                    } else {
                                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                    }
                                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                                    set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                                    set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, spec.faceDetectMode)
                                }
                                session.setRepeatingRequest(req.build(), captureCallback, handler)
                            } catch (tr: Throwable) {
                                ModuleLog.w("Camera2 setRepeatingRequest failed: ${tr.message}")
                                finish(MultiFaceResult.Unavailable("repeating_request_failed"))
                            }
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            finish(MultiFaceResult.Unavailable("session_configure_failed"))
                        }
                    }

                    val config = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        listOf(OutputConfiguration(surface)),
                        handlerExecutor,
                        sessionCallback,
                    )
                    camera.createCaptureSession(config)
                } catch (tr: Throwable) {
                    ModuleLog.w("Camera2 session setup failed: ${tr.message}")
                    finish(MultiFaceResult.Unavailable("session_setup_failed"))
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                finish(MultiFaceResult.Unavailable("camera_disconnected"))
            }

            override fun onError(camera: CameraDevice, error: Int) {
                finish(MultiFaceResult.Unavailable("camera_device_error_$error"))
            }
        }

        withSystemIdentity {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            if (cm == null) {
                handler.post { finish(MultiFaceResult.Unavailable("camera_manager_null")) }
            } else {
                try {
                    cm.openCamera(spec.cameraId, stateCallback, handler)
                } catch (se: SecurityException) {
                    ModuleLog.w("Camera2 openCamera denied: ${se.message}")
                    handler.post {
                        finish(MultiFaceResult.Unavailable("security_denied", isPermissionError = true))
                    }
                } catch (cae: CameraAccessException) {
                    ModuleLog.d("Camera2 openCamera unavailable (reason=${cae.reason})")
                    handler.post {
                        finish(MultiFaceResult.Unavailable("camera_access_${cae.reason}"))
                    }
                } catch (tr: Throwable) {
                    ModuleLog.w("Camera2 openCamera threw: ${tr.message}")
                    handler.post { finish(MultiFaceResult.Unavailable("camera_open_threw")) }
                }
            }
        }

        return object : CancelHandle {
            override val isCanceled: Boolean
                get() = finished.get()

            override fun cancel() {
                handler.post { finish(null) }
            }
        }
    }

    private fun extractPackedLuma(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()

        val out = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width) {
            buffer.get(out, 0, out.size)
            return out
        }
        val rowBuf = ByteArray(rowStride)
        for (y in 0 until height) {
            val toRead = minOf(rowStride, buffer.remaining())
            if (toRead <= 0) break
            buffer.get(rowBuf, 0, toRead)
            val dstRow = y * width
            if (pixelStride == 1) {
                System.arraycopy(rowBuf, 0, out, dstRow, minOf(width, toRead))
            } else {
                var x = 0
                var srcIdx = 0
                while (x < width && srcIdx < toRead) {
                    out[dstRow + x] = rowBuf[srcIdx]
                    x++
                    srcIdx += pixelStride
                }
            }
        }
        return out
    }

    /**
     * Converts packed Y luma into an upright high-resolution {@link Bitmap.Config.RGB_565} bitmap
     * (e.g. 1280x960 -> 768x1024) with optional shadow-lifting gamma LUT, then runs Android's
     * built-in {@link FaceDetector}. Zero external ML libraries; detects distant faces up to ~2m.
     */
    private fun scanFacesFromLuma(
        luma: ByteArray,
        srcW: Int,
        srcH: Int,
        rotationCw: Int,
        shadowLift: Boolean,
    ): SwScanResult {
        if (luma.size < srcW * srcH) return SwScanResult(0, 0, emptyList())
        val target = MultiFaceGeometry.computeSwTargetDim(srcW, srcH, SW_TARGET_LONG_EDGE)
        val subW = target.width
        val subH = target.height
        if (subW < 64 || subH < 64) return SwScanResult(0, 0, emptyList())

        val swapped = rotationCw == 90 || rotationCw == 270
        val dstW = if (swapped) subH else subW
        val dstH = if (swapped) subW else subH
        val pixels = IntArray(dstW * dstH)
        val srcXTable = IntArray(subW) { sx -> (sx * srcW) / subW }
        val lut = if (shadowLift) MultiFaceGeometry.SHADOW_LIFT_LUT else null

        for (sy in 0 until subH) {
            val srcRow = ((sy * srcH) / subH) * srcW
            for (sx in 0 until subW) {
                val rawY = luma[srcRow + srcXTable[sx]].toInt() and 0xFF
                val yVal = if (lut != null) lut[rawY] else rawY
                val argb = (0xFF shl 24) or (yVal shl 16) or (yVal shl 8) or yVal
                val dx: Int
                val dy: Int
                when (rotationCw) {
                    90 -> {
                        dx = subH - 1 - sy
                        dy = sx
                    }
                    180 -> {
                        dx = subW - 1 - sx
                        dy = subH - 1 - sy
                    }
                    270 -> {
                        dx = sy
                        dy = subW - 1 - sx
                    }
                    else -> {
                        dx = sx
                        dy = sy
                    }
                }
                pixels[dy * dstW + dx] = argb
            }
        }

        val bitmap = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.RGB_565)
        return try {
            bitmap.setPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            val detector = FaceDetector(dstW, dstH, MAX_SW_FACES)
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_SW_FACES)
            val found = detector.findFaces(bitmap, faces)
            var highCount = 0
            var softCount = 0
            val hits = ArrayList<SwFaceHit>(found.coerceAtLeast(0))
            val mid = PointF()
            for (i in 0 until found) {
                val f = faces[i] ?: continue
                val conf = f.confidence()
                val eyes = f.eyesDistance()
                if (eyes < SW_MIN_EYES_DISTANCE_PX) continue
                if (conf >= SW_SOFT_CONFIDENCE) {
                    softCount++
                    if (conf >= SW_HIGH_CONFIDENCE) {
                        highCount++
                    }
                    f.getMidPoint(mid)
                    hits += SwFaceHit(
                        center = MultiFaceGeometry.NormPoint(
                            x = (mid.x / dstW.toFloat()).coerceIn(0f, 1f),
                            y = (mid.y / dstH.toFloat()).coerceIn(0f, 1f),
                        ),
                        confidence = conf,
                    )
                }
            }
            SwScanResult(highConfCount = highCount, softConfCount = softCount, hits = hits)
        } catch (tr: Throwable) {
            ModuleLog.d("SW FaceDetector failed: ${tr.message}")
            SwScanResult(0, 0, emptyList())
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 1450L
        private const val MIN_AE_FRAMES = 4
        private const val AE_WARMUP_FALLBACK_FRAMES = 6
        private const val SECOND_SW_CHECK_FRAME = 9
        private const val MIN_TOTAL_CONFIRM_FRAMES = 11
        private const val POST_FACE_CONFIRM_FRAMES = 5
        private const val MIN_ACTIVE_CAPTURE_MS = 450L
        private const val MAX_SW_CHECKS = 2
        private const val MAX_SW_FACES = 4
        private const val SW_TARGET_LONG_EDGE = 1024
        private const val SW_HIGH_CONFIDENCE = 0.40f
        private const val SW_SOFT_CONFIDENCE = 0.34f
        private const val SW_DISJOINT_HIGH_CONFIDENCE = 0.50f
        private const val SW_DISJOINT_SOFT_CONFIDENCE = 0.42f
        private const val SW_MIN_EYES_DISTANCE_PX = 12f
    }
}
