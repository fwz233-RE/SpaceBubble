package com.psp.spacebubble

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.spatial.HmdPoseHistory
import com.psp.spacebubble.spatial.SpatialMlFaceTracker
import com.psp.spacebubble.spatial.StageWorldFaceAnchor
import com.psp.spacebubble.spatial.TimestampedHmdPose
import com.psp.spacebubble.spatial.rotateVectorByQuat
import com.psp.spacebubble.state.ApiSettings
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.SpaceBubbleStore
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.hasEnoughSpeechForLivePreview
import com.psp.spacebubble.state.isWrongTargetLanguageOutput
import com.psp.spacebubble.state.shouldFilterOwnVoiceForLockedDirection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ExampleUnitTest {

    @Before
    fun setUp() {
        SpaceBubbleStore.resetForTests()
    }

    @After
    fun tearDown() {
        SpaceBubbleStore.resetForTests()
    }

    @Test
    fun pinnedSubtitle_neverOverwrittenByAsrPlaceholders() {
        var fakeNow = 10_000L
        SpaceBubbleStore.clockMs = { fakeNow }

        // Sentence 1 completes with a real Chinese translation
        val firstId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Good morning, nice to meet you.",
            translatedText = "早上好，很高兴认识你。",
            engineLabel = "豆包全双工",
            latencyMs = 310L,
            isStreaming = false,
        )
        assertTrue(firstId > 0L)
        assertEquals("早上好，很高兴认识你。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)

        // 40ms later, Sentence 2 starts streaming ASR text ("边说边识中…" / "实时同传中…")
        fakeNow += 40L
        val secondId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "How is the project",
            translatedText = "实时同传中…",
            engineLabel = "豆包全双工",
            latencyMs = 0L,
            isStreaming = true,
        )
        assertTrue(secondId > firstId)

        // Sentence 1 MUST remain pinned on the main headline, while Sentence 2 scrolls in liveNextOriginal!
        val afterPlaceholder = SpaceBubbleStore.state.value
        assertEquals("早上好，很高兴认识你。", afterPlaceholder.activeBubble?.translatedText)
        assertEquals("How is the project", afterPlaceholder.liveNextOriginal)

        // Even after 3 seconds, an unfinished ASR-only placeholder still does NOT erase Sentence 1
        fakeNow += 3_000L
        SpaceBubbleStore.updateBubbleTranslation(
            id = secondId,
            translatedText = "边说边识中…",
            latencyMs = 0L,
            engineLabel = "豆包全双工",
            isStreaming = true,
            originalText = "How is the project going today?",
        )
        assertEquals("早上好，很高兴认识你。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals("How is the project going today?", SpaceBubbleStore.state.value.liveNextOriginal)

        // As soon as Sentence 2 produces a real translation (and hold window already elapsed), it promotes cleanly
        SpaceBubbleStore.updateBubbleTranslation(
            id = secondId,
            translatedText = "今天项目进展得怎么样？",
            latencyMs = 340L,
            engineLabel = "豆包全双工",
            isStreaming = false,
            originalText = "How is the project going today?",
        )
        assertEquals("今天项目进展得怎么样？", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)
    }

    @Test
    fun pinnedSubtitle_enforcesMinimumReadableHoldBeforePromotingRapidBurst() {
        var fakeNow = 50_000L
        SpaceBubbleStore.clockMs = { fakeNow }

        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "First short clause.",
            translatedText = "第一句简短译文。",
            engineLabel = "DeepSeek",
            latencyMs = 280L,
            isStreaming = false,
        )
        assertEquals("第一句简短译文。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // Second real translation arrives only 300ms later (< 1450ms readable hold)
        fakeNow += 300L
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Second rapid clause.",
            translatedText = "紧接着的第二句译文。",
            engineLabel = "DeepSeek",
            latencyMs = 260L,
            isStreaming = false,
        )

        // First translation stays readable; second waits in queue and previews in footer
        assertEquals("第一句简短译文。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertTrue(SpaceBubbleStore.state.value.liveNextOriginal.contains("紧接着的第二句译文。"))
        assertTrue(SpaceBubbleStore.remainingHoldMsForPending() > 1_000L)
        assertFalse(SpaceBubbleStore.promotePendingBubbleIfReady())

        // Advance past MIN_READABLE_HOLD_MS (1450ms) and promote
        fakeNow += 1_200L
        assertEquals(0L, SpaceBubbleStore.remainingHoldMsForPending())
        assertTrue(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("紧接着的第二句译文。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)
    }

    @Test
    fun pinnedSubtitle_skipTokenDiscardsOwnVoiceTurnWithoutTouchingPinnedBubble() {
        var fakeNow = 20_000L
        SpaceBubbleStore.clockMs = { fakeNow }

        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Let's test the headset.",
            translatedText = "我们来测试一下头显。",
            engineLabel = "豆包全双工",
            latencyMs = 290L,
            isStreaming = false,
        )

        fakeNow += 2_000L
        val provisionalId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Oh okay",
            translatedText = "实时同传中…",
            engineLabel = "豆包全双工",
            latencyMs = 0L,
            isStreaming = true,
        )
        SpaceBubbleStore.updateBubbleTranslation(
            id = provisionalId,
            translatedText = "[SKIP]",
            latencyMs = 120L,
            engineLabel = "豆包全双工",
            isStreaming = false,
        )

        assertEquals("我们来测试一下头显。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)
    }

    @Test
    fun ownVoiceFilter_defaultsToForeignToZhAndBlocksCodeSwitchedChinese() {
        assertEquals(TranslationDirection.FOREIGN_TO_ZH, ApiSettings().translationDirection)
        assertEquals(TranslationDirection.FOREIGN_TO_ZH, TranslationDirection.fromKey(null))

        // Mixed Chinese + English words spoken by the headset wearer MUST be filtered in FOREIGN_TO_ZH
        for (lang in ForeignLanguage.entries) {
            assertTrue(
                "Expected mixed Chinese+English to be filtered for $lang",
                shouldFilterOwnVoiceForLockedDirection("测一下 DeepSeek 速度", lang, TranslationDirection.FOREIGN_TO_ZH),
            )
            assertTrue(
                "Expected 'OK 好的' to be filtered for $lang",
                shouldFilterOwnVoiceForLockedDirection("OK 好的我听见了", lang, TranslationDirection.FOREIGN_TO_ZH),
            )
            assertTrue(
                "Expected pure Chinese to be filtered for $lang",
                shouldFilterOwnVoiceForLockedDirection("还是有我说的话也被识别", lang, TranslationDirection.FOREIGN_TO_ZH),
            )
        }

        // Genuine opposite-speaker foreign utterances MUST NOT be filtered
        assertFalse(
            shouldFilterOwnVoiceForLockedDirection(
                "Hello, can you hear me clearly?",
                ForeignLanguage.ENGLISH,
                TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertFalse(
            shouldFilterOwnVoiceForLockedDirection(
                "こんにちは、今日の会議を始めましょう",
                ForeignLanguage.JAPANESE,
                TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertFalse(
            shouldFilterOwnVoiceForLockedDirection(
                "안녕하세요 만나서 반갑습니다",
                ForeignLanguage.KOREAN,
                TranslationDirection.FOREIGN_TO_ZH,
            )
        )

        // 1-2 letter phoneme onset noise should not flash a live bubble prematurely
        assertFalse(hasEnoughSpeechForLivePreview("He"))
        assertFalse(hasEnoughSpeechForLivePreview("Th"))
        assertTrue(hasEnoughSpeechForLivePreview("Hello"))
        assertTrue(hasEnoughSpeechForLivePreview("你好"))
    }

    @Test
    fun spatialMlDecoder_recovers3dPositionWhenSinglePixelStereoDropsOut() {
        // Row-major 4x4 frame_pose where single-pixel stereo disparity returned 0 -> pz = +0.02f
        val stereoDropoutPose = floatArrayOf(
            0.22f, 0f, 0f, 0.0f,
            0f, 0.22f, 0f, 0.0f,
            0f, 0f, 0.22f, 0.02f,
            0f, 0f, 0f, 1.0f,
        )
        // Valid 2D face box centered near (290, 155) with height 40px and confidence 0.84 in 580x326 VST frame
        val validPostDet = FloatArray(21).apply {
            this[0] = 270f
            this[1] = 135f
            this[2] = 310f
            this[3] = 175f
            this[4] = 0.84f
        }

        val recovered = SpatialMlFaceTracker.decodeCameraFacePosition(
            poseMat = stereoDropoutPose,
            detVec = validPostDet,
            nowElapsedMs = 5_200L,
            lastStereoZ = -1.65f,
            lastStereoAtMs = 4_800L,
        )
        assertNotNull(recovered)
        assertFalse(recovered!!.usedStereoDepth)
        assertEquals(0.84f, recovered.score, 1e-4f)
        assertTrue("Recovered Z should stay ~1.65m in front of camera, got ${recovered.position.z}", recovered.position.z in -1.80f..-1.50f)
        assertEquals(0f, recovered.position.x, 0.05f)
    }

    @Test
    fun stageWorldAnchor_holdsFixedRoomCoordinatesWhenWearerTurnsHead() {
        val history = HmdPoseHistory()
        val anchor = StageWorldFaceAnchor()

        // t=1000ms: Wearer is at (0, 1.60, 0) looking straight along -Z (identity quaternion)
        val identityQuat = Quat(0f, 0f, 0f, 1f)
        val hmdAtCapture = TimestampedHmdPose(1_000L, Vector3(0f, 1.60f, 0f), identityQuat)
        history.record(1_000L, hmdAtCapture.position, hmdAtCapture.rotation)

        // SpatialML locks opposite speaker's face 1.70m straight ahead in camera space: (0, 0, -1.70)
        val (lockedPlacement, _) = anchor.stepWorldPlacement(
            frameSequence = 1L,
            camFacePos = Vector3(0f, 0f, -1.70f),
            captureHmdPose = history.atCapture(1_000L),
            currentHmdPose = hmdAtCapture,
            depthPreset = DepthPreset.MID,
            smoothingEnabled = true,
            dtSec = 0.016f,
        )
        assertEquals(0f, lockedPlacement.faceWorldPosition.x, 1e-3f)
        assertEquals(1.60f, lockedPlacement.faceWorldPosition.y, 1e-3f)
        assertEquals(-1.70f, lockedPlacement.faceWorldPosition.z, 1e-3f)
        // Bubble should sit ~0.44m to the viewer's right (+X when looking along -Z) so face stays unobstructed
        assertEquals(StageWorldFaceAnchor.REAL_HEAD_CLEARANCE_OFFSET_M, lockedPlacement.bubblePosition.x, 0.02f)

        // t=1500ms: Wearer turns head 60 degrees to the right (around +Y axis, so -60 deg yaw),
        // causing the opposite speaker to leave the camera FOV (camFacePos = null).
        val halfAngleRad = Math.toRadians(-30.0)
        val turnedQuat = Quat(0f, sin(halfAngleRad).toFloat(), 0f, cos(halfAngleRad).toFloat())
        val rotatedForward = rotateVectorByQuat(turnedQuat, Vector3(0f, 0f, -1f))
        assertTrue("Turned right should point toward +X", rotatedForward.x > 0.8f)

        val hmdAfterTurn = TimestampedHmdPose(1_500L, Vector3(0f, 1.60f, 0f), turnedQuat)
        history.record(1_500L, hmdAfterTurn.position, hmdAfterTurn.rotation)

        val (heldPlacement, _) = anchor.stepWorldPlacement(
            frameSequence = 2L,
            camFacePos = null,
            captureHmdPose = null,
            currentHmdPose = hmdAfterTurn,
            depthPreset = DepthPreset.MID,
            smoothingEnabled = true,
            dtSec = 0.016f,
        )

        // Crucial check: the speaker's world-space anchor MUST NOT swing with the wearer's head turn!
        assertEquals(0f, heldPlacement.faceWorldPosition.x, 1e-3f)
        assertEquals(1.60f, heldPlacement.faceWorldPosition.y, 1e-3f)
        assertEquals(-1.70f, heldPlacement.faceWorldPosition.z, 1e-3f)
    }

    @Test
    fun wrongTargetLanguageGuard_catchesLeakedEndToEndOwnVoiceOutputs() {
        // When locked to FOREIGN_TO_ZH (output MUST be Simplified Chinese), pure English output means
        // the E2E audio model translated the wearer's own Chinese speech into English instead of [SKIP]
        assertTrue(
            isWrongTargetLanguageOutput(
                translatedText = "Let's test the translation speed.",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
                isFinal = true,
            )
        )
        assertFalse(
            isWrongTargetLanguageOutput(
                translatedText = "我们来测试一下翻译速度。",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
                isFinal = true,
            )
        )

        // When locked to ZH_TO_FOREIGN (output MUST be English), pure Chinese output is rejected
        assertTrue(
            isWrongTargetLanguageOutput(
                translatedText = "你好，很高兴认识你。",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.ZH_TO_FOREIGN,
                isFinal = true,
            )
        )
        assertFalse(
            isWrongTargetLanguageOutput(
                translatedText = "Hello, nice to meet you.",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.ZH_TO_FOREIGN,
                isFinal = true,
            )
        )
    }

    @Test
    fun stopListeningMic_cleansUpOrphanedPlaceholdersWithoutDeletingRealTranslations() {
        SpaceBubbleStore.setListeningMic(true)
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Partial half word",
            translatedText = "实时同传中…",
            engineLabel = "豆包全双工",
            latencyMs = 0L,
            isStreaming = true,
        )
        assertNotNull(SpaceBubbleStore.state.value.activeBubble)

        // Stopping mic when only an unfinished placeholder exists must clear it so bubble doesn't freeze in mid-air
        SpaceBubbleStore.setListeningMic(false)
        assertNull(SpaceBubbleStore.state.value.activeBubble)
        assertTrue(SpaceBubbleStore.state.value.history.isEmpty())
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)

        // When a real completed translation exists + a trailing unfinished placeholder, stopping mic preserves the real translation
        SpaceBubbleStore.setListeningMic(true)
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Welcome to Shanghai.",
            translatedText = "欢迎来到上海。",
            engineLabel = "豆包全双工",
            latencyMs = 280L,
            isStreaming = false,
        )
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Next unfinished...",
            translatedText = "边说边识中…",
            engineLabel = "豆包全双工",
            latencyMs = 0L,
            isStreaming = true,
        )
        assertEquals("Next unfinished...", SpaceBubbleStore.state.value.liveNextOriginal)

        SpaceBubbleStore.setListeningMic(false)
        assertEquals("欢迎来到上海。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals(1, SpaceBubbleStore.state.value.history.size)
        assertEquals("", SpaceBubbleStore.state.value.liveNextOriginal)
    }
}
