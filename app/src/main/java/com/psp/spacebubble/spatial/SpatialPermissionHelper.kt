package com.psp.spacebubble.spatial

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.psp.spacebubble.state.SpaceBubbleStore
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

data class SpatialPermissionSnapshot(
    val cameraGranted: Boolean = false,
    val spatialDataGranted: Boolean = false,
    val audioGranted: Boolean = false,
) {
    /**
     * True as soon as CAMERA is granted (minimum requirement for VST camera-derived SpatialML readback).
     */
    val readbackReady: Boolean
        get() = cameraGranted

    /**
     * True when both CAMERA and PICO SPATIAL_DATA are granted.
     */
    val fullSpatialReady: Boolean
        get() = cameraGranted && spatialDataGranted

    fun summaryLabel(): String = when {
        cameraGranted && spatialDataGranted -> "相机 + 空间定位已授权"
        cameraGranted && !spatialDataGranted -> "已授相机（待授 SPATIAL_DATA）"
        else -> "未授 CAMERA 相机权限"
    }
}

/**
 * Runtime permission helper for PICO OS 6 Full-Space Stage SpatialML Readback Mode
 * (`android.permission.CAMERA` + `com.picovr.permission.SPATIAL_DATA` + `RECORD_AUDIO`).
 *
 * Tracks the live foreground Activity (`SpatialStubActivity` in Full Space Stage as well as
 * `LaunchActivity`) so runtime permission prompts always attach to the active visible window
 * rather than failing inside Stage `AttachmentPanel` virtual-display contexts.
 */
object SpatialPermissionHelper {
    private const val TAG = "SpaceBubblePerm"
    const val PERMISSION_SPATIAL_DATA = "com.picovr.permission.SPATIAL_DATA"
    const val REQ_CODE_SPATIAL_PERMS = 6301
    const val REQ_CODE_AUDIO_PERM = 6302

    private val lifecycleInstalled = AtomicBoolean(false)
    @Volatile
    private var activeActivityRef: WeakReference<Activity>? = null

    fun installActivityTracker(application: Application) {
        if (!lifecycleInstalled.compareAndSet(false, true)) return
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activeActivityRef = WeakReference(activity)
                    }
                }

                override fun onActivityStarted(activity: Activity) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activeActivityRef = WeakReference(activity)
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activeActivityRef = WeakReference(activity)
                        // Wake SpatialML tracker whenever returning from OS permission dialog in Full Space
                        SpaceBubbleStore.requestTrackerRetry()
                    }
                }

                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) {
                    if (activeActivityRef?.get() === activity) {
                        activeActivityRef = null
                    }
                }
            }
        )
    }

    fun snapshot(context: Context): SpatialPermissionSnapshot {
        val cam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val audio = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val spatialDefined = isPermissionDefinedOnDevice(context, PERMISSION_SPATIAL_DATA)
        val spatial = if (!spatialDefined) {
            true
        } else {
            ContextCompat.checkSelfPermission(context, PERMISSION_SPATIAL_DATA) ==
                PackageManager.PERMISSION_GRANTED
        }
        return SpatialPermissionSnapshot(
            cameraGranted = cam,
            spatialDataGranted = spatial,
            audioGranted = audio,
        )
    }

    fun missingPermissions(context: Context, includeAudio: Boolean = true): List<String> {
        return buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.CAMERA)
            }
            if (isPermissionDefinedOnDevice(context, PERMISSION_SPATIAL_DATA) &&
                ContextCompat.checkSelfPermission(context, PERMISSION_SPATIAL_DATA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(PERMISSION_SPATIAL_DATA)
            }
            if (includeAudio &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    fun requestMissingPermissions(context: Context, includeAudio: Boolean = true): Boolean {
        val missing = missingPermissions(context, includeAudio = includeAudio)
        if (missing.isEmpty()) return false
        val activity = resolveActivity(context) ?: run {
            Log.w(TAG, "No active hosting Activity available yet to prompt: ${missing.joinToString()}")
            return false
        }
        Log.i(TAG, "Requesting runtime permissions on ${activity.javaClass.simpleName}: ${missing.joinToString()}")
        ActivityCompat.requestPermissions(activity, missing.toTypedArray(), REQ_CODE_SPATIAL_PERMS)
        return true
    }

    fun requestAudioPermission(context: Context): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val activity = resolveActivity(context) ?: run {
            Log.w(TAG, "No active hosting Activity available to prompt RECORD_AUDIO permission")
            return false
        }
        Log.i(TAG, "Requesting runtime permission RECORD_AUDIO on ${activity.javaClass.simpleName}")
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQ_CODE_AUDIO_PERM,
        )
        return true
    }

    private fun resolveActivity(context: Context): Activity? {
        val fromCtx = context.findActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
        if (fromCtx != null) return fromCtx
        return activeActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    private fun isPermissionDefinedOnDevice(context: Context, permission: String): Boolean {
        return try {
            context.packageManager.getPermissionInfo(permission, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
