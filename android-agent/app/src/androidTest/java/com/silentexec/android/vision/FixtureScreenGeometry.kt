package com.silentexec.android.vision

import kotlin.math.roundToInt

/**
 * Test-only coordinate contract. The capture must be proved to be an
 * uncropped window-sized raster; the preprocessing transform is explicit.
 * Coordinates 0..1000 refer to first/last pixel centers of the model canvas.
 * No gesture, model, screen capture, or Android permission is implemented here.
 */
internal object FixtureScreenGeometry {
    data class RectPx(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Long get() = right.toLong() - left
        val height: Long get() = bottom.toLong() - top
        fun contains(other: RectPx): Boolean =
            other.width > 0 && other.height > 0 &&
                other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom
    }
    data class Stamp(
        val packageName: String, val windowId: Int, val displayId: Int,
        val bounds: RectPx, val displayRotation: Int, val observationEpoch: Long
    )
    data class Snapshot(
        val stamp: Stamp, val startMs: Long, val rasterWidth: Int, val rasterHeight: Int,
        val crop: RectPx, val clockwiseRotation: Int, val canvasWidth: Int, val canvasHeight: Int,
        val content: RectPx
    )
    data class Point(val x: Int, val y: Int)

    fun map(
        snapshot: Snapshot, freshStamp: Stamp?, nowMs: Long, optedIn: Boolean,
        safeWindow: Boolean, nx: Double, ny: Double
    ): Point? {
        val s = snapshot
        val b = s.stamp.bounds
        if (!optedIn || !safeWindow || freshStamp != s.stamp ||
            s.startMs < 0 || nowMs < s.startMs || nowMs - s.startMs > 5_000L ||
            s.stamp.packageName.isBlank() || s.stamp.windowId < 0 || s.stamp.displayId < 0 ||
            s.stamp.displayRotation !in 0..3 || s.stamp.observationEpoch < 0 ||
            b.left < 0 || b.top < 0 || b.width != s.rasterWidth.toLong() ||
            b.height != s.rasterHeight.toLong() || s.rasterWidth < 2 || s.rasterHeight < 2 ||
            s.canvasWidth < 2 || s.canvasHeight < 2 ||
            !nx.isFinite() || !ny.isFinite() || nx !in 0.0..1000.0 || ny !in 0.0..1000.0 ||
            !RectPx(0, 0, s.rasterWidth, s.rasterHeight).contains(s.crop) ||
            !RectPx(0, 0, s.canvasWidth, s.canvasHeight).contains(s.content) ||
            s.crop.width < 2 || s.crop.height < 2 || s.content.width < 2 || s.content.height < 2 ||
            s.clockwiseRotation !in listOf(0, 90, 180, 270)
        ) return null

        val u = nx * (s.canvasWidth - 1) / 1000.0
        val v = ny * (s.canvasHeight - 1) / 1000.0
        val c = s.content
        if (u < c.left || u > c.right - 1 || v < c.top || v > c.bottom - 1) return null
        val w = s.crop.width - 1
        val h = s.crop.height - 1
        val quarterTurn = s.clockwiseRotation == 90 || s.clockwiseRotation == 270
        val rx = (u - c.left) * (if (quarterTurn) h else w) / (c.width - 1)
        val ry = (v - c.top) * (if (quarterTurn) w else h) / (c.height - 1)
        val (x, y) = when (s.clockwiseRotation) {
            0 -> rx to ry
            90 -> ry to h - rx
            180 -> w - rx to h - ry
            else -> w - ry to rx
        }
        val ix = x.roundToInt()
        val iy = y.roundToInt()
        if (ix.toLong() !in 0..w || iy.toLong() !in 0..h) return null
        return Point(
            (b.left.toLong() + s.crop.left + ix).toInt(),
            (b.top.toLong() + s.crop.top + iy).toInt()
        )
    }
}
