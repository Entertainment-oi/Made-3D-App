package io.github.entertainmentoi.made3d.nativeapp

import android.graphics.Color

object Config {
    const val HOST = "entertainment-oi.github.io"
    const val BASE_PATH = "/Made-3D-Correction/"
    const val BASE_URL = "https://$HOST$BASE_PATH"
    const val MANIFEST_NAME = "app-files.json"
    const val BRIDGE_SCRIPT_NAME = "__made3d_native_bridge.js"
    const val PREFS = "made3d_native"
    const val PREF_ORIENTATION = "orientation"
    const val TAG = "Made3D"
    val BG_COLOR: Int = Color.parseColor("#0d0e12")
}