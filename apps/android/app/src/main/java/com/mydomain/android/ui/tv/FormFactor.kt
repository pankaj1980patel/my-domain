package com.mydomain.android.ui.tv

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.staticCompositionLocalOf
import com.mydomain.android.core.FormFactorPlan
import com.mydomain.android.core.TvHardware
import android.hardware.camera2.CameraManager

/**
 * Whether this device is a TV, worked out once ([FormFactorPlan]) from the
 * UI mode and the leanback / touch screen features, and cached. Everything
 * else asks here (or [LocalIsTv] in a composable): the checks are not
 * scattered.
 */
object FormFactor {
    @Volatile private var cached: Boolean? = null
    @Volatile private var hw: TvHardware? = null

    /** A debug override (tests, screenshots on a phone): null = detect. */
    @Volatile var override: Boolean? = null

    @Suppress("DEPRECATION")
    fun isTv(ctx: Context): Boolean {
        override?.let { return it }
        cached?.let { return it }
        val app = ctx.applicationContext ?: ctx
        val pm = app.packageManager
        val mode = runCatching { app.getSystemService(UiModeManager::class.java)?.currentModeType }.getOrNull() ?: 0
        val leanback = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }.getOrDefault(false)
        val touch = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }.getOrDefault(true)
        return FormFactorPlan.isTv(mode, leanback, touch).also { cached = it }
    }

    /** What this TV has that a phone would (GPS, camera). */
    fun hardware(ctx: Context): TvHardware = hw ?: run {
        val pm = ctx.applicationContext.packageManager
        TvHardware(
            gps = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS) }.getOrDefault(false),
            // Some boxes claim a camera they don't have: there must be one to open.
            camera = runCatching {
                pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
                    ctx.getSystemService(CameraManager::class.java)?.cameraIdList?.isNotEmpty() == true
            }.getOrDefault(false),
        ).also { hw = it }
    }
}

/** True on a TV: provided once, at the top of the app. */
val LocalIsTv = staticCompositionLocalOf { false }
