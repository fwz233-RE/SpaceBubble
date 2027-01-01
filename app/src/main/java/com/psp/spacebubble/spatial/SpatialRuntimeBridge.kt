package com.psp.spacebubble.spatial

import android.content.Context
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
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

    /**
     * Returns true only when the wearer's headset has remained rotationally and translationally steady
     * across the past [windowMs] (default 260ms: <= 3.6 deg excursion and <= 4.5cm translation).
     * Rejects asynchronous SpatialML camera observations captured during or immediately after head turns,
     * preventing VST camera-to-HMD extrinsic tilt and pipeline latency from dragging the world anchor.
     */
    @Synchronized
    fun isHeadSteady(
        nowElapsedMs: Long = -1L,
        windowMs: Long = HMD_STEADY_WINDOW_MS,
        maxAngleDeg: Float = HMD_STEADY_MAX_ANGLE_DEG,
        maxShiftMeters: Float = HMD_STEADY_MAX_SHIFT_M,
    ): Boolean {
        if (buffer.size < 2) return true
        val first = buffer.first()
        val ref = buffer.last()
        val effectiveNow = if (nowElapsedMs > 0L) nowElapsedMs else ref.elapsedMs
        val recordedSpanMs = (effectiveNow - first.elapsedMs).coerceAtLeast(1L)
        // Scale excursion bounds proportionally during the first <260ms of startup so fast head turns
        // on frame 2-5 cannot slip under a full-window 3.6 deg budget.
        val windowScale = (recordedSpanMs.toFloat() / windowMs.toFloat()).coerceIn(0.15f, 1.0f)
        val scaledMaxAngle = maxAngleDeg * windowScale
        val scaledMaxShift = maxShiftMeters * windowScale
        val windowStart = effectiveNow - windowMs
        val boundaryPose = atCapture(windowStart, maxGapMs = 1_200L)
        if (boundaryPose != null) {
            if (quatAngleDegrees(boundaryPose.rotation, ref.rotation) > scaledMaxAngle) return false
            if (distance3d(boundaryPose.position, ref.position) > scaledMaxShift) return false
        }
        for (sample in buffer) {
            if (sample.elapsedMs >= windowStart) {
                if (quatAngleDegrees(sample.rotation, ref.rotation) > scaledMaxAngle) return false
                if (distance3d(sample.position, ref.position) > scaledMaxShift) return false
            }
        }
        return true
    }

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

    companion object {
        const val HMD_STEADY_WINDOW_MS = 260L
        const val HMD_STEADY_MAX_ANGLE_DEG = 3.6f
        const val HMD_STEADY_MAX_SHIFT_M = 0.045f

        fun quatAngleDegrees(a: Quat, b: Quat): Float {
            val normSqA = a.x * a.x + a.y * a.y + a.z * a.z + a.w * a.w
            val normSqB = b.x * b.x + b.y * b.y + b.z * b.z + b.w * b.w
            if (!normSqA.isFinite() || !normSqB.isFinite() || normSqA < 1e-8f || normSqB < 1e-8f) {
                return 0f
            }
            val dot = abs((a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w) / sqrt(normSqA * normSqB))
                .coerceIn(0f, 1f)
            return Math.toDegrees(2.0 * acos(dot.toDouble())).toFloat()
        }

        internal fun distance3d(a: Vector3, b: Vector3): Float {
            val dx = a.x - b.x
            val dy = a.y - b.y
            val dz = a.z - b.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}

data class BubbleWorldPlacement(
    val bubblePosition: Vector3,
    val yawDegrees: Float,
    val faceWorldPosition: Vector3,
)

/**
 * First-principles "Anchor & Latch" Stage world-space face pin (meters).
 *
 * Instead of continuously driving a reading panel with noisy 580x326 stereo detections every 50ms:
 * 1. ACQUIRE -> PIN: Once confirmed while the wearer's HMD is steady, the speaker's 3D world anchor
 *    and the bubble's side-offset placement are latched with 0.0mm movement.
 * 2. HEAD-TURN IMMUNITY: Turning or nodding the wearer's head freezes visual updates completely;
 *    PICO's hardware 6DoF Stage keeps the bubble rock-steady in the room with zero drift or bellows.
 * 3. ASYMMETRIC LARGE-MOVE RELOCATION: Background patrol only relocates the pin when the wearer's head
 *    is steady AND the speaker moves >= 38cm laterally/vertically (or >= 60cm in verified stereo depth)
 *    and stays settled at the new spot (tight cluster < 12cm lateral spread) for >= 0.9s, gliding smoothly
 *    over 0.45s before re-latching at 0.0mm.
 */
class StageWorldFaceAnchor {
    private data class RelocationSample(
        val elapsedMs: Long,
        val worldPos: Vector3,
        val usedStereoDepth: Boolean,
    )

    private var pinnedFaceWorldPos: Vector3? = null
    private var pinnedPlacement: BubbleWorldPlacement? = null
    private var pinnedViewerRefPos: Vector3? = null

    private var glideStartPlacement: BubbleWorldPlacement? = null
    private var glideTargetPlacement: BubbleWorldPlacement? = null
    private var glideElapsedSec: Float = 0f

    private val relocationSamples = ArrayDeque<RelocationSample>(16)
    private var fallbackWorldPos: Vector3? = null
    private var smoothedYawDeg: Float? = null
    private var lastProcessedSequence: Long = -1L
    private var ignoreSequenceUpTo: Long = -1L
    private var prevRawWorldPos: Vector3? = null
    private var prevDisplayedFacePos: Vector3? = null
    private var lastRawDeltaMm: Float = 0f
    private var lastSmoothDeltaMm: Float = 0f
    private var syntheticClockMs: Long = 1_000L

    fun hasEverLockedFace(): Boolean = pinnedFaceWorldPos != null

    fun isWorldPinned(): Boolean = pinnedFaceWorldPos != null

    fun isRelocating(): Boolean = glideTargetPlacement != null

    fun resetToFrontOfViewer(
        viewerPose: TimestampedHmdPose?,
        depthMeters: Float,
        currentSequence: Long = -1L,
    ) {
        pinnedFaceWorldPos = null
        pinnedPlacement = null
        pinnedViewerRefPos = null
        glideStartPlacement = null
        glideTargetPlacement = null
        glideElapsedSec = 0f
        relocationSamples.clear()
        smoothedYawDeg = null
        prevRawWorldPos = null
        prevDisplayedFacePos = null
        lastRawDeltaMm = 0f
        lastSmoothDeltaMm = 0f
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
        usedStereoDepth: Boolean = true,
        headSteady: Boolean = true,
        nowElapsedMs: Long = -1L,
    ): Pair<BubbleWorldPlacement, Triple<Vector3, Float, Float>> {
        val viewerPos = currentHmdPose?.position ?: Vector3(0f, 1.56f, 0f)
        val clampedDt = dtSec.coerceIn(0.002f, 0.08f)
        syntheticClockMs += (clampedDt * 1000f).toLong().coerceAtLeast(1L)
        val effectiveNowMs = if (nowElapsedMs > 0L) nowElapsedMs else syntheticClockMs

        var latestRawForTelemetry: Vector3? = null
        val isFreshObservation = camFacePos != null &&
            frameSequence > ignoreSequenceUpTo &&
            frameSequence != lastProcessedSequence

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
            latestRawForTelemetry = rawWorld

            // Raw diagnostic mode (only when user explicitly turns off anti-jitter switch in Console)
            if (!smoothingEnabled) {
                if (isFreshObservation) {
                    prevRawWorldPos?.let { lastRawDeltaMm = HmdPoseHistory.distance3d(it, rawWorld) * 1000f }
                    prevRawWorldPos = rawWorld
                    lastProcessedSequence = frameSequence
                }
                val rawPlace = computeSideBubblePlacement(rawWorld, viewerPos, REAL_HEAD_CLEARANCE_OFFSET_M)
                prevDisplayedFacePos?.let { lastSmoothDeltaMm = HmdPoseHistory.distance3d(it, rawWorld) * 1000f }
                prevDisplayedFacePos = rawWorld
                pinnedFaceWorldPos = rawWorld
                pinnedPlacement = rawPlace
                pinnedViewerRefPos = viewerPos
                return rawPlace to Triple(rawWorld, lastRawDeltaMm, lastSmoothDeltaMm)
            }

            if (isFreshObservation) {
                lastProcessedSequence = frameSequence
                prevRawWorldPos?.let { lastRawDeltaMm = HmdPoseHistory.distance3d(it, rawWorld) * 1000f }
                prevRawWorldPos = rawWorld

                val currentPin = pinnedFaceWorldPos
                if (currentPin == null) {
                    // Initial lock: latch only when wearer's HMD is steady
                    if (headSteady) {
                        val initialPlacement = computeSideBubblePlacement(
                            faceWorld = rawWorld,
                            viewerWorld = viewerPos,
                            sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
                        )
                        pinnedFaceWorldPos = rawWorld
                        pinnedPlacement = initialPlacement
                        pinnedViewerRefPos = viewerPos
                        smoothedYawDeg = initialPlacement.yawDegrees
                        prevDisplayedFacePos = rawWorld
                        lastSmoothDeltaMm = 0f
                        relocationSamples.clear()
                    }
                } else if (!headSteady) {
                    // Wearer is turning/moving head: discard asynchronous visual sample so camera extrinsic
                    // angle & pipeline delay can never pull or accumulate false world displacement.
                    relocationSamples.clear()
                } else if (glideTargetPlacement == null) {
                    // Already pinned & head is steady: check asymmetric large-move deadzone
                    val (lateralDelta, alongDepthDelta) = computeViewerFrameDeltas(
                        pinnedFace = currentPin,
                        candidateFace = rawWorld,
                        viewerPos = viewerPos,
                    )
                    val exceedsDeadzone = lateralDelta >= LATERAL_RELOCATE_THRESHOLD_M ||
                        (usedStereoDepth && alongDepthDelta >= STEREO_DEPTH_RELOCATE_THRESHOLD_M)

                    if (!exceedsDeadzone) {
                        // Inside stationary deadzone (< 38cm lateral, < 60cm stereo depth): stay 100% welded!
                        relocationSamples.clear()
                    } else {
                        pushAndEvaluateRelocation(
                            sample = RelocationSample(effectiveNowMs, rawWorld, usedStereoDepth),
                            currentPin = currentPin,
                            viewerPos = viewerPos,
                        )
                    }
                }
            }
        } else if (!headSteady) {
            relocationSamples.clear()
        }

        // Active discrete relocation glide (0.45s smoothstep ease-in-out -> immediately re-latch at 0.0mm)
        val gStart = glideStartPlacement
        val gTarget = glideTargetPlacement
        if (gStart != null && gTarget != null) {
            glideElapsedSec += clampedDt
            val u = (glideElapsedSec / RELOCATE_GLIDE_DURATION_SEC).coerceIn(0f, 1f)
            val s = u * u * (3f - 2f * u) // C1-continuous smoothstep (zero start/end velocity)
            if (u >= 1f) {
                pinnedFaceWorldPos = gTarget.faceWorldPosition
                pinnedPlacement = gTarget
                pinnedViewerRefPos = viewerPos
                smoothedYawDeg = gTarget.yawDegrees
                glideStartPlacement = null
                glideTargetPlacement = null
                glideElapsedSec = 0f
                lastSmoothDeltaMm = 0f
                prevDisplayedFacePos = gTarget.faceWorldPosition
                return gTarget to Triple(latestRawForTelemetry ?: gTarget.faceWorldPosition, lastRawDeltaMm, 0f)
            } else {
                val interpFace = lerpVec3(gStart.faceWorldPosition, gTarget.faceWorldPosition, s)
                val interpBubble = lerpVec3(gStart.bubblePosition, gTarget.bubblePosition, s)
                val interpYaw = lerpAngleDeg(gStart.yawDegrees, gTarget.yawDegrees, s)
                val gliding = BubbleWorldPlacement(
                    bubblePosition = interpBubble,
                    yawDegrees = interpYaw,
                    faceWorldPosition = interpFace,
                )
                val stepMm = prevDisplayedFacePos?.let { HmdPoseHistory.distance3d(it, interpFace) * 1000f } ?: 0f
                prevDisplayedFacePos = interpFace
                lastSmoothDeltaMm = stepMm
                smoothedYawDeg = interpYaw
                return gliding to Triple(latestRawForTelemetry ?: interpFace, lastRawDeltaMm, stepMm)
            }
        }

        // Latched PINNED state: 0.0mm world jitter!
        val heldFace = pinnedFaceWorldPos
        val heldPlacement = pinnedPlacement
        if (heldFace != null && heldPlacement != null) {
            val refViewer = pinnedViewerRefPos ?: viewerPos
            val viewerWalkDist = HmdPoseHistory.distance3d(viewerPos, refViewer)
            if (viewerWalkDist >= VIEWER_WALK_REORIENT_THRESHOLD_M && headSteady) {
                // Wearer physically walked to a new vantage point in the room: smoothly re-orient side offset
                val reorientedTarget = computeSideBubblePlacement(
                    faceWorld = heldFace,
                    viewerWorld = viewerPos,
                    sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
                )
                glideStartPlacement = heldPlacement
                glideTargetPlacement = reorientedTarget
                glideElapsedSec = 0f
                pinnedViewerRefPos = viewerPos
            }
            prevDisplayedFacePos = heldFace
            lastSmoothDeltaMm = 0f
            return heldPlacement to Triple(latestRawForTelemetry ?: heldFace, lastRawDeltaMm, 0f)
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

    private fun pushAndEvaluateRelocation(
        sample: RelocationSample,
        currentPin: Vector3,
        viewerPos: Vector3,
    ) {
        val lastSample = relocationSamples.lastOrNull()
        if (lastSample != null && (sample.elapsedMs - lastSample.elapsedMs) > RELOCATE_MAX_SAMPLE_GAP_MS) {
            relocationSamples.clear()
        }
        while (
            relocationSamples.isNotEmpty() &&
            (sample.elapsedMs - relocationSamples.first().elapsedMs) > RELOCATE_WINDOW_MAX_AGE_MS
        ) {
            relocationSamples.removeFirst()
        }
        if (relocationSamples.size >= 16) {
            relocationSamples.removeFirst()
        }
        relocationSamples.addLast(sample)

        val spanMs = sample.elapsedMs - relocationSamples.first().elapsedMs
        if (spanMs < RELOCATE_SUSTAIN_MS || relocationSamples.size < RELOCATE_MIN_SAMPLES) {
            return
        }

        // Compute coordinate-wise median of the candidate cluster
        val n = relocationSamples.size
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val zs = FloatArray(n)
        var stereoCount = 0
        for ((idx, s) in relocationSamples.withIndex()) {
            xs[idx] = s.worldPos.x
            ys[idx] = s.worldPos.y
            zs[idx] = s.worldPos.z
            if (s.usedStereoDepth) stereoCount++
        }
        xs.sort()
        ys.sort()
        zs.sort()
        val medianWorld = Vector3(xs[n / 2], ys[n / 2], zs[n / 2])
        val clusterHasStereo = stereoCount * 2 >= n

        // Verify cluster tightness using trimmed spread (tolerates 1 single-frame stereo spike when n >= 6)
        // while still rejecting walking passersby whose trajectory spreads across multiple samples!
        val latSpreads = FloatArray(n)
        val depSpreads = FloatArray(n)
        for ((idx, s) in relocationSamples.withIndex()) {
            val (latSpread, depSpread) = computeViewerFrameDeltas(
                pinnedFace = medianWorld,
                candidateFace = s.worldPos,
                viewerPos = viewerPos,
            )
            latSpreads[idx] = latSpread
            depSpreads[idx] = depSpread
        }
        latSpreads.sort()
        depSpreads.sort()
        val checkIdx = if (n >= 6) n - 2 else n - 1
        if (
            latSpreads[checkIdx] > RELOCATE_CLUSTER_MAX_LATERAL_SPREAD_M ||
            depSpreads[checkIdx] > RELOCATE_CLUSTER_MAX_DEPTH_SPREAD_M
        ) {
            return
        }

        // Confirm the settled cluster median still exceeds the asymmetric relocation threshold
        val (medLateralDelta, medDepthDelta) = computeViewerFrameDeltas(
            pinnedFace = currentPin,
            candidateFace = medianWorld,
            viewerPos = viewerPos,
        )
        val confirmedMove = medLateralDelta >= LATERAL_RELOCATE_THRESHOLD_M ||
            (clusterHasStereo && medDepthDelta >= STEREO_DEPTH_RELOCATE_THRESHOLD_M)
        if (!confirmedMove) {
            return
        }

        val startPlace = pinnedPlacement ?: computeSideBubblePlacement(
            faceWorld = currentPin,
            viewerWorld = viewerPos,
            sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
        )
        val targetPlace = computeSideBubblePlacement(
            faceWorld = medianWorld,
            viewerWorld = viewerPos,
            sideOffsetMeters = REAL_HEAD_CLEARANCE_OFFSET_M,
        )
        glideStartPlacement = startPlace
        glideTargetPlacement = targetPlace
        glideElapsedSec = 0f
        relocationSamples.clear()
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
        internal const val LATERAL_RELOCATE_THRESHOLD_M = 0.38f // 38cm cross-sight horizontal/vertical deadzone
        internal const val STEREO_DEPTH_RELOCATE_THRESHOLD_M = 0.60f // 60cm along-sight stereo depth deadzone
        internal const val RELOCATE_SUSTAIN_MS = 900L // Must stay settled at new position for >= 0.9s
        internal const val RELOCATE_WINDOW_MAX_AGE_MS = 1_250L
        internal const val RELOCATE_MAX_SAMPLE_GAP_MS = 550L
        internal const val RELOCATE_MIN_SAMPLES = 5
        internal const val RELOCATE_CLUSTER_MAX_LATERAL_SPREAD_M = 0.12f // Filters walking passersby (< 12cm lateral spread)
        internal const val RELOCATE_CLUSTER_MAX_DEPTH_SPREAD_M = 0.24f // Rejects bouncing background wall spikes
        internal const val RELOCATE_GLIDE_DURATION_SEC = 0.45f // Smooth 0.45s ease-in-out glide before re-latching
        internal const val VIEWER_WALK_REORIENT_THRESHOLD_M = 0.28f
        private const val YAW_DEADBAND_DEG = 0.55f
        private const val MAX_YAW_SPEED_DEG_PER_SEC = 110f

        /**
         * Decomposes 3D displacement (candidateFace - pinnedFace) into rotationally-invariant
         * cross-sight (lateral + vertical) vs along-sight (depth) deltas relative to [viewerPos],
         * so facing any wall in the room gets identical depth-vs-lateral noise protection.
         */
        internal fun computeViewerFrameDeltas(
            pinnedFace: Vector3,
            candidateFace: Vector3,
            viewerPos: Vector3,
        ): Pair<Float, Float> {
            val losX = pinnedFace.x - viewerPos.x
            val losZ = pinnedFace.z - viewerPos.z
            val losHoriz = sqrt(losX * losX + losZ * losZ)
            val fwdX = if (losHoriz > 1e-3f) losX / losHoriz else 0f
            val fwdZ = if (losHoriz > 1e-3f) losZ / losHoriz else -1f
            val rightX = -fwdZ
            val rightZ = fwdX

            val dx = candidateFace.x - pinnedFace.x
            val dy = candidateFace.y - pinnedFace.y
            val dz = candidateFace.z - pinnedFace.z

            val alongDepth = abs(dx * fwdX + dz * fwdZ)
            val horizLateral = dx * rightX + dz * rightZ
            val lateralVert = sqrt(horizLateral * horizLateral + dy * dy)
            return lateralVert to alongDepth
        }

        private fun lerpVec3(a: Vector3, b: Vector3, t: Float): Vector3 = Vector3(
            a.x + (b.x - a.x) * t,
            a.y + (b.y - a.y) * t,
            a.z + (b.z - a.z) * t,
        )

        private fun lerpAngleDeg(fromDeg: Float, toDeg: Float, t: Float): Float {
            var delta = (toDeg - fromDeg) % 360f
            if (delta > 180f) delta -= 360f
            if (delta < -180f) delta += 360f
            return fromDeg + delta * t
        }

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
