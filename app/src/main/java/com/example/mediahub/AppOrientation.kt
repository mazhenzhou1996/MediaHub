package com.example.mediahub

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo

internal const val KEY_GENERAL_ORIENTATION = "general_orientation"

internal fun generalOrientationMode(prefs: android.content.SharedPreferences): String =
    prefs.getString(KEY_GENERAL_ORIENTATION, "system") ?: "system"

internal fun applyOrientationMode(context: Context, mode: String) {
    val activity = context as? Activity ?: return
    activity.requestedOrientation = when (mode) {
        "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }
}
