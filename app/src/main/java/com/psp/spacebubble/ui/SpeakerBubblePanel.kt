package com.psp.spacebubble.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.psp.spacebubble.state.BubbleMessage
import com.psp.spacebubble.state.ForeignLanguage
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.TranslationDirection
import com.psp.spacebubble.state.TranslationEngine
import java.util.Locale

/**
 * First-principles AR Live Translate spatial speech bubble.
 * Hidden by default on launch (never blocks FOV with an uncloseable Welcome card),
 * includes an explicit top-right close button (`✕`), and reflects live multilingual
 * forward/reverse direction badges.
 */
@Composable
fun SpeakerBubblePanel(
    message: BubbleMessage?,
    foreignLanguage: ForeignLanguage,
    translationDirection: TranslationDirection,
    activeEngine: TranslationEngine,
    onDismiss: () -> Unit,
) {
    val activeSpeaker = message?.speaker ?: when (translationDirection) {
        TranslationDirection.ZH_TO_FOREIGN -> SpeakerId.LIN_ZH
        else -> SpeakerId.ALEX_EN
    }
    val tokens = GoogleSpatialTheme.forSpeaker(activeSpeaker)
    val bubbleShape = RoundedCornerShape(
        topStart = 32.dp,
        topEnd = 32.dp,
        bottomEnd = 32.dp,
        bottomStart = 8.dp,
    )

    val eyebrowRole: String
    val eyebrowDirection: String
    val badgeText: String
    val topLineText: String
    val bottomLineText: String

    if (message != null) {
        val shortEngine = when {
            message.engineLabel.contains("DeepSeek", ignoreCase = true) -> "DeepSeek"
            message.engineLabel.contains("Realtime", ignoreCase = true) -> "豆包 Realtime"
            message.engineLabel.contains("豆包") -> "豆包"
            message.engineLabel.contains("Index-2B", ignoreCase = true) -> "端侧 Index-2B"
            message.engineLabel.contains("0.5B", ignoreCase = true) -> "端侧 0.5B"
            else -> "端侧离线"
        }
        val latencyText = if (message.latencyMs >= 1000L) {
            String.format(Locale.US, "%.1fs", message.latencyMs / 1000f)
        } else {
            "${message.latencyMs}ms"
        }
        eyebrowRole = message.roleLabel
        eyebrowDirection = message.directionLabel
        badgeText = if (message.isStreaming) "$shortEngine · 翻译中" else "$shortEngine · $latencyText"
        topLineText = message.originalText
        bottomLineText = message.translatedText
    } else {
        eyebrowRole = "实时聆听中"
        eyebrowDirection = translationDirection.chipLabel(foreignLanguage)
        badgeText = "${activeEngine.shortLabel} · 待开口"
        topLineText = "麦克风已开启，请直接开口说话…"
        bottomLineText = when (translationDirection) {
            TranslationDirection.AUTO -> "中 ↔ ${foreignLanguage.zhName} 自动双向同传"
            TranslationDirection.FOREIGN_TO_ZH -> "正向锁定：${foreignLanguage.zhName} → 中文"
            TranslationDirection.ZH_TO_FOREIGN -> "反向锁定：中文 → ${foreignLanguage.zhName}"
        }
    }

    Column(
        modifier = Modifier
            .size(620.dp, 240.dp)
            .clip(bubbleShape)
            .backgroundMaterial(enable = true, style = Material.Regular)
            .background(
                Brush.verticalGradient(
                    listOf(
                        tokens.glassSurfaceElevated,
                        tokens.glassSurface,
                    )
                )
            )
            .border(1.dp, tokens.glassRim, bubbleShape)
            .padding(horizontal = 28.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Header: Direction badge on left, engine latency pill + explicit Close (✕) button on right
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (message == null) tokens.liveGreen else tokens.primary),
                )
                Text(
                    text = eyebrowRole,
                    style = PicoTheme.typography.titleSmall.copy(fontSize = 18.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.primary,
                )
                Text(
                    text = "·  $eyebrowDirection",
                    style = PicoTheme.typography.bodySmall.copy(fontSize = 15.sp),
                    color = tokens.onSurfaceMuted,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(tokens.surfaceContainer)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = badgeText,
                        style = PicoTheme.typography.labelSmall.copy(fontSize = 13.sp),
                        fontWeight = FontWeight.Medium,
                        color = tokens.onSurfaceVariant,
                    )
                }

                Button(
                    onClick = onDismiss,
                    size = ButtonDefaults.Small,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = tokens.surfaceContainerHigh,
                        contentColor = tokens.onSurfaceVariant,
                    ),
                ) {
                    Text(
                        text = "✕",
                        style = PicoTheme.typography.labelMedium.copy(fontSize = 14.sp),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Body: live recognized speech + bold high-contrast translation
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = topLineText,
                style = PicoTheme.typography.bodyMediumMultiline.copy(
                    fontSize = 17.sp,
                    lineHeight = 23.sp,
                ),
                color = tokens.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = bottomLineText,
                style = PicoTheme.typography.headlineMedium.copy(
                    fontSize = if (message != null) 28.sp else 24.sp,
                    lineHeight = if (message != null) 36.sp else 32.sp,
                ),
                fontWeight = FontWeight.Bold,
                color = tokens.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
