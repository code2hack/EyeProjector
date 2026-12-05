package com.code2hack.eyeprojector.directrg

import kotlin.math.abs

internal enum class PanelFixturePhase {
    BASELINE, RESTORED;

    // Allow codec/color conversion while rejecting gray backgrounds, white cursor and monochrome grid.
    fun matches(rgb: Int): Boolean {
        val red = (rgb ushr 16) and 255
        val green = (rgb ushr 8) and 255
        val blue = rgb and 255
        return blue >= 144 && when (this) {
            BASELINE -> red >= 144 && green <= 112
            RESTORED -> green >= 144 && red <= 112
        }
    }
}

/** Probe only the middle band, where the fixture paints its wide moving bar. */
internal fun panelFixturePixels(width: Int, height: Int, phase: PanelFixturePhase,
                                pixel: (x: Int, y: Int) -> Int): PanelFixturePixels {
    val top = height * 45 / 100
    val bottom = height * 55 / 100
    var bright = 0
    var marker = 0
    var markerX = 0L
    var left = width
    var right = -1
    for (y in top until bottom) for (x in 0 until width) {
        val rgb = pixel(x, y)
        if ((rgb and 0x00808080) != 0) bright++ // High bit set in at least one color channel.
        if (phase.matches(rgb)) {
            marker++
            markerX += x
            left = minOf(left, x)
            right = maxOf(right, x)
        }
    }
    val rows = bottom - top
    return PanelFixturePixels(width, width * rows, bright, marker, markerX, (right - left + 1).coerceAtLeast(0) * rows)
}

internal data class PanelFixturePixels(val width: Int, val pixels: Int, val bright: Int,
                                       val marker: Int, private val markerX: Long, private val markerColumnPixels: Int) {
    val centerX get() = if (marker == 0) null else markerX.toDouble() / marker
    val hasMarker get() = pixels > 0 && marker >= pixels * .08 && marker <= pixels * .23 && marker >= markerColumnPixels * .8

    fun movedTo(other: PanelFixturePixels): Boolean =
        width == other.width && pixels == other.pixels && hasMarker && other.hasMarker &&
            bright > pixels / 2 && other.bright > other.pixels / 2 &&
            abs(checkNotNull(centerX) - checkNotNull(other.centerX)) >= width * .05
}
