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
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonChip
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.ChipsDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SegmentControl
import com.pico.spatial.ui.design.SegmentControlDefaults
import com.pico.spatial.ui.design.SegmentItem
import com.pico.spatial.ui.design.Switch
import com.pico.spatial.ui.design.SwitchDefaults
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TextFieldDefaults
import com.pico.spatial.ui.design.itemContentPadding
import com.pico.spatial.ui.design.textStyle
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.psp.spacebubble.spatial.SpatialPermissionHelper
import com.psp.spacebubble.state.ApiConfigStore
import com.psp.spacebubble.state.BubbleMessage
import com.psp.spacebubble.state.DeepSeekAsrSource
import com.psp.spacebubble.state.DepthPreset
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.OfflineNmtTier
import com.psp.spacebubble.state.SpaceBubbleStore
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.TranslationEngine
import com.psp.spacebubble.translation.DoubaoSeedRealtimeClient
import com.psp.spacebubble.translation.LocalLlamaTranslator
import kotlinx.coroutines.launch
import java.util.Locale

const val CONSOLE_WINDOW_ID = "TranscriptConsole"
const val CONSOLE_WINDOW_TAG = "main"

/**
 * Two-Pane Spatial Console Window (independent WindowContainer).
 * Left pane: Multilingual conversation transcript stream.
 * Right pane: Target language & forward/reverse selector, Cloud/Edge model configuration, and 3D spatial tracking controls.
 */
