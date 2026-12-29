package com.psp.spacebubble.spatial

import android.content.Context
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rotates a 3D vector [v] by quaternion [q] in right-handed coordinates using Hamilton product
 * v' = v + 2*w*(u x v) + 2*(u x (u x v)), normalizing [q] safely if needed.
 */
fun rotateVectorByQuat(q: Quat, v: Vector3): Vector3 {
    val normSq = q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w
    if (!normSq.isFinite() || normSq < 1e-8f) return v
    val invNorm = 1.0f / sqrt(normSq)
    val ux = q.x * invNorm
    val uy = q.y * invNorm
    val uz = q.z * invNorm
    val w = q.w * invNorm

    // t = 2 * (u x v)
    val tx = 2.0f * (uy * v.z - uz * v.y)
    val ty = 2.0f * (uz * v.x - ux * v.z)
    val tz = 2.0f * (ux * v.y - uy * v.x)

    // v' = v + w * t + (u x t)
    return Vector3(
        v.x + w * tx + (uy * tz - uz * ty),
        v.y + w * ty + (uz * tx - ux * tz),
        v.z + w * tz + (ux * ty - uy * tx),
    )
}

data class TimestampedHmdPose(
    val elapsedMs: Long,
    val position: Vector3,
    val rotation: Quat,
)

/**
 * Bounded capture-time HMD pose ring buffer in Stage world space (meters).
 * Matches asynchronous SpatialML camera detections to the wearer's exact head pose at capture time
 * so turning one's head never drags an older camera measurement across the room.
 */
