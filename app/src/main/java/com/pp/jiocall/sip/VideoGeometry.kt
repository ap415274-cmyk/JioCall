package com.pp.jiocall.sip

import kotlin.math.abs

/**
 * Picking the picture size we encode.
 *
 * The camera scales its own output into whatever surface it is given, so asking
 * for a size the sensor does not produce stretches the picture along one axis —
 * circles arrive as ovals at the far end, and a landscape sensor squeezed into a
 * portrait frame looks "wrong ratio". Choosing a size the camera lists itself
 * makes that scaling a no-op, which is what pjmedia does by capturing the
 * device's own format.
 */
object VideoGeometry {
    /** 640x480: small enough for a mobile uplink, and the size Jio answers. */
    const val TARGET_PIXELS = 640 * 480

    /**
     * The size to encode once the camera's frame is turned [rotation] degrees
     * upright: a quarter turn swaps the sides, so a 640x480 sensor becomes a
     * 480x640 picture and nothing is squashed into a landscape frame.
     */
    fun uprightSize(width: Int, height: Int, rotation: Int): Pair<Int, Int> =
        if (rotation % 180 == 0) width to height else height to width

    /**
     * The camera size closest in pixel count to [targetPixels], preferring 4:3
     * so the stream matches the classic video aspect. Null when the camera
     * lists nothing usable (odd dimensions cannot be encoded).
     */
    fun pickEncoderSize(
        sizes: List<Pair<Int, Int>>,
        targetPixels: Int = TARGET_PIXELS,
    ): Pair<Int, Int>? {
        val usable = sizes.filter { it.first > 0 && it.second > 0 && it.first % 2 == 0 && it.second % 2 == 0 }
        if (usable.isEmpty()) return null
        val classic = usable.filter { abs(it.first.toFloat() / it.second - 4f / 3f) < 0.08f }
        return (classic.ifEmpty { usable }).minByOrNull { abs(it.first * it.second - targetPixels) }
    }

    /**
     * Computes exact `(width, height)` for rendering a video with aspect [videoAspect]
     * inside a `[boxWidth] x [boxHeight]` container without stretching.
     *
     * When [coverSameOrientation] is true and container and video share orientation
     * (portrait-in-portrait or landscape-in-landscape), scales to fill the container
     * edge-to-edge (WhatsApp-style center crop). Cross-orientation falls back to fit
     * so subjects are never heavily cropped.
     */
    fun fitVideoSize(
        boxWidth: Float,
        boxHeight: Float,
        videoAspect: Float,
        coverSameOrientation: Boolean = false,
    ): Pair<Float, Float> {
        val safeAspect = videoAspect.takeIf { it.isFinite() && it > 0.05f } ?: (3f / 4f)
        if (!boxWidth.isFinite() || !boxHeight.isFinite() || boxWidth <= 0f || boxHeight <= 0f) {
            return boxWidth.coerceAtLeast(1f) to boxHeight.coerceAtLeast(1f)
        }
        val boxAspect = boxWidth / boxHeight
        val sameOrientation = (safeAspect <= 1.05f && boxAspect <= 1.05f) ||
            (safeAspect >= 0.95f && boxAspect >= 0.95f)
        return if (coverSameOrientation && sameOrientation) {
            if (safeAspect >= boxAspect) {
                (boxHeight * safeAspect) to boxHeight
            } else {
                boxWidth to (boxWidth / safeAspect)
            }
        } else {
            if (safeAspect >= boxAspect) {
                boxWidth to (boxWidth / safeAspect)
            } else {
                (boxHeight * safeAspect) to boxHeight
            }
        }
    }
}
