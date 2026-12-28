package com.bandcam.app

import org.json.JSONObject

const val PATH = "/bandcam/v1"
fun packet(type: String) = JSONObject().put("path", PATH).put("t", type)

interface Link {
    fun start()
    fun stop()
    fun reconnect()
    fun send(message: JSONObject, done: (Boolean) -> Unit = {})
}

val PRESETS = setOf("smooth", "balance", "quality")

/** Only three fixed presets remain. Zoom is a normalized linear value 0..1. */
data class Config(
    val preset: String = "balance",
    val facing: String = "back",
    val zoom: Float = 0f,
    val recording: Boolean = false
) {
    val quality: Int get() = when (preset) { "smooth" -> 60; "balance" -> 85; "quality" -> 70; else -> 85 }
    val fps: Int get() = when (preset) { "smooth" -> 12; "balance" -> 8; "quality" -> 4; else -> 8 }
    val width: Int get() = when (preset) { "smooth" -> 128; "balance" -> 160; "quality" -> 192; else -> 160 }
    val height: Int get() = when (preset) { "smooth" -> 170; "balance" -> 212; "quality" -> 256; else -> 212 }
    /** Raw JPEG budget per preset; every preset adapts JPEG quality first, then width if still over. */
    val jpegBudget: Int get() = when (preset) { "smooth" -> 1500; "balance" -> 3400; "quality" -> 3400; else -> 3400 }

    fun select(name: String) = if (name in PRESETS) copy(preset = name) else this

    fun json() = packet("cfg")
        .put("preset", preset)
        .put("facing", facing)
        .put("zoom", zoom.toDouble().coerceIn(0.0, 1.0))
        .put("recording", recording)

    companion object {
        fun read(j: JSONObject): Config {
            val preset = j.optString("preset").takeIf { it in PRESETS } ?: "balance"
            val facing = if (j.optString("facing") == "front") "front" else "back"
            val rawZoom = j.optDouble("zoom", 0.0)
            val zoom = if (rawZoom.isNaN()) 0.0 else rawZoom.coerceIn(0.0, 1.0)
            return Config(preset = preset, facing = facing, zoom = zoom.toFloat(), recording = false)
        }
    }
}
