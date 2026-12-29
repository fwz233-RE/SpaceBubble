package com.psp.spacebubble.platform

import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.psp.spacebubble.state.SpaceBubbleStore

class LaunchActivity : SpatialLaunchActivity() {
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        SpaceBubbleStore.requestTrackerRetry()
    }
}
