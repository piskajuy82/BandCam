package com.bandcam.app

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/** Centre-crop in display coordinates before sampling YUV; honour crop, row and chroma pixel strides. */
fun encode(image: ImageProxy, cfg: Config): ByteArray {
    val crop = image.cropRect
    val rot = image.imageInfo.rotationDegrees
    val sideways = rot == 90 || rot == 270
    val rw = if (sideways) crop.height() else crop.width()
    val rh = if (sideways) crop.width() else crop.height()
    val w = cfg.width
    val h = cfg.height
    val scale = minOf(rw.toDouble()/w, rh.toDouble()/h)
    val left = (rw-scale*w)/2
    val top = (rh-scale*h)/2
    val planes = image.planes
    val buffers = planes.map { it.buffer.duplicate() }
    val rows = planes.map { it.rowStride }
    val pixels = planes.map { it.pixelStride }
    val yb = buffers[0]
    val ub = buffers[1]
    val vb = buffers[2]
    val yp = yb.position()
    val up = ub.position()
    val vp = vb.position()
    val yr = rows[0]
    val ur = rows[1]
    val vr = rows[2]
    val ys = pixels[0]
    val us = pixels[1]
    val vs = pixels[2]
    val rgb = IntArray(w*h)
    val front = cfg.facing == "front"
    for (dy in 0 until h) {
        val v = (top + (dy + 0.5) * scale).toInt().coerceIn(0, rh - 1)
        for (dx in 0 until w) {
            val u = (left + ((if (front) w - 1 - dx else dx) + 0.5) * scale).toInt().coerceIn(0, rw - 1)
            val x = crop.left + when (rot) { 90 -> v; 180 -> crop.width() - 1 - u; 270 -> crop.width() - 1 - v; else -> u }
            val y = crop.top + when (rot) { 90 -> crop.height() - 1 - u; 180 -> crop.height() - 1 - v; 270 -> u; else -> v }
            val luma = 298 * ((yb.get(yp + y * yr + x * ys).toInt() and 255) - 16)
            val l = if (luma > 0) luma else 0
            val cx = x / 2
            val cy = y / 2
            val cb = (ub.get(up + cy * ur + cx * us).toInt() and 255) - 128
            val cr = (vb.get(vp + cy * vr + cx * vs).toInt() and 255) - 128
            var red = (l + 409 * cr + 128) shr 8
            if (red < 0) red = 0 else if (red > 255) red = 255
            var green = (l - 100 * cb - 208 * cr + 128) shr 8
            if (green < 0) green = 0 else if (green > 255) green = 255
            var blue = (l + 516 * cb + 128) shr 8
            if (blue < 0) blue = 0 else if (blue > 255) blue = 255
            rgb[dy * w + dx] = (255 shl 24) or (red shl 16) or (green shl 8) or blue
        }
    }
    val bitmap = Bitmap.createBitmap(rgb,w,h,Bitmap.Config.ARGB_8888)
    fun compress(source: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().use { out ->
        check(source.compress(Bitmap.CompressFormat.JPEG, quality, out))
        out.toByteArray()
    }
    val budget = cfg.jpegBudget
    return try {
        var encoded = compress(bitmap, cfg.quality)
        if (cfg.preset == "quality") {
            // Prefer 192x256 and 176x234; only heavy textured scenes fall back to lower steps.
            val plan = listOf(
                192 to 65, 192 to 60, 192 to 55,
                176 to 60, 176 to 55, 176 to 50,
                160 to 55, 160 to 50, 160 to 45, 160 to 40, 160 to 35,
                144 to 45, 144 to 40, 144 to 35, 144 to 30,
                128 to 40, 128 to 35, 128 to 30,
                112 to 35, 112 to 30, 112 to 25,
                96 to 30, 96 to 25,
                80 to 25, 80 to 20,
                64 to 20
            )
            for ((targetWidth, nextQuality) in plan) {
                if (encoded.size <= budget) break
                if (targetWidth > w) continue
                val scaled = if (targetWidth == w) bitmap else Bitmap.createScaledBitmap(bitmap, targetWidth, targetWidth * 4 / 3, true)
                encoded = try { compress(scaled, nextQuality) } finally { if (scaled !== bitmap) scaled.recycle() }
            }
        } else {
            var quality = cfg.quality
            val qualitySteps = when (cfg.preset) {
                "smooth" -> listOf(55, 50, 45)
                "balance" -> listOf(80, 75, 70, 65)
                else -> emptyList()
            }
            for (next in qualitySteps) {
                if (encoded.size <= budget) break
                quality = next
                encoded = compress(bitmap, quality)
            }
            val widths = when (cfg.preset) {
                "smooth" -> listOf(128, 112, 96, 80, 64)
                "balance" -> listOf(160, 144, 128, 112, 96, 80)
                else -> emptyList()
            }
            if (encoded.size > budget) {
                for (targetWidth in widths) {
                    if (encoded.size <= budget) break
                    if (targetWidth >= w) continue
                    val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetWidth * 4 / 3, true)
                    encoded = try { compress(scaled, quality) } finally { scaled.recycle() }
                }
            }
        }
        encoded
    } finally { bitmap.recycle() }
}
