package com.luizpaulo.estudiolive.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteOrder

/** rec = vídeo do codificador da gravação (o da transmissão tem rec = false). */
class Sample(val video: Boolean, val data: ByteArray, val ptsUs: Long, val key: Boolean, val rec: Boolean = false) {
    /** Formato do vídeo: 0 = horizontal, 1 = vertical. */
    @Volatile var ch: Int = 0
}

interface MediaSink {
    fun onSample(s: Sample)
}

class VideoEncoder(
    width: Int, height: Int, bitrate: Int, fps: Int, iFrameSeconds: Int,
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (Sample) -> Unit,
    private val mime: String = MIME,
    cbr: Boolean = true,
    codecName: String? = null,
    private val rec: Boolean = false,
) {
    private val thread = HandlerThread("venc").apply { start() }
    private val codec = if (codecName != null) MediaCodec.createByCodecName(codecName) else MediaCodec.createEncoderByType(mime)
    val inputSurface: Surface
    @Volatile private var released = false
    /** Regiões de interesse ligadas (Android 15+, se o codificador aceitar). Declarado antes do init. */
    @Volatile var roiOn = false
        private set
    private var lastRoi = ""

    private val callback = object : MediaCodec.Callback() {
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
                    onSample(Sample(true, d, info.presentationTimeUs, key, rec))
                }
                c.releaseOutputBuffer(index, false)
            } catch (_: Exception) {
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {}

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            onFormat(format)
        }
    }

    private fun format(width: Int, height: Int, bitrate: Int, fps: Int, iFrameSeconds: Int, cbr: Boolean, profile: Boolean, bFrames: Boolean = profile): MediaFormat {
        roiOn = false
        val f = MediaFormat.createVideoFormat(mime, width, height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSeconds)
        try {
            val caps = codec.codecInfo.getCapabilitiesForType(mime)
            val enc = caps.encoderCapabilities
            // Transmissão: taxa constante (estável na internet). Gravação: taxa variável
            // (gasta pouco quando a tela está parada e mais quando há movimento).
            val mode = if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            if (enc.isBitrateModeSupported(mode)) f.setInteger(MediaFormat.KEY_BITRATE_MODE, mode)
            // Gravação: esforço máximo de compressão (arquivo menor com a mesma qualidade)
            if (profile) {
                val cr = enc.complexityRange
                if (cr != null && cr.upper > cr.lower) f.setInteger(MediaFormat.KEY_COMPLEXITY, cr.upper)
            }
            // Gravação: quadros B (previsão nos dois sentidos) — mesma qualidade com bem menos bytes
            if (bFrames && android.os.Build.VERSION.SDK_INT >= 29) f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 2)
            // Gravação (Android 15+): regiões de interesse — mais qualidade no texto da tela,
            // menos na câmera, com o mesmo tamanho de arquivo.
            if (profile && Build.VERSION.SDK_INT >= 35) {
                try {
                    if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_Roi)) {
                        f.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_Roi, true)
                        roiOn = true
                    }
                } catch (_: Exception) {
                }
            }
            if (profile && mime == MIME) {
                val high = caps.profileLevels.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }.maxByOrNull { it.level }
                if (high != null) {
                    f.setInteger(MediaFormat.KEY_PROFILE, high.profile)
                    f.setInteger(MediaFormat.KEY_LEVEL, high.level)
                }
            }
        } catch (_: Exception) {
        }
        return f
    }

    init {
        codec.setCallback(callback, Handler(thread.looper))
        // Tenta do melhor para o mais simples: (perfil + esforço máximo + quadros B) →
        // (sem quadros B) → (configuração básica). Alguns aparelhos recusam algumas opções.
        val attempts = if (rec) listOf(true to true, true to false, false to false) else listOf(false to false)
        var ok = false
        for ((i, a) in attempts.withIndex()) {
            try {
                if (i > 0) { codec.reset(); setCallbackAgain() }
                codec.configure(format(width, height, bitrate, fps, iFrameSeconds, cbr, a.first, a.second), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                ok = true
                break
            } catch (e: Exception) {
                if (i == attempts.lastIndex) throw e
            }
        }
        if (!ok) throw IllegalStateException("codificador")
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    @Volatile var bitrate = bitrate
        private set

    /** Muda a taxa de dados sem reiniciar o codificador. */
    fun setBitrate(bps: Int) {
        if (released || bps == bitrate) return
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            bitrate = bps
        } catch (_: Exception) {
        }
    }

    /** Regiões com ajuste de qualidade: (esquerda, topo, direita, baixo em pixels, ajuste de QP; negativo = mais qualidade). */
    fun setRoi(rects: List<IntArray>) {
        if (released || !roiOn || Build.VERSION.SDK_INT < 35) return
        try {
            val list = rects.map { MediaFormat.QpOffsetRect(android.graphics.Rect(it[0], it[1], it[2], it[3]), it[4]) }
            val str = MediaFormat.QpOffsetRect.flattenToString(list)
            if (str == lastRoi) return
            lastRoi = str
            codec.setParameters(Bundle().apply { putString(MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS, str) })
        } catch (_: Exception) {
        }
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

    private fun setCallbackAgain() = codec.setCallback(callback, Handler(thread.looper))

    companion object {
        const val MIME = "video/avc"
        const val HEVC = "video/hevc"

        /** Nome do codificador de hardware que suporta o formato e o tamanho, ou nulo. */
        fun hardwareEncoder(mime: String, w: Int, h: Int, fps: Int = 30): String? = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, true) } &&
                    (if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                     else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")) &&
                    info.getCapabilitiesForType(mime).videoCapabilities.let { vc ->
                        vc.isSizeSupported(w, h) && (fps <= 30 || vc.areSizeAndRateSupported(w, h, fps.toDouble()))
                    }
            }?.name
        } catch (e: Exception) {
            null
        }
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
        f.setInteger(MediaFormat.KEY_BIT_RATE, 96_000) // voz com ótima qualidade, arquivo menor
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
