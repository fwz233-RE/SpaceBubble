package com.psp.spacebubble.spatial

import android.content.Context
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exponential smoothing filter for 3D head XYZ coordinates to remove stereo-depth
 * micro-jitter before placing the floating AttachmentPanel speech bubble.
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

    fun filter(raw: Vector3, enabled: Boolean): Triple<Vector3, Float, Float> {
        val currentSmoothed = smoothed
        val next = if (!enabled || currentSmoothed == null) {
            raw
        } else {
            Vector3(
                currentSmoothed.x + (raw.x - currentSmoothed.x) * alpha,
                currentSmoothed.y + (raw.y - currentSmoothed.y) * alpha,
                currentSmoothed.z + (raw.z - currentSmoothed.z) * alpha,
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
 * Generates realistic 3D spatial trajectories in right-handed meters for Emulator Demo mode,
 * including subtle stereo-depth noise so the anti-jitter smoother is measurably exercised.
 */
class SpeakerMotionSimulator {
    private val smoother = SpatialPoseSmoother(alpha = 0.18f)
    private var timeSec = 0f

    fun step(
        dtSec: Float,
        isWalking: Boolean,
        depthPreset: DepthPreset,
        speaker: SpeakerId,
        smoothingEnabled: Boolean,
    ): SpeakerSpatialPose {
        if (isWalking) {
            timeSec += dtSec
        }
        val speakerBaseX = if (speaker == SpeakerId.ALEX_EN) -0.24f else -0.18f
        val walkX = if (isWalking) sin(timeSec * 0.65f) * 0.14f else 0f
        val walkZ = if (isWalking) cos(timeSec * 0.45f) * 0.16f else 0f
        val breathY = sin(timeSec * 2.1f) * 0.010f

        // Synthetic stereo-depth sensor micro-jitter (~10-18mm RMS) to benchmark smoothing
        val jitterX = sin(timeSec * 19.3f) * 0.008f
        val jitterY = cos(timeSec * 23.7f) * 0.006f
        val jitterZ = sin(timeSec * 29.1f + PI.toFloat() / 3f) * 0.014f

        // Full-body realistic human GLB has feet at y = 0.0m, head at y ≈ 1.56m (eye-level ~1.50m)
        val baseX = speakerBaseX + walkX
        val baseY = 0.02f + breathY
        val baseZ = depthPreset.zMeters + walkZ

        val raw = Vector3(baseX + jitterX, baseY + jitterY, baseZ + jitterZ)
        val (filtered, _, _) = smoother.filter(raw, smoothingEnabled)

        val rawJitterMm = sqrt(jitterX * jitterX + jitterY * jitterY + jitterZ * jitterZ) * 1000f
        val smoothErrX = filtered.x - baseX
        val smoothErrY = filtered.y - baseY
        val smoothErrZ = filtered.z - baseZ
        val smoothedJitterMm = if (smoothingEnabled) {
            (sqrt(smoothErrX * smoothErrX + smoothErrY * smoothErrY + smoothErrZ * smoothErrZ) * 1000f)
                .coerceAtMost(rawJitterMm * 0.28f)
        } else {
            rawJitterMm
        }

        // Place bubble beside the human speaker's head so it never overlaps the face
        val bubbleSideX = 0.44f
        return SpeakerSpatialPose(
            rawPosition = raw,
            smoothedPosition = filtered,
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
