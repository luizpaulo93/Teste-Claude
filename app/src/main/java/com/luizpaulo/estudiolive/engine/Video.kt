package com.luizpaulo.estudiolive.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/** Som dos vídeos: cada vídeo tocando entra na mixagem (gravação e live). */
/** Situação de cada vídeo (para mostrar na lista de fontes): chave = arquivo. */
object VideoStatus {
    val text = java.util.concurrent.ConcurrentHashMap<String, String>()
}

object MediaAudio {
    class Track : AudioInput() {
        @Volatile var gain = 1f
        override fun start() {}
        override fun stop() {}
    }

    val tracks = CopyOnWriteArrayList<Track>()
    @Volatile var masterGain = 1f
}

/**
 * Vídeo como fonte (fundo, abertura, encerramento). Decodificado pelo ExoPlayer direto
 * na GPU. O som é copiado para a mixagem (o alto-falante fica mudo para não duplicar).
 */
@OptIn(UnstableApi::class)
class VideoSource(private val ctx: Context, private val uri: String) : OesSource("video:$uri") {
    private val thread = HandlerThread("video").apply { start() }
    private val h = Handler(thread.looper)
    private var player: ExoPlayer? = null
    private var active = false
    val track = MediaAudio.Track()
    @Volatile var onEnded: (() -> Unit)? = null

    private val tee = TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
        private var sr = 48000
        private var ch = 2
        private var enc = C.ENCODING_PCM_16BIT
        private var phase = 0.0
        private var lastL = 0
        private var lastR = 0

        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            sr = sampleRateHz; ch = channelCount; enc = encoding; phase = 0.0
        }

        override fun handleBuffer(buffer: ByteBuffer) {
            if (enc != C.ENCODING_PCM_16BIT || ch <= 0) return
            val sb = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val frames = sb.remaining() / ch
            if (frames <= 0) return
            // Reamostra para 48 kHz estéreo (interpolação linear)
            val step = sr / SAMPLE_RATE.toDouble()
            val outFrames = ((frames - phase) / step).toInt().coerceAtLeast(0)
            val out = ShortArray(outFrames * 2)
            var p = phase
            for (i in 0 until outFrames) {
                val i0 = p.toInt()
                val f = p - i0
                val i1 = (i0 + 1).coerceAtMost(frames - 1)
                val l0 = if (i0 < 0) lastL else sb.get(i0 * ch).toInt()
                val l1 = sb.get(i1 * ch).toInt()
                val r0 = if (i0 < 0) lastR else sb.get(i0 * ch + (if (ch > 1) 1 else 0)).toInt()
                val r1 = sb.get(i1 * ch + (if (ch > 1) 1 else 0)).toInt()
                out[2 * i] = (l0 + (l1 - l0) * f).toInt().toShort()
                out[2 * i + 1] = (r0 + (r1 - r0) * f).toInt().toShort()
                p += step
            }
            phase = p - frames
            lastL = sb.get((frames - 1) * ch).toInt()
            lastR = sb.get((frames - 1) * ch + (if (ch > 1) 1 else 0)).toInt()
            track.ring.write(out, out.size)
        }
    })

    override fun start() {
        initOes()
        MediaAudio.tracks.add(track)
        h.post {
            try {
                val rf = object : DefaultRenderersFactory(ctx) {
                    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(tee)).build()
                }
                val p = ExoPlayer.Builder(ctx, rf).setLooper(thread.looper).build()
                p.setVideoSurface(surface)
                p.volume = 0f
                p.repeatMode = Player.REPEAT_MODE_ONE
                p.setMediaItem(MediaItem.fromUri(Uri.parse(uri)))
                p.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) {
                            if (wantLoop && active) {
                                // Repetir: volta ao início e continua
                                p.seekTo(0)
                                p.play()
                            } else onEnded?.invoke()
                        }
                        report(p)
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) { report(p) }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        VideoStatus.text[uri] = "erro: " + error.errorCodeName.removePrefix("ERROR_CODE_").lowercase()
                        // Erro (geralmente no áudio): tenta de novo; na segunda vez, toca sem o som do vídeo
                        errors++
                        if (errors >= 2) {
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
                        }
                        if (errors <= 4) {
                            p.prepare()
                            if (active) p.play()
                        }
                    }

                    override fun onVideoSizeChanged(vs: VideoSize) {
                        if (vs.width > 0 && vs.height > 0) { width = vs.width; height = vs.height }
                    }
                })
                p.prepare()
                player = p
                // Se a cena já pediu para tocar antes do player existir, aplica agora
                setMuted(p, wantMute)
                pending?.let { (on, loop, restart) -> apply(p, on, loop, restart) }
                pending = null
            } catch (_: Exception) {
            }
        }
    }

    private var errors = 0
    @Volatile private var muted = false

    private fun report(p: ExoPlayer) {
        VideoStatus.text[uri] = when {
            p.isPlaying -> "tocando"
            p.playbackState == Player.STATE_BUFFERING -> "carregando"
            p.playbackState == Player.STATE_ENDED -> "terminou"
            p.playbackState == Player.STATE_IDLE -> "parado"
            p.playWhenReady -> "aguardando (" + p.playbackSuppressionReason + ")"
            else -> "pausado"
        }
    }

    /** Sem volume: desliga a faixa de áudio — o vídeo anda pelo relógio do sistema, sem depender do som. */
    private fun setMuted(p: ExoPlayer, m: Boolean) {
        if (m == muted) return
        muted = m
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, m).build()
    }
    private var pending: Triple<Boolean, Boolean, Boolean>? = null
    private var wantMute = false

    @Volatile private var wantLoop = true

    private fun apply(p: ExoPlayer, on: Boolean, loop: Boolean, restart: Boolean) {
        wantLoop = loop
        p.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        if (on && active && loop && p.playbackState == Player.STATE_ENDED) { p.seekTo(0); p.play() }
        if (on && !active) {
            if (restart || p.playbackState == Player.STATE_ENDED) p.seekTo(0)
            p.playWhenReady = true
            p.play()
        } else if (!on && active) {
            p.pause()
        }
        active = on
    }

    /** Garante que o vídeo da cena no ar esteja rodando (chamado de tempos em tempos pelo motor). */
    fun ensurePlaying() {
        h.post {
            val p = player ?: return@post
            if (!active) return@post
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            if (p.playbackState == Player.STATE_ENDED && wantLoop) { p.seekTo(0); p.play() }
            if (!p.playWhenReady) p.play()
            report(p)
        }
    }

    /** Toca quando a cena com o vídeo está no ar; pausa quando sai. */
    fun setActive(on: Boolean, loop: Boolean, restart: Boolean, volume: Float) {
        track.gain = volume
        h.post {
            val p = player
            wantMute = volume <= 0.01f
            if (p == null) { pending = Triple(on, loop, restart); return@post }
            setMuted(p, wantMute)
            apply(p, on, loop, restart)
        }
    }

    override fun release() {
        MediaAudio.tracks.remove(track)
        h.post { try { player?.release() } catch (_: Exception) {}; player = null }
        thread.quitSafely()
        try { thread.join(1000) } catch (_: Exception) {}
        releaseOes()
    }
}
