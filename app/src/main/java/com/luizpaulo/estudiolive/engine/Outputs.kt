package com.luizpaulo.estudiolive.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import com.luizpaulo.estudiolive.util.formatTime
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RtmpOutput(
    private val engine: Engine,
    private val chain: Engine.Chain,
    private val server: String,
    private val key: String,
    private val kbpsTarget: Int,
) : MediaSink {
    private class Pkt(val type: Int, val ts: Long, val data: ByteArray)

    @Volatile private var running = true
    @Volatile var live = false; private set
    @Volatile var state = "Conectando…"; private set
    @Volatile private var client: RtmpClient? = null
    private val queue = LinkedBlockingDeque<Pkt>()
    private var headers = false
    private var waitKey = true
    private var baseUs = -1L
    private var liveSince = 0L
    private var lastBytes = 0L
    private var lastT = 0L
    private var kbps = 0

    fun start() {
        thread(name = "rtmp") { loop() }
    }

    private fun loop() {
        var attempt = 0
        while (running) {
            val c = try { RtmpClient(server, key) } catch (e: Exception) {
                state = "Servidor inválido"; running = false; break
            }
            try {
                state = if (attempt == 0) "Conectando…" else "Reconectando…"
                c.connect()
                synchronized(this) { queue.clear(); headers = false; waitKey = true; baseUs = -1 }
                client = c
                lastBytes = 0; lastT = SystemClock.elapsedRealtime()
                if (attempt == 0 || liveSince == 0L) liveSince = SystemClock.elapsedRealtime()
                live = true
                attempt = 0
                chain.requestKeyFrame()
                while (running) {
                    c.checkError()
                    val p = queue.poll(300, TimeUnit.MILLISECONDS) ?: continue
                    c.sendMedia(p.type, p.ts, p.data)
                }
            } catch (e: Exception) {
                if (running) state = "Sem conexão: ${e.message ?: "erro"}"
            } finally {
                live = false
                client = null
                c.close()
            }
            attempt++
            if (running) try { Thread.sleep(3000) } catch (_: InterruptedException) {}
        }
    }

    override fun onSample(s: Sample) {
        if (!live) return
        if (s.video && (s.rec || s.ch != chain.tag)) return
        synchronized(this) {
            if (!headers) {
                if (!s.video || !s.key) return
                val vf = chain.videoFormat ?: return
                val af = engine.audioFormat ?: return
                queue.add(Pkt(18, 0, Flv.metadata(if (chain.streamW > 0) chain.streamW else chain.w, if (chain.streamH > 0) chain.streamH else chain.h, kbpsTarget)))
                queue.add(Pkt(9, 0, Flv.avcSequenceHeader(vf)))
                queue.add(Pkt(8, 0, Flv.aacSequenceHeader(af)))
                headers = true
                waitKey = false
                baseUs = s.ptsUs
            }
            if (s.ptsUs < baseUs) return
            if (s.video && waitKey) {
                if (!s.key) return
                waitKey = false
            }
            if (queue.size > 600) {
                // Rede lenta: descarta vídeo atrasado e recomeça no próximo quadro-chave.
                queue.removeIf { it.type == 9 && it.ts > 0 }
                waitKey = true
                chain.requestKeyFrame()
                if (s.video) return
            }
            val ts = (s.ptsUs - baseUs) / 1000
            queue.add(if (s.video) Pkt(9, ts, Flv.avcFrame(s.data, s.key)) else Pkt(8, ts, Flv.aacFrame(s.data)))
        }
    }

    fun statusText(): String {
        if (!live) return state
        val now = SystemClock.elapsedRealtime()
        val c = client
        if (c != null && now - lastT >= 1000) {
            kbps = ((c.bytesSent - lastBytes) * 8 / (now - lastT)).toInt()
            lastBytes = c.bytesSent; lastT = now
        }
        return "AO VIVO  ${formatTime(now - liveSince)}  ·  ${"%.1f".format(kbps / 1000f)} Mb/s"
    }

    fun stop() {
        running = false
        live = false
        client?.close()
        queue.clear()
    }
}

class Mp4Output(private val ctx: Context, private val engine: Engine, private val chain: Engine.Chain, private val suffix: String = "") : MediaSink {
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var started = false
    private var stopped = false
    private var vTrack = -1
    private var aTrack = -1
    private var baseUs = -1L
    private val since = SystemClock.elapsedRealtime()
    var fileName = ""
        private set

    fun open() {
        val name = "EstudioLive_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + suffix + ".mp4"
        fileName = name
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/EstudioLive")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)!!
            uri = u
            pfd = ctx.contentResolver.openFileDescriptor(u, "rw")
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)!!
            muxer = MediaMuxer(File(dir, name).absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
    }

    @Synchronized
    override fun onSample(s: Sample) {
        if (stopped) return
        if (s.video && (!s.rec || s.ch != chain.tag)) return
        val m = muxer ?: return
        if (!started) {
            if (!s.video || !s.key) return
            val vf = chain.recFormat ?: return
            val af = engine.audioFormat ?: return
            vTrack = m.addTrack(vf)
            aTrack = m.addTrack(af)
            m.start()
            started = true
            baseUs = s.ptsUs
        }
        if (s.ptsUs < baseUs) return
        val info = MediaCodec.BufferInfo()
        info.set(0, s.data.size, s.ptsUs - baseUs, if (s.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        try {
            m.writeSampleData(if (s.video) vTrack else aTrack, ByteBuffer.wrap(s.data), info)
        } catch (_: Exception) {
        }
    }

    fun statusText() = "REC  ${formatTime(SystemClock.elapsedRealtime() - since)}  ·  ${chain.recLabel}  ·  ${chain.recBytes / 1_000_000} MB"

    @Synchronized
    fun close() {
        stopped = true
        try { if (started) muxer?.stop() } catch (_: Exception) {}
        try { muxer?.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        val u = uri ?: return
        try {
            if (started) {
                val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                ctx.contentResolver.update(u, v, null, null)
            } else {
                ctx.contentResolver.delete(u, null, null)
            }
        } catch (_: Exception) {
        }
    }
}
