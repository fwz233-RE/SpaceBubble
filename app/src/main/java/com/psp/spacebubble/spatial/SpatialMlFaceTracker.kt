package com.psp.spacebubble.spatial

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ml.readback.readbackContentSuspend
import com.pico.spatial.ml.securemr.GlobalTensor
import com.pico.spatial.ml.securemr.Pipeline
import com.pico.spatial.ml.securemr.SpatialMLException
import com.pico.spatial.ml.securemr.SpatialMLInstance
import com.pico.spatial.ml.securemr.SpatialMLSession
import com.pico.spatial.ml.securemr.loadPipelinePackageFromAssets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteOrder

enum class SpatialMlTrackerPhase {
    IDLE,
    EMULATOR_BYPASS,
    AWAITING_PERMISSION,
    CONNECTING_SERVICE,
    RUNNING_SEARCHING,
    TRACKING_FACE_LOCKED,
    PERMISSION_DENIED,
    UNAVAILABLE_FALLBACK,
}

data class LiveFaceTrackFrame(
    val phase: SpatialMlTrackerPhase = SpatialMlTrackerPhase.IDLE,
    val hasFaceLock: Boolean = false,
    val cameraSpacePosition: Vector3? = null,
    val confidence: Float = 0f,
    val sequence: Long = 0L,
    val captureElapsedMs: Long = 0L,
    val updatedAtMs: Long = 0L,
    val usedStereoDepth: Boolean = false,
    val statusMessage: String = "SpatialML 待启动",
)

internal data class DecodedCameraFace(
    val position: Vector3,
    val score: Float,
    val usedStereoDepth: Boolean,
    val calibratedFocalSample: Float? = null,
)

/**
 * Real-device PICO OS 6 SpatialML face 3D coordinate tracker (Readback Mode).
 *
 * Uses the official Kotlin Spatial SDK 6.3 APIs:
 * 1. [SpatialMLInstance.create] -> [SpatialMLSession] with [SpatialMLSession.ContainerType.DISABLED]
 *    (app renders its own Full Space Compose AttachmentPanel bubble).
 * 2. [SpatialMLSession.loadPipelinePackageFromAssets] for `SpatialML/face-mediapipe-pipeline`.
 * 3. Chained submission (`detection` -> `display`) with `waitFor` dependency handles.
 * 4. Permitted global tensor readback ([readbackContentSuspend]) of `frame_pose` (4x4 FLOAT32)
 *    and `post_det` (1x21 FLOAT32 bounding box + score) into camera-space 3D meters, with seamless
 *    calibrated 2D-box pinhole recovery whenever single-pixel stereo disparity momentarily drops out.
 */
