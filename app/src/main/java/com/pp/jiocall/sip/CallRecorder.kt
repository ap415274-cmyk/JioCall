package com.pp.jiocall.sip

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Asynchronous 16-bit mono WAV call recorder mixing local TX mic and remote RX
 * playout via soft-knee summing on a dedicated low-priority writer thread so
 * disk I/O never stalls real-time RTP threads.
 */
class CallRecorder(
    private val outputFile: File,
    private val sampleRate: Int,
) {
    private data class MixChunk(val isRx: Boolean, val pcm: ShortArray)

    private val frameSamples = sampleRate / 50
    private val rxQueue = ArrayDeque<ShortArray>(8)
    private val txQueue = ArrayDeque<ShortArray>(8)
    private val writeQueue = ArrayBlockingQueue<MixChunk>(64)
    private val running = AtomicBoolean(false)
    private var writerThread: Thread? = null
    @Volatile private var totalDataBytes: Long = 0L

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val parent = outputFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()

        writerThread = Thread({
            var raf: RandomAccessFile? = null
            try {
                raf = RandomAccessFile(outputFile, "rw")
                raf.setLength(0L)
                raf.write(buildWavHeader(0L, sampleRate))
                val byteBuf = ByteArray(frameSamples * 2)
                var dataBytes = 0L

                while (running.get() || writeQueue.isNotEmpty()) {
                    val item = writeQueue.poll(50L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (item != null) {
                        if (item.isRx) {
                            if (rxQueue.size >= 8) rxQueue.removeFirst()
                            rxQueue.addLast(item.pcm)
                        } else {
                            if (txQueue.size >= 8) txQueue.removeFirst()
                            txQueue.addLast(item.pcm)
                        }
                    }

                    while ((rxQueue.isNotEmpty() && txQueue.isNotEmpty()) || rxQueue.size >= 4 || txQueue.size >= 4) {
                        val rx = if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else ShortArray(frameSamples)
                        val tx = if (txQueue.isNotEmpty()) txQueue.removeFirst() else ShortArray(frameSamples)
                        dataBytes += writeMixedFrame(raf, rx, tx, byteBuf)
                    }
                    if (!running.get() && writeQueue.isEmpty()) {
                        while (rxQueue.isNotEmpty() || txQueue.isNotEmpty()) {
                            val rx = if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else ShortArray(frameSamples)
                            val tx = if (txQueue.isNotEmpty()) txQueue.removeFirst() else ShortArray(frameSamples)
                            dataBytes += writeMixedFrame(raf, rx, tx, byteBuf)
                        }
                    }
                }
                totalDataBytes = dataBytes
                patchWavHeader(raf, dataBytes)
                Log.i(TAG, "Recording finished: ${outputFile.absolutePath} ($dataBytes bytes)")
            } catch (e: Exception) {
                Log.e(TAG, "Error writing audio to ${outputFile.name}: ${e.message}")
            } finally {
                runCatching { raf?.close() }
            }
        }, "CallRecorder-Writer").apply {
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY + 1)
            start()
        }
        return true
    }

    fun writeRx(pcm: ShortArray, srcRate: Int = sampleRate) {
        if (!running.get() || pcm.isEmpty()) return
        val normalized = if (srcRate != sampleRate) PcmResampler.resample(pcm, srcRate, sampleRate) else pcm.copyOf()
        enqueue(MixChunk(isRx = true, pcm = normalized))
    }

    fun writeTx(pcm: ShortArray, srcRate: Int = sampleRate) {
        if (!running.get() || pcm.isEmpty()) return
        val normalized = if (srcRate != sampleRate) PcmResampler.resample(pcm, srcRate, sampleRate) else pcm.copyOf()
        enqueue(MixChunk(isRx = false, pcm = normalized))
    }

    /** Adds a frame; if the writer falls behind, drop the oldest frame instead of the new one. */
    private fun enqueue(chunk: MixChunk) {
        if (!writeQueue.offer(chunk)) {
            writeQueue.poll()
            writeQueue.offer(chunk)
        }
    }

    fun stop(): File? {
        running.set(false)
        val thread = writerThread
        writerThread = null
        runCatching { thread?.join(10_000L) }
        if (thread?.isAlive == true) {
            thread.interrupt()
            runCatching { thread.join(1_000L) }
        }
        return if (outputFile.exists() && outputFile.length() > 44L) outputFile else null
    }

    private fun writeMixedFrame(
        raf: RandomAccessFile,
        rx: ShortArray,
        tx: ShortArray,
        byteBuf: ByteArray,
    ): Int {
        val len = maxOf(rx.size, tx.size)
        val buf = if (byteBuf.size >= len * 2) byteBuf else ByteArray(len * 2)
        for (i in 0 until len) {
            val r = if (i < rx.size) rx[i].toInt() else 0
            val t = if (i < tx.size) tx[i].toInt() else 0
            val mixed = mixSoftKnee(r, t)
            buf[i shl 1] = (mixed and 0xFF).toByte()
            buf[(i shl 1) + 1] = ((mixed ushr 8) and 0xFF).toByte()
        }
        raf.write(buf, 0, len * 2)
        return len * 2
    }

    companion object {
        private const val TAG = "CallRecorder"
        private const val KNEE = 26_000
        const val PUBLIC_FOLDER_NAME = "JioCall"
        private val INVALID_FILENAME_CHARS = Regex("[/\\\\:*?\"<>|\\r\\n\\t]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        /**
         * Returns true when JioCall can write directly into the shared
         * `Music/JioCall` folder via POSIX file APIs (used by PJSIP and CallRecorder).
         */
        fun hasPublicStoragePermission(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
            }

        fun publicRecordingDir(): File =
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), PUBLIC_FOLDER_NAME)

        fun privateRecordingDir(context: Context): File {
            val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
            return File(baseDir, PUBLIC_FOLDER_NAME)
        }

        internal fun sanitizeFilePart(raw: String): String =
            raw.replace(INVALID_FILENAME_CHARS, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim(' ', '.', '_', '-')
                .take(40)
                .trim(' ', '.', '_', '-')

        /**
         * Builds a standard, chronological call-recording filename with contact/number,
         * direction, and readable date & time (`yyyy-MM-dd_HH-mm-ss`).
         */
        fun buildRecordingFileName(
            remoteNumber: String,
            remoteName: String = "",
            outgoing: Boolean,
            timestampMs: Long = System.currentTimeMillis(),
        ): String {
            val preferred = remoteName.takeIf { it.isNotBlank() && it != remoteNumber } ?: remoteNumber
            val label = sanitizeFilePart(preferred).ifBlank { "Unknown" }
            val direction = if (outgoing) "Outgoing" else "Incoming"
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(timestampMs))
            return "Call recording $label ($direction) $stamp.wav"
        }

        fun createRecordingFile(
            context: Context,
            remoteNumber: String,
            outgoing: Boolean,
        ): File = createRecordingFile(
            context = context,
            remoteNumber = remoteNumber,
            remoteName = "",
            outgoing = outgoing,
        )

        fun createRecordingFile(
            context: Context,
            remoteNumber: String,
            remoteName: String,
            outgoing: Boolean,
            timestampMs: Long = System.currentTimeMillis(),
        ): File {
            val recDir = chooseWritableDir(context)
            val baseFileName = buildRecordingFileName(remoteNumber, remoteName, outgoing, timestampMs)
            val stem = baseFileName.removeSuffix(".wav")
            var candidate = File(recDir, baseFileName)
            var index = 2
            while (candidate.exists()) {
                candidate = File(recDir, "${stem}_$index.wav")
                index++
            }
            return candidate
        }

        fun createSegmentFile(baseFile: File): File {
            val dir = baseFile.parentFile ?: error("Recording base file has no parent")
            if (!dir.exists()) dir.mkdirs()
            val stem = baseFile.name.removeSuffix(".wav")
            var idx = 1
            var candidate = File(dir, ".part_${stem}_$idx.wav")
            while (candidate.exists()) {
                idx++
                candidate = File(dir, ".part_${stem}_$idx.wav")
            }
            return candidate
        }

        private data class WavFormat(val sampleRate: Int, val channels: Int)

        private fun readWavFormat(file: File): WavFormat {
            if (!file.exists() || file.length() < 44L) return WavFormat(16_000, 1)
            return runCatching {
                val hdr = ByteArray(44)
                FileInputStream(file).use { input ->
                    var off = 0
                    while (off < 44) {
                        val n = input.read(hdr, off, 44 - off)
                        if (n <= 0) break
                        off += n
                    }
                }
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val channels = bb.getShort(22).toInt().coerceIn(1, 2)
                val sampleRate = bb.getInt(24).takeIf { it in 8_000..48_000 } ?: 16_000
                WavFormat(sampleRate, channels)
            }.getOrDefault(WavFormat(16_000, 1))
        }

        /**
         * Appends a resumed recording segment ([segmentFile]) seamlessly onto [baseFile],
         * updating the WAV RIFF/data headers and deleting [segmentFile].
         * If the formats match (standard 16 kHz mono PCM), copies raw bytes directly with ~0% CPU.
         */
        fun appendWavSegment(baseFile: File, segmentFile: File): File {
            if (!segmentFile.exists() || segmentFile.length() <= 44L) {
                runCatching { segmentFile.delete() }
                return baseFile
            }
            if (!baseFile.exists() || baseFile.length() <= 44L) {
                runCatching {
                    if (baseFile.exists()) baseFile.delete()
                    if (!segmentFile.renameTo(baseFile)) {
                        FileInputStream(segmentFile).use { input ->
                            baseFile.outputStream().use { out -> input.copyTo(out) }
                        }
                        segmentFile.delete()
                    }
                }
                return baseFile
            }

            val baseFmt = readWavFormat(baseFile)
            val segFmt = readWavFormat(segmentFile)
            var appended = false
            runCatching {
                RandomAccessFile(baseFile, "rw").use { raf ->
                    var dataBytes = (baseFile.length() - 44L).coerceAtLeast(0L)
                    raf.seek(44L + dataBytes)
                    FileInputStream(segmentFile).use { input ->
                        var toSkip = 44L
                        while (toSkip > 0L) {
                            val skipped = input.skip(toSkip)
                            if (skipped <= 0L) {
                                if (input.read() < 0) break
                                toSkip--
                            } else {
                                toSkip -= skipped
                            }
                        }
                        if (baseFmt == segFmt) {
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                raf.write(buf, 0, n)
                                dataBytes += n
                            }
                        } else {
                            // Rare sample-rate mismatch fallback: convert in chunks so a long
                            // segment never has to fit in memory all at once.
                            val bytesPerFrame = 2 * segFmt.channels
                            val raw = ByteArray(4096 * bytesPerFrame)
                            var carry = 0
                            while (true) {
                                val n = input.read(raw, carry, raw.size - carry)
                                if (n < 0) break
                                val total = carry + n
                                val frames = total / bytesPerFrame
                                if (frames <= 0) {
                                    carry = total
                                    continue
                                }
                                val bb = ByteBuffer.wrap(raw, 0, frames * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
                                val mono = ShortArray(frames)
                                for (i in 0 until frames) {
                                    mono[i] = bb.short
                                    if (segFmt.channels > 1) {
                                        for (c in 1 until segFmt.channels) bb.short
                                    }
                                }
                                val converted = if (segFmt.sampleRate != baseFmt.sampleRate) {
                                    PcmResampler.resample(mono, segFmt.sampleRate, baseFmt.sampleRate)
                                } else {
                                    mono
                                }
                                val outBuf = ByteBuffer.allocate(converted.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                                converted.forEach { outBuf.putShort(it) }
                                val arr = outBuf.array()
                                raf.write(arr)
                                dataBytes += arr.size
                                carry = total - frames * bytesPerFrame
                                if (carry > 0) System.arraycopy(raw, frames * bytesPerFrame, raw, 0, carry)
                            }
                        }
                    }
                    patchWavHeader(raf, dataBytes)
                }
            }.onSuccess {
                appended = true
            }.onFailure { e ->
                Log.w(TAG, "Failed to append WAV segment ${segmentFile.name}: ${e.message}")
            }
            // Keep the segment file if the append failed so the audio is not lost.
            if (appended) runCatching { segmentFile.delete() }
            return baseFile
        }

        private fun chooseWritableDir(context: Context): File {
            if (hasPublicStoragePermission(context)) {
                val publicDir = publicRecordingDir()
                val ok = runCatching {
                    (publicDir.exists() || publicDir.mkdirs()) && publicDir.canWrite()
                }.getOrDefault(false)
                if (ok) return publicDir
            }
            return privateRecordingDir(context).apply { mkdirs() }
        }

        /**
         * Finalizes a stopped WAV recording: deletes empty/header-only files, triggers
         * MediaScanner when already saved in `Music/JioCall`, or exports private fallback
         * files into `Music/JioCall` via MediaStore on Android 10+.
         */
        fun finalizeRecordingFile(context: Context, file: File?): String {
            if (file == null || !file.exists()) return ""
            if (file.length() <= 44L) {
                runCatching { file.delete() }
                return ""
            }
            val publicPath = runCatching { publicRecordingDir().canonicalPath }.getOrNull()
            val parentPath = runCatching { file.parentFile?.canonicalPath }.getOrNull()
            if (publicPath != null && parentPath == publicPath) {
                runCatching {
                    MediaScannerConnection.scanFile(
                        context.applicationContext,
                        arrayOf(file.absolutePath),
                        arrayOf("audio/wav"),
                        null,
                    )
                }
                return file.absolutePath
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val exported = exportToPublicMediaStore(context, file)
                if (!exported.isNullOrBlank()) {
                    runCatching { file.delete() }
                    return exported
                }
            }
            return file.absolutePath
        }

        private fun exportToPublicMediaStore(context: Context, src: File): String? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, src.name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$PUBLIC_FOLDER_NAME")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = runCatching { resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) }.getOrNull()
                ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out) }
                } ?: throw IllegalStateException("Cannot open MediaStore output stream")
                val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                resolveMediaStoreFilePath(context, uri) ?: uri.toString()
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore export failed, keeping local copy: ${e.message}")
                runCatching { resolver.delete(uri, null, null) }
                null
            }
        }

        private fun resolveMediaStoreFilePath(context: Context, uri: Uri): String? {
            val col = MediaStore.Audio.Media.DATA
            return runCatching {
                context.contentResolver.query(uri, arrayOf(col), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val path = cursor.getString(0)
                        if (!path.isNullOrBlank() && File(path).let { it.exists() && it.length() > 44L }) path else null
                    } else {
                        null
                    }
                }
            }.getOrNull()
        }

        fun isRecordingAvailable(context: Context, path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            if (path.startsWith("content://")) {
                return runCatching {
                    context.contentResolver.openAssetFileDescriptor(Uri.parse(path), "r")?.use { afd ->
                        afd.length > 44L || afd.length == -1L
                    } ?: false
                }.getOrDefault(false)
            }
            return runCatching {
                val f = File(path)
                f.exists() && f.length() > 44L
            }.getOrDefault(false)
        }

        fun deleteRecordingFile(context: Context, path: String?) {
            if (path.isNullOrBlank()) return
            if (path.startsWith("content://")) {
                runCatching { context.contentResolver.delete(Uri.parse(path), null, null) }
                return
            }
            val file = File(path)
            val deleted = runCatching { file.takeIf { it.exists() }?.delete() ?: false }.getOrDefault(false)
            if (deleted) {
                runCatching {
                    MediaScannerConnection.scanFile(context.applicationContext, arrayOf(path), null, null)
                }
            }
        }

        fun shareableUri(context: Context, path: String): Uri? {
            if (path.isBlank()) return null
            if (path.startsWith("content://")) return Uri.parse(path)
            val file = File(path)
            if (!file.exists()) return null
            return runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }.getOrNull()
        }

        fun recordingDisplayName(context: Context, path: String): String {
            if (path.startsWith("content://")) {
                val resolved = runCatching {
                    context.contentResolver.query(
                        Uri.parse(path),
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()
                if (!resolved.isNullOrBlank()) return resolved.removeSuffix(".wav")
            }
            return File(path).name.removeSuffix(".wav").ifBlank { "Call recording" }
        }

        fun mixSoftKnee(rxSample: Int, txSample: Int): Int {
            val sum = rxSample + txSample
            val a = abs(sum)
            if (a <= KNEE) return sum
            val headroom = 32_767 - KNEE
            val excess = (a - KNEE).toDouble() / headroom
            val shaped = KNEE + (headroom * tanh(excess)).roundToInt()
            return (if (sum >= 0) shaped else -shaped).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        }

        fun buildWavHeader(dataBytes: Long, sampleRate: Int, channels: Int = 1): ByteArray {
            val byteRate = sampleRate * channels * 2L
            val blockAlign = (channels * 2).toShort()
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt((dataBytes + 36L).coerceAtMost(0xFFFFFFFFL).toInt())
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate.toInt())
                putShort(blockAlign)
                putShort(16) // Bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataBytes.coerceAtMost(0xFFFFFFFFL).toInt())
            }.array()
        }

        fun patchWavHeader(raf: RandomAccessFile, dataBytes: Long) {
            val sizeBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            raf.seek(4L)
            sizeBuf.putInt((dataBytes + 36L).coerceAtMost(0xFFFFFFFFL).toInt())
            raf.write(sizeBuf.array())
            sizeBuf.clear()
            raf.seek(40L)
            sizeBuf.putInt(dataBytes.coerceAtMost(0xFFFFFFFFL).toInt())
            raf.write(sizeBuf.array())
        }
    }
}
