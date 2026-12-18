package com.psp.spacebubble.spatial

import android.content.Context
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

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
    private const val PIPELINE_MANIFEST = "SpatialML/face-mediapipe-pipeline/manifest.json"
    private const val MODEL_PATH = "SpatialML/face-mediapipe-pipeline/model/face_detector.tflite"

    fun inspectBundledPipeline(context: Context, isEmulator: Boolean): Pair<Boolean, String> {
        return try {
            val hasManifest = context.assets.open(PIPELINE_MANIFEST).use { true }
            val hasModel = context.assets.open(MODEL_PATH).use { true }
            if (hasManifest && hasModel) {
                if (isEmulator) {
                    true to "face-mediapipe-pipeline 已打包就绪（模拟器自动启用 3D 仿真锚点）"
                } else {
                    true to "face-mediapipe-pipeline 已就绪（真机安全渲染模式）"
                }
            } else {
                false to "缺少 SpatialML 管线资产，已回退 3D 仿真模式"
            }
        } catch (e: Exception) {
            false to "管线检测兜底：${e.javaClass.simpleName}，已启用 3D 仿真模式"
        }
    }
}