@Composable
fun TranscriptConsoleWindow() {
    val context = LocalContext.current
    val state by SpaceBubbleStore.state.collectAsState()
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    var isFetchingTrial by remember { mutableStateOf(false) }
    var trialFeedback by remember { mutableStateOf("") }
    var showCustomKeyInputs by remember { mutableStateOf(false) }
    val tokens = GoogleSpatialTheme.forSpeaker(state.activeSpeaker)
    val pillShape = RoundedCornerShape(999.dp)
    val segmentSpec = SegmentControlDefaults.Small
    val activeLang = state.apiSettings.foreignLanguage
    val activeDir = state.apiSettings.translationDirection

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
            .padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Top App Bar (includes direct Mic Toggle & Engine Switcher so Console Window is 100% self-contained)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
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
                    style = PicoTheme.typography.headlineSmall.copy(fontSize = 21.sp),
                    fontWeight = FontWeight.Bold,
                    color = tokens.onSurface,
                )
                Text(
                    text = state.statusBanner,
                    style = PicoTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = tokens.onSurfaceMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Direct Engine Switcher inside Console Window
            SegmentControl(
                modifier = Modifier
                    .width(264.dp)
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
                        onClick = {
                            SpaceBubbleStore.selectEngine(engine)
                            ApiConfigStore.saveSelectedEngine(context, engine)
                        },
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

            // Direct Live Mic Toggle inside Console Window
            Button(
                onClick = { SpaceBubbleStore.requestMicToggle() },
                size = ButtonDefaults.Small,
                shape = pillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isListeningMic) tokens.recordingContainer else tokens.primary,
                    contentColor = if (state.isListeningMic) tokens.onRecordingContainer else tokens.onPrimary,
                ),
            ) {
                Text(
                    text = if (state.isListeningMic) "停止同传" else "实时同传",
                    fontWeight = FontWeight.Bold,
                )
            }

            if (state.isBubbleDismissed && (state.isListeningMic || state.activeBubble != null)) {
                Button(
                    onClick = { SpaceBubbleStore.restoreBubble() },
                    size = ButtonDefaults.Small,
                    shape = pillShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = tokens.secondaryContainer,
                        contentColor = tokens.onSecondaryContainer,
                    ),
                ) {
                    Text("显示气泡")
                }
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

        // Adaptive Two-Pane Body
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // LEFT PANE: Multilingual Conversation Stream
            Column(
                modifier = Modifier
                    .weight(1.12f)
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
                        text = "多语种会话流",
                        style = PicoTheme.typography.titleSmall.copy(fontSize = 16.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.onSurface,
                    )
                    Text(
                        text = "${activeDir.chipLabel(activeLang)} · ${state.history.size} 条记录",
                        style = PicoTheme.typography.labelSmall,
                        color = tokens.onSurfaceMuted,
                    )
                }

                if (state.history.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(20.dp))
                            .background(tokens.surfaceContainer)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "等待实时同传对话",
                                style = PicoTheme.typography.titleSmall.copy(fontSize = 17.sp),
                                fontWeight = FontWeight.SemiBold,
                                color = tokens.onSurface,
                            )
                            Text(
                                text = "点击底部控制栏「实时同传」即可开启收音；右侧可自由选择英语、日语、韩语、法语、德语、西语及自动双向 / 正反向锁定。",
                                style = PicoTheme.typography.bodySmall.copy(fontSize = 14.sp),
                                color = tokens.onSurfaceVariant,
                            )
                        }
                    }
                } else {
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
            }

            // RIGHT PANE: Language & Direction + Cloud/Edge Models + 3D Tracking
            Column(
                modifier = Modifier
                    .width(396.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Card 0: Target Foreign Language & Forward/Reverse Direction Selector
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(tokens.surfaceContainerLow)
                        .border(1.dp, tokens.glassRim, RoundedCornerShape(22.dp))
                        .padding(13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "同传语种与正反向",
                            style = PicoTheme.typography.titleSmall.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.onSurface,
                        )
                        Text(
                            text = "中 ↔ ${activeLang.zhName}",
                            style = PicoTheme.typography.labelSmall,
                            color = tokens.primary,
                        )
                    }

                    val allLangs = ForeignLanguage.entries
                    listOf(allLangs.subList(0, 3), allLangs.subList(3, 6)).forEach { rowLangs ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            rowLangs.forEach { lang ->
                                val selected = activeLang == lang
                                ButtonChip(
                                    label = { Text("${lang.zhName} ${lang.badgeCode}", maxLines = 1) },
                                    onClick = {
                                        SpaceBubbleStore.selectForeignLanguage(lang)
                                        ApiConfigStore.save(
                                            context,
                                            SpaceBubbleStore.state.value.apiSettings,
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

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TranslationDirection.entries.forEach { dir ->
                            val selected = activeDir == dir
                            ButtonChip(
                                label = {
                                    Text(
                                        text = dir.dockLabel(activeLang),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                onClick = {
                                    SpaceBubbleStore.selectTranslationDirection(dir)
                                    ApiConfigStore.save(
                                        context,
                                        SpaceBubbleStore.state.value.apiSettings,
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

                // Card A: Cloud API Keys + DeepSeek ASR Source + Offline llama.cpp Dual-Tier NMT
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(tokens.surfaceContainerLow)
                        .border(1.dp, tokens.glassRim, RoundedCornerShape(22.dp))
                        .padding(13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val dsReady = state.apiSettings.deepSeekApiKey.isNotBlank()
                    val dbReady = state.apiSettings.doubaoApiKey.isNotBlank()
                    val bothTrialReady = dsReady && dbReady

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "端云模型与 ASR 配置",
                            style = PicoTheme.typography.titleSmall.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = tokens.onSurface,
                        )
                        if (bothTrialReady) {
                            ButtonChip(
                                label = { Text(if (showCustomKeyInputs) "收起自定义Key" else "自定义Key", maxLines = 1) },
                                onClick = { showCustomKeyInputs = !showCustomKeyInputs },
                                colors = ChipsDefaults.chipColors(
                                    backgroundColor = tokens.surfaceContainer,
                                    contentColor = tokens.onSurfaceVariant,
                                ),
                            )
                        }
                    }

                    // One-tap Contest Evaluation API Key Auto-Fill Banner
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(tokens.surfaceContainer)
                            .border(1.dp, tokens.glassRim, RoundedCornerShape(18.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (bothTrialReady) "比赛测试 API 通道 · 已就绪" else "比赛评审测试通道",
                                style = PicoTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (bothTrialReady) tokens.liveGreen else tokens.primary,
                            )
                            Button(
                                onClick = {
                                    if (!isFetchingTrial) {
                                        isFetchingTrial = true
                                        trialFeedback = "正在获取比赛测试 API Key…"
                                        scope.launch {
                                            val res = ApiConfigStore.fetchContestTrialConfig(
                                                context = context,
                                                current = SpaceBubbleStore.state.value.apiSettings,
                                            )
                                            isFetchingTrial = false
                                            res.onSuccess { filled ->
                                                DoubaoSeedRealtimeClient.clearUnreachableCooldown()
                                                val merged = SpaceBubbleStore.mergeTrialKeysPreservingUserChoices(filled.settings)
                                                ApiConfigStore.save(context, merged)
                                                if (SpaceBubbleStore.state.value.engine == TranslationEngine.OFFLINE_EDGE) {
                                                    SpaceBubbleStore.selectEngine(TranslationEngine.DOUBAO_CLOUD)
                                                    ApiConfigStore.saveSelectedEngine(context, TranslationEngine.DOUBAO_CLOUD)
                                                }
                                                SpaceBubbleStore.updateStatusBanner(filled.bannerMessage)
                                                trialFeedback = "已自动填入两个测试 API Key，支持多语种云端实时同传"
                                            }.onFailure { err ->
                                                val isNonPico = err.message == "NON_PICO_DEVICE"
                                                trialFeedback = if (isNonPico) {
                                                    "设备鉴权未通过：测试通道仅限 PICO 空间设备使用"
                                                } else {
                                                    "PICO 设备鉴权或拉取失败，请确认头显已联网后重试"
                                                }
                                                SpaceBubbleStore.updateStatusBanner(trialFeedback)
                                            }
                                        }
                                    }
                                },
                                size = ButtonDefaults.Small,
                                shape = pillShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (bothTrialReady) tokens.secondaryContainer else tokens.primaryContainer,
                                    contentColor = if (bothTrialReady) tokens.onSecondaryContainer else tokens.onPrimaryContainer,
                                ),
                            ) {
                                Text(
                                    when {
                                        isFetchingTrial -> "填入中…"
                                        bothTrialReady -> "重新填入测试 Key"
                                        else -> "填入测试 API Key"
                                    }
                                )
                            }
                        }
                        Text(
                            text = if (trialFeedback.isNotEmpty()) {
                                trialFeedback
                            } else if (bothTrialReady) {
                                "本作品提供大赛评审专用测试 API，双通道密钥均已配置，支持英/日/韩/法/德/西多语种实时同传。"
                            } else {
                                "本作品提供大赛评审专用测试 API，点击上方按钮即可自动填入 DeepSeek 与豆包密钥并正常使用。"
                            },
                            style = PicoTheme.typography.labelSmall,
                            color = tokens.onSurfaceVariant,
                        )
                    }
                    if (!bothTrialReady || showCustomKeyInputs) {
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
                    }

                    // DeepSeek ASR Source Toggle (Cloud Streaming ASR vs Built-in Local Zipformer Small)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val activeAsr = state.apiSettings.deepSeekAsrSource
                        Text(
                            text = "识别语音源",
                            style = PicoTheme.typography.labelSmall,
                            color = tokens.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DeepSeekAsrSource.entries.forEach { source ->
                                val selected = activeAsr == source
                                ButtonChip(
                                    label = { Text(source.shortLabel, maxLines = 1) },
                                    onClick = {
                                        SpaceBubbleStore.selectDeepSeekAsrSource(source)
                                        ApiConfigStore.save(
                                            context,
                                            SpaceBubbleStore.state.value.apiSettings,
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

                    if (!bothTrialReady || showCustomKeyInputs) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "豆包 (${state.apiSettings.doubaoModel}) · ${if (dbReady) "已就绪" else "未配置"}",
                                style = PicoTheme.typography.labelSmall,
                                color = if (dbReady) tokens.primary else tokens.onSurfaceMuted,
                            )
                            TextField(
                                value = state.apiSettings.doubaoApiKey,
                                onValueChange = { key ->
                                    DoubaoSeedRealtimeClient.clearUnreachableCooldown()
                                    val updated = state.apiSettings.copy(doubaoApiKey = key)
                                    SpaceBubbleStore.updateApiSettings { updated }
                                    ApiConfigStore.save(context, updated)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                visualTransformation = PasswordVisualTransformation(),
                                placeholder = { Text("输入豆包 Key（同步支持多语种云端流式 ASR）") },
                                colors = TextFieldDefaults.textFieldColors(
                                    backgroundColor = tokens.surfaceContainer,
                                    focusedColor = tokens.surfaceContainerHigh,
                                    textColor = tokens.onSurface,
                                    placeholderColor = tokens.onSurfaceMuted,
                                ),
                            )
                        }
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
                                            SpaceBubbleStore.state.value.apiSettings,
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

                // Card B: 3D Tracking & Spatial Permissions
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(tokens.surfaceContainerLow)
                        .border(1.dp, tokens.glassRim, RoundedCornerShape(22.dp))
                        .padding(13.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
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
                        val permTag = when {
                            state.cameraPermissionGranted && state.spatialDataPermissionGranted -> "相机+空间已授权"
                            state.cameraPermissionGranted -> "待授SPATIAL_DATA"
                            else -> "待授CAMERA"
                        }
                        Text(
                            text = state.spatialMlStatusNote,
                            style = PicoTheme.typography.labelSmall,
                            color = if (state.liveFaceLocked) tokens.liveGreen else tokens.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "世界坐标 (%.2f, %.2f, %.2f)m · 防抖 %.1f→%.1fmm · %s",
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
                                    label = { Text(preset.label, maxLines = 1) },
                                    onClick = { SpaceBubbleStore.selectDepthPreset(preset) },
                                    colors = ChipsDefaults.chipColors(
                                        backgroundColor = if (selected) tokens.primaryContainer else tokens.surfaceContainer,
                                        contentColor = if (selected) tokens.onPrimaryContainer else tokens.onSurfaceVariant,
                                    ),
                                )
                            }
                        }
                        if (!state.isEmulator || !state.cameraPermissionGranted || !state.spatialDataPermissionGranted) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!state.isEmulator) {
                                    ButtonChip(
                                        label = { Text("重置到眼前", maxLines = 1) },
                                        onClick = { SpaceBubbleStore.requestWorldAnchorReset() },
                                        colors = ChipsDefaults.chipColors(
                                            backgroundColor = tokens.secondaryContainer,
                                            contentColor = tokens.onSecondaryContainer,
                                        ),
                                    )
                                }
                                if (!state.cameraPermissionGranted || !state.spatialDataPermissionGranted) {
                                    ButtonChip(
                                        label = { Text("授权视觉", maxLines = 1) },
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
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "3D 空间坐标低通防抖滤波",
                            style = PicoTheme.typography.labelMedium,
                            color = tokens.onSurfaceVariant,
                        )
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
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${item.roleLabel} · ${item.directionLabel}",
                style = PicoTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = cardTokens.primary,
                maxLines = 1,
            )
            Text(
                text = "${item.engineLabel} · ${item.latencyMs}ms · ${item.timestamp}",
                modifier = Modifier.weight(1f),
                style = PicoTheme.typography.labelSmall,
                color = cardTokens.onSurfaceMuted,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
