package com.psp.spacebubble.platform

import android.os.Bundle
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.psp.spacebubble.spatial.SpatialPermissionHelper
import com.psp.spacebubble.state.detectEmulator

class LaunchActivity : SpatialLaunchActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // On physical PICO headsets, prompt CAMERA + SPATIAL_DATA + RECORD_AUDIO once at startup
        // so SpatialML Readback Mode can lock onto real speakers' 3D head XYZ coordinates.
        if (!detectEmulator()) {
            SpatialPermissionHelper.requestMissingPermissions(this, includeAudio = true)
        }
    }
}