class SpatialMlFaceTracker(
    private val appContext: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null
    private var generation: Long = 0L
    @Volatile
    private var startedWithSpatialDataPerm: Boolean = false

    private val _trackState = MutableStateFlow(LiveFaceTrackFrame())
    val trackState: StateFlow<LiveFaceTrackFrame> = _trackState.asStateFlow()

    fun isActivelyRunning(): Boolean {
        if (workerJob?.isActive != true) return false
        return when (_trackState.value.phase) {
            SpatialMlTrackerPhase.CONNECTING_SERVICE,
            SpatialMlTrackerPhase.RUNNING_SEARCHING,
            SpatialMlTrackerPhase.TRACKING_FACE_LOCKED -> true
            else -> false
        }
    }

    fun start(isEmulator: Boolean, forceRestart: Boolean = false) {
        if (isEmulator) {
            _trackState.value = LiveFaceTrackFrame(
                phase = SpatialMlTrackerPhase.EMULATOR_BYPASS,
                hasFaceLock = false,
                statusMessage = "模拟器无物理双目摄像头，自动运行 3D 仿真锚点",
            )
            return
        }

        val perms = SpatialPermissionHelper.snapshot(appContext)
        if (!perms.readbackReady) {
            _trackState.value = LiveFaceTrackFrame(
                phase = SpatialMlTrackerPhase.AWAITING_PERMISSION,
                hasFaceLock = false,
                statusMessage = "等待授予相机视觉权限（${perms.summaryLabel()}）…",
            )
            return
        }

        val permUpgraded = perms.spatialDataGranted && !startedWithSpatialDataPerm
        if (!forceRestart && !permUpgraded && isActivelyRunning()) {
            return
        }

        startedWithSpatialDataPerm = perms.spatialDataGranted
        val currentGen = ++generation
        val previousJob = workerJob
        workerJob = scope.launch {
            if (previousJob != null) {
                try {
                    previousJob.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            runTrackerLoop(currentGen)
        }
    }

    fun stop() {
        generation++
        workerJob?.cancel()
        workerJob = null
    }

    private suspend fun runTrackerLoop(gen: Long) {
        if (gen != generation) return
        _trackState.value = LiveFaceTrackFrame(
            phase = SpatialMlTrackerPhase.CONNECTING_SERVICE,
            statusMessage = "正在连接 PICO SpatialML NPU 服务…",
        )

        var instance: SpatialMLInstance? = null
        var session: SpatialMLSession? = null
        var loadedBundle: com.pico.spatial.ml.securemr.PipelinePackageBundle? = null
        var initWaitTask: Pipeline.RunTask? = null

        try {
            // Bounded startup retry in case PICO SpatialML service is cold-starting right after OS permission dialog
            for (attempt in 1..2) {
                instance = SpatialMLInstance.create(appContext)
                val deadline = SystemClock.elapsedRealtime() + SERVICE_READY_TIMEOUT_MS
                while (scope.isActive && gen == generation && instance?.ready != true) {
                    if (SystemClock.elapsedRealtime() > deadline) {
                        break
                    }
                    delay(READY_POLL_MS)
                }
                if (!scope.isActive || gen != generation) return
                val readyInstance = instance ?: continue
                if (readyInstance.ready) {
                    // 1. Prefer zero-size disabled container per Full Space Readback Mode spec.
                    // 2. Fallback to hidden Portal-enabled Volumetric container if native createScene for
                    //    face-mediapipe-pipeline's bundled frame_gltf rejects a 0x0x0 disabled container.
                    val disabledSession = try {
                        readyInstance.createSession(
                            SpatialMLSession.InitInfo(
                                imageWidth = VST_WIDTH,
                                imageHeight = VST_HEIGHT,
                                containerWidth = 0,
                                containerHeight = 0,
                                containerDepth = 0,
                                containerType = SpatialMLSession.ContainerType.DISABLED,
                            )
                        )
                    } catch (e: SpatialMLException) {
                        Log.w(TAG, "Disabled container session rejected (${e.message}), falling back to volumetric")
                        null
                    }
                    if (disabledSession != null) {
                        try {
                            loadedBundle = disabledSession.loadPipelinePackageFromAssets(PACKAGE_ASSET_ROOT)
                            session = disabledSession
                            break
                        } catch (e: SpatialMLException) {
                            Log.w(
                                TAG,
                                "Package load on DISABLED container failed (${e.message}); retrying with hidden VOLUMETRIC container"
                            )
                        }
                    }

                    val volumetricSession = readyInstance.createSession(
                        SpatialMLSession.InitInfo(
                            imageWidth = VST_WIDTH,
                            imageHeight = VST_HEIGHT,
                            containerWidth = 1000,
                            containerHeight = 1000,
                            containerDepth = 10,
                            containerType = SpatialMLSession.ContainerType.VOLUMETRIC,
                        ).addPortal()
                    )
                    if (volumetricSession != null) {
                        val b = volumetricSession.loadPipelinePackageFromAssets(PACKAGE_ASSET_ROOT)
                        // Explicitly hide the package's built-in glTF wireframe so only SpaceBubble's panel renders
                        val frameScene = b.globalTensors["frame_gltf"]
                        if (frameScene != null) {
                            try {
                                initWaitTask = volumetricSession.newPipeline().run {
                                    switchSceneVisibility(frameScene, newLocalTensor(0.toByte()))
                                    submit(emptyMap(), null, null)
                                }
                            } catch (_: Exception) {
                            }
                        }
                        loadedBundle = b
                        session = volumetricSession
                        break
                    }
                }
                if (attempt == 1) {
                    Log.w(TAG, "SpatialML service/session not ready on attempt 1; retrying once after 1.2s")
                    loadedBundle = null
                    session = null
                    instance = null
                    delay(1_200L)
                }
            }
            val bundle = loadedBundle
            if (session == null || bundle == null) {
                publishIfCurrent(
                    gen,
                    LiveFaceTrackFrame(
                        phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                        statusMessage = "SpatialML 服务连接或会话创建未就绪，已回退正前方稳定锚点",
                    )
                )
                return
            }

            val detection = bundle.pipelines["detection"]
                ?: error("face-mediapipe-pipeline missing 'detection' pipeline")
            val display = bundle.pipelines["display"]
                ?: error("face-mediapipe-pipeline missing 'display' pipeline")
            val framePoseTensor = bundle.globalTensors["frame_pose"]
                ?: error("face-mediapipe-pipeline missing 'frame_pose' global tensor")
            val postDetTensor = bundle.globalTensors["post_det"]
            val camMatrixTensor = bundle.globalTensors["vst_camera_matrix"]

            Log.i(
                TAG,
                "SpatialML face-mediapipe-pipeline loaded (pipelines=${bundle.pipelines.keys}, " +
                    "globals=${bundle.globalTensors.keys})"
            )

            publishIfCurrent(
                gen,
                LiveFaceTrackFrame(
                    phase = SpatialMlTrackerPhase.RUNNING_SEARCHING,
                    statusMessage = "真机 SpatialML NPU 已就绪，正在检测说话人人脸…",
                )
            )

            var waitFor: Pipeline.RunTask? = initWaitTask
            var seq = 0L
            var consecutiveErrors = 0
            var lastValidPose: Vector3? = null
            var lastValidConfidence = 0f
            var lastValidSeq = 0L
            var lastValidCaptureMs = 0L
            var lastValidAtMs = 0L
            var lastValidUsedStereo = false
            var calibratedFocalPx = DEFAULT_VST_FOCAL_PX
            var cachedCamIntrinsics: FloatArray? = null
            var lastValidStereoZ = -1.55f
            var lastValidStereoAtMs = 0L

            while (scope.isActive && gen == generation) {
                val frameStart = SystemClock.elapsedRealtime()
                try {
                    val detTask = detection.pipeline.submit(detection.submitBindings, null, waitFor)
                    val dispTask = display.pipeline.submit(display.submitBindings, null, detTask)
                    waitFor = dispTask

                    val poseMat = readFloatTensor(framePoseTensor, POSE_MAT_FLOATS)
                    val detVec = if (postDetTensor != null) {
                        readFloatTensor(postDetTensor, POST_DET_FLOATS)
                    } else {
                        null
                    }
                    if (cachedCamIntrinsics == null && camMatrixTensor != null) {
                        val rawK = try {
                            readFloatTensor(camMatrixTensor, CAM_MATRIX_FLOATS)
                        } catch (_: Exception) {
                            null
                        }
                        if (rawK != null && rawK[0].isFinite() && rawK[0] > 120f) {
                            cachedCamIntrinsics = rawK
                        }
                    }

                    val now = SystemClock.elapsedRealtime()
                    val decoded = decodeCameraFacePosition(
                        poseMat = poseMat,
                        detVec = detVec,
                        nowElapsedMs = now,
                        lastStereoZ = lastValidStereoZ,
                        lastStereoAtMs = lastValidStereoAtMs,
                        focalPx = calibratedFocalPx,
                        camMatrix = cachedCamIntrinsics,
                    )
                    consecutiveErrors = 0

                    if (decoded != null) {
                        seq++
                        decoded.calibratedFocalSample?.let { instFocal ->
                            calibratedFocalPx = calibratedFocalPx * 0.85f + instFocal * 0.15f
                        }
                        if (decoded.usedStereoDepth) {
                            lastValidStereoZ = decoded.position.z
                            lastValidStereoAtMs = now
                        }
                        lastValidPose = decoded.position
                        lastValidConfidence = decoded.score
                        lastValidSeq = seq
                        lastValidCaptureMs = frameStart
                        lastValidAtMs = now
                        lastValidUsedStereo = decoded.usedStereoDepth
                        val depthTag = if (decoded.usedStereoDepth) "双目3D" else "2D框补帧"
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = decoded.position,
                                confidence = decoded.score,
                                sequence = seq,
                                captureElapsedMs = frameStart,
                                updatedAtMs = now,
                                usedStereoDepth = decoded.usedStereoDepth,
                                statusMessage = "已锁定人头 ($depthTag · 置信度 ${(decoded.score * 100).toInt()}%)",
                            )
                        )
                    } else if (lastValidPose != null && (now - lastValidAtMs) <= FACE_HOLD_MS) {
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = lastValidPose,
                                confidence = lastValidConfidence,
                                sequence = lastValidSeq,
                                captureElapsedMs = lastValidCaptureMs,
                                updatedAtMs = now,
                                usedStereoDepth = lastValidUsedStereo,
                                statusMessage = "保持人头世界锚点…",
                            )
                        )
                    } else {
                        lastValidPose = null
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.RUNNING_SEARCHING,
                                hasFaceLock = false,
                                cameraSpacePosition = null,
                                confidence = 0f,
                                sequence = seq,
                                captureElapsedMs = frameStart,
                                updatedAtMs = now,
                                statusMessage = "SpatialML 运行中，等待人脸进入视野（气泡停留在原世界位置）",
                            )
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    Log.w(TAG, "SpatialML readback permission denied: ${se.message}")
                    publishIfCurrent(
                        gen,
                        LiveFaceTrackFrame(
                            phase = SpatialMlTrackerPhase.PERMISSION_DENIED,
                            statusMessage = "未获相机/空间回读授权，请在系统设置开启相机与空间权限",
                        )
                    )
                    return
                } catch (mle: SpatialMLException) {
                    val msg = mle.message.orEmpty()
                    if (isPermissionError(msg)) {
                        Log.w(TAG, "SpatialML service denied readback permission: $msg")
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.PERMISSION_DENIED,
                                statusMessage = "系统暂拒张量回读（需授权 CAMERA + SPATIAL_DATA）",
                            )
                        )
                        return
                    }
                    consecutiveErrors++
                    Log.w(TAG, "SpatialML frame error #$consecutiveErrors: $msg")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                                statusMessage = "SpatialML 连续异常 ($msg)，气泡保持世界空间固定锚点",
                            )
                        )
                        return
                    }
                    delay(ERROR_BACKOFF_MS)
                } catch (e: Exception) {
                    consecutiveErrors++
                    Log.w(TAG, "Unexpected SpatialML readback error #$consecutiveErrors: ${e.message}")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                                statusMessage = "SpatialML 异常 (${e.javaClass.simpleName})，气泡保持世界空间锚点",
                            )
                        )
                        return
                    }
                    delay(ERROR_BACKOFF_MS)
                }

                val elapsed = SystemClock.elapsedRealtime() - frameStart
                delay((FRAME_INTERVAL_MS - elapsed).coerceAtLeast(1L))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "SpatialML init fallback: ${e.javaClass.simpleName}: ${e.message}")
            publishIfCurrent(
                gen,
                LiveFaceTrackFrame(
                    phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                    statusMessage = "SpatialML 初始化未就绪 (${e.javaClass.simpleName})，已启用世界空间锚点",
                )
            )
        } finally {
            // Do NOT invoke BaseHandle.destructor.destroy() manually; SDK cleaner owns native teardown.
            session = null
            instance = null
        }
    }

    private suspend fun readFloatTensor(tensor: GlobalTensor, expectedFloats: Int): FloatArray {
        return tensor.readbackContentSuspend().use { content ->
            val bytes = content.buffer.duplicate().order(ByteOrder.nativeOrder())
            bytes.rewind()
            val expectedBytes = expectedFloats * Float.SIZE_BYTES
            require(bytes.remaining() >= expectedBytes) {
                "Unexpected tensor byte count: ${bytes.remaining()} < $expectedBytes"
            }
            FloatArray(expectedFloats) { bytes.float }
        }
    }

    private fun isPermissionError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("permission") ||
            lower.contains("denied") ||
            lower.contains("unauthorized") ||
            lower.contains("appop")
    }

    private fun publishIfCurrent(gen: Long, frame: LiveFaceTrackFrame) {
        if (gen == generation) {
            _trackState.value = frame
        }
    }

    companion object {
        private const val TAG = "SpaceBubbleML"
        private const val PACKAGE_ASSET_ROOT = "SpatialML/face-mediapipe-pipeline"
        internal const val VST_WIDTH = 580
        internal const val VST_HEIGHT = 326
        internal const val DEFAULT_VST_FOCAL_PX = 315f
        private const val TYPICAL_FACE_BOX_HEIGHT_M = 0.21f
        private const val POSE_MAT_FLOATS = 16
        private const val POST_DET_FLOATS = 21
        private const val CAM_MATRIX_FLOATS = 9
        private const val MIN_FACE_SCORE = 0.20f
        private const val MIN_VALID_SCALE = 0.008f
        private const val SERVICE_READY_TIMEOUT_MS = 8_000L
        private const val READY_POLL_MS = 120L
        private const val FRAME_INTERVAL_MS = 50L // ~20 FPS for crisp head follow
        private const val FACE_HOLD_MS = 1_200L // Brief camera-level hold; StageWorldFaceAnchor holds indefinitely in room space
        private const val ERROR_BACKOFF_MS = 350L
        private const val MAX_CONSECUTIVE_ERRORS = 6

        /**
         * Decodes `face_display_pipeline.json`'s row-major 4x4 `frame_pose` matrix:
         *   anchor[0] = scale (0.0001f sentinel when no face),
         *   anchor[3] = px, anchor[7] = py, anchor[11] = pz (-6.0f sentinel when no face, +0.02f when stereo pixel is 0).
         *
         * When `post_det` has a valid 2D face bounding box (`detVec[0..4]`) in `580x326` VST pixels
         * but single-pixel stereo disparity momentarily returned 0 (`pz > -0.25f`), seamlessly recovers
         * the 3D camera-space ray + calibrated pinhole/recent-stereo depth so conversational faces at 1.5-2.8m
         * never drop tracking lock.
         */
        internal fun decodeCameraFacePosition(
            poseMat: FloatArray,
            detVec: FloatArray?,
            nowElapsedMs: Long,
            lastStereoZ: Float,
            lastStereoAtMs: Long,
            focalPx: Float = DEFAULT_VST_FOCAL_PX,
            camMatrix: FloatArray? = null,
        ): DecodedCameraFace? {
            if (poseMat.size < POSE_MAT_FLOATS) return null
            val score = detVec?.getOrNull(4)?.takeIf { it.isFinite() } ?: 1.0f
            if (score < MIN_FACE_SCORE) return null

            val x1 = detVec?.getOrNull(0) ?: 0f
            val y1 = detVec?.getOrNull(1) ?: 0f
            val x2 = detVec?.getOrNull(2) ?: 0f
            val y2 = detVec?.getOrNull(3) ?: 0f
            val boxW = x2 - x1
            val boxH = y2 - y1
            val hasValid2dBox = detVec != null &&
                x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite() &&
                boxW >= 7f && boxH >= 7f

            val scale = poseMat[0]
            val px = poseMat[3]
            val py = poseMat[7]
            val pz = poseMat[11]
            val stereoValid = scale.isFinite() && px.isFinite() && py.isFinite() && pz.isFinite() &&
                scale >= MIN_VALID_SCALE && pz <= -0.25f && pz >= -5.2f

            if (stereoValid) {
                val focalSample = if (hasValid2dBox && boxH in 12f..280f) {
                    ((boxH * (-pz)) / TYPICAL_FACE_BOX_HEIGHT_M).coerceIn(180f, 520f)
                } else {
                    null
                }
                return DecodedCameraFace(
                    position = Vector3(px, py, pz),
                    score = score,
                    usedStereoDepth = true,
                    calibratedFocalSample = focalSample,
                )
            }

            // Single-pixel stereo disparity dropped out (e.g. smooth skin or 1.8m-2.8m distance),
            // but 2D MediaPipe face detector locked onto the face box in 580x326 VST pixels!
            if (hasValid2dBox) {
                val u = (x1 + x2) * 0.5f
                val v = (y1 + y2) * 0.5f
                val kFx = camMatrix?.getOrNull(0)?.takeIf { it.isFinite() && it in 140f..620f }
                val kFy = camMatrix?.getOrNull(4)?.takeIf { it.isFinite() && it in 140f..620f }
                val fx = kFx ?: focalPx.coerceIn(180f, 520f)
                val fy = kFy ?: fx
                val cx = when {
                    camMatrix != null && camMatrix.size >= 9 && camMatrix[2].isFinite() && camMatrix[2] in 140f..440f -> camMatrix[2]
                    camMatrix != null && camMatrix.size >= 9 && camMatrix[6].isFinite() && camMatrix[6] in 140f..440f -> camMatrix[6]
                    else -> VST_WIDTH * 0.5f
                }
                val cy = when {
                    camMatrix != null && camMatrix.size >= 9 && camMatrix[5].isFinite() && camMatrix[5] in 70f..260f -> camMatrix[5]
                    camMatrix != null && camMatrix.size >= 9 && camMatrix[7].isFinite() && camMatrix[7] in 70f..260f -> camMatrix[7]
                    else -> VST_HEIGHT * 0.5f
                }
                val monoDepth = ((fy * TYPICAL_FACE_BOX_HEIGHT_M) / boxH.coerceAtLeast(9f))
                    .coerceIn(0.45f, 3.60f)
                val monoZ = -monoDepth
                val estZ = if (lastStereoAtMs > 0L && (nowElapsedMs - lastStereoAtMs) <= 2_500L) {
                    lastStereoZ * 0.65f + monoZ * 0.35f
                } else {
                    monoZ
                }
                val depthMeters = -estZ
                val estX = ((u - cx) / fx) * depthMeters
                val estY = -((v - cy) / fy) * depthMeters
                if (estX.isFinite() && estY.isFinite() && estZ.isFinite()) {
                    return DecodedCameraFace(
                        position = Vector3(estX, estY, estZ),
                        score = score,
                        usedStereoDepth = false,
                        calibratedFocalSample = null,
                    )
                }
            }
            return null
        }
    }
}
