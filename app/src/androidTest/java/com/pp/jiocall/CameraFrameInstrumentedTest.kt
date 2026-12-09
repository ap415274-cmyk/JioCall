package com.pp.jiocall

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Saves one frame from each camera, plus its sensor orientation and the display
 * rotation, so the picture's real geometry can be checked rather than assumed.
 */
class CameraFrameInstrumentedTest {

    @Test
    fun savesOneFramePerCamera() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.CAMERA)
        val manager = context.getSystemService(CameraManager::class.java)!!
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
            val display = runCatching { context.display?.rotation }.getOrNull()
            val saved = runCatching { capture(context, manager, id) }.getOrNull()
            Log.i(
                "CamFrame",
                "camera=$id facing=$facing sensor=$sensor displayRotation=$display saved=$saved",
            )
        }
    }

    private fun capture(context: Context, manager: CameraManager, id: String): String {
        val reader = ImageReader.newInstance(640, 480, android.graphics.ImageFormat.JPEG, 2)
        val thread = HandlerThread("cam-$id").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        val file = File(context.getExternalFilesDir(null), "cam-$id.jpg")
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            image.use {
                val buffer = it.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                file.writeBytes(bytes)
                Log.i("CamFrame", "camera=$id bytes=${bytes.size} image=${it.width}x${it.height}")
                done.countDown()
            }
        }, handler)

        val opened = CountDownLatch(1)
        var device: CameraDevice? = null
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                opened.countDown()
            }

            override fun onDisconnected(camera: CameraDevice) = camera.close()
            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                opened.countDown()
            }
        }, handler)
        if (!opened.await(10, TimeUnit.SECONDS)) return "open failed"
        val camera = device ?: return "no device"
        val configured = CountDownLatch(1)
        camera.createCaptureSession(
            listOf(reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                    }
                    session.capture(request.build(), null, handler)
                    configured.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = configured.countDown()
            },
            handler,
        )
        val got = configured.await(10, TimeUnit.SECONDS) && done.await(10, TimeUnit.SECONDS)
        camera.close()
        thread.quitSafely()
        return if (got) file.absolutePath else "no frame"
    }
}
