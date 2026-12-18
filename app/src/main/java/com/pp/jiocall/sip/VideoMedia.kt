package com.pp.jiocall.sip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * UI surface sink implemented by both [PjsipVideoController] (native PJSIP)
 * and [VideoMedia] (pure-Kotlin fallback).
 */
interface VideoSurfaceTarget {
    fun setRemoteSurface(surface: Surface?)
    fun setPreviewSurface(surface: Surface?)

    /**
     * Detaches only if [surface] is still the currently registered surface so an older
     * destroyed SurfaceView (for example during ringing -> active screen transitions) cannot
     * wipe out a newer SurfaceView's surface.
     */
    fun clearRemoteSurface(surface: Surface)

    fun clearPreviewSurface(surface: Surface)

    /** Our picture's width / height, so the preview is never stretched. */
    val previewAspect: Float get() = 4f / 3f

    /** The far end's picture's width / height, for the same reason. */
    val remoteAspect: Float get() = 4f / 3f

    /** Observable [previewAspect] stream so Compose updates dynamically on format changes. */
    val previewAspectState: StateFlow<Float> get() = MutableStateFlow(previewAspect)

    /** Observable [remoteAspect] stream so Compose updates dynamically on format changes. */
    val remoteAspectState: StateFlow<Float> get() = MutableStateFlow(remoteAspect)
}

/**
 * The video pipeline of one call: camera -> MediaCodec H.264 encoder -> RTP,
 * and RTP -> MediaCodec H.264 decoder -> the call's SurfaceView.
 *
 * The encoder writes into a Surface the camera captures to, so no pixel copy
 * ever happens on the Java side.  SPS/PPS are cached from the encoder's codec
 * specific data and re-sent just before every key frame, which is what lets a
 * peer that joined late (or lost packets) start decoding.
 */
class VideoMedia(private val context: Context, private val label: String = "call") : VideoSurfaceTarget {
    private val transport = RtpVideo()
    private val encoderLock = Any()

    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encoderThread: Thread? = null
    private var decoder: MediaCodec? = null
    private var decoderThread: Thread? = null
    private var decoderSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var cameraId: String? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var inputPts = 0L

    @Volatile private var running = false
    @Volatile private var sending = false

    /** The encoder's picture size: one the camera produces natively (see chooseEncoderSize). */
    @Volatile private var width = 640
    @Volatile private var height = 480

    /** The camera's own frame size, before it is turned upright. */
    private var cameraWidth = 640
    private var cameraHeight = 480
    private var rotator: CameraRotator? = null

    private val _previewAspectState = MutableStateFlow(width.toFloat() / height)
    private val _remoteAspectState = MutableStateFlow(4f / 3f)

    override val previewAspectState: StateFlow<Float> = _previewAspectState.asStateFlow()
    override val remoteAspectState: StateFlow<Float> = _remoteAspectState.asStateFlow()
    override val previewAspect: Float get() = _previewAspectState.value
    override var remoteAspect: Float
        get() = _remoteAspectState.value
        set(value) {
            if (value.isFinite() && value > 0.05f) {
                _remoteAspectState.value = value
            }
        }
    @Volatile var isCameraOn: Boolean = false
        private set
    @Volatile var lastError: String? = null
        private set

    /** The port to advertise; bound as soon as the call decides to use video. */
    val port: Int get() = transport.port

    val stats: String get() = transport.stats

    fun prepareFor(remoteHost: String) {
        transport.prepareFor(remoteHost)
    }

    fun start(remoteHost: String, remotePort: Int, payloadType: Int, send: Boolean, receive: Boolean) {
        if (!running) {
            running = true
            if (receive) startDecoder()
        }
        transport.start(
            remoteHost = remoteHost,
            remotePort = remotePort,
            payloadType = payloadType,
            onNal = { nal -> feedDecoder(nal) },
            // The peer asked for a key frame (PLI/FIR): give it one immediately.
            onKeyFrameRequested = { requestKeyFrame() },
        )
        sending = send
        Log.i("JioCall", "video[$label]: ${if (send) "sending" else "not sending"} to $remoteHost:$remotePort pt=$payloadType, receive=$receive")
    }

    /** Stops everything; safe to call more than once. */
    fun stop() {
        running = false
        sending = false
        stopCamera()
        runCatching { transport.stop() }
        stopDecoder()
        val encThread = encoderThread
        encoderThread = null
        encThread?.interrupt()
        runCatching { encThread?.join(500L) }
        synchronized(encoderLock) {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            encoder = null
            runCatching { encoderSurface?.release() }
            encoderSurface = null
        }
        runCatching { cameraThread?.quitSafely() }
        cameraThread = null
        cameraHandler = null
    }

    override fun setRemoteSurface(surface: Surface?) {
        if (decoderSurface === surface) return
        decoderSurface = surface
        if (surface != null && running) {
            stopDecoder()
            startDecoder()
        }
    }

