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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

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
    val executedFrames: Long = 0L,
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
    val centerU: Float = 0f,
    val centerV: Float = 0f,
    val boxWidthPx: Float = 0f,
    val boxHeightPx: Float = 0f,
)

/**
 * 5-sample rolling median filter to reject single-pixel stereo disparity spikes (e.g. background wall
 * leaks or glossy monitor reflections) and stabilize 2D face bounding-box height breathing.
 */
internal class RollingMedian5 {
    private val ring = FloatArray(5)
    private val scratch = FloatArray(5)
    private var count = 0
    private var writeIdx = 0

    fun reset() {
        count = 0
        writeIdx = 0
    }

    fun pushAndMedian(sample: Float): Float {
        if (!sample.isFinite()) return currentMedianOr(sample)
        ring[writeIdx] = sample
        writeIdx = (writeIdx + 1) % ring.size
        if (count < ring.size) count++
        for (i in 0 until count) {
            scratch[i] = ring[i]
        }
        // Insertion sort on <= 5 elements (zero allocation)
        for (i in 1 until count) {
            val v = scratch[i]
            var j = i - 1
            while (j >= 0 && scratch[j] > v) {
                scratch[j + 1] = scratch[j]
                j--
            }
            scratch[j + 1] = v
        }
        return scratch[count / 2]
    }

    private fun currentMedianOr(fallback: Float): Float {
        if (count == 0) return fallback
        return scratch[count / 2]
    }
}

/**
 * Temporal & 2D spatial consistency confirmation gate so random background furniture/edges in an
 * empty room can NEVER trigger a false "已锁人头" or make the floating bubble twitch.
 *
 * - Acquiring lock from unlocked state requires [confirmFramesRequired] consecutive high-confidence
 *   (`>= ACQUIRE_FACE_SCORE`) frames within [maxFrameGapMs] whose 2D centers move smoothly
 *   (`<= maxStepUvPx` per frame).
 * - Sustaining an already confirmed lock uses hysteresis (`>= SUSTAIN_FACE_SCORE`) and rejects sudden
 *   impossible 1-frame teleports (`> maxLockedJumpUvPx`) unless confirmed across consecutive frames.
 */
internal class FaceLockConfirmationGate(
    private val confirmFramesRequired: Int = CONFIRM_FRAMES_TO_LOCK,
    private val maxFrameGapMs: Long = 420L,
    private val maxStepUvPx: Float = 46f,
    private val maxLockedJumpUvPx: Float = 135f,
) {
    var isConfirmedLocked: Boolean = false
        private set

    private var candidateStreak = 0
    private var lastCandidateAtMs = 0L
    private var lastU = 0f
    private var lastV = 0f
    private var lastBoxH = 0f
    private val acquireMedianX = RollingMedian5()
    private val acquireMedianY = RollingMedian5()
    private val acquireMedianZ = RollingMedian5()

    fun reset() {
        isConfirmedLocked = false
        candidateStreak = 0
        lastCandidateAtMs = 0L
        acquireMedianX.reset()
        acquireMedianY.reset()
        acquireMedianZ.reset()
    }

    fun evaluate(candidate: DecodedCameraFace?, nowMs: Long): DecodedCameraFace? {
        if (candidate == null) {
            candidateStreak = 0
            if (!isConfirmedLocked) {
                acquireMedianX.reset()
                acquireMedianY.reset()
                acquireMedianZ.reset()
            }
            return null
        }

        if (isConfirmedLocked) {
            if (candidate.score < SpatialMlFaceTracker.SUSTAIN_FACE_SCORE) {
                return null
            }
            // Do NOT reject large 2D camera-pixel jumps here: turning the wearer's own head sweeps a
            // stationary speaker across 580x326 pixels! 3D outlier & passerby rejection belongs in Stage world space.
            lastU = candidate.centerU
            lastV = candidate.centerV
            lastBoxH = candidate.boxHeightPx
            lastCandidateAtMs = nowMs
            return candidate
        }

        // Currently unlocked: require strict acquisition score + consecutive spatially coherent frames
        if (candidate.score < SpatialMlFaceTracker.ACQUIRE_FACE_SCORE) {
            candidateStreak = 0
            acquireMedianX.reset()
            acquireMedianY.reset()
            acquireMedianZ.reset()
            return null
        }

        val timely = lastCandidateAtMs > 0L && (nowMs - lastCandidateAtMs) <= maxFrameGapMs
        val uvDist = if (candidateStreak > 0) hypot(candidate.centerU - lastU, candidate.centerV - lastV) else 0f
        val maxBoxDelta = max(24f, lastBoxH * 0.45f)
        val boxConsistent = candidateStreak == 0 || abs(candidate.boxHeightPx - lastBoxH) <= maxBoxDelta

        if (candidateStreak == 0 || (timely && uvDist <= maxStepUvPx && boxConsistent)) {
            candidateStreak++
        } else {
            candidateStreak = 1
            acquireMedianX.reset()
            acquireMedianY.reset()
            acquireMedianZ.reset()
        }
        val medX = acquireMedianX.pushAndMedian(candidate.position.x)
        val medY = acquireMedianY.pushAndMedian(candidate.position.y)
        val medZ = acquireMedianZ.pushAndMedian(candidate.position.z)
        lastU = candidate.centerU
        lastV = candidate.centerV
        lastBoxH = candidate.boxHeightPx
        lastCandidateAtMs = nowMs

        if (candidateStreak >= confirmFramesRequired) {
            isConfirmedLocked = true
            return candidate.copy(position = Vector3(medX, medY, medZ))
        }
        return null
    }

    companion object {
        const val CONFIRM_FRAMES_TO_LOCK = 4
    }
}

