package com.pp.jiocall

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.sip.VideoGeometry
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * What the camera can actually deliver, and the size the app would encode.
 * The picture has to be one the sensor produces itself: rescaling it into a
 * different frame is what stretches faces.
 */
class CameraSizesInstrumentedTest {

    @Test
    fun printsCameraSizesAndTheChoice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(CameraManager::class.java)
        assertNotNull(manager)
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
            val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
                ?.map { it.width to it.height }
                .orEmpty()
            val pick = VideoGeometry.pickEncoderSize(sizes)
            android.util.Log.i(
                "CameraSizes",
                "camera $id facing=$facing orientation=$orientation sizes=$sizes pick=$pick",
            )
        }
    }
}
