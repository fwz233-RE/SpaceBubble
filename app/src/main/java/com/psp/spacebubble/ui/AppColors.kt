package com.psp.spacebubble.ui

import androidx.compose.ui.graphics.Color
import com.psp.spacebubble.state.SpeakerId

/**
 * Google Android XR × Material Design 3 Expressive (Dark Tonal Glass) design tokens.
 * Built purely with Compose Color + PICO SpatialUI (zero Material3 library imports).
 *
 * First-principles rationale:
 * - In bright MR passthrough rooms, translucent dark-tonal glass (Material.Regular + ~80% deep
 *   neutral tint + 1dp specular hairline rim) delivers effortless readability and true spatial depth,
 *   avoiding the "flat white sticker pasted on a photo" look.
 * - Dynamic tonal accents shift cleanly between Google Blue (Alex EN->ZH) and Google Mint (林悦 ZH->EN).
 */
data class M3SpatialTokens(
    // Translucent spatial glass surfaces
    val glassSurface: Color,
    val glassSurfaceElevated: Color,
    val glassRim: Color,
    val dividerHairline: Color,
    // Tonal containers (Material 3 Dark Dynamic roles)
    val surfaceContainerLow: Color,
    val surfaceContainer: Color,
    val surfaceContainerHigh: Color,
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val tertiaryContainer: Color,
    val onTertiaryContainer: Color,
    // Text hierarchy
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val onSurfaceMuted: Color,
    // Semantic state
    val liveGreen: Color,
    val recordingContainer: Color,
    val onRecordingContainer: Color,
)

object GoogleSpatialTheme {
    // Google Material 3 Dark Dynamic — Google Blue seed (Alex · EN -> ZH)
    val blueSeed = M3SpatialTokens(
        glassSurface = Color(0xCC16181E),
        glassSurfaceElevated = Color(0xDB1D2028),
        glassRim = Color(0x33FFFFFF),
        dividerHairline = Color(0x24FFFFFF),
        surfaceContainerLow = Color(0xB81E212B),
        surfaceContainer = Color(0xCC252936),
        surfaceContainerHigh = Color(0xE02E3342),
        primary = Color(0xFFA8C7FA),
        onPrimary = Color(0xFF062E6F),
        primaryContainer = Color(0xFF0842A0),
        onPrimaryContainer = Color(0xFFD3E3FD),
        secondaryContainer = Color(0xFF2B3242),
        onSecondaryContainer = Color(0xFFDCE4F5),
        tertiaryContainer = Color(0xFF263B32),
        onTertiaryContainer = Color(0xFFC4EED0),
        onSurface = Color(0xFFF3F5FA),
        onSurfaceVariant = Color(0xFFC2C9D6),
        onSurfaceMuted = Color(0x999AA3B5),
        liveGreen = Color(0xFF6DD58C),
        recordingContainer = Color(0xFF8C1D18),
        onRecordingContainer = Color(0xFFFFDAD6),
    )

    // Google Material 3 Dark Dynamic — Google Mint / Emerald seed (林悦 · ZH -> EN)
    val mintSeed = M3SpatialTokens(
        glassSurface = Color(0xCC141B18),
        glassSurfaceElevated = Color(0xDB1A2420),
        glassRim = Color(0x33FFFFFF),
        dividerHairline = Color(0x24FFFFFF),
        surfaceContainerLow = Color(0xB81B2520),
        surfaceContainer = Color(0xCC223029),
        surfaceContainerHigh = Color(0xE02B3D34),
        primary = Color(0xFF6DD58C),
        onPrimary = Color(0xFF00391B),
        primaryContainer = Color(0xFF0F5223),
        onPrimaryContainer = Color(0xFFC4EED0),
        secondaryContainer = Color(0xFF25372E),
        onSecondaryContainer = Color(0xFFD5EDE0),
        tertiaryContainer = Color(0xFF1F3448),
        onTertiaryContainer = Color(0xFFD3E3FD),
        onSurface = Color(0xFFF2F7F4),
        onSurfaceVariant = Color(0xFFB9CCC1),
        onSurfaceMuted = Color(0x998FA69A),
        liveGreen = Color(0xFF6DD58C),
        recordingContainer = Color(0xFF8C1D18),
        onRecordingContainer = Color(0xFFFFDAD6),
    )

    fun forSpeaker(speaker: SpeakerId): M3SpatialTokens =
        if (speaker == SpeakerId.ALEX_EN) blueSeed else mintSeed
}
