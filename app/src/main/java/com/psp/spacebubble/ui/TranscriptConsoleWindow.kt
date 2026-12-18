package com.psp.spacebubble.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonChip
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.ChipsDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.SwitchDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TextFieldDefaults
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.psp.spacebubble.spatial.SpatialPermissionHelper
import com.psp.spacebubble.state.ApiConfigStore
import com.psp.spacebubble.state.BubbleMessage
import com.psp.spacebubble.state.DeepSeekAsrSource
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.OfflineNmtTier
import com.psp.spacebubble.state.SpaceBubbleStore
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.translation.LocalLlamaTranslator
import java.util.Locale

const val CONSOLE_WINDOW_ID = "TranscriptConsole"
const val CONSOLE_WINDOW_TAG = "main"

/**
 * Google Material 3 Two-Pane Spatial Console Window (independent WindowContainer).
 * Left pane: Bilingual conversation transcript stream (Google Messages aesthetic).
 * Right pane: Cloud API configuration (masked local storage) & 3D spatial simulation lab controls.
 */
@Composable
fun TranscriptConsoleWindow() {
    val context = LocalContext.current
    val state by SpaceBubbleStore.state.collectAsState()
    val navigator = LocalSpatialNavigator.current
    val tokens = GoogleSpatialTheme.forSpeaker(state.activeSpeaker)
    val pillShape = RoundedCornerShape(999.dp)

    DisposableEffect(Unit) {
        SpaceBubbleStore.setConsoleWindowOpen(true)
        onDispose {
            SpaceBubbleStore.setConsoleWindowOpen(false)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.glassSurface)
            .padding(26.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Top Material 3 App Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(tokens.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "译",
                    style = PicoTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = tokens.onPrimaryContainer,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "SpaceBubble 控制台",
                    style = PicoTheme.typography.headlineSmall.copy(fontSize = 23.sp),
                    fontWeight = FontWeight.Bold,
                    color = tokens.onSurface,
                )
                Text(
                    text = state.statusBanner,
                    style = PicoTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = tokens.onSurfaceMuted,
                )
            }
            Button(
                onClick = { navigator.closeWindowContainer(CONSOLE_WINDOW_ID, CONSOLE_WINDOW_TAG) },
                size = ButtonDefaults.Small,
                shape = pillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = tokens.surfaceContainerHigh,
                    contentColor = tokens.onSurface,
                ),
            ) {
                Text("完成")
            }
        }

        // Material 3 Adaptive Two-Pane Body
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // LEFT PANE: Bilingual Conversation Stream
            Column(
                modifier = Modifier
                    .weight(1.15f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(26.dp))
                    .background(tokens.surfaceContainerLow)
                    .border(1.dp, tokens.glassRim, RoundedCornerShape(26.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "双语会话流",
                        style = PicoTheme.typography.titleSmall.copy(fontSize = 16.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.onSurface,
                    )
                    Text(
                        text = "${state.history.size} 条记录",
                        style = PicoTheme.typography.labelSmall,
                        color = tokens.onSurfaceMuted,
                    )
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(state.history, key = { it.id }) { item ->
                        M3TranscriptMessageCard(item)
                    }
                }
            }

            // RIGHT PANE: Cloud API Keys + On-Device llama.cpp GGUF + 3D Spatial Tracking Controls
            Column(
                modifier = Modifier
                    .width(356.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Card A: Cloud API Keys + DeepSeek ASR Source + Offline llama.cpp Dual-Tier NMT
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(tokens.surfaceContainerLow)
                        .border(1.dp, tokens.glassRim, RoundedCornerShape(26.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "端云模型与 ASR 配置",
                        style = PicoTheme.typography.titleSmall.copy(fontSize = 16.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.onSurface,
                    )

                    val dsReady = state.apiSettings.deepSeekApiKey.isNotBlank()
                    val dbReady = state.apiSettings.doubaoApiKey.isNotBlank()
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "DeepSeek (${state.apiSettings.deepSeekModel} 无思考) · ${if (dsReady) "已就绪" else "未配置"}",
                            style = PicoTheme.typography.labelSmall,
                            color = if (dsReady) tokens.primary else tokens.onSurfaceMuted,
                        )
                        TextField(
                            value = state.apiSettings.deepSeekApiKey,
                            onValueChange = { key ->
                                val updated = state.apiSettings.copy(deepSeekApiKey = key)
                                SpaceBubbleStore.updateApiSettings { updated }
                                ApiConfigStore.save(context, updated)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = { Text("输入 DeepSeek Key") },
                            colors = TextFieldDefaults.textFieldColors(
                                backgroundColor = tokens.surfaceContainer,
                                focusedColor = tokens.surfaceContainerHigh,
                                textColor = tokens.onSurface,
                                placeholderColor = tokens.onSurfaceMuted,
                            ),
                        )
                    }

                    // DeepSeek ASR Source Toggle (Cloud Streaming ASR vs Built-in Local Zipformer Small)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val activeAsr = state.apiSettings.deepSeekAsrSource
                        val asrHint = when (activeAsr) {
                            DeepSeekAsrSource.CLOUD_STREAMING ->
                                if (dbReady) "豆包云端实时流式 ASR → DeepSeek" else "未填豆包 Key，自动回退内置 Zipformer"
                            DeepSeekAsrSource.LOCAL_ZIPFORMER ->
                                "内置 Zipformer Small (47MB) → DeepSeek"
                        }
                        Text(
                            text = "DeepSeek ASR 来源 · $asrHint",
                            style = PicoTheme.typography.labelSmall,
                            color = tokens.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DeepSeekAsrSource.entries.forEach { source ->
                                val selected = activeAsr == source
                                ButtonChip(
                                    label = { Text(source.shortLabel) },
                                    onClick = {
                                        SpaceBubbleStore.selectDeepSeekAsrSource(source)
                                        ApiConfigStore.save(
                                            context,
                                            state.apiSettings.copy(deepSeekAsrSource = source),
                                        )
                                    },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = if (selected) tokens.primaryContainer else tokens.surfaceContainer,
                                        contentColor = if (selected) tokens.onPrimaryContainer else tokens.onSurfaceVariant,
                                    ),
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "豆包 (${state.apiSettings.doubaoModel}) · ${if (dbReady) "已就绪" else "未配置"}",
                            style = PicoTheme.typography.labelSmall,
                            color = if (dbReady) tokens.primary else tokens.onSurfaceMuted,
                        )
                        TextField(
                            value = state.apiSettings.doubaoApiKey,
                            onValueChange = { key ->
                                val updated = state.apiSettings.copy(doubaoApiKey = key)
                                SpaceBubbleStore.updateApiSettings { updated }
                                ApiConfigStore.save(context, updated)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = { Text("输入豆包 Key（同步支持云端流式 ASR）") },
                            colors = TextFieldDefaults.textFieldColors(
                                backgroundColor = tokens.surfaceContainer,
                                focusedColor = tokens.surfaceContainerHigh,
                                textColor = tokens.onSurface,
                                placeholderColor = tokens.onSurfaceMuted,
                            ),
                        )
                    }

                    // Dual-tier On-Device Offline Neural Translation (llama.cpp GGUF: 0.5B Fast vs Bilibili Index-2B)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val activeTier = state.apiSettings.offlineNmtTier
                        val tierInstalled = activeTier in state.offlineNmtInstalledTiers
                        val isDownloading = state.offlineNmtDownloadingTier != null
                        Text(
                            text = "端侧神经翻译 · ${state.offlineNmtStatusNote}",
                            style = PicoTheme.typography.labelSmall,
                            color = if (tierInstalled) tokens.liveGreen else tokens.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OfflineNmtTier.entries.forEach { tier ->
                                val selected = activeTier == tier
                                val installed = tier in state.offlineNmtInstalledTiers
                                val chipText = if (installed) "${tier.shortLabel} ✓" else tier.shortLabel
                                ButtonChip(
                                    label = { Text(chipText) },
                                    onClick = {
                                        SpaceBubbleStore.selectOfflineNmtTier(tier)
                                        ApiConfigStore.save(
                                            context,
                                            state.apiSettings.copy(offlineNmtTier = tier),
                                        )
                                        LocalLlamaTranslator.refreshInstalledStatus(context)
                                        LocalLlamaTranslator.prewarmAsync(context, tier)
                                    },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = if (selected) tokens.primaryContainer else tokens.surfaceContainer,
                                        contentColor = if (selected) tokens.onPrimaryContainer else tokens.onSurfaceVariant,
                                    ),
                                )
                            }
                            if (isDownloading) {
                                ButtonChip(
                                    label = { Text("取消 ${state.offlineNmtDownloadPercent}%") },
                                    onClick = { LocalLlamaTranslator.cancelDownload(context) },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = tokens.recordingContainer,
                                        contentColor = tokens.onRecordingContainer,
                                    ),
                                )
                            } else if (!tierInstalled) {
                                ButtonChip(
                                    label = { Text("魔搭下载") },
                                    onClick = { LocalLlamaTranslator.startDownload(context, activeTier) },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = tokens.secondaryContainer,
                                        contentColor = tokens.onSecondaryContainer,
                                    ),
                                )
                            }
                        }
                    }
                }

                // Card B: 3D Tracking & Simulator Controls (neatly tucked away from main AR FOV)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(tokens.surfaceContainerLow)
                        .border(1.dp, tokens.glassRim, RoundedCornerShape(26.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "空间定位与视觉权限",
                                style = PicoTheme.typography.titleSmall.copy(fontSize = 16.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = tokens.onSurface,
                            )
                            Text(
                                text = if (state.liveFaceLocked) {
                                    "真机锁定 ${(state.liveFaceConfidence * 100).toInt()}%"
                                } else {
                                    state.trackingSource.label
                                },
                                style = PicoTheme.typography.labelSmall,
                                color = tokens.liveGreen,
                            )
                        }

                        val p = state.pose.smoothedPosition
                        val permTag = if (state.cameraPermissionGranted && state.spatialDataPermissionGranted) {
                            "视觉权限就绪"
                        } else {
                            "待授 CAMERA/SPATIAL"
                        }
                        Text(
                            text = String.format(
                                Locale.US,
                                "XYZ (%.2f, %.2f, %.2f)m · 防抖 %.1f→%.1fmm · %s",
                                p.x,
                                p.y + state.pose.headOffsetY,
                                p.z,
                                state.pose.rawJitterMm,
                                state.pose.smoothedJitterMm,
                                permTag,
                            ),
                            style = PicoTheme.typography.labelSmall,
                            color = tokens.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DepthPreset.entries.forEach { preset ->
                                val selected = state.depthPreset == preset
                                ButtonChip(
                                    label = { Text(preset.label) },
                                    onClick = { SpaceBubbleStore.selectDepthPreset(preset) },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = if (selected) tokens.primaryContainer else tokens.surfaceContainer,
                                        contentColor = if (selected) tokens.onPrimaryContainer else tokens.onSurfaceVariant,
                                    ),
                                )
                            }
                            if (!state.cameraPermissionGranted || !state.spatialDataPermissionGranted) {
                                ButtonChip(
                                    label = { Text("授权视觉") },
                                    onClick = {
                                        SpatialPermissionHelper.requestMissingPermissions(context, includeAudio = true)
                                        SpaceBubbleStore.requestTrackerRetry()
                                    },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = tokens.surfaceContainerHigh,
                                        contentColor = tokens.primary,
                                    ),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("走动", style = PicoTheme.typography.labelMedium, color = tokens.onSurfaceVariant)
                            Switch(
                                checked = state.isWalking,
                                onCheckedChange = { SpaceBubbleStore.toggleWalking() },
                                colors = SwitchDefaults.switchColors(
                                    checkedTrackColor = tokens.primary,
                                    checkedThumbColor = tokens.onPrimary,
                                    uncheckedTrackColor = tokens.surfaceContainerHigh,
                                    uncheckedThumbColor = tokens.onSurfaceVariant,
                                ),
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("防抖", style = PicoTheme.typography.labelMedium, color = tokens.onSurfaceVariant)
                            Switch(
                                checked = state.smoothingEnabled,
                                onCheckedChange = { SpaceBubbleStore.toggleSmoothing() },
                                colors = SwitchDefaults.switchColors(
                                    checkedTrackColor = tokens.primary,
                                    checkedThumbColor = tokens.onPrimary,
                                    uncheckedTrackColor = tokens.surfaceContainerHigh,
                                    uncheckedThumbColor = tokens.onSurfaceVariant,
                                ),
                            )
                        }
                        Button(
                            onClick = { SpaceBubbleStore.switchSpeaker() },
                            size = ButtonDefaults.Small,
                            shape = pillShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = tokens.secondaryContainer,
                                contentColor = tokens.onSecondaryContainer,
                            ),
                        ) {
                            Text(if (state.activeSpeaker == SpeakerId.ALEX_EN) "切林悦" else "切Alex")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun M3TranscriptMessageCard(item: BubbleMessage) {
    val cardTokens = GoogleSpatialTheme.forSpeaker(item.speaker)
    val cardShape = RoundedCornerShape(
        topStart = 20.dp,
        topEnd = 20.dp,
        bottomEnd = 20.dp,
        bottomStart = 6.dp,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(cardTokens.surfaceContainer)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${item.speaker.displayName} · ${item.speaker.directionTag}",
                style = PicoTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = cardTokens.primary,
            )
            Text(
                text = "${item.latencyMs}ms · ${item.timestamp}",
                style = PicoTheme.typography.labelSmall,
                color = cardTokens.onSurfaceMuted,
            )
        }
        Text(
            text = item.originalText,
            style = PicoTheme.typography.bodySmall.copy(fontSize = 14.sp),
            color = cardTokens.onSurfaceVariant,
        )
        Text(
            text = item.translatedText,
            style = PicoTheme.typography.bodyLargeMultiline.copy(fontSize = 18.sp),
            fontWeight = FontWeight.SemiBold,
            color = cardTokens.onSurface,
        )
    }
}
