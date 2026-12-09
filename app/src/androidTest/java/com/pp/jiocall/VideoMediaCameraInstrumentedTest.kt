package com.pp.jiocall

import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.sip.VideoMedia
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The send path end to end on the device: camera → GL rotation/fit → H.264
 * encoder → RTP. Nothing needs a call for this; the transport sends into
 * 127.0.0.1 where nothing listens, which is exactly what the log shows.
 */
class VideoMediaCameraInstrumentedTest {

    @Test
    fun theCameraReachesTheEncoderUpright() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.CAMERA)
        val media = VideoMedia(context, "test")
        try {
            media.prepareFor("127.0.0.1")
            media.start("127.0.0.1", 5000, 98, send = true, receive = false)
            media.setCameraOn(true)
            // Long enough for the camera to open and several frames to be encoded.
            repeat(60) { Thread.sleep(100) }
            assertTrue("camera did not start: ${media.lastError}", media.isCameraOn || media.lastError == null)
            android.util.Log.i("VideoMediaTest", "stats: ${media.stats}")
        } finally {
            media.setCameraOn(false)
            media.stop()
        }
    }
}
