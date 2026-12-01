package com.luizpaulo.estudiolive.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteOrder

class Sample(val video: Boolean, val data: ByteArray, val ptsUs: Long, val key: Boolean)

interface MediaSink {
    fun onSample(s: Sample)
}

class VideoEncoder(
    width: Int, height: Int, bitrate: Int, fps: Int, iFrameSeconds: Int,
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (Sample) -> Unit,
) {
    private val thread = HandlerThread("venc").apply { start() }
    private val codec = MediaCodec.createEncoderByType(MIME)
    val inputSurface: Surface
    @Volatile private var released = false

    init {
        val f = MediaFormat.createVideoFormat(MIME, width, height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSeconds)
        try {
            val caps = codec.codecInfo.getCapabilitiesForType(MIME).encoderCapabilities
            if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
        } catch (_: Exception) {
        }
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (released) return
                try {
                    val b = c.getOutputBuffer(index)
                    if (b != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        b.position(info.offset)
                        b.limit(info.offset + info.size)
                        val d = ByteArray(info.size)
                        b.get(d)
                        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        onSample(Sample(true, d, info.presentationTimeUs, key))
                    }
                    c.releaseOutputBuffer(index, false)
                } catch (_: Exception) {
                }
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {}

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
                onFormat(format)
            }
        }, Handler(thread.looper))
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    fun requestKeyFrame() {
        if (released) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: Exception) {
        }
    }

    fun release() {
        released = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { inputSurface.release() } catch (_: Exception) {}
        thread.quitSafely()
    }

    companion object {
        const val MIME = "video/avc"
    }
}

class AudioEncoder(
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (Sample) -> Unit,
) {
    private val codec = MediaCodec.createEncoderByType(MIME)
    private val info = MediaCodec.BufferInfo()
    private var released = false

    init {
        val f = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, 2)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    @Synchronized
    fun feed(pcm: ShortArray, n: Int, ptsUs: Long) {
        if (released) return
        val idx = codec.dequeueInputBuffer(5000)
        if (idx >= 0) {
            val b = codec.getInputBuffer(idx)!!
            b.clear()
            b.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, n)
            codec.queueInputBuffer(idx, 0, n * 2, ptsUs, 0)
        }
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 0)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onFormat(codec.outputFormat)
            } else if (o >= 0) {
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    val b = codec.getOutputBuffer(o)!!
                    b.position(info.offset)
                    b.limit(info.offset + info.size)
                    val d = ByteArray(info.size)
                    b.get(d)
                    onSample(Sample(false, d, info.presentationTimeUs, false))
                }
                codec.releaseOutputBuffer(o, false)
            } else {
                break
            }
        }
    }

    @Synchronized
    fun release() {
        released = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    companion object {
        const val MIME = "audio/mp4a-latm"
    }
}
