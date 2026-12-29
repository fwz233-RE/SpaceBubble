package com.psp.spacebubble.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.psp.spacebubble.spatial.SpatialMlTrackerPhase
import com.psp.spacebubble.state.SpaceBubbleUiState
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.TranslationEngine

/**
 * Google Android XR "Orbiter" floating control bar.
 * Single-row translucent dark-glass capsule exposing:
 * 1. Live Translate Mic toggle
 * 2. One-tap Target Foreign Language selector (英语 / 日语 / 韩语 / 法语 / 德语 / 西语)
 * 3. One-tap Forward / Reverse / Auto-Bidirectional toggle (自动 中↔X / 仅 X→中 / 仅 中→X)
 * 4. Engine Switch (端侧 / DeepSeek / 豆包)
 * 5. Settings & Transcript Console toggle
 */
@Composable
fun ControlDockPanel(
    state: SpaceBubbleUiState,
    onSelectEngine: (TranslationEngine) -> Unit,
    onCycleLanguage: () -> Unit,
    onCycleDirection: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleConsoleWindow: () -> Unit,
    onRetryTracking: () -> Unit = {},
) {
    val tokens = GoogleSpatialTheme.forSpeaker(state.activeSpeaker)
    val pillShape = RoundedCornerShape(999.dp)
    val segmentSpec = SegmentControlDefaults.Small
    val lang = state.apiSettings.foreignLanguage
    val direction = state.apiSettings.translationDirection
    val isDirectionLocked = direction != TranslationDirection.AUTO

    Row(
        modifier = Modifier
            .size(920.dp, 88.dp)
            .clip(pillShape)
            .backgroundMaterial(enable = true, style = Material.Regular)
            .background(tokens.glassSurface)
            .border(1.dp, tokens.glassRim, pillShape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Primary Live Translate Mic Button
        Button(
            onClick = onToggleMic,
            size = ButtonDefaults.Regular,
            shape = pillShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.isListeningMic) tokens.recordingContainer else tokens.primary,
                contentColor = if (state.isListeningMic) tokens.onRecordingContainer else tokens.onPrimary,
            ),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(if (state.isListeningMic) tokens.onRecordingContainer else tokens.onPrimary),
                )
                Text(
                    text = if (state.isListeningMic) "停止同传" else "实时同传",
                    style = PicoTheme.typography.labelLarge.copy(fontSize = 15.sp),
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Live 3D head-lock & diagnostic indicator pill on real headsets (tap to re-authorize or restart tracker)
        if (!state.isEmulator) {
            val isErrorPhase = !state.cameraPermissionGranted ||
                state.trackerPhase == SpatialMlTrackerPhase.PERMISSION_DENIED ||
                state.trackerPhase == SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK
            val trackLabel = when {
                state.liveFaceLocked -> "已锁人头"
                !state.cameraPermissionGranted -> "点此授相机"
                state.trackerPhase == SpatialMlTrackerPhase.PERMISSION_DENIED -> "权限受限"
                state.trackerPhase == SpatialMlTrackerPhase.UNAVAILABLE_FALLBACK -> "点此重连追踪"
                state.trackerPhase == SpatialMlTrackerPhase.CONNECTING_SERVICE ||
                    state.trackerPhase == SpatialMlTrackerPhase.IDLE -> "连接NPU…"
                state.spatialMlExecutedFrames <= 0L -> "等待首帧…"
                else -> "寻人中"
            }
            val dotColor = when {
                state.liveFaceLocked -> tokens.liveGreen
                isErrorPhase -> tokens.recordingContainer
                else -> tokens.primary
            }
            val labelColor = when {
                state.liveFaceLocked -> tokens.liveGreen
                isErrorPhase -> tokens.primary
                else -> tokens.onSurfaceVariant
            }
            Button(
                onClick = onRetryTracking,
                modifier = Modifier.width(114.dp),
                size = ButtonDefaults.Small,
                shape = pillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = tokens.surfaceContainer,
                    contentColor = labelColor,
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = trackLabel,
                        style = PicoTheme.typography.labelSmall.copy(fontSize = 12.sp),
                        color = labelColor,
                    )
                }
            }
        }

        HairlineDivider(tokens)

        // 2. Quick Foreign Language Selector + Auto / Forward / Reverse Direction Toggle
        Button(
            onClick = onCycleLanguage,
            size = ButtonDefaults.Small,
            shape = pillShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = tokens.secondaryContainer,
                contentColor = tokens.onSecondaryContainer,
            ),
        ) {
            Text(lang.dockLabel)
        }

        Button(
            onClick = onCycleDirection,
            size = ButtonDefaults.Small,
            shape = pillShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isDirectionLocked) tokens.primaryContainer else tokens.surfaceContainerHigh,
                contentColor = if (isDirectionLocked) tokens.onPrimaryContainer else tokens.onSurface,
            ),
        ) {
            Text(direction.dockLabel(lang))
        }

        HairlineDivider(tokens)

        // 3. Inline Engine Segment Pill (端侧 / DeepSeek / 豆包)
        SegmentControl(
            modifier = Modifier
                .weight(1f)
                .height(segmentSpec.height),
            cornerRadius = 999.dp,
            backgroundColor = tokens.surfaceContainerLow,
        ) {
            listOf(
                TranslationEngine.OFFLINE_EDGE to "端侧",
                TranslationEngine.DEEPSEEK_CLOUD to "DeepSeek",
                TranslationEngine.DOUBAO_CLOUD to "豆包",
            ).forEach { (engine, label) ->
                SegmentItem(
                    selected = state.engine == engine,
                    onClick = { onSelectEngine(engine) },
                    title = { Text(label) },
                    contentPadding = segmentSpec.itemContentPadding(),
                    textStyle = segmentSpec.textStyle(),
                    colors = SegmentControlDefaults.colors(
                        itemContentColor = tokens.onSurfaceVariant,
                        selectedItemBackgroundColor = tokens.surfaceContainerHigh,
                        selectedItemContentColor = tokens.onSurface,
                    ),
                )
            }
        }

        HairlineDivider(tokens)

        // 4. Secondary Window toggle pill (Settings, Full Language Grid, API Keys & History)
        Button(
            onClick = onToggleConsoleWindow,
            size = ButtonDefaults.Small,
            shape = pillShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.consoleWindowOpen) tokens.primaryContainer else tokens.surfaceContainerHigh,
                contentColor = if (state.consoleWindowOpen) tokens.onPrimaryContainer else tokens.onSurface,
            ),
        ) {
            Text(if (state.consoleWindowOpen) "收起面板" else "设置与记录")
        }
    }
}

@Composable
private fun HairlineDivider(tokens: M3SpatialTokens) {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(34.dp)
            .background(tokens.dividerHairline),
    )
}
