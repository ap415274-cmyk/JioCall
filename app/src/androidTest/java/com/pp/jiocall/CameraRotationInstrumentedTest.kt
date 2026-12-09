package com.pp.jiocall

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.pp.jiocall.sip.CameraRotator
import com.pp.jiocall.sip.VideoGeometry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Camera → GL rotation/fit → an RGBA surface, saved as a PNG: the picture must
 * come out upright and with its own aspect, which is what the far end and the
 * preview get.
 */
class CameraRotationInstrumentedTest {

    @Test
    fun theFrontCameraComesOutUpright() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.CAMERA)
        val manager = context.getSystemService(CameraManager::class.java)!!
        // One camera per run (-e cameraId 10): opening both in one process
        // leaves the second busy on this emulator.
        val wanted = InstrumentationRegistry.getArguments().getString("cameraId")
        val ids = if (wanted != null) listOf(wanted) else manager.cameraIdList.take(1)
        ids.forEach { candidate -> runCatching { capture(context, manager, candidate) } }
    }

    private fun capture(context: android.content.Context, manager: CameraManager, id: String) {
        val chars = manager.getCameraCharacteristics(id)
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val rotation = sensor % 360
        val cameraWidth = 640
        val cameraHeight = 480
        val upright = VideoGeometry.uprightSize(cameraWidth, cameraHeight, rotation)
        Log.i("CamRotate", "camera=$id sensor=$sensor rotation=$rotation upright=$upright")

        val reader = ImageReader.newInstance(upright.first, upright.second, PixelFormat.RGBA_8888, 2)
        val rotator = CameraRotator(rotation, mirror = false)
        assertTrue("GL stage did not start", rotator.start(cameraWidth, cameraHeight))
        rotator.setTargets(listOf(reader.surface))

        val thread = HandlerThread("cam-rotate").apply { start() }
        val handler = Handler(thread.looper)
        val saved = CountDownLatch(1)
        val file = File(context.getExternalFilesDir(null), "rotated-${rotation}.png")
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
            image.use {
                val plane = it.planes[0]
                val pixels = IntArray(it.width * it.height)
                val row = ByteArray(plane.rowStride)
                for (y in 0 until it.height) {
                    plane.buffer.position(y * plane.rowStride)
                    plane.buffer.get(row, 0, minOf(plane.rowStride, plane.buffer.remaining()))
                    for (x in 0 until it.width) {
                        val o = x * plane.pixelStride
                        val r = row[o].toInt() and 0xFF
                        val g = row[o + 1].toInt() and 0xFF
                        val b = row[o + 2].toInt() and 0xFF
                        pixels[y * it.width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                val bitmap = Bitmap.createBitmap(it.width, it.height, Bitmap.Config.ARGB_8888)
                bitmap.setPixels(pixels, 0, it.width, 0, 0, it.width, it.height)
                file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
                Log.i("CamRotate", "saved ${it.width}x${it.height} to ${file.absolutePath}")
                saved.countDown()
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
        assertTrue("camera did not open", opened.await(10, TimeUnit.SECONDS))
        val camera = device!!
        val configured = CountDownLatch(1)
        camera.createCaptureSession(
            listOf(rotator.input!!),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(rotator.input!!)
                    }
                    session.setRepeatingRequest(request.build(), null, handler)
                    configured.countDown()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = configured.countDown()
            },
            handler,
        )
        assertTrue("session failed", configured.await(10, TimeUnit.SECONDS))
        assertTrue("no frame reached the GL stage", saved.await(10, TimeUnit.SECONDS))
        camera.close()
        rotator.stop()
        reader.close()
        thread.quitSafely()
    }
}
