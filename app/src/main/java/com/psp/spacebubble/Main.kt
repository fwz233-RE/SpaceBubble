package com.psp.spacebubble

import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultStage
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.WindowContainerSize
import com.psp.spacebubble.content.HomeStage
import com.psp.spacebubble.ui.CONSOLE_WINDOW_ID
import com.psp.spacebubble.ui.TranscriptConsoleWindow

fun mainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultStage {
            PicoTheme {
                HomeStage()
            }
        }

        WindowContainer(
            id = CONSOLE_WINDOW_ID,
            defaultSize = WindowContainerSize(width = 940.dp, height = 650.dp),
        ) {
            PicoTheme {
                TranscriptConsoleWindow()
            }
        }
    }
