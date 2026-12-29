package com.psp.spacebubble.platform

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch
import com.psp.spacebubble.mainApp
import com.psp.spacebubble.spatial.SpatialPermissionHelper

class SpatialApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SpatialPermissionHelper.installActivityTracker(this)
        launch(::mainApp)
    }
}
