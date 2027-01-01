package com.psp.spacebubble

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.psp.spacebubble.spatial.FaceLockConfirmationGate
import com.psp.spacebubble.spatial.HmdPoseHistory
import com.psp.spacebubble.spatial.RollingMedian5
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
import com.psp.spacebubble.translation.DoubaoLiveStreamListener
import com.psp.spacebubble.translation.DoubaoOutputGuard
import com.psp.spacebubble.translation.DoubaoSeedRealtimeClient
import com.psp.spacebubble.translation.LiveSentenceSlicer
import com.psp.spacebubble.translation.TranslationRouter
import kotlinx.coroutines.CompletableDeferred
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
        DoubaoSeedRealtimeClient.resetForTests()
    }

    @After
    fun tearDown() {
        SpaceBubbleStore.resetForTests()
        DoubaoSeedRealtimeClient.resetForTests()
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

    @Test
    fun decodeFacePacket_handlesBothStereoSignConventionsAndFlatScreenPinholeRecovery() {
        // 1. Unexecuted zero buffer must never trigger a false face lock
        val unexecuted = FloatArray(12)
        assertNull(
            SpatialMlFaceTracker.decodeFacePacket(
                packet = unexecuted,
                nowElapsedMs = 1_000L,
                lastStereoZ = -1.6f,
                lastStereoAtMs = 0L,
            )
        )

        // 2. Negative right-handed camera-space Z (-1.65m)
        val negStereo = floatArrayOf(1f, 1f, 0.89f, -0.18f, 0.06f, -1.65f, 210f, 100f, 290f, 180f, 0.066f, -1.63f)
        val decNeg = SpatialMlFaceTracker.decodeFacePacket(
            packet = negStereo,
            nowElapsedMs = 1_050L,
            lastStereoZ = -1.55f,
            lastStereoAtMs = 0L,
        )
        assertNotNull(decNeg)
        assertTrue(decNeg!!.usedStereoDepth)
        assertEquals(-1.65f, decNeg.position.z, 1e-4f)

        // 3. Positive OpenCV camera-space Z (+2.175m) normalized to right-handed -Z (-2.175m)
        val posStereo = floatArrayOf(1f, 1f, 0.88f, -0.22f, 0.29f, 2.175f, 199f, 101f, 263f, 137f, 0.03f, 2.195f)
        val decPos = SpatialMlFaceTracker.decodeFacePacket(
            packet = posStereo,
            nowElapsedMs = 1_100L,
            lastStereoZ = -1.65f,
            lastStereoAtMs = 1_050L,
        )
        assertNotNull(decPos)
        assertTrue(decPos!!.usedStereoDepth)
        assertEquals(-2.175f, decPos.position.z, 1e-4f)

        // 4. Flat monitor screen video where stereo disparity drops to 0.0f -> 2D box pinhole recovery locks cleanly
        val flatMonitor = floatArrayOf(1f, 1f, 0.84f, 0f, 0f, 0f, 240f, 105f, 340f, 205f, 0.083f, 0.02f)
        val decMonitor = SpatialMlFaceTracker.decodeFacePacket(
            packet = flatMonitor,
            nowElapsedMs = 5_000L,
            lastStereoZ = -1.65f,
            lastStereoAtMs = 0L,
        )
        assertNotNull(decMonitor)
        assertFalse(decMonitor!!.usedStereoDepth)
        assertTrue(decMonitor.position.z in -1.2f..-0.45f)
    }

    @Test
    fun emptyRoomFalsePositives_and_worldAnchorAntiTwitchFilters_stayRockSteady() {
        // 1. Sub-threshold clutter (score 0.578 < 0.64) and tiny 14px noise chips must be rejected outright
        val weakClutter = floatArrayOf(1f, 1f, 0.578f, -0.1f, 0.3f, -1.8f, 260f, 98f, 320f, 145f, 0.04f, -1.78f)
        assertNull(SpatialMlFaceTracker.decodeFacePacket(weakClutter, 1_000L, -1.6f, 0L))

        val tinyChip = floatArrayOf(1f, 1f, 0.82f, 0.1f, 0.1f, -1.5f, 260f, 100f, 289f, 114f, 0.03f, -1.48f)
        assertNull(SpatialMlFaceTracker.decodeFacePacket(tinyChip, 1_050L, -1.6f, 0L))

        // 2. Confirmation gate rejects scattered 1-2 frame room hits and requires 4 coherent consecutive frames
        val gate = FaceLockConfirmationGate()
        val hitLeft = SpatialMlFaceTracker.decodeFacePacket(
            floatArrayOf(1f, 1f, 0.78f, -0.4f, 0.1f, -1.6f, 70f, 100f, 140f, 155f, 0.045f, -1.58f),
            2_000L, -1.6f, 0L
        )
        val hitRight = SpatialMlFaceTracker.decodeFacePacket(
            floatArrayOf(1f, 1f, 0.81f, 0.5f, -0.1f, -2.4f, 430f, 140f, 500f, 195f, 0.045f, -2.38f),
            2_050L, -1.6f, 0L
        )
        assertNull(gate.evaluate(hitLeft, 2_000L))
        assertNull(gate.evaluate(hitRight, 2_050L)) // Scattered jump resets streak -> stays unlocked!
        assertFalse(gate.isConfirmedLocked)

        for (i in 1..3) {
            val f = SpatialMlFaceTracker.decodeFacePacket(
                floatArrayOf(1f, 1f, 0.86f, 0f, 0f, -1.5f, 240f + i * 2f, 100f, 320f + i * 2f, 160f, 0.05f, -1.48f),
                3_000L + i * 50L, -1.5f, 0L
            )
            assertNull(gate.evaluate(f, 3_000L + i * 50L))
        }
        // Frame 4 confirms lock cleanly!
        val frame4 = SpatialMlFaceTracker.decodeFacePacket(
            floatArrayOf(1f, 1f, 0.88f, 0f, 0f, -1.5f, 248f, 100f, 328f, 160f, 0.05f, -1.48f),
            3_200L, -1.5f, 0L
        )
        assertNotNull(gate.evaluate(frame4, 3_200L))
        assertTrue(gate.isConfirmedLocked)

        // 3. Rolling 5-sample median eliminates 1-frame stereo wall spikes (e.g. 3.9m spike behind 1.45m speaker)
        val med = RollingMedian5()
        med.pushAndMedian(1.45f)
        med.pushAndMedian(1.46f)
        val afterSpike = med.pushAndMedian(3.90f)
        assertEquals(1.46f, afterSpike, 1e-3f)

        // 4. StageWorldFaceAnchor never teleports on a sudden 2.6m depth jump and holds 0mm deadband stillness
        val anchor = StageWorldFaceAnchor()
        val hmd = TimestampedHmdPose(1_000L, Vector3(0f, 1.56f, 0f), Quat(0f, 0f, 0f, 1f))
        val (p1, _) = anchor.stepWorldPlacement(1L, Vector3(0f, 0f, -1.50f), hmd, hmd, DepthPreset.MID, true, 0.016f)
        // Micro-breathing (< 5mm) must keep bubble 100% motionless
        val (pStill, _) = anchor.stepWorldPlacement(2L, Vector3(0.003f, -0.002f, -1.503f), hmd, hmd, DepthPreset.MID, true, 0.016f)
        assertEquals(p1.bubblePosition.x, pStill.bubblePosition.x, 1e-5f)
        assertEquals(p1.bubblePosition.y, pStill.bubblePosition.y, 1e-5f)
        assertEquals(p1.bubblePosition.z, pStill.bubblePosition.z, 1e-5f)

        // Huge 2.6m outlier jump must NEVER teleport (clamped by 1.55 m/s * 0.016s = ~0.025m max step!)
        val (pClamped, _) = anchor.stepWorldPlacement(3L, Vector3(1.2f, 0.4f, -3.8f), hmd, hmd, DepthPreset.MID, true, 0.016f)
        val dz = kotlin.math.abs(pClamped.faceWorldPosition.z - p1.faceWorldPosition.z)
        assertTrue("Expected bounded glide step <= 0.04m, got dz=$dz", dz <= 0.04f)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun doubaoRealtimeFixes_fastFailError_zeroSkipPoison_and_turnIdAdvancesAfterFilteredChinese() {
        var fakeClock = 10_000L
        DoubaoSeedRealtimeClient.clockMs = { fakeClock }

        // 1. Session instructions must NEVER contain [SKIP] so solo user testing never poisons subsequent English turns
        for (lang in ForeignLanguage.entries) {
            val prompt = DoubaoSeedRealtimeClient.buildSessionInstructions(lang)
            assertFalse("Session prompt for $lang must not contain [SKIP]", prompt.contains("[SKIP]", ignoreCase = true))
        }

        // 2. Server error frame during session.create must fast-fail sessionReadyDeferred immediately (0ms hang!)
        val handshakeDef = CompletableDeferred<Boolean>()
        DoubaoSeedRealtimeClient.attachSessionDeferredForTest(handshakeDef)
        DoubaoSeedRealtimeClient.handleParsedEvent(
            ws = null,
            type = "error",
            errorCode = "auth_error",
            errorMsg = "invalid api key",
            connectStartMs = fakeClock,
        )
        assertTrue(handshakeDef.isCompleted)
        assertFalse(handshakeDef.getCompleted())

        // 3. Zero-dead-mic pre-handshake buffer preserves exact FIFO PCM chunks for instant Zipformer fallback
        DoubaoSeedRealtimeClient.setAutoReconnectEnabled(false)
        DoubaoSeedRealtimeClient.setLiveMicActive(true)
        for (idx in 1..6) {
            fakeClock += 100L
            DoubaoSeedRealtimeClient.sendLiveAudioChunk(byteArrayOf(idx.toByte(), (idx + 10).toByte()))
        }
        val drained = DoubaoSeedRealtimeClient.drainPendingLiveAudio()
        assertEquals(6, drained.size)
        assertEquals(1.toByte(), drained[0][0])
        assertEquals(6.toByte(), drained[5][0])

        // 4. Solo wearer speaks Chinese (filtered + response.canceled), then immediately speaks English:
        //    turnId MUST advance (2 > 1) and deliver the English -> Chinese translation cleanly!
        val filteredTurns = mutableSetOf<Long>()
        val deliveredTranslations = mutableListOf<Triple<Long, String, String>>()
        DoubaoSeedRealtimeClient.markSessionReadyForTest(true)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
            override fun onConnectionState(connected: Boolean, detail: String) {}
            override fun onTurnStarted(turnId: Long, itemId: String) {}
            override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {
                if (shouldFilterOwnVoiceForLockedDirection(transcript, ForeignLanguage.ENGLISH, TranslationDirection.FOREIGN_TO_ZH)) {
                    filteredTurns.add(turnId)
                    DoubaoSeedRealtimeClient.cancelActiveResponse()
                }
            }
            override fun onLiveTranslationDone(
                turnId: Long,
                transcript: String,
                translatedText: String,
                detectedLang: String,
                ttftMs: Long,
                totalMs: Long,
                warm: Boolean,
            ) {
                if (turnId !in filteredTurns) {
                    deliveredTranslations.add(Triple(turnId, transcript, translatedText))
                }
            }
        })

        // Turn 1: Wearer says Chinese -> filtered + cancelled (server sends response.canceled, NO output_text.done)
        fakeClock += 200L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "item_zh_1")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.delta", itemId = "item_zh_1", delta = "我先试一下豆包")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.canceled")
        assertTrue(1L in filteredTurns)
        assertTrue(deliveredTranslations.isEmpty())

        // Turn 2: Same wearer speaks English -> turnId MUST increment to 2L and NOT collide with filtered 1L!
        fakeClock += 300L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "item_en_2")
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.completed",
            itemId = "item_en_2",
            transcript = "Hello, can you recognize my English now?",
        )
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.delta", questionId = "item_en_2", delta = "你好，")
        fakeClock += 120L
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "response.output_text.done",
            questionId = "item_en_2",
            text = "你好，现在能识别我的英文了吗？",
        )

        assertEquals(1, deliveredTranslations.size)
        val (enTurnId, enTranscript, zhTranslation) = deliveredTranslations.single()
        assertEquals(2L, enTurnId)
        assertEquals("Hello, can you recognize my English now?", enTranscript)
        assertEquals("你好，现在能识别我的英文了吗？", zhTranslation)
    }

    @Test
    fun liveSentenceSlicer_splitsContinuousVideoMonologue_and_repairsGluedAsrBoundaries() {
        val repaired = LiveSentenceSlicer.normalizeAsrSpacing(
            "this new sensorThis whole system here,but iPhone 18 Pro Max and DeepSeek stay intact.sure.now let us test"
        )
        assertTrue(repaired.contains("sensor. This whole"))
        assertTrue(repaired.contains("iPhone 18 Pro Max"))
        assertTrue(repaired.contains("DeepSeek"))
        assertTrue(repaired.contains("sure. now"))

        val monologue = "on the back. sure. now i also do want to give a run or up, and there's a lot of others " +
            "that have had like really really high end camera systems. we all know they have huge sensors, huge megapixel counts, " +
            "but out of nowhere the moto signature 27 blew me away. i wasn't really expecting it to blow me away. " +
            "i have tested other past couple years, their flagships have been fine in the camera department, " +
            "this new sensorThis whole system here, triple cameras. Phenomenal. With a tiny bit of tuning, " +
            "could literally be the best smartphone camera system that i tried this year, which is crazy to say " +
            "this is available in the US. That's amazing."

        val slicer = LiveSentenceSlicer()
        val words = monologue.split(" ")
        val cumulative = StringBuilder()
        val allSlices = mutableListOf<String>()
        var clock = 1_000L

        for (w in words) {
            if (cumulative.isNotEmpty()) cumulative.append(' ')
            cumulative.append(w)
            clock += 240L
            val step = slicer.onPartialTranscript(turnId = 7L, rawTranscript = cumulative.toString(), nowMs = clock)
            allSlices.addAll(step.committedSlices)
        }
        val tail = slicer.flushRemainder(turnId = 7L, rawTranscript = cumulative.toString(), nowMs = clock + 300L)
        if (tail.isNotBlank()) allSlices.add(tail)
        // Second flush on same turnId must return empty (prevents duplicate paragraph cards!)
        assertEquals("", slicer.flushRemainder(turnId = 7L, rawTranscript = cumulative.toString(), nowMs = clock + 400L))

        assertTrue("Expected >= 6 progressive sentences, got ${allSlices.size}: $allSlices", allSlices.size >= 6)
        for (slice in allSlices) {
            val wc = LiveSentenceSlicer.countWords(slice)
            assertTrue("Each slice must stay concise for 3D bubble (got $wc words: \"$slice\")", wc <= 22)
        }
    }

    @Test
    fun doubaoOutputGuard_catchesHelloChatbotReply_stripsMetaPrefix_and_purgesZombiePlaceholders() {
        // 1. "hello" -> "Hi there! How can I help you today?" in FOREIGN_TO_ZH must trigger stateless repair!
        assertTrue(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "hello",
                cleanedTranslation = "Hi there! How can I help you today?",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )

        // 2. Meta-chatter prefix stripped cleanly
        val stripped = DoubaoOutputGuard.sanitizeTranslation("你发的这段英文，翻译过来大致是：给我看看18 Pro Max")
        assertEquals("给我看看18 Pro Max", stripped)

        // 3. Valid Chinese translation passes cleanly without unnecessary fallback
        assertFalse(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "Mark films with cameras for a living.",
                cleanedTranslation = "Mark靠拍摄影像为生。",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )

        // 4. Orphaned placeholder cards ("翻译中…" / "边说边识中…") are purged while real translations remain intact
        val realId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Hello world",
            translatedText = "你好，世界",
            engineLabel = "DeepSeek",
            latencyMs = 320L,
            isStreaming = false,
        )
        val zombieId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "unfinished streaming speech",
            translatedText = "边说边识中…",
            engineLabel = "云端流式ASR",
            latencyMs = 0L,
            isStreaming = true,
        )
        assertEquals(2, SpaceBubbleStore.state.value.history.size)
        SpaceBubbleStore.discardOrphanedPlaceholders(listOf(realId, zombieId))
        assertEquals(1, SpaceBubbleStore.state.value.history.size)
        assertEquals("你好，世界", SpaceBubbleStore.state.value.history.single().translatedText)
    }

    @Test
    fun doubaoAntiChat_silencesVoiceAssistantReplies_and_catchesChineseQuestionAnswers() {
        DoubaoSeedRealtimeClient.resetForTests()
        var fakeClock = 50_000L
        DoubaoSeedRealtimeClient.clockMs = { fakeClock }
        DoubaoSeedRealtimeClient.markSessionReadyForTest(true)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(true)
        DoubaoSeedRealtimeClient.setLiveMicActive(true)

        val finalizedAsrTurns = mutableListOf<Pair<Long, String>>()
        val leakedChatbotDeltas = mutableListOf<String>()
        val leakedChatbotFinals = mutableListOf<String>()

        DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
            override fun onConnectionState(connected: Boolean, detail: String) {}
            override fun onTurnStarted(turnId: Long, itemId: String) {}
            override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {}
            override fun onLiveTranslationDelta(turnId: Long, partialText: String, ttftMs: Long) {
                leakedChatbotDeltas.add(partialText)
            }
            override fun onLiveTranslationDone(
                turnId: Long,
                transcript: String,
                translatedText: String,
                detectedLang: String,
                ttftMs: Long,
                totalMs: Long,
                warm: Boolean,
            ) {
                leakedChatbotFinals.add(translatedText)
            }
            override fun onLiveAsrFinalized(
                turnId: Long,
                transcript: String,
                detectedLang: String,
                tailLatencyMs: Long,
                warm: Boolean,
            ) {
                finalizedAsrTurns.add(turnId to transcript)
            }
        })

        // Order A: transcription.completed arrives BEFORE response.created, followed by chatty S2S reply tokens
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "q_1")
        fakeClock += 120L
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.completed",
            itemId = "q_1",
            transcript = "What is the weather like in Beijing today?",
        )
        fakeClock += 30L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created")
        // Even if server sends conversational Chinese reply tokens before response.cancel takes effect, client drops 100% of them!
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.delta", questionId = "q_1", delta = "北京今天晴朗，")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.done", questionId = "q_1", text = "北京今天晴朗，气温大约15度。")

        assertTrue("Zero chatty deltas may leak in ASR+stateless-NMT mode", leakedChatbotDeltas.isEmpty())
        assertTrue("Zero chatty finals may leak in ASR+stateless-NMT mode", leakedChatbotFinals.isEmpty())
        assertEquals(listOf(1L to "What is the weather like in Beijing today?"), finalizedAsrTurns)

        // Order B: response.created arrives BEFORE transcription.completed -> dispatches immediately when completed arrives (once!)
        fakeClock += 200L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "q_2")
        fakeClock += 40L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created")
        fakeClock += 70L
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.completed",
            itemId = "q_2",
            transcript = "Who are you and what can you do?",
        )
        assertEquals(2, finalizedAsrTurns.size)
        assertEquals(2L to "Who are you and what can you do?", finalizedAsrTurns[1])

        // Fallback DoubaoOutputGuard also catches Chinese conversational answers to English questions & chatty hello replies
        assertTrue(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "What is the weather like in Beijing today?",
                cleanedTranslation = "北京今天晴朗，气温大约15度，非常适合外出。",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertTrue(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "hello",
                cleanedTranslation = "你好！今天想聊点什么？",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        // While literal Chinese question & greeting translations pass cleanly!
        assertFalse(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "What is the weather like in Beijing today?",
                cleanedTranslation = "今天北京的天气怎么样？",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertFalse(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "hello",
                cleanedTranslation = "你好！",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertEquals("今天北京的天气怎么样？", TranslationRouter.stripSpeechTags("<speech>今天北京的天气怎么样？</speech>"))
    }

    @Test
    fun fourAuditFixes_stopMicKeepsInFlightNmt_fifoShownHoldNoFlash_japaneseKanji_and_keyMerge() {
        var fakeClock = 10_000L
        SpaceBubbleStore.clockMs = { fakeClock }
        SpaceBubbleStore.setListeningMic(true)

        // 1. Stop-mic preserves in-flight "翻译中…" card while purging uncommitted "边说边识中…" ASR placeholder
        val uncommittedAsrId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "half spoken",
            translatedText = "边说边识中…",
            engineLabel = "云端流式ASR",
            latencyMs = 0L,
            isStreaming = true,
        )
        val inFlightNmtId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "This camera sensor is truly phenomenal.",
            translatedText = "翻译中…",
            engineLabel = "豆包实时同传",
            latencyMs = 80L,
            isStreaming = true,
        )
        assertTrue(uncommittedAsrId > 0L && inFlightNmtId > 0L)
        SpaceBubbleStore.setListeningMic(false, "已停止麦克风收音")
        assertEquals(listOf(inFlightNmtId), SpaceBubbleStore.state.value.history.map { it.id })

        // 300ms later cloud translation finishes -> must land cleanly on activeBubble & history!
        fakeClock += 300L
        SpaceBubbleStore.updateBubbleTranslation(
            id = inFlightNmtId,
            translatedText = "这颗相机传感器真的太惊艳了。",
            latencyMs = 310L,
            engineLabel = "豆包实时同传 · TTFT 230ms",
            isStreaming = false,
        )
        assertEquals("这颗相机传感器真的太惊艳了。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals(fakeClock, SpaceBubbleStore.state.value.activeBubble?.shownOnBubbleAtMs)

        // 2. Queued fast-video sentences promote in strict FIFO order with full on-screen reading hold (never 0.1s flash or skipped!)
        // Sentence 2 arrives 200ms into Sentence 1's hold; Sentence 3 arrives 700ms into Sentence 1's hold.
        fakeClock += 200L // t = 10_500 (200ms after Sentence 1 shown at 10_300)
        val s2Id = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Triple cameras on the back.",
            translatedText = "背面配备了三摄系统。",
            engineLabel = "豆包实时同传",
            latencyMs = 240L,
            isStreaming = false,
        )
        fakeClock += 500L // t = 11_000 (700ms after Sentence 1 shown)
        val s3Id = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Available in the US today.",
            translatedText = "今天已在美国开售。",
            engineLabel = "豆包实时同传",
            latencyMs = 250L,
            isStreaming = false,
        )
        assertTrue(s2Id > 0L && s3Id > 0L)
        // Sentence 1 is still pinned during its backlog-paced 1150ms hold
        assertEquals("这颗相机传感器真的太惊艳了。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // Cross Sentence 1's 1150ms backlog hold -> promotePendingBubbleIfReady MUST show Sentence 2 first (FIFO, never skipping s2!)
        fakeClock = 10_300L + SpaceBubbleStore.QUEUED_READABLE_HOLD_MS + 20L // t = 11_470
        assertTrue(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("背面配备了三摄系统。", SpaceBubbleStore.state.value.activeBubble?.translatedText)
        assertEquals(fakeClock, SpaceBubbleStore.state.value.activeBubble?.shownOnBubbleAtMs)

        // 150ms after Sentence 2 first appeared on screen (even though 1120ms elapsed since s2 finished in background!),
        // Sentence 2 MUST still have > 1200ms of on-screen reading hold remaining so s3 cannot flash-overwrite it!
        fakeClock += 150L // t = 11_620
        assertTrue(
            "Expected >= 1200ms remaining on-screen hold for Sentence 2, got ${SpaceBubbleStore.remainingHoldMsForPending()}",
            SpaceBubbleStore.remainingHoldMsForPending() >= 1_200L,
        )
        assertFalse(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("背面配备了三摄系统。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // Once Sentence 2 completes its full 1450ms on-screen window, Sentence 3 promotes cleanly
        fakeClock += 1_350L
        assertTrue(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("今天已在美国开售。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // 3. Japanese pure-Kanji 4-char nouns ("東京大学", "会議室", "電話番号") are preserved as Japanese, while Mandarin is filtered
        assertFalse(
            shouldFilterOwnVoiceForLockedDirection("東京大学", ForeignLanguage.JAPANESE, TranslationDirection.FOREIGN_TO_ZH)
        )
        assertFalse(
            shouldFilterOwnVoiceForLockedDirection("会議室", ForeignLanguage.JAPANESE, TranslationDirection.FOREIGN_TO_ZH)
        )
        assertEquals("ja", com.psp.spacebubble.state.detectUtteranceLangCode("東京大学", "ja"))
        assertTrue(
            shouldFilterOwnVoiceForLockedDirection("我今天去开会", ForeignLanguage.JAPANESE, TranslationDirection.FOREIGN_TO_ZH)
        )

        // 4. Async trial-key merge never clobbers a concurrent user language or direction change
        SpaceBubbleStore.selectForeignLanguage(ForeignLanguage.JAPANESE)
        SpaceBubbleStore.selectTranslationDirection(TranslationDirection.AUTO)
        val staleSnapshotFetched = ApiSettings(
            deepSeekApiKey = "ds_test_ok",
            doubaoApiKey = "db_test_ok",
            foreignLanguage = ForeignLanguage.ENGLISH,
            translationDirection = TranslationDirection.FOREIGN_TO_ZH,
        )
        val merged = SpaceBubbleStore.mergeTrialKeysPreservingUserChoices(staleSnapshotFetched)
        assertEquals("ds_test_ok", merged.deepSeekApiKey)
        assertEquals("db_test_ok", merged.doubaoApiKey)
        assertEquals(ForeignLanguage.JAPANESE, SpaceBubbleStore.state.value.apiSettings.foreignLanguage)
        assertEquals(TranslationDirection.AUTO, SpaceBubbleStore.state.value.apiSettings.translationDirection)
    }

    @Test
    fun threeHardBugFixes_midTurnContinuation_overlapIsolation_and_postStreamTailHold() {
        // 1. LiveSentenceSlicer: early mid-sentence flush never drops continued speech on the same turnId,
        //    and repeated flushes of unchanged text never duplicate!
        val slicer = LiveSentenceSlicer()
        val firstHalf = slicer.flushRemainder(1L, "I tested this phone", 1_000L)
        assertEquals("I tested this phone", firstHalf)
        assertEquals("", slicer.flushRemainder(1L, "I tested this phone", 1_100L))

        val stepCont = slicer.onPartialTranscript(
            turnId = 1L,
            rawTranscript = "I tested this phone and the camera blew me away",
            nowMs = 1_500L,
        )
        assertEquals("and the camera blew me away", stepCont.activePreview)
        val secondHalf = slicer.flushRemainder(
            turnId = 1L,
            rawTranscript = "I tested this phone and the camera blew me away.",
            nowMs = 1_800L,
        )
        assertEquals("and the camera blew me away.", secondHalf)
        assertEquals("", slicer.flushRemainder(1L, "I tested this phone and the camera blew me away.", 1_900L))

        // 2. DoubaoSeedRealtimeClient: overlapping item_B starting before item_A's response.created
        //    settles item_A via questionId without prematurely finalizing item_B, and same-item continuation re-dispatches!
        DoubaoSeedRealtimeClient.resetForTests()
        var wsClock = 30_000L
        DoubaoSeedRealtimeClient.clockMs = { wsClock }
        DoubaoSeedRealtimeClient.markSessionReadyForTest(true)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(true)
        DoubaoSeedRealtimeClient.setLiveMicActive(true)

        val finalizedEvents = mutableListOf<Pair<Long, String>>()
        DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
            override fun onConnectionState(connected: Boolean, detail: String) {}
            override fun onTurnStarted(turnId: Long, itemId: String) {}
            override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {}
            override fun onLiveAsrFinalized(
                turnId: Long,
                transcript: String,
                detectedLang: String,
                tailLatencyMs: Long,
                warm: Boolean,
            ) {
                finalizedEvents.add(turnId to transcript)
            }
        })

        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "item_A")
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.completed",
            itemId = "item_A",
            transcript = "First sentence completed.",
        )
        // Speaker immediately starts item_B BEFORE item_A's response.created arrives
        wsClock += 40L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "item_B")
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.delta",
            itemId = "item_B",
            delta = "Second sentence still",
        )
        // Late response.created for item_A must finalize turn 1 (item_A), NOT turn 2 (item_B)!
        wsClock += 20L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created", questionId = "item_A")
        assertEquals(listOf(1L to "First sentence completed."), finalizedEvents)

        // Now item_B finishes speaking and gets finalized intact!
        wsClock += 300L
        DoubaoSeedRealtimeClient.handleParsedEvent(
            null,
            "conversation.item.input_audio_transcription.completed",
            itemId = "item_B",
            transcript = "Second sentence still keeps all its words.",
        )
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created", questionId = "item_B")
        assertEquals(2, finalizedEvents.size)
        assertEquals(2L to "Second sentence still keeps all its words.", finalizedEvents[1])

        // 3. SpaceBubbleStore: slow-streaming long sentence is never yanked mid-stream and keeps full
        //    post-completion tail readability hold after its final word lands!
        SpaceBubbleStore.resetForTests()
        var uiClock = 20_000L
        SpaceBubbleStore.clockMs = { uiClock }

        val longId = SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "With a tiny bit of tuning, this could be the best smartphone camera system.",
            translatedText = "翻译中…",
            engineLabel = "DeepSeek",
            latencyMs = 80L,
            isStreaming = true,
        )
        // First streaming token lands at t = 20_200
        uiClock = 20_200L
        SpaceBubbleStore.updateBubbleTranslation(
            id = longId,
            translatedText = "稍加调校，",
            latencyMs = 280L,
            engineLabel = "DeepSeek",
            isStreaming = true,
        )
        // Two fast subsequent slices already complete in background at t = 20_700 & t = 21_000 (backlog = 2)
        uiClock = 20_700L
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "That is crazy to say.",
            translatedText = "说这话真的很疯狂。",
            engineLabel = "DeepSeek",
            latencyMs = 220L,
            isStreaming = false,
        )
        uiClock = 21_000L
        SpaceBubbleStore.pushBubble(
            speaker = SpeakerId.ALEX_EN,
            originalText = "Available in the US.",
            translatedText = "而且这在美国有售。",
            engineLabel = "DeepSeek",
            latencyMs = 210L,
            isStreaming = false,
        )

        // At t = 21_500 (1300ms > 1150ms after first token, while Sentence 1 is STILL streaming), must NOT yank mid-stream!
        uiClock = 21_500L
        assertFalse(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("稍加调校，", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // Sentence 1 finishes streaming its final words at t = 21_700
        uiClock = 21_700L
        SpaceBubbleStore.updateBubbleTranslation(
            id = longId,
            translatedText = "稍加调校，它简直可能是今年最好的手机相机系统。",
            latencyMs = 1500L,
            engineLabel = "DeepSeek",
            isStreaming = false,
        )
        // 100ms after final words land (t = 21_800), ending must NOT vanish in 0ms!
        uiClock = 21_800L
        assertTrue(SpaceBubbleStore.remainingHoldMsForPending() >= 650L)
        assertFalse(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("稍加调校，它简直可能是今年最好的手机相机系统。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // After POST_STREAM_BACKLOG_HOLD_MS (800ms) post-completion tail hold elapses, Sentence 2 promotes in FIFO order!
        uiClock = 21_700L + SpaceBubbleStore.POST_STREAM_BACKLOG_HOLD_MS + 20L
        assertTrue(SpaceBubbleStore.promotePendingBubbleIfReady())
        assertEquals("说这话真的很疯狂。", SpaceBubbleStore.state.value.activeBubble?.translatedText)

        // 4. SAMI 52000033 AudioServerNoAudioInputTooLongError resets sessionReady immediately without
        //    triggering a 25s unreachable cooldown penalty so next spoken word reconnects cleanly!
        DoubaoSeedRealtimeClient.resetForTests()
        DoubaoSeedRealtimeClient.clockMs = { wsClock }
        DoubaoSeedRealtimeClient.markSessionReadyForTest(true)
        DoubaoSeedRealtimeClient.setLiveMicActive(true)
        DoubaoSeedRealtimeClient.handleParsedEvent(
            ws = null,
            type = "error",
            errorCode = "55000000",
            errorMsg = "sami error: codes=52000033, desc=AudioServerNoAudioInputTooLongError",
        )
        assertFalse(DoubaoSeedRealtimeClient.isConnected())
        assertFalse(DoubaoSeedRealtimeClient.isRecentlyUnreachable())
    }

    @Test
    fun firstPrinciplesDoubao20ms_zeroFrameExact640B_nativeOneHop_midStreamCircuitBreaker_and_directionPrompt() {
        // 1. Precomputed 20ms silence payload must decode to exact 640 zero bytes (16kHz * 0.02s * 2B)
        val decodedZero = java.util.Base64.getDecoder().decode(DoubaoSeedRealtimeClient.ZERO_20MS_BASE64)
        assertEquals(DoubaoSeedRealtimeClient.FRAME_BYTES_20MS, decodedZero.size)
        assertEquals(640, decodedZero.size)
        assertTrue(decodedZero.all { it == 0.toByte() })

        // 2. Direction-locked Chinese interpreter instructions must cover all 3 directions without [SKIP]
        for (lang in ForeignLanguage.entries) {
            for (dir in TranslationDirection.entries) {
                val prompt = DoubaoSeedRealtimeClient.buildSessionInstructions(lang, dir)
                assertFalse(prompt.contains("[SKIP]", ignoreCase = true))
                assertTrue(prompt.contains("同声传译"))
                assertTrue(prompt.contains("问句守恒"))
            }
        }

        // 3. Mid-stream anti-chat circuit breaker catches unprompted assistant replies while passing valid translations
        assertTrue(
            DoubaoOutputGuard.needsMidStreamAbort(
                transcript = "Tell me a funny joke",
                cleanedPartial = "好的，从前有个人",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertFalse(
            DoubaoOutputGuard.needsMidStreamAbort(
                transcript = "Sure, let's test the new camera.",
                cleanedPartial = "好的，我们来测试一下新相机。",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertTrue(
            DoubaoOutputGuard.needsMidStreamAbort(
                transcript = "Thank you very much",
                cleanedPartial = "不客气！",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        assertFalse(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "Thank you very much",
                cleanedTranslation = "非常感谢。",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        // Lagging 1-2 word partial ASR transcript must NEVER false-abort ahead 1-hop audio translation!
        assertFalse(
            DoubaoOutputGuard.needsMidStreamAbort(
                transcript = "Excuse me",
                cleanedPartial = "打扰一下，请问最近的地铁站在哪里？",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )
        // Declarative English statement must NOT trigger an invented counter-question
        assertTrue(
            DoubaoOutputGuard.needsStatelessRepair(
                transcript = "I bought this camera lens yesterday.",
                cleanedTranslation = "真不错，你买的是什么焦段的镜头呢？",
                detectedSourceLang = "en",
                foreignLang = ForeignLanguage.ENGLISH,
                direction = TranslationDirection.FOREIGN_TO_ZH,
            )
        )

        // 4. Native 1-hop Doubao streaming (`liveAsrOnlyMode = false`):
        //    - Turn 1 attempts to chat -> `abortTurnForStatelessRepair(1L)` blocks residual chatbot deltas/done
        //    - Turn 2 normal translation -> streams 1-hop deltas and completion directly!
        DoubaoSeedRealtimeClient.resetForTests()
        var clock = 80_000L
        DoubaoSeedRealtimeClient.clockMs = { clock }
        DoubaoSeedRealtimeClient.markSessionReadyForTest(true)
        DoubaoSeedRealtimeClient.setLiveAsrOnlyMode(false)
        DoubaoSeedRealtimeClient.setLiveMicActive(true)

        val seenDeltas = mutableListOf<Pair<Long, String>>()
        val seenDones = mutableListOf<Pair<Long, String>>()
        DoubaoSeedRealtimeClient.setLiveListener(object : DoubaoLiveStreamListener {
            override fun onConnectionState(connected: Boolean, detail: String) {}
            override fun onTurnStarted(turnId: Long, itemId: String) {}
            override fun onLiveTranscript(turnId: Long, itemId: String, transcript: String, detectedLang: String) {}
            override fun onLiveTranslationDelta(turnId: Long, partialText: String, ttftMs: Long) {
                seenDeltas.add(turnId to partialText)
                if (partialText.contains("我是豆包")) {
                    DoubaoSeedRealtimeClient.abortTurnForStatelessRepair(turnId)
                }
            }
            override fun onLiveTranslationDone(
                turnId: Long,
                transcript: String,
                translatedText: String,
                detectedLang: String,
                ttftMs: Long,
                totalMs: Long,
                warm: Boolean,
            ) {
                seenDones.add(turnId to translatedText)
            }
        })

        // Turn 1: Chatty reply aborted mid-stream -> subsequent delta and done for turn 1 must be suppressed!
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "t_chat")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.completed", itemId = "t_chat", transcript = "Who are you?")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created", questionId = "t_chat")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.delta", questionId = "t_chat", delta = "我是豆包")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.delta", questionId = "t_chat", delta = "，很高兴为你服务！")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.done", questionId = "t_chat", text = "我是豆包，很高兴为你服务！")
        assertTrue("Aborted chatty turn 1 must never emit onLiveTranslationDone", seenDones.none { it.first == 1L })
        assertEquals("Aborted chatty turn 1 must suppress post-abort deltas", 1, seenDeltas.count { it.first == 1L })

        // Turn 2: Normal literal 1-hop translation streams straight through!
        clock += 250L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.started", itemId = "t_ok")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "conversation.item.input_audio_transcription.completed", itemId = "t_ok", transcript = "This camera sensor is phenomenal.")
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.created", questionId = "t_ok")
        clock += 180L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.delta", questionId = "t_ok", delta = "这颗相机传感器")
        clock += 60L
        DoubaoSeedRealtimeClient.handleParsedEvent(null, "response.output_text.done", questionId = "t_ok", text = "这颗相机传感器太惊艳了。")
        assertEquals(listOf(2L to "这颗相机传感器太惊艳了。"), seenDones)
    }

    @Test
    fun latchedWorldPin_eliminatesTwitchAndBellows_ignoresHeadTurnAndPassersby_and_relocatesOnSettledMove() {
        val history = HmdPoseHistory()
        val anchor = StageWorldFaceAnchor()
        val idQuat = Quat(0f, 0f, 0f, 1f)
        val steadyHmd = TimestampedHmdPose(1_000L, Vector3(0f, 1.60f, 0f), idQuat)
        history.record(1_000L, steadyHmd.position, steadyHmd.rotation)

        // 1. Initial lock at (0, 1.60, -1.70) while HMD is steady
        val (pin0, _) = anchor.stepWorldPlacement(
            frameSequence = 1L,
            camFacePos = Vector3(0f, 0f, -1.70f),
            captureHmdPose = steadyHmd,
            currentHmdPose = steadyHmd,
            depthPreset = DepthPreset.MID,
            smoothingEnabled = true,
            dtSec = 0.016f,
            usedStereoDepth = true,
            headSteady = history.isHeadSteady(1_000L),
            nowElapsedMs = 1_000L,
        )
        assertTrue(anchor.isWorldPinned())
        assertEquals(0f, pin0.faceWorldPosition.x, 1e-4f)
        assertEquals(-1.70f, pin0.faceWorldPosition.z, 1e-4f)

        // 2. Conversational posture sway (+/-24cm lateral < 38cm, +/-45cm stereo depth < 60cm) & huge 1.2m
        //    pinhole-only box zoom jump (usedStereoDepth=false) MUST produce 0.000mm movement and 0.00 deg yaw wobble!
        var seq = 2L
        var tMs = 1_125L
        val subThresholdSamples = listOf(
            Vector3(0.22f, 0.08f, -1.95f) to true,
            Vector3(-0.24f, -0.06f, -1.32f) to true,
            Vector3(0.15f, 0.04f, -2.12f) to true,
            Vector3(0.08f, 0.02f, -0.65f) to false, // Pinhole 2D-box close-up cut: 1.05m depth jump ignored!
            Vector3(-0.10f, -0.03f, -2.85f) to false, // Pinhole 2D-box wide shot: 1.15m depth jump ignored!
        )
        for ((sampleCam, isStereo) in subThresholdSamples) {
            val (held, metrics) = anchor.stepWorldPlacement(
                frameSequence = seq++,
                camFacePos = sampleCam,
                captureHmdPose = steadyHmd,
                currentHmdPose = steadyHmd,
                depthPreset = DepthPreset.MID,
                smoothingEnabled = true,
                dtSec = 0.016f,
                usedStereoDepth = isStereo,
                headSteady = true,
                nowElapsedMs = tMs,
            )
            tMs += 125L
            assertEquals(pin0.bubblePosition.x, held.bubblePosition.x, 1e-5f)
            assertEquals(pin0.bubblePosition.y, held.bubblePosition.y, 1e-5f)
            assertEquals(pin0.bubblePosition.z, held.bubblePosition.z, 1e-5f)
            assertEquals(pin0.yawDegrees, held.yawDegrees, 1e-5f)
            assertEquals(0f, metrics.third, 1e-5f)
        }

        // 3. Wearer turns head 24 degrees in 150ms: HmdPoseHistory.isHeadSteady() turns false, and even large
        //    extrinsic-skewed observations during/right-after the turn are completely frozen out!
        val halfTurn = Math.toRadians(12.0)
        val turningQuat = Quat(0f, sin(halfTurn).toFloat(), 0f, cos(halfTurn).toFloat())
        val turningHmd = TimestampedHmdPose(2_000L, Vector3(0.03f, 1.60f, 0f), turningQuat)
        history.record(1_850L, steadyHmd.position, steadyHmd.rotation)
        history.record(2_000L, turningHmd.position, turningHmd.rotation)
        assertFalse("24 deg rotation within 150ms must mark HMD unsteady", history.isHeadSteady(2_050L))

        for (i in 0 until 8) {
            val sampleTime = 2_000L + i * 125L
            val (duringTurn, _) = anchor.stepWorldPlacement(
                frameSequence = seq++,
                camFacePos = Vector3(0.75f, 0.1f, -1.70f),
                captureHmdPose = turningHmd,
                currentHmdPose = turningHmd,
                depthPreset = DepthPreset.MID,
                smoothingEnabled = true,
                dtSec = 0.016f,
                usedStereoDepth = true,
                headSteady = false,
                nowElapsedMs = sampleTime,
            )
            // Even with 3cm neck shift & 0.75m skewed observation, bubble stays 100% bolted to room coordinates!
            assertEquals(pin0.bubblePosition.x, duringTurn.bubblePosition.x, 1e-5f)
            assertEquals(pin0.bubblePosition.z, duringTurn.bubblePosition.z, 1e-5f)
            assertFalse(anchor.isRelocating())
        }

        // Head has now been still for > 260ms at identity pose
        val settledHmd = TimestampedHmdPose(3_500L, Vector3(0f, 1.60f, 0f), idQuat)
        history.record(3_200L, settledHmd.position, settledHmd.rotation)
        history.record(3_500L, settledHmd.position, settledHmd.rotation)
        assertTrue("300ms stillness must mark HMD steady again", history.isHeadSteady(3_500L))

        // 4. Walking passerby crosses behind speaker over 1.0s (x = 0.45 -> 1.15m, high dispersion > 12cm):
        //    must NEVER steal the locked bubble!
        for (i in 0..7) {
            val walkX = 0.45f + i * 0.10f
            anchor.stepWorldPlacement(
                frameSequence = seq++,
                camFacePos = Vector3(walkX, 0f, -1.80f),
                captureHmdPose = settledHmd,
                currentHmdPose = settledHmd,
                depthPreset = DepthPreset.MID,
                smoothingEnabled = true,
                dtSec = 0.016f,
                usedStereoDepth = true,
                headSteady = true,
                nowElapsedMs = 3_600L + i * 130L,
            )
        }
        assertFalse("Walking passerby must not trigger relocation", anchor.isRelocating())

        // 5. Real speaker moves to a new seat 0.58m to the right (>= 0.38m) and sits still for >= 0.9s:
        //    even if 1 single frame has a 0.48m stereo wall-reflection glitch, trimmed cluster gating still
        //    triggers smooth 0.45s glide and re-latches cleanly at the new seat!
        for (i in 0..8) {
            val jitter = (i % 3 - 1) * 0.015f // 1.5cm natural seated micro-noise (< 12cm spread)
            val singleFrameWallSpikeZ = if (i == 4) -2.20f else -1.72f
            anchor.stepWorldPlacement(
                frameSequence = seq++,
                camFacePos = Vector3(0.58f + jitter, 0f, singleFrameWallSpikeZ),
                captureHmdPose = settledHmd,
                currentHmdPose = settledHmd,
                depthPreset = DepthPreset.MID,
                smoothingEnabled = true,
                dtSec = 0.016f,
                usedStereoDepth = true,
                headSteady = true,
                nowElapsedMs = 5_000L + i * 125L,
            )
        }
        assertTrue("Settled large move >= 0.9s (with 1 depth spike) must start smooth relocation glide", anchor.isRelocating())

        // Step through the 0.45s ease-in-out glide (10 x 50ms = 0.50s)
        var afterGlide = pin0
        for (step in 1..10) {
            afterGlide = anchor.stepWorldPlacement(
                frameSequence = seq,
                camFacePos = null,
                captureHmdPose = null,
                currentHmdPose = settledHmd,
                depthPreset = DepthPreset.MID,
                smoothingEnabled = true,
                dtSec = 0.05f,
                usedStereoDepth = true,
                headSteady = true,
                nowElapsedMs = 6_100L + step * 50L,
            ).first
        }
        assertFalse("Glide must finish and re-latch into PINNED state", anchor.isRelocating())
        assertEquals(0.58f, afterGlide.faceWorldPosition.x, 0.025f)
        assertEquals(-1.72f, afterGlide.faceWorldPosition.z, 0.025f)

        // 6. Once stereo depth is locked in session, allowPinholeFallback=false blocks 2D-box depth bellows,
        //    and locked FaceLockConfirmationGate never drops wide 2D camera sweeps after head turns!
        val stereoDropoutPacket = floatArrayOf(1f, 1f, 0.86f, 0f, 0f, 0f, 240f, 105f, 340f, 205f, 0.08f, 0.02f)
        assertNull(
            "Stereo-locked session must reject pinhole fallback when stereo drops out",
            SpatialMlFaceTracker.decodeFacePacket(
                packet = stereoDropoutPacket,
                nowElapsedMs = 7_000L,
                lastStereoZ = -1.70f,
                lastStereoAtMs = 6_900L,
                allowPinholeFallback = false,
            )
        )
    }
}
