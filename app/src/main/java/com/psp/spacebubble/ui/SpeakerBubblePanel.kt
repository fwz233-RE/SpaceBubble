package com.psp.spacebubble.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.material.backgroundMaterial
import com.pico.spatial.ui.platform.Material
import com.psp.spacebubble.state.BubbleMessage
import com.psp.spacebubble.state.SpeakerId
import com.psp.spacebubble.state.SpeakerSpatialPose
import java.util.Locale

/**
 * First-principles AR Live Translate spatial speech bubble (Google Android XR × Material 3).
 * Zero developer clutter, zero nested boxes — pure breathing room, huge legible translated text,
 * soft dark-tonal translucent glass, and a single subtle speaker & latency header.
 */
@Composable
fun SpeakerBubblePanel(
    message: BubbleMessage,
    pose: SpeakerSpatialPose,
    smoothingEnabled: Boolean,
) {
    val tokens = GoogleSpatialTheme.forSpeaker(message.speaker)
    val bubbleShape = RoundedCornerShape(
        topStart = 32.dp,
        topEnd = 32.dp,
        bottomEnd = 32.dp,
        bottomStart = 8.dp,
    )
    val shortEngine = when {
        message.engineLabel.contains("DeepSeek", ignoreCase = true) -> "DeepSeek"
        message.engineLabel.contains("Seed-Realtime", ignoreCase = true) -> "豆包 Realtime"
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
            .padding(horizontal = 30.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Minimal single-line speaker & engine eyebrow (no noisy debug badges)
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
                        .background(tokens.primary),
                )
                Text(
                    text = message.speaker.displayName,
                    style = PicoTheme.typography.titleSmall.copy(fontSize = 18.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.primary,
                )
                Text(
                    text = "·  ${message.speaker.directionTag}",
                    style = PicoTheme.typography.bodySmall.copy(fontSize = 15.sp),
                    color = tokens.onSurfaceMuted,
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(tokens.surfaceContainer)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = if (message.isStreaming) "$shortEngine · 翻译中" else "$shortEngine · $latencyText",
                    style = PicoTheme.typography.labelSmall.copy(fontSize = 13.sp),
                    fontWeight = FontWeight.Medium,
                    color = tokens.onSurfaceVariant,
                )
            }
        }

        // Hero content: calm original speech + bold high-contrast large translation
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = message.originalText,
                style = PicoTheme.typography.bodyMediumMultiline.copy(
                    fontSize = 17.sp,
                    lineHeight = 23.sp,
                ),
                color = tokens.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = message.translatedText,
                style = PicoTheme.typography.headlineMedium.copy(
                    fontSize = 29.sp,
                    lineHeight = 37.sp,
                ),
                fontWeight = FontWeight.Bold,
                color = tokens.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