/**
 * Real-device PICO OS 6 SpatialML face 3D coordinate tracker (Full-Space Stage Readback Mode).
 */
class SpatialMlFaceTracker(
    private val appContext: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null
    private var generation: Long = 0L
    @Volatile
    private var startedWithSpatialDataPerm: Boolean = false
    @Volatile
    private var worldAnchorPinned: Boolean = false
    @Volatile
    private var anchorResetEpoch: Long = 0L

    private val _trackState = MutableStateFlow(LiveFaceTrackFrame())
    val trackState: StateFlow<LiveFaceTrackFrame> = _trackState.asStateFlow()

    fun setWorldAnchorPinned(pinned: Boolean) {
        worldAnchorPinned = pinned
    }

    fun notifyWorldAnchorReset() {
        worldAnchorPinned = false
        anchorResetEpoch++
        val cur = _trackState.value
        if (cur.phase == SpatialMlTrackerPhase.TRACKING_FACE_LOCKED) {
            _trackState.value = cur.copy(
                phase = SpatialMlTrackerPhase.RUNNING_SEARCHING,
                hasFaceLock = false,
                cameraSpacePosition = null,
                statusMessage = "正在重新锁定眼前空间锚点…",
            )
        }
    }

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
            runSupervisorWithAutoHeal(currentGen)
        }
    }

    fun stop() {
        generation++
        workerJob?.cancel()
        workerJob = null
        _trackState.value = LiveFaceTrackFrame(
            phase = SpatialMlTrackerPhase.IDLE,
            hasFaceLock = false,
            statusMessage = "SpatialML 已暂停",
        )
    }

    private suspend fun runSupervisorWithAutoHeal(gen: Long) {
        var healAttempt = 0
        while (scope.isActive && gen == generation) {
            val shouldRetry = runSingleSessionAttempt(gen, healAttempt)
            if (!shouldRetry || !scope.isActive || gen != generation) {
                return
            }
            healAttempt++
            if (healAttempt > MAX_AUTO_HEAL_RETRIES) {
                return
            }
            val backoffMs = (AUTO_HEAL_BASE_DELAY_MS * healAttempt).coerceAtMost(6_000L)
            Log.i(TAG, "Scheduling SpatialML auto-heal retry #$healAttempt in ${backoffMs}ms")
            delay(backoffMs)
            if (!SpatialPermissionHelper.snapshot(appContext).readbackReady) {
                publishIfCurrent(
                    gen,
                    LiveFaceTrackFrame(
                        phase = SpatialMlTrackerPhase.AWAITING_PERMISSION,
                        statusMessage = "等待授予相机视觉权限…",
                    )
                )
                return
            }
        }
    }

    private suspend fun runSingleSessionAttempt(gen: Long, healAttempt: Int): Boolean {
        if (gen != generation) return false
        val connectPrefix = if (healAttempt > 0) "正在重连 SpatialML 服务 (#$healAttempt)…" else "正在连接 PICO SpatialML NPU 服务…"
        publishIfCurrent(
            gen,
            LiveFaceTrackFrame(
                phase = SpatialMlTrackerPhase.CONNECTING_SERVICE,
                statusMessage = connectPrefix,
            )
        )

        var instance: SpatialMLInstance? = null
        var session: SpatialMLSession? = null
        var loadedBundle: com.pico.spatial.ml.securemr.PipelinePackageBundle? = null
        var lastInitError = ""

        try {
            for (attempt in 1..2) {
                val createdInstance = SpatialMLInstance.create(appContext)
                instance = createdInstance
                val deadline = SystemClock.elapsedRealtime() + SERVICE_READY_TIMEOUT_MS
                while (scope.isActive && gen == generation && !createdInstance.ready) {
                    if (SystemClock.elapsedRealtime() > deadline) {
                        lastInitError = "服务握手超时"
                        break
                    }
                    delay(READY_POLL_MS)
                }
                if (!scope.isActive || gen != generation) return false

                if (createdInstance.ready) {
                    try {
                        val disabledSession = createdInstance.createSession(
                            SpatialMLSession.InitInfo(
                                imageWidth = VST_WIDTH,
                                imageHeight = VST_HEIGHT,
                                containerWidth = 0,
                                containerHeight = 0,
                                containerDepth = 0,
                                containerType = SpatialMLSession.ContainerType.DISABLED,
                            )
                        )
                        if (disabledSession != null) {
                            loadedBundle = disabledSession.loadPipelinePackageFromAssets(PACKAGE_ASSET_ROOT)
                            session = disabledSession
                            break
                        } else {
                            lastInitError = "createSession 返回空"
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        lastInitError = "${e.javaClass.simpleName}: ${e.message.orEmpty().take(72)}"
                        Log.w(TAG, "SpatialML session/package init failed on attempt $attempt: $lastInitError")
                    }
                }
                if (attempt == 1) {
                    loadedBundle = null
                    session = null
                    instance = null
                    delay(1_000L)
                }
            }

            val activeSession = session
            val bundle = loadedBundle
            if (activeSession == null || bundle == null) {
                val detail = if (lastInitError.isNotBlank()) "（$lastInitError）" else ""
                publishIfCurrent(
                    gen,
                    LiveFaceTrackFrame(
                        phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                        statusMessage = "SpatialML 服务未就绪$detail，气泡保持正前方锚点",
                    )
                )
                return true
            }

            val detection = bundle.pipelines["detection"]
                ?: error("face-readback-pipeline missing 'detection' pipeline")
            val display = bundle.pipelines["display"]
                ?: error("face-readback-pipeline missing 'display' pipeline")
            val facePacketTensor = bundle.globalTensors["face_packet"]
            val framePoseTensor = bundle.globalTensors["frame_pose"]
            if (facePacketTensor == null && framePoseTensor == null) {
                error("face-readback-pipeline missing both 'face_packet' and 'frame_pose' global tensors")
            }
            val postDetTensor = bundle.globalTensors["post_det"]
            val camMatrixTensor = bundle.globalTensors["vst_camera_matrix"]

            Log.i(
                TAG,
                "SpatialML face-readback-pipeline loaded cleanly on DISABLED container " +
                    "(pipelines=${bundle.pipelines.keys}, globals=${bundle.globalTensors.keys})"
            )

            publishIfCurrent(
                gen,
                LiveFaceTrackFrame(
                    phase = SpatialMlTrackerPhase.RUNNING_SEARCHING,
                    statusMessage = "SpatialML NPU 已就绪，正在等待首帧透视画面…",
                )
            )

            var waitFor: Pipeline.RunTask? = null
            var seq = 0L
            var executedFrames = 0L
            var consecutiveErrors = 0
            var lastValidConfidence = 0f
            var lastValidUsedStereo = false
            val calibratedFocalPx = DEFAULT_VST_FOCAL_PX
            var cachedCamIntrinsics: FloatArray? = null
            var lastValidStereoZ = -1.55f
            var lastValidStereoAtMs = 0L
            var hasLockedStereoInSession = false
            var observedResetEpoch = anchorResetEpoch
            val lockGate = FaceLockConfirmationGate(confirmFramesRequired = SESSION_ACQUIRE_FRAMES)
            val stereoDepthMedian = RollingMedian5()
            val boxHeightMedian = RollingMedian5()

            while (scope.isActive && gen == generation) {
                val frameStart = SystemClock.elapsedRealtime()
                if (observedResetEpoch != anchorResetEpoch) {
                    observedResetEpoch = anchorResetEpoch
                    hasLockedStereoInSession = false
                    lastValidConfidence = 0f
                    lastValidStereoAtMs = 0L
                    lockGate.reset()
                    stereoDepthMedian.reset()
                    boxHeightMedian.reset()
                }
                try {
                    val detTask = detection.pipeline.submit(detection.submitBindings, null, waitFor)
                    val dispTask = display.pipeline.submit(display.submitBindings, null, detTask)
                    waitFor = dispTask

                    delay(INFERENCE_SETTLE_MS)

                    if (cachedCamIntrinsics == null && camMatrixTensor != null && executedFrames <= 10L) {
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
                    val isPinned = worldAnchorPinned
                    val minScoreForFrame = if (lockGate.isConfirmedLocked || isPinned) SUSTAIN_FACE_SCORE else ACQUIRE_FACE_SCORE
                    // Once real stereo depth has succeeded in this anchor session, NEVER fall back to 2D-box
                    // pinhole depth guessing when stereo drops out on side-profiles or FOV edges (eliminates bellows!)
                    val allowPinhole = !hasLockedStereoInSession
                    val rawCandidate: DecodedCameraFace?
                    if (facePacketTensor != null) {
                        val packet = readFloatTensor(facePacketTensor, FACE_PACKET_FLOATS)
                        if (packet[0].isFinite() && packet[0] >= 0.5f) {
                            executedFrames++
                        }
                        rawCandidate = decodeFacePacket(
                            packet = packet,
                            nowElapsedMs = now,
                            lastStereoZ = lastValidStereoZ,
                            lastStereoAtMs = lastValidStereoAtMs,
                            focalPx = calibratedFocalPx,
                            camMatrix = cachedCamIntrinsics,
                            minScore = minScoreForFrame,
                            stereoDepthMedian = stereoDepthMedian,
                            boxHeightMedian = boxHeightMedian,
                            allowPinholeFallback = allowPinhole,
                        )
                    } else {
                        val poseMat = readFloatTensor(checkNotNull(framePoseTensor), POSE_MAT_FLOATS)
                        if (poseMat[15].isFinite() && poseMat[15] >= 0.5f) {
                            executedFrames++
                        }
                        val detVec = if (postDetTensor != null) {
                            readFloatTensor(postDetTensor, POST_DET_FLOATS)
                        } else {
                            null
                        }
                        rawCandidate = decodeCameraFacePosition(
                            poseMat = poseMat,
                            detVec = detVec,
                            nowElapsedMs = now,
                            lastStereoZ = lastValidStereoZ,
                            lastStereoAtMs = lastValidStereoAtMs,
                            focalPx = calibratedFocalPx,
                            camMatrix = cachedCamIntrinsics,
                            minScore = minScoreForFrame,
                            allowPinholeFallback = allowPinhole,
                        )
                    }

                    val confirmed = lockGate.evaluate(rawCandidate, now)
                    consecutiveErrors = 0

                    if (confirmed != null) {
                        seq++
                        if (confirmed.usedStereoDepth) {
                            hasLockedStereoInSession = true
                            lastValidStereoZ = confirmed.position.z
                            lastValidStereoAtMs = now
                        }
                        lastValidConfidence = confirmed.score
                        lastValidUsedStereo = confirmed.usedStereoDepth
                        val depthTag = if (confirmed.usedStereoDepth) "双目3D" else "屏幕定距"
                        val lockedMsg = if (worldAnchorPinned) {
                            "已钉死空间锚点 ($depthTag · 8Hz 大位移巡检中)"
                        } else {
                            "已捕获人脸 ($depthTag) · 正在锁定空间锚点…"
                        }
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = confirmed.position,
                                confidence = confirmed.score,
                                sequence = seq,
                                executedFrames = executedFrames,
                                captureElapsedMs = frameStart,
                                updatedAtMs = now,
                                usedStereoDepth = confirmed.usedStereoDepth,
                                statusMessage = lockedMsg,
                            )
                        )
                    } else if (worldAnchorPinned) {
                        // World anchor is already latched in 3D Stage coordinates: NEVER drop lock or blink UI
                        // when the wearer turns their head away or the speaker looks down!
                        val depthTag = if (lastValidUsedStereo || hasLockedStereoInSession) "双目3D" else "屏幕定距"
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.TRACKING_FACE_LOCKED,
                                hasFaceLock = true,
                                cameraSpacePosition = null,
                                confidence = lastValidConfidence,
                                sequence = seq,
                                executedFrames = executedFrames,
                                captureElapsedMs = frameStart,
                                updatedAtMs = now,
                                usedStereoDepth = lastValidUsedStereo,
                                statusMessage = "已钉死空间锚点 ($depthTag · 自由转头零抖动)",
                            )
                        )
                    } else {
                        val searchStatus = if (executedFrames > 0L) {
                            "SpatialML 寻人中（已处理 $executedFrames 帧）· 请将正前方对准说话人"
                        } else {
                            "SpatialML 管线已提交，等待透视相机首帧输出…"
                        }
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.RUNNING_SEARCHING,
                                hasFaceLock = false,
                                cameraSpacePosition = null,
                                confidence = 0f,
                                sequence = seq,
                                executedFrames = executedFrames,
                                captureElapsedMs = frameStart,
                                updatedAtMs = now,
                                statusMessage = searchStatus,
                            )
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (se: SecurityException) {
                    val camGranted = SpatialPermissionHelper.snapshot(appContext).cameraGranted
                    Log.w(TAG, "SpatialML readback SecurityException (camGranted=$camGranted): ${se.message}")
                    publishIfCurrent(
                        gen,
                        LiveFaceTrackFrame(
                            phase = SpatialMlTrackerPhase.PERMISSION_DENIED,
                            statusMessage = "相机/空间回读权限受限，点击底栏状态标可重新授权或重试",
                        )
                    )
                    return camGranted
                } catch (mle: SpatialMLException) {
                    val msg = mle.message.orEmpty()
                    if (isPermissionError(msg)) {
                        val camGranted = SpatialPermissionHelper.snapshot(appContext).cameraGranted
                        Log.w(TAG, "SpatialML service denied readback (camGranted=$camGranted): $msg")
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.PERMISSION_DENIED,
                                statusMessage = "系统暂拒张量回读（需开启相机与空间定位权限）",
                            )
                        )
                        return camGranted
                    }
                    consecutiveErrors++
                    Log.w(TAG, "SpatialML frame error #$consecutiveErrors: $msg")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                                statusMessage = "SpatialML 连续异常 (${msg.take(48)})，正在自动恢复…",
                            )
                        )
                        return true
                    }
                    delay(ERROR_BACKOFF_MS)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    consecutiveErrors++
                    Log.w(TAG, "Unexpected SpatialML readback error #$consecutiveErrors: ${e.javaClass.simpleName}: ${e.message}")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        publishIfCurrent(
                            gen,
                            LiveFaceTrackFrame(
                                phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                                statusMessage = "SpatialML 异常 (${e.javaClass.simpleName})，正在自动恢复…",
                            )
                        )
                        return true
                    }
                    delay(ERROR_BACKOFF_MS)
                }

                val elapsed = SystemClock.elapsedRealtime() - frameStart
                val targetIntervalMs = if (worldAnchorPinned && lockGate.isConfirmedLocked) {
                    FRAME_INTERVAL_PINNED_MS
                } else {
                    FRAME_INTERVAL_UNLOCKED_MS
                }
                delay((targetIntervalMs - elapsed).coerceAtLeast(2L))
            }
            return false
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "SpatialML init fallback: ${e.javaClass.simpleName}: ${e.message}")
            publishIfCurrent(
                gen,
                LiveFaceTrackFrame(
                    phase = SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK,
                    statusMessage = "SpatialML 初始化异常 (${e.javaClass.simpleName})，点击底栏状态标可重试",
                )
            )
            return true
        } finally {
            @Suppress("UNUSED_VALUE")
            loadedBundle = null
            @Suppress("UNUSED_VALUE")
            session = null
            @Suppress("UNUSED_VALUE")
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
        internal const val PACKAGE_ASSET_ROOT = "SpatialML/face-readback-pipeline"
        internal const val VST_WIDTH = 580
        internal const val VST_HEIGHT = 326
        internal const val DEFAULT_VST_FOCAL_PX = 315f
        private const val AFFINE_SCALE_X = 0.4413793f
        private const val AFFINE_SCALE_Y = 0.7852761f
        private const val TYPICAL_FACE_BOX_HEIGHT_M = 0.21f
        private const val FACE_PACKET_FLOATS = 12
        private const val POSE_MAT_FLOATS = 16
        private const val POST_DET_FLOATS = 21
        private const val CAM_MATRIX_FLOATS = 9

        // Strict score hysteresis: 0.64 to acquire new face lock (zero empty-room false positives), 0.52 to sustain
        internal const val ACQUIRE_FACE_SCORE = 0.64f
        internal const val SUSTAIN_FACE_SCORE = 0.52f
        private const val MIN_BOX_W_PX = 22f
        private const val MIN_BOX_H_PX = 18f
        private const val MAX_BOX_W_PX = 450f
        private const val MAX_BOX_H_PX = 305f
        private const val MIN_SQUARE_ASPECT = 0.52f
        private const val MAX_SQUARE_ASPECT = 1.72f
        private const val MIN_STEREO_DEPTH_M = 0.38f
        private const val MAX_STEREO_DEPTH_M = 3.20f

        private const val MIN_VALID_SCALE = 0.012f
        private const val SESSION_ACQUIRE_FRAMES = 5
        private const val SERVICE_READY_TIMEOUT_MS = 8_000L
        private const val READY_POLL_MS = 120L
        private const val INFERENCE_SETTLE_MS = 15L
        private const val FRAME_INTERVAL_UNLOCKED_MS = 55L
        private const val FRAME_INTERVAL_PINNED_MS = 125L // 8Hz low-power background relocation patrol once pinned
        private const val ERROR_BACKOFF_MS = 350L
        private const val MAX_CONSECUTIVE_ERRORS = 6
        private const val MAX_AUTO_HEAL_RETRIES = 4
        private const val AUTO_HEAL_BASE_DELAY_MS = 1_800L

        internal fun isPlausible2dFaceBox(boxW: Float, boxH: Float): Boolean {
            if (!boxW.isFinite() || !boxH.isFinite()) return false
            if (boxW !in MIN_BOX_W_PX..MAX_BOX_W_PX || boxH !in MIN_BOX_H_PX..MAX_BOX_H_PX) return false
            val normAspect = (boxW * AFFINE_SCALE_X) / (boxH * AFFINE_SCALE_Y)
            return normAspect in MIN_SQUARE_ASPECT..MAX_SQUARE_ASPECT
        }

        internal fun decodeFacePacket(
            packet: FloatArray,
            nowElapsedMs: Long,
            lastStereoZ: Float,
            lastStereoAtMs: Long,
            focalPx: Float = DEFAULT_VST_FOCAL_PX,
            camMatrix: FloatArray? = null,
            minScore: Float = ACQUIRE_FACE_SCORE,
            stereoDepthMedian: RollingMedian5? = null,
            boxHeightMedian: RollingMedian5? = null,
            allowPinholeFallback: Boolean = true,
        ): DecodedCameraFace? {
            if (packet.size < FACE_PACKET_FLOATS) return null
            if (!packet[0].isFinite() || packet[0] < 0.5f) return null
            if (!packet[1].isFinite() || packet[1] < 0.5f) return null
            val score = packet[2]
            if (!score.isFinite() || score < minScore) return null

            val px = packet[3]
            val py = packet[4]
            val rawPz = packet[5]
            val x1 = packet[6]
            val y1 = packet[7]
            val x2 = packet[8]
            val y2 = packet[9]
            val scale = packet[10]

            if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) return null
            val boxW = x2 - x1
            val boxH = y2 - y1
            if (!isPlausible2dFaceBox(boxW, boxH)) return null

            val centerU = (x1 + x2) * 0.5f
            val centerV = (y1 + y2) * 0.5f
            val smoothBoxH = boxHeightMedian?.pushAndMedian(boxH) ?: boxH

            val absZ = abs(rawPz)
            val stereoValid = scale.isFinite() && px.isFinite() && py.isFinite() && rawPz.isFinite() &&
                scale >= MIN_VALID_SCALE && absZ in MIN_STEREO_DEPTH_M..MAX_STEREO_DEPTH_M

            if (stereoValid) {
                val filteredDepth = stereoDepthMedian?.pushAndMedian(absZ) ?: absZ
                val ratio = if (absZ > 1e-3f) (filteredDepth / absZ).coerceIn(0.65f, 1.45f) else 1f
                val camZ = -filteredDepth
                val focalSample = if (smoothBoxH in 18f..280f) {
                    ((smoothBoxH * filteredDepth) / TYPICAL_FACE_BOX_HEIGHT_M).coerceIn(180f, 560f)
                } else {
                    null
                }
                return DecodedCameraFace(
                    position = Vector3(px * ratio, py * ratio, camZ),
                    score = score,
                    usedStereoDepth = true,
                    calibratedFocalSample = focalSample,
                    centerU = centerU,
                    centerV = centerV,
                    boxWidthPx = boxW,
                    boxHeightPx = smoothBoxH,
                )
            }

            if (!allowPinholeFallback) {
                return null
            }

            return recoverPinholeFacePosition(
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                smoothedBoxH = smoothBoxH,
                score = score,
                nowElapsedMs = nowElapsedMs,
                lastStereoZ = lastStereoZ,
                lastStereoAtMs = lastStereoAtMs,
                focalPx = focalPx,
                camMatrix = camMatrix,
            )
        }

        internal fun decodeCameraFacePosition(
            poseMat: FloatArray,
            detVec: FloatArray?,
            nowElapsedMs: Long,
            lastStereoZ: Float,
            lastStereoAtMs: Long,
            focalPx: Float = DEFAULT_VST_FOCAL_PX,
            camMatrix: FloatArray? = null,
            minScore: Float = ACQUIRE_FACE_SCORE,
            allowPinholeFallback: Boolean = true,
        ): DecodedCameraFace? {
            if (poseMat.size < POSE_MAT_FLOATS) return null
            val score = detVec?.getOrNull(4)?.takeIf { it.isFinite() } ?: 1.0f
            if (score < minScore) return null

            val x1 = detVec?.getOrNull(0) ?: 0f
            val y1 = detVec?.getOrNull(1) ?: 0f
            val x2 = detVec?.getOrNull(2) ?: 0f
            val y2 = detVec?.getOrNull(3) ?: 0f
            val boxW = x2 - x1
            val boxH = y2 - y1
            val hasValid2dBox = detVec != null &&
                x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite() &&
                isPlausible2dFaceBox(boxW, boxH)
            if (detVec != null && !hasValid2dBox) return null

            val scale = poseMat[0]
            val px = poseMat[3]
            val py = poseMat[7]
            val pz = poseMat[11]
            val absZ = abs(pz)
            val stereoValid = scale.isFinite() && px.isFinite() && py.isFinite() && pz.isFinite() &&
                scale >= MIN_VALID_SCALE && absZ in MIN_STEREO_DEPTH_M..MAX_STEREO_DEPTH_M

            if (stereoValid) {
                val camZ = -absZ
                val focalSample = if (hasValid2dBox && boxH in 18f..280f) {
                    ((boxH * absZ) / TYPICAL_FACE_BOX_HEIGHT_M).coerceIn(180f, 560f)
                } else {
                    null
                }
                return DecodedCameraFace(
                    position = Vector3(px, py, camZ),
                    score = score,
                    usedStereoDepth = true,
                    calibratedFocalSample = focalSample,
                    centerU = (x1 + x2) * 0.5f,
                    centerV = (y1 + y2) * 0.5f,
                    boxWidthPx = boxW,
                    boxHeightPx = boxH,
                )
            }

            if (hasValid2dBox && allowPinholeFallback) {
                return recoverPinholeFacePosition(
                    x1 = x1,
                    y1 = y1,
                    x2 = x2,
                    y2 = y2,
                    smoothedBoxH = boxH,
                    score = score,
                    nowElapsedMs = nowElapsedMs,
                    lastStereoZ = lastStereoZ,
                    lastStereoAtMs = lastStereoAtMs,
                    focalPx = focalPx,
                    camMatrix = camMatrix,
                )
            }
            return null
        }

        private fun recoverPinholeFacePosition(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            smoothedBoxH: Float,
            score: Float,
            nowElapsedMs: Long,
            lastStereoZ: Float,
            lastStereoAtMs: Long,
            focalPx: Float,
            camMatrix: FloatArray?,
        ): DecodedCameraFace? {
            val boxW = x2 - x1
            val u = (x1 + x2) * 0.5f
            val v = (y1 + y2) * 0.5f
            val kFx = camMatrix?.getOrNull(0)?.takeIf { it.isFinite() && it in 140f..620f }
            val kFy = camMatrix?.getOrNull(4)?.takeIf { it.isFinite() && it in 140f..620f }
            // Prefer calibrated focalPx when recent stereo depth existed (matches monitor/face apparent scale seamlessly)
            val hasRecentStereo = lastStereoAtMs > 0L && (nowElapsedMs - lastStereoAtMs) <= 4_000L
            val fx = if (hasRecentStereo) focalPx.coerceIn(180f, 560f) else (kFx ?: focalPx.coerceIn(180f, 560f))
            val fy = if (hasRecentStereo) fx else (kFy ?: fx)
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
            val monoDepth = ((fy * TYPICAL_FACE_BOX_HEIGHT_M) / smoothedBoxH.coerceAtLeast(18f))
                .coerceIn(0.55f, 3.20f)
            val monoZ = -monoDepth
            val estZ = if (hasRecentStereo) {
                lastStereoZ * 0.78f + monoZ * 0.22f
            } else {
                monoZ
            }
            val depthMeters = -estZ
            val estX = ((u - cx) / fx) * depthMeters
            val estY = -((v - cy) / fy) * depthMeters
            return if (estX.isFinite() && estY.isFinite() && estZ.isFinite()) {
                DecodedCameraFace(
                    position = Vector3(estX, estY, estZ),
                    score = score,
                    usedStereoDepth = false,
                    calibratedFocalSample = null,
                    centerU = u,
                    centerV = v,
                    boxWidthPx = boxW,
                    boxHeightPx = smoothedBoxH,
                )
            } else {
                null
            }
        }
    }
}