    override fun clearRemoteSurface(surface: Surface) {
        if (decoderSurface === surface) setRemoteSurface(null)
    }

    override fun clearPreviewSurface(surface: Surface) {
        if (previewSurface === surface) setPreviewSurface(null)
    }

    override fun setPreviewSurface(surface: Surface?) {
        if (previewSurface === surface) return
        previewSurface = surface
        // The camera only ever renders into the GL stage, which draws into the
        // encoder and the preview: a new preview surface needs no new session.
        rotator?.setTargets(glTargets())
    }

    private fun glTargets(): List<Surface> = listOfNotNull(encoderSurface, previewSurface)

    fun setCameraOn(on: Boolean) {
        if (on == isCameraOn) return
        if (on) startCamera() else stopCamera()
    }

    fun requestKeyFrame() {
        // Inside the lock: the RTCP thread calls this while a call teardown may
        // be releasing the encoder.
        runCatching {
            synchronized(encoderLock) {
                encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }
    }

    // ------------------------------------------------------------- encoding

    private fun ensureEncoder(): Boolean {
        synchronized(encoderLock) {
            encoder?.let { return true }
            if (!sending) return false
            return try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    runCatching { setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline) }
                    // Baseline level 3.0 = profile-level-id 42e01e, the level the
                    // SDP advertises and the one Jio's video gateway answers.
                    runCatching { setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel3) }
                }
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                codec.start()
                encoder = codec
                encoderSurface = surface
                rotator?.setTargets(glTargets())
                Log.i("JioCall", "video[$label]: H.264 encoder started ${width}x$height @${FRAME_RATE}fps")
                encoderThread = Thread({ drainEncoder(codec) }, "JioCall-video-enc").apply {
                    isDaemon = true
                    start()
                }
                true
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.e("JioCall", "video[$label]: cannot start the H.264 encoder: ${t.message}", t)
                false
            }
        }
    }

    private fun drainEncoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running && sending) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (t: Throwable) {
                if (running) Log.w("JioCall", "video[$label]: encoder stopped: ${t.message}")
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    sps = format.getByteBuffer("csd-0")?.let { buffer -> ByteArray(buffer.remaining()).also { buffer.get(it) } }
                    pps = format.getByteBuffer("csd-1")?.let { buffer -> ByteArray(buffer.remaining()).also { buffer.get(it) } }
                }

                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        val data = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(data)
                        emit(data)
                    }
                    codec.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    private fun emit(data: ByteArray) {
        if (!running || !sending) return
        val nals = H264.splitAnnexB(data).toMutableList()
        if (nals.isEmpty()) return
        // Key frames carry SPS/PPS so a decoder can always (re)start.
        if (H264.isKeyFrame(nals)) {
            val params = listOfNotNull(sps, pps)
            if (params.isNotEmpty() && !nals.any { H264.nalType(it) == 7 }) {
                nals.addAll(0, params)
            }
        }
        if (!loggedFirstFrame) {
            loggedFirstFrame = true
            Log.i("JioCall", "video[$label]: first encoded frame, ${nals.size} NALs, ${data.size} bytes")
        }
        transport.sendFrame(nals)
    }

    @Volatile private var loggedFirstFrame = false

    // ------------------------------------------------------------- decoding

    private fun startDecoder() {
        val surface = decoderSurface ?: run {
            Log.i("JioCall", "video[$label]: no surface yet, decoding starts when one attaches")
            return
        }
        if (decoder != null) return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surface, null, 0)
            codec.start()
            decoder = codec
            inputPts = 0L
            decoderThread = Thread({ drainDecoder(codec) }, "JioCall-video-dec").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            Log.e("JioCall", "video[$label]: cannot start the H.264 decoder: ${t.message}", t)
        }
    }

    private fun stopDecoder() {
        val codec = decoder
        decoder = null
        val thread = decoderThread
        decoderThread = null
        thread?.interrupt()
        runCatching { thread?.join(300L) }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
    }

    private fun feedDecoder(nal: ByteArray) {
        val codec = decoder ?: return
        if (!running) return
        runCatching {
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) return
            val buffer: ByteBuffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            val data = H264.annexB(nal)
            buffer.put(data)
            inputPts += 33_333L
            codec.queueInputBuffer(index, 0, data.size, inputPts, 0)
        }.onFailure { if (running) Log.w("JioCall", "video[$label]: decode input failed: ${it.message}") }
    }

    private fun drainDecoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running && decoder === codec) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (t: Throwable) {
                if (running) Log.w("JioCall", "video[$label]: decoder stopped: ${t.message}")
                break
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // The stream's real size: the far end may not send what we assumed.
                val format = runCatching { codec.outputFormat }.getOrNull()
                val w = if (format != null && format.containsKey("width")) format.getInteger("width") else width
                val h = if (format != null && format.containsKey("height")) format.getInteger("height") else height
                if (w > 0 && h > 0) remoteAspect = w.toFloat() / h
            } else if (index >= 0) {
                runCatching { codec.releaseOutputBuffer(index, true) }
            }
        }
    }

    // --------------------------------------------------------------- camera

    private fun startCamera() {
        if (isCameraOn) return
        if (!sending) sending = true
        val manager = context.getSystemService(CameraManager::class.java) ?: return
        val id = cameraId ?: chooseCamera(manager)
        if (id == null) {
            lastError = "no camera"
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            lastError = "camera permission denied"
            return
        }
        cameraId = id
        // Encode exactly what the camera produces: a size it has to rescale into
        // our frame arrives with circles turned into ovals at the far end.
        chooseEncoderSize(manager, id)
        if (!ensureEncoder()) return
        // The camera renders into the GL stage, which turns the picture upright
        // and draws it into the encoder and the preview.
        rotator?.stop()
        val gl = CameraRotator(captureRotation(manager, id), mirror = isFrontCamera(manager, id))
        if (!gl.start(cameraWidth, cameraHeight)) {
            gl.stop()
            lastError = "video conversion failed"
            return
        }
        gl.setTargets(glTargets())
        rotator = gl
        isCameraOn = true
        val thread = cameraThread ?: HandlerThread("JioCall-video-cam").also {
            it.start()
            cameraThread = it
            cameraHandler = Handler(it.looper)
        }
        val handler = cameraHandler ?: return
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    Log.i("JioCall", "video[$label]: camera $id opened")
                    createSession(device)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    camera = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    lastError = "camera error $error"
                    Log.w("JioCall", "video[$label]: camera error $error")
                    device.close()
                    camera = null
                }
            }, handler)
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            Log.e("JioCall", "video[$label]: cannot open the camera: ${t.message}", t)
            isCameraOn = false
        }
    }

    /**
     * Picks a camera output size for the encoder: closest to 640x480, preferring
     * 4:3, among sizes the sensor lists itself — the same thing pjmedia gets by
     * capturing the device's own format instead of forcing one.
     */
    private fun chooseEncoderSize(manager: CameraManager, id: String) {
        val sizes = runCatching {
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)
                ?.map { it.width to it.height }
        }.getOrNull().orEmpty()
        val best = VideoGeometry.pickEncoderSize(sizes) ?: return
        cameraWidth = best.first
        cameraHeight = best.second
        val upright = VideoGeometry.uprightSize(best.first, best.second, captureRotation(manager, id))
        if (upright.first == width && upright.second == height) return
        width = upright.first
        height = upright.second
        _previewAspectState.value = width.toFloat() / height
        Log.i(
            "JioCall",
            "video[$label]: camera ${cameraWidth}x$cameraHeight, encoding ${width}x$height " +
                "(${captureRotation(manager, id)}°, ${sizes.size} sizes)",
        )
    }

    /** Clockwise degrees that turn the camera's frame upright on screen. */
    private fun captureRotation(manager: CameraManager, id: String): Int {
        val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return 0
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val display = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation
            }
        }.getOrNull() ?: Surface.ROTATION_0
        val displayDegrees = when (display) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (isFrontCamera(manager, id)) {
            (sensor + displayDegrees) % 360
        } else {
            (sensor - displayDegrees + 360) % 360
        }
    }

    private fun isFrontCamera(manager: CameraManager, id: String): Boolean = runCatching {
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_FRONT
    }.getOrDefault(false)

    private fun chooseCamera(manager: CameraManager): String? = runCatching {
        val ids = manager.cameraIdList
        ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: ids.firstOrNull()
    }.getOrNull()

    private fun createSession(device: CameraDevice) {
        // The camera has exactly one output: the GL stage, which feeds the rest.
        val cameraTarget = rotator?.input ?: encoderSurface ?: return
        val handler = cameraHandler ?: return
        val targets = listOf(cameraTarget)
        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    session = configured
                    startRepeating(configured, device)
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    lastError = "camera session failed"
                    Log.w("JioCall", "video[$label]: camera session failed")
                }
            }, handler)
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            Log.e("JioCall", "video[$label]: cannot configure the camera session: ${t.message}", t)
        }
    }

    private fun startRepeating(session: CameraCaptureSession, device: CameraDevice) {
        val cameraTarget = rotator?.input ?: encoderSurface ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(cameraTarget)
                set(CaptureRequest.CONTROL_MODE, CameraCharacteristics.CONTROL_MODE_AUTO)
            }
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (t: Throwable) {
            Log.w("JioCall", "video[$label]: repeating request failed: ${t.message}")
        }
    }

    private fun stopCamera() {
        isCameraOn = false
        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        rotator?.stop()
        rotator = null
    }

    private companion object {
        const val FRAME_RATE = 30
        const val BITRATE = 800_000
    }
}
