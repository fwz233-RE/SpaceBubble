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
    val updatedAtMs: Long = 0L,
    val statusMessage: String = "SpatialML 待启动",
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
 *    and `post_det` (1x21 FLOAT32 confidence score) into camera-space 3D meters.
 *
 * On PICO Emulator or when CAMERA/SPATIAL_DATA permissions are denied, cleanly stays in
 * fallback mode without crashing or issuing forbidden retry loops.
 */
class SpatialMlFaceTracker(
    private val appContext: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null
    private var generation: Long = 0L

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

        if (!forceRestart && isActivelyRunning()) {
            return
        }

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
                if (instance?.ready == true) {
                    // Explicit zero-size disabled container per official Full Space Readback Mode spec
                    session = instance.createSession(
                        SpatialMLSession.InitInfo(
                            imageWidth = VST_WIDTH,
                            imageHeight = VST_HEIGHT,
                            containerWidth = 0,
                            containerHeight = 0,
                            containerDepth = 0,
                            containerType = SpatialMLSession.ContainerType.DISABLED,
                        )
                    )
                    if (session != null) break
                }
                if (attempt == 1) {
                    Log.w(TAG, "SpatialML service/session not ready on attempt 1; retrying once after 1.2s")
                    session = null
                    instance = null
                    delay(1_200L)
                }
            }
            val activeSession = session
            if (activeSession == null) {
                publishIfCurrent(
                    gen,
                    LiveFaceTrackFrame(
                        phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                        statusMessage = "SpatialML 服务连接或会话创建未就绪，已回退正前方稳定锚点",
                    )
                )
                return
            }

            // Mandatory: load Pipeline Zoo package via Kotlin SDK package loader
            val bundle = activeSession.loadPipelinePackageFromAssets(PACKAGE_ASSET_ROOT)
            val detection = bundle.pipelines["detection"]
                ?: error("face-mediapipe-pipeline missing 'detection' pipeline")
            val display = bundle.pipelines["display"]
                ?: error("face-mediapipe-pipeline missing 'display' pipeline")
            val framePoseTensor = bundle.globalTensors["frame_pose"]
                ?: error("face-mediapipe-pipeline missing 'frame_pose' global tensor")
            val postDetTensor = bundle.globalTensors["post_det"]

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

            var waitFor: Pipeline.RunTask? = null
            var seq = 0L
            var consecutiveErrors = 0
            var lastValidPose: Vector3? = null
            var lastValidConfidence = 0f
            var lastValidAtMs = 0L

            while (scope.isActive && gen == generation) {
                val frameStart = SystemClock.elapsedRealtime()
                try {
                    val detTask = detection.pipeline.submit(detection.submitBindings, null, waitFor)
                    val dispTask = display.pipeline.submit(display.submitBindings, null, detTask)
                    waitFor = dispTask

                    val poseMat = readFloatTensor(framePoseTensor, POSE_MAT_FLOATS)
                    val score = if (postDetTensor != null) {
                        val detVec = readFloatTensor(postDetTensor, POST_DET_FLOATS)
                        detVec[4]
                    } else {
                        1.0f
                    }

                    val now = SystemClock.elapsedRealtime()
                    val parsed = decodeCameraFacePosition(poseMat, score)
                    seq++
                    consecutiveErrors = 0

                    if (parsed != null) {
                        lastValidPose = parsed
                        lastValidConfidence = score
                        lastValidAtMs = now
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = parsed,
                                confidence = score,
                                sequence = seq,
                                updatedAtMs = now,
                                statusMessage = "真机 SpatialML 已锁定真人 3D 人头 (置信度 ${(score * 100).toInt()}%)",
                            )
                        )
                    } else if (lastValidPose != null && (now - lastValidAtMs) <= FACE_HOLD_MS) {
                        // Brief hold window (500ms) avoids bubble flicker on single-frame blinks
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = lastValidPose,
                                confidence = lastValidConfidence,
                                sequence = seq,
                                updatedAtMs = now,
                                statusMessage = "真机 SpatialML 保持人头锚点…",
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
                                updatedAtMs = now,
                                statusMessage = "真机 SpatialML 运行中，等待人脸进入视野…",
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
                            statusMessage = "未获相机/空间回读授权，已停止回读并保持兜底模式",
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
                                statusMessage = "系统拒绝张量回读（需授权 CAMERA + SPATIAL_DATA），已切换兜底",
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
                                statusMessage = "SpatialML 连续异常 ($msg)，已回退 3D 仿真模式",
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
                                statusMessage = "SpatialML 不可用 (${e.javaClass.simpleName})，已回退仿真模式",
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
                    statusMessage = "当前环境不支持真机 SpatialML，已自动运行 3D 仿真模式",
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

    /**
     * Decodes `face_display_pipeline.json`'s row-major 4x4 `frame_pose` matrix:
     *   anchor[0] = scale (0.0001f sentinel when no face),
     *   anchor[3] = px, anchor[7] = py, anchor[11] = pz (-6.0f sentinel when no face).
     */
    private fun decodeCameraFacePosition(poseMat: FloatArray, score: Float): Vector3? {
        if (poseMat.size < POSE_MAT_FLOATS) return null
        val scale = poseMat[0]
        val px = poseMat[3]
        val py = poseMat[7]
        val pz = poseMat[11]
        if (!scale.isFinite() || !px.isFinite() || !py.isFinite() || !pz.isFinite()) return null
        if (score < MIN_FACE_SCORE) return null
        if (scale < MIN_VALID_SCALE) return null
        // Reject sentinel no-face pose (pz = -6.0f) and impossible near/far distances
        if (pz > -0.22f || pz < -5.5f) return null
        return Vector3(px, py, pz)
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
        private const val VST_WIDTH = 580
        private const val VST_HEIGHT = 326
        private const val POSE_MAT_FLOATS = 16
        private const val POST_DET_FLOATS = 21
        private const val MIN_FACE_SCORE = 0.25f
        private const val MIN_VALID_SCALE = 0.01f
        private const val SERVICE_READY_TIMEOUT_MS = 8_000L
        private const val READY_POLL_MS = 120L
        private const val FRAME_INTERVAL_MS = 50L // ~20 FPS for crisp head follow
        private const val FACE_HOLD_MS = 1_800L // Hold last locked 3D head pose across blinks & brief head turns
        private const val ERROR_BACKOFF_MS = 350L
        private const val MAX_CONSECUTIVE_ERRORS = 6
    }
}
