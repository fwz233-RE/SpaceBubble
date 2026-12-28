package com.psp.spacebubble.spatial

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

data class SpatialPermissionSnapshot(
    val cameraGranted: Boolean = false,
    val spatialDataGranted: Boolean = false,
    val audioGranted: Boolean = false,
) {
    /**
     * True as soon as CAMERA is granted (minimum requirement for VST camera-derived readback).
     */
    val readbackReady: Boolean
        get() = cameraGranted

    /**
     * True when both CAMERA and PICO SPATIAL_DATA are granted so stereo 3D camera-space readback
     * never races ahead while the second OS permission popup is still open.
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
 * Runtime permission helper for PICO OS 6 SpatialML Readback Mode
 * (`android.permission.CAMERA` + `com.picovr.permission.SPATIAL_DATA` + `RECORD_AUDIO`).
 */
object SpatialPermissionHelper {
    private const val TAG = "SpaceBubblePerm"
    const val PERMISSION_SPATIAL_DATA = "com.picovr.permission.SPATIAL_DATA"
    const val REQ_CODE_SPATIAL_PERMS = 6301
    const val REQ_CODE_AUDIO_PERM = 6302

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

    fun requestMissingPermissions(context: Context, includeAudio: Boolean = true): Boolean {
        val activity = context.findActivity() ?: run {
            Log.w(TAG, "No hosting Activity available to prompt runtime permissions")
            return false
        }
        val missing = buildList {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.CAMERA)
            }
            // Check SPATIAL_DATA independently so upgraded installs that already had CAMERA still prompt it
            if (isPermissionDefinedOnDevice(activity, PERMISSION_SPATIAL_DATA) &&
                ContextCompat.checkSelfPermission(activity, PERMISSION_SPATIAL_DATA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(PERMISSION_SPATIAL_DATA)
            }
            if (includeAudio &&
                ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (missing.isEmpty()) return false
        Log.i(TAG, "Requesting runtime permissions: ${missing.joinToString()}")
        ActivityCompat.requestPermissions(activity, missing.toTypedArray(), REQ_CODE_SPATIAL_PERMS)
        return true
    }

    fun requestAudioPermission(context: Context): Boolean {
        val activity = context.findActivity() ?: run {
            Log.w(TAG, "No hosting Activity available to prompt RECORD_AUDIO permission")
            return false
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        Log.i(TAG, "Requesting runtime permission: RECORD_AUDIO")
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQ_CODE_AUDIO_PERM,
        )
        return true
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