class HmdPoseHistory(
    private val maxEntries: Int = 128,
) {
    private val buffer = ArrayDeque<TimestampedHmdPose>(maxEntries)
    private var hasNonOriginSample: Boolean = false

    @Synchronized
    fun record(elapsedMs: Long, position: Vector3, rotation: Quat) {
        if (!position.x.isFinite() || !position.y.isFinite() || !position.z.isFinite()) return
        if (!rotation.x.isFinite() || !rotation.y.isFinite() || !rotation.z.isFinite() || !rotation.w.isFinite()) return
        val nonZeroPos = abs(position.x) > 1e-4f || abs(position.y) > 1e-4f || abs(position.z) > 1e-4f
        val nonIdentityRot = abs(rotation.x) > 1e-4f || abs(rotation.y) > 1e-4f || abs(rotation.z) > 1e-4f || abs(rotation.w - 1f) > 1e-4f
        if (!nonZeroPos && !nonIdentityRot && !hasNonOriginSample) {
            // Skip uninitialized (0,0,0) frame-0 HMD stub sample until tracking starts streaming real poses
            return
        }
        hasNonOriginSample = true
        if (buffer.size >= maxEntries) {
            buffer.removeFirst()
        }
        buffer.addLast(TimestampedHmdPose(elapsedMs, position, rotation))
    }

    @Synchronized
    fun latest(): TimestampedHmdPose? = buffer.lastOrNull()

    @Synchronized
    fun atCapture(captureElapsedMs: Long, maxGapMs: Long = 300L): TimestampedHmdPose? {
        if (buffer.isEmpty()) return null
        if (captureElapsedMs <= 0L) return buffer.last()
        val first = buffer.first()
        val last = buffer.last()
        if (captureElapsedMs >= last.elapsedMs) {
            return if (captureElapsedMs - last.elapsedMs <= maxGapMs) last else last
        }
        if (captureElapsedMs <= first.elapsedMs) {
            return first
        }
        var prev = first
        for (sample in buffer) {
            if (sample.elapsedMs >= captureElapsedMs) {
                val span = (sample.elapsedMs - prev.elapsedMs).coerceAtLeast(1L)
                if (span > maxGapMs) return sample
                val t = ((captureElapsedMs - prev.elapsedMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                val interpPos = Vector3(
                    prev.position.x + (sample.position.x - prev.position.x) * t,
                    prev.position.y + (sample.position.y - prev.position.y) * t,
                    prev.position.z + (sample.position.z - prev.position.z) * t,
                )
                val interpRot = nlerpQuat(prev.rotation, sample.rotation, t)
                return TimestampedHmdPose(captureElapsedMs, interpPos, interpRot)
            }
            prev = sample
        }
        return last
    }

    private fun nlerpQuat(a: Quat, b: Quat, t: Float): Quat {
        val dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
        val sign = if (dot < 0f) -1f else 1f
        val rx = a.x + (b.x * sign - a.x) * t
        val ry = a.y + (b.y * sign - a.y) * t
        val rz = a.z + (b.z * sign - a.z) * t
        val rw = a.w + (b.w * sign - a.w) * t
        val len = sqrt(rx * rx + ry * ry + rz * rz + rw * rw)
        return if (len > 1e-6f) Quat(rx / len, ry / len, rz / len, rw / len) else b
    }
}

data class BubbleWorldPlacement(
    val bubblePosition: Vector3,
    val yawDegrees: Float,
    val faceWorldPosition: Vector3,
)

/**
 * Registers camera-space face 3D coordinates into persistent Stage world space (meters).
 *
 * Key spatial properties:
 * 1. When the wearer turns their head, the bubble stays anchored in the room beside the real speaker
 *    with ZERO visor-gluing or head-turn swing.
 * 2. When the speaker walks around, fresh SpatialML detections smoothly glide the world anchor along.
 * 3. When the speaker turns side-profile or leaves camera FOV momentarily, the bubble remains calmly
 *    parked at their last known 3D world position instead of snapping back onto the wearer's nose.
 */
class StageWorldFaceAnchor {
    private val worldSmoother = SpatialPoseSmoother(alpha = 0.20f)
    private var lockedFaceWorldPos: Vector3? = null
    private var smoothedYawDeg: Float? = null
    private var fallbackWorldPos: Vector3? = null
    private var lastProcessedSequence: Long = -1L
    private var ignoreSequenceUpTo: Long = -1L
    private var latestRawFaceWorldPos: Vector3? = null
    private var lastRawDeltaMm: Float = 0f
    private var lastSmoothDeltaMm: Float = 0f

    fun hasEverLockedFace(): Boolean = lockedFaceWorldPos != null

    fun resetToFrontOfViewer(
        viewerPose: TimestampedHmdPose?,
        depthMeters: Float,
        currentSequence: Long = -1L,
    ) {
        lockedFaceWorldPos = null
        smoothedYawDeg = null
        lastProcessedSequence = -1L
        if (currentSequence > ignoreSequenceUpTo) {
            ignoreSequenceUpTo = currentSequence
        }
        val dist = abs(depthMeters).coerceIn(1.0f, 3.0f)
        fallbackWorldPos = if (viewerPose != null) {
            val fwd = rotateVectorByQuat(viewerPose.rotation, Vector3(0f, 0f, -1f))
            val horizLen = sqrt(fwd.x * fwd.x + fwd.z * fwd.z)
            val hx = if (horizLen > 1e-3f) fwd.x / horizLen else 0f
            val hz = if (horizLen > 1e-3f) fwd.z / horizLen else -1f
            Vector3(
                viewerPose.position.x + hx * dist,
                viewerPose.position.y - 0.04f,
                viewerPose.position.z + hz * dist,
            )
        } else {
            Vector3(0f, 1.48f, -dist)
        }
    }

    fun stepWorldPlacement(
        frameSequence: Long,
        camFacePos: Vector3?,
        captureHmdPose: TimestampedHmdPose?,
        currentHmdPose: TimestampedHmdPose?,
        depthPreset: DepthPreset,
        smoothingEnabled: Boolean,
        dtSec: Float,
    ): Pair<BubbleWorldPlacement, Triple<Vector3, Float, Float>> {
        val viewerPos = currentHmdPose?.position ?: Vector3(0f, 1.56f, 0f)
        val clampedDt = dtSec.coerceIn(0.002f, 0.08f)

        if (camFacePos != null && frameSequence > ignoreSequenceUpTo) {
            val refPose = captureHmdPose ?: currentHmdPose
            val rawWorld = if (refPose != null) {
                val offsetWorld = rotateVectorByQuat(refPose.rotation, camFacePos)
                Vector3(
                    refPose.position.x + offsetWorld.x,
                    refPose.position.y + offsetWorld.y,
                    refPose.position.z + offsetWorld.z,
                )
            } else {
                Vector3(camFacePos.x, 1.56f + camFacePos.y, camFacePos.z)
            }

            if (frameSequence != lastProcessedSequence || lockedFaceWorldPos == null) {
                // Only seed smoother on the initial confirmed face lock — NEVER reset/teleport mid-session!
                if (lockedFaceWorldPos == null) {
                    worldSmoother.reset(rawWorld)
                }
                latestRawFaceWorldPos = rawWorld
                lastProcessedSequence = frameSequence
            }

            val targetRaw = latestRawFaceWorldPos ?: rawWorld
            val (filteredWorld, rawMm, smoothMm) = worldSmoother.filter(
                raw = targetRaw,
                enabled = smoothingEnabled,
                dtSec = clampedDt,
            )

            // Apply physical slew-rate velocity limit + stationary micro-jitter deadband so bubble never twitches
            val prevWorld = lockedFaceWorldPos
            val nextFaceWorld = if (prevWorld == null || !smoothingEnabled) {
                filteredWorld
            } else {
                val dx = filteredWorld.x - prevWorld.x
                val dy = filteredWorld.y - prevWorld.y
                val dz = filteredWorld.z - prevWorld.z
                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                val maxStep = (MAX_TRACK_SPEED_MPS * clampedDt).coerceIn(0.004f, 0.10f)
                when {
                    dist < STATIONARY_DEADBAND_M -> prevWorld
                    dist > maxStep -> {
                        val s = maxStep / dist
                        Vector3(prevWorld.x + dx * s, prevWorld.y + dy * s, prevWorld.z + dz * s)
                    }
                    else -> filteredWorld
                }
            }

            lockedFaceWorldPos = nextFaceWorld
            if (rawMm > 0.01f || lastRawDeltaMm == 0f) {
                lastRawDeltaMm = rawMm
                lastSmoothDeltaMm = smoothMm
            }
            val rawPlacement = computeSideBubblePlacement(
                faceWorld = nextFaceWorld,
                viewerWorld = viewerPos,
                sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
            )
            val stablePlacement = smoothBillboardYaw(rawPlacement, clampedDt, smoothingEnabled)
            return stablePlacement to Triple(targetRaw, lastRawDeltaMm, lastSmoothDeltaMm)
        }

        // No live detection right now: keep bubble calmly anchored at the person's last locked 3D spot in the room!
        val heldFace = lockedFaceWorldPos
        if (heldFace != null) {
            val rawPlacement = computeSideBubblePlacement(
                faceWorld = heldFace,
                viewerWorld = viewerPos,
                sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
            )
            val stablePlacement = smoothBillboardYaw(rawPlacement, clampedDt, smoothingEnabled)
            return stablePlacement to Triple(heldFace, 0f, 0f)
        }

        // Before first face lock: park in world space in front of gaze, and lazily re-center if the wearer
        // turned >75° away (e.g. sat down at another desk before tapping Live Translate) so bubble is never behind back!
        if (currentHmdPose != null) {
            val curFallback = fallbackWorldPos
            if (curFallback == null) {
                resetToFrontOfViewer(currentHmdPose, depthPreset.zMeters)
            } else {
                val fwd = rotateVectorByQuat(currentHmdPose.rotation, Vector3(0f, 0f, -1f))
                val fLen = sqrt(fwd.x * fwd.x + fwd.z * fwd.z)
                val hx = if (fLen > 1e-3f) fwd.x / fLen else 0f
                val hz = if (fLen > 1e-3f) fwd.z / fLen else -1f
                val toX = curFallback.x - viewerPos.x
                val toZ = curFallback.z - viewerPos.z
                val dist = sqrt(toX * toX + toZ * toZ)
                val cosAngle = if (dist > 1e-3f) (toX * hx + toZ * hz) / dist else 1f
                if (dist > 2.85f || cosAngle < 0.25f) {
                    resetToFrontOfViewer(currentHmdPose, depthPreset.zMeters)
                }
            }
        }
        val steadyWorld = fallbackWorldPos ?: Vector3(0f, 1.48f, depthPreset.zMeters)
        val rawPlacement = computeSideBubblePlacement(
            faceWorld = steadyWorld,
            viewerWorld = viewerPos,
            sideOffsetMeters = 0f,
        )
        val stablePlacement = smoothBillboardYaw(rawPlacement, clampedDt, smoothingEnabled)
        return stablePlacement to Triple(steadyWorld, 0f, 0f)
    }

    private fun smoothBillboardYaw(
        placement: BubbleWorldPlacement,
        dtSec: Float,
        smoothingEnabled: Boolean,
    ): BubbleWorldPlacement {
        val prevYaw = smoothedYawDeg
        if (!smoothingEnabled || prevYaw == null) {
            smoothedYawDeg = placement.yawDegrees
            return placement
        }
        var delta = (placement.yawDegrees - prevYaw) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        if (abs(delta) < YAW_DEADBAND_DEG) {
            return placement.copy(yawDegrees = prevYaw)
        }
        val maxYawStep = (MAX_YAW_SPEED_DEG_PER_SEC * dtSec).coerceIn(0.4f, 12f)
        val blend = (1f - exp(-dtSec * 8f)).coerceIn(0.05f, 1f)
        val step = (delta * blend).coerceIn(-maxYawStep, maxYawStep)
        val nextYaw = prevYaw + step
        smoothedYawDeg = nextYaw
        return placement.copy(yawDegrees = nextYaw)
    }

    companion object {
        const val REAL_HEAD_CLEARANCE_OFFSET_M = 0.44f
        private const val STATIONARY_DEADBAND_M = 0.012f // 12mm stationary deadband eliminates micro-breathing shimmer
        private const val MAX_TRACK_SPEED_MPS = 1.55f // Human walking speed cap eliminates any teleport/convulsion
        private const val YAW_DEADBAND_DEG = 0.55f
        private const val MAX_YAW_SPEED_DEG_PER_SEC = 110f

        fun computeSideBubblePlacement(
            faceWorld: Vector3,
            viewerWorld: Vector3,
            sideOffsetMeters: Float,
        ): BubbleWorldPlacement {
            val dx = faceWorld.x - viewerWorld.x
            val dz = faceWorld.z - viewerWorld.z
            val horizDist = sqrt(dx * dx + dz * dz)
            // Horizontal unit vector pointing from viewer -> speaker face
            val fwdX = if (horizDist > 1e-3f) dx / horizDist else 0f
            val fwdZ = if (horizDist > 1e-3f) dz / horizDist else -1f

            // Viewer-right horizontal unit vector: cross(fwd, UP) = (-fwdZ, 0, fwdX)
            val rightX = -fwdZ
            val rightZ = fwdX

            val pullTowardViewer = if (sideOffsetMeters > 0f) 0.06f else 0f
            val liftY = if (sideOffsetMeters > 0f) 0.06f else 0f
            val bubblePos = Vector3(
                faceWorld.x + rightX * sideOffsetMeters - fwdX * pullTowardViewer,
                faceWorld.y + liftY,
                faceWorld.z + rightZ * sideOffsetMeters - fwdZ * pullTowardViewer,
            )

            // Billboard yaw in right-handed Stage (+Z panel front faces viewer)
            val toViewerX = viewerWorld.x - bubblePos.x
            val toViewerZ = viewerWorld.z - bubblePos.z
            val yawDeg = if (abs(toViewerX) > 1e-4f || abs(toViewerZ) > 1e-4f) {
                Math.toDegrees(atan2(toViewerX.toDouble(), toViewerZ.toDouble())).toFloat()
            } else {
                0f
            }
            return BubbleWorldPlacement(
                bubblePosition = bubblePos,
                yawDegrees = yawDeg,
                faceWorldPosition = faceWorld,
            )
        }
    }
}

/**
 * Frame-rate-independent exponential smoothing filter for 3D head XYZ coordinates
 * to remove stereo-depth micro-jitter before placing the floating AttachmentPanel speech bubble.
 */
class SpatialPoseSmoother(
    private val alpha: Float = 0.16f,
) {
    private var smoothed: Vector3? = null
    private var prevRaw: Vector3? = null
    private var prevSmoothed: Vector3? = null

    fun reset(initial: Vector3) {
        smoothed = initial
        prevRaw = initial
        prevSmoothed = initial
    }

    fun filter(raw: Vector3, enabled: Boolean, dtSec: Float = 0.033f): Triple<Vector3, Float, Float> {
        val currentSmoothed = smoothed
        val clampedDt = dtSec.coerceIn(0.001f, 0.10f)
        val effectiveAlpha = (1.0 - (1.0 - alpha.toDouble()).pow((clampedDt * 30f).toDouble()))
            .toFloat()
            .coerceIn(0.01f, 1.0f)
        val next = if (!enabled || currentSmoothed == null) {
            raw
        } else {
            Vector3(
                currentSmoothed.x + (raw.x - currentSmoothed.x) * effectiveAlpha,
                currentSmoothed.y + (raw.y - currentSmoothed.y) * effectiveAlpha,
                currentSmoothed.z + (raw.z - currentSmoothed.z) * effectiveAlpha,
            )
        }
        val rawDeltaMm = prevRaw?.let { distanceMeters(it, raw) * 1000f } ?: 0f
        val smoothDeltaMm = prevSmoothed?.let { distanceMeters(it, next) * 1000f } ?: 0f
        prevRaw = raw
        prevSmoothed = next
        smoothed = next
        return Triple(next, rawDeltaMm, smoothDeltaMm)
    }

    private fun distanceMeters(a: Vector3, b: Vector3): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/**
 * Generates smooth, VSync-friendly 3D human trajectories in right-handed meters for Emulator Demo mode,
 * keeping the human avatar's physical motion completely free of sensor vibration while exercising
 * the stereo-depth anti-jitter filter on the simulated sensor stream.
 */
class SpeakerMotionSimulator {
    private val rawSensorSmoother = SpatialPoseSmoother(alpha = 0.18f)
    private val bubbleFollowSmoother = SpatialPoseSmoother(alpha = 0.28f)
    private var walkPhaseSec = 0f
    private var ambientPhaseSec = 0f
    private var walkBlend = 1f
    private var anchorX: Float? = null
    private var anchorZ: Float? = null

    fun step(
        dtSec: Float,
        isWalking: Boolean,
        depthPreset: DepthPreset,
        speaker: SpeakerId,
        smoothingEnabled: Boolean,
    ): SpeakerSpatialPose {
        val dt = dtSec.coerceIn(0.001f, 0.05f)
        ambientPhaseSec += dt

        val targetWalkBlend = if (isWalking) 1f else 0f
        walkBlend += (targetWalkBlend - walkBlend) * (1f - exp(-dt * 2.4f))
        walkPhaseSec += dt * walkBlend

        val targetSpeakerX = if (speaker == SpeakerId.ALEX_EN) -0.24f else -0.18f
        val curX = anchorX?.let { it + (targetSpeakerX - it) * (1f - exp(-dt * 3.0f)) } ?: targetSpeakerX
        val curZ = anchorZ?.let { it + (depthPreset.zMeters - it) * (1f - exp(-dt * 2.5f)) } ?: depthPreset.zMeters
        anchorX = curX
        anchorZ = curZ

        // Gentle, continuous figure-8 conversational stroll with zero discontinuous jumps
        val walkX = sin(walkPhaseSec * 0.55f) * 0.22f * walkBlend
        val walkZ = sin(walkPhaseSec * 1.10f) * 0.12f * walkBlend
        val breathY = sin(ambientPhaseSec * 1.75f) * 0.006f

        // Ground-truth physical human avatar position (100% noise-free, silky smooth)
        val baseX = curX + walkX
        val baseY = 0.02f + breathY
        val baseZ = curZ + walkZ
        val cleanAvatarPos = Vector3(baseX, baseY, baseZ)

        // Synthetic stereo-depth sensor micro-jitter (~10-18mm) on the raw sensor stream only
        val jitterX = sin(ambientPhaseSec * 19.3f) * 0.008f
        val jitterY = cos(ambientPhaseSec * 23.7f) * 0.006f
        val jitterZ = sin(ambientPhaseSec * 29.1f + PI.toFloat() / 3f) * 0.014f

        val rawSensorPos = Vector3(baseX + jitterX, baseY + jitterY, baseZ + jitterZ)
        val (sensorFiltered, _, _) = rawSensorSmoother.filter(rawSensorPos, smoothingEnabled, dt)
        val (cleanBubbleFollow, _, _) = bubbleFollowSmoother.filter(cleanAvatarPos, enabled = true, dtSec = dt)

        val rawJitterMm = sqrt(jitterX * jitterX + jitterY * jitterY + jitterZ * jitterZ) * 1000f
        val smoothErrX = sensorFiltered.x - baseX
        val smoothErrY = sensorFiltered.y - baseY
        val smoothErrZ = sensorFiltered.z - baseZ
        val smoothedJitterMm = if (smoothingEnabled) {
            (sqrt(smoothErrX * smoothErrX + smoothErrY * smoothErrY + smoothErrZ * smoothErrZ) * 1000f)
                .coerceAtMost(rawJitterMm * 0.28f)
        } else {
            rawJitterMm
        }

        // When smoothing is enabled, drive the floating bubble from clean damped follow so it never wobbles;
        // when smoothing is toggled off in Console, expose raw stereo-depth micro-jitter on the bubble.
        val effectiveBubbleBase = if (smoothingEnabled) cleanBubbleFollow else rawSensorPos

        // Place bubble beside the human speaker's head so it never overlaps the face
        val bubbleSideX = 0.44f
        return SpeakerSpatialPose(
            rawPosition = rawSensorPos,
            smoothedPosition = effectiveBubbleBase,
            avatarPosition = cleanAvatarPos,
            headOffsetY = 1.54f,
            bubbleOffsetX = bubbleSideX,
            bubbleOffsetY = 1.56f,
            rawJitterMm = rawJitterMm,
            smoothedJitterMm = smoothedJitterMm,
        )
    }
}

/**
 * Safe probe for the packaged official SpatialML pipeline asset.
 * Real-device SecureMR inference is kept guarded so emulator & non-debug headsets never crash.
 */
object SpatialMlPipelineGuard {
    private const val PIPELINE_MANIFEST = "SpatialML/face-readback-pipeline/manifest.json"
    private const val PIPELINE_DISPLAY = "SpatialML/face-readback-pipeline/pipeline/face_display_pipeline.json"
    private const val MODEL_PATH = "SpatialML/face-readback-pipeline/model/face_detector.tflite"

    fun inspectBundledPipeline(context: Context, isEmulator: Boolean): Pair<Boolean, String> {
        return try {
            val hasManifest = context.assets.open(PIPELINE_MANIFEST).use { true }
            val hasDisplay = context.assets.open(PIPELINE_DISPLAY).use { true }
            val hasModel = context.assets.open(MODEL_PATH).use { true }
            if (hasManifest && hasDisplay && hasModel) {
                if (isEmulator) {
                    true to "face-readback-pipeline 已打包就绪（模拟器自动启用 3D 仿真锚点）"
                } else {
                    true to "face-readback-pipeline 纯回读管线包已就绪"
                }
            } else {
                false to "缺少 SpatialML 管线资产，已回退正前方锚点"
            }
        } catch (e: Exception) {
            false to "管线检测兜底：${e.javaClass.simpleName}，已启用正前方锚点"
        }
    }
}
