package com.pp.jiocall

import com.pp.jiocall.sip.VideoGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The picture we encode has to be one the camera produces itself; otherwise the
 * camera rescales it into our frame and the far end sees a stretched picture.
 */
class VideoGeometryTest {

    @Test
    fun `a camera with 4 by 3 modes gets 640x480`() {
        val sizes = listOf(176 to 144, 320 to 240, 640 to 480, 1280 to 720, 1920 to 1080)
        assertEquals(640 to 480, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `4 by 3 wins over a 16 by 9 mode of similar size`() {
        val sizes = listOf(640 to 480, 640 to 360)
        assertEquals(640 to 480, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `without a 4 by 3 mode the closest pixel count is used`() {
        val sizes = listOf(1280 to 720, 1920 to 1080, 3840 to 2160)
        assertEquals(1280 to 720, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `a 4 by 3 mode is preferred even when a 16 by 9 mode is larger`() {
        // 960x720 (4:3) is the closest 4:3 mode; 1280x720 is not preferred.
        val sizes = listOf(960 to 720, 1280 to 720)
        assertEquals(960 to 720, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `odd dimensions are skipped because they cannot be encoded`() {
        val sizes = listOf(641 to 481, 320 to 240)
        assertEquals(320 to 240, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `a quarter turn encodes the upright picture`() {
        // The front camera here reports 90°: its 640x480 frame is portrait once
        // it is upright, so that is what must be encoded.
        assertEquals(480 to 640, VideoGeometry.uprightSize(640, 480, 90))
        assertEquals(480 to 640, VideoGeometry.uprightSize(640, 480, 270))
    }

    @Test
    fun `no turn keeps the camera's frame`() {
        assertEquals(640 to 480, VideoGeometry.uprightSize(640, 480, 0))
        assertEquals(640 to 480, VideoGeometry.uprightSize(640, 480, 180))
    }

    @Test
    fun `an empty or unusable list picks nothing`() {
        assertNull(VideoGeometry.pickEncoderSize(emptyList()))
        assertNull(VideoGeometry.pickEncoderSize(listOf(0 to 0, 1 to 1)))
    }

    @Test
    fun `a camera that only lists portrait sizes keeps its own orientation`() {
        val sizes = listOf(720 to 1280, 480 to 640)
        assertEquals(480 to 640, VideoGeometry.pickEncoderSize(sizes))
    }

    @Test
    fun `whatsapp cover fills portrait phone screen with portrait stream without stretching`() {
        val (w, h) = VideoGeometry.fitVideoSize(
            boxWidth = 400f,
            boxHeight = 890f,
            videoAspect = 0.75f,
            coverSameOrientation = true,
        )
        assertEquals(890f, h, 0.01f)
        assertEquals(890f * 0.75f, w, 0.01f)
        assertEquals(0.75f, w / h, 0.001f)
    }

    @Test
    fun `landscape stream on portrait phone fits inside width instead of cropping edges`() {
        val (w, h) = VideoGeometry.fitVideoSize(
            boxWidth = 400f,
            boxHeight = 890f,
            videoAspect = 16f / 9f,
            coverSameOrientation = true,
        )
        assertEquals(400f, w, 0.01f)
        assertEquals(400f / (16f / 9f), h, 0.01f)
    }
}
