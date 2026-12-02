package com.luizpaulo.estudiolive.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import com.luizpaulo.estudiolive.util.Mics
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

const val SAMPLE_RATE = 48000
const val AAC_FRAMES = 1024

/** Buffer circular de áudio estéreo (amostras de 16 bits intercaladas). */
class AudioRing(private val cap: Int = SAMPLE_RATE * 2) {
    private val buf = ShortArray(cap)
    private var r = 0
    private var w = 0
    private var size = 0
    private var primed = false
    private val basePrime = AAC_FRAMES * 2 * 3
    private var prime = basePrime
    private var maxLatency = basePrime + SAMPLE_RATE / 2 // + 0,25 s estéreo

    /** Atrasa a saída em [ms] (para casar o som com a imagem atrasada da câmera). */
    @Synchronized
    fun setDelay(ms: Int) {
        val p = basePrime + ((ms.coerceIn(0, 600) * SAMPLE_RATE / 1000) * 2)
        if (abs(p - prime) > SAMPLE_RATE * 2 * 20 / 1000) {
            prime = p
            maxLatency = p + SAMPLE_RATE / 2
            primed = false
        }
    }

    @Synchronized
    fun write(src: ShortArray, n: Int) {
        for (i in 0 until n) {
            if (size == cap) { r = (r + 1) % cap; size-- }
            buf[w] = src[i]
            w = (w + 1) % cap
            size++
        }
        if (size > maxLatency) {
            val drop = (size - prime) and 1.inv()
            r = (r + drop) % cap
            size -= drop
        }
    }

    @Synchronized
    fun read(dst: ShortArray, n: Int): Int {
        if (!primed) {
            if (size >= prime) primed = true else return 0
        }
        val m = min(n, size)
        for (i in 0 until m) {
            dst[i] = buf[r]
            r = (r + 1) % cap
        }
        size -= m
        if (m < n) primed = false
        return m
    }
}

abstract class AudioInput {
    val ring = AudioRing()
    abstract fun start()
    abstract fun stop()
}

class RecordInput(private val factory: () -> AudioRecord, private val denoise: Boolean = false) : AudioInput() {
    @Volatile private var running = false
    private var t: Thread? = null

    override fun start() {
        running = true
        t = thread(name = "audio-in") {
          while (running) {
            var rec: AudioRecord? = null
            var dn: Denoiser? = null
            try {
                rec = factory()
                val ch = rec.channelCount
                if (denoise && ch == 1) {
                    dn = Denoiser()
                    if (!dn.active) AudioFactory.platformNoiseSuppressor(rec)
                }
                rec.startRecording()
                if (ch == 1) {
                    // Blocos de 10 ms (480 amostras) — o tamanho que a IA de redução de ruído usa.
                    val frame = ShortArray(Denoiser.FRAME)
                    val stereo = ShortArray(Denoiser.FRAME * 2)
                    var filled = 0
                    while (running) {
                        val n = rec.read(frame, filled, frame.size - filled)
                        if (n < 0) break
                        filled += n
                        if (filled < frame.size) continue
                        filled = 0
                        dn?.process(frame)
                        for (i in frame.indices) { stereo[2 * i] = frame[i]; stereo[2 * i + 1] = frame[i] }
                        ring.write(stereo, stereo.size)
                    }
                } else {
                    val buf = ShortArray(2048)
                    while (running) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        ring.write(buf, n - n % 2)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
                dn?.release()
            }
            // Interrompido pelo sistema (outro app, troca de fone…): reabre.
            if (running) try { Thread.sleep(400) } catch (_: InterruptedException) {}
          }
        }
    }

    override fun stop() {
        running = false
        t?.join(500)
    }
}

/** Áudio que chega dos celulares. */
object RemoteAudioHub {
    private val rings = ConcurrentHashMap<String, AudioRing>()
    fun register(host: String, ring: AudioRing) { rings[host] = ring }
    fun unregister(host: String) { rings.remove(host) }
    fun push(host: String, bytes: ByteArray) {
        val ring = rings[host] ?: return
        val n = bytes.size / 2
        val st = ShortArray(n * 2)
        for (i in 0 until n) {
            val v = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort()
            st[2 * i] = v; st[2 * i + 1] = v
        }
        ring.write(st, st.size)
    }
}

class RemoteInput(private val host: String) : AudioInput() {
    override fun start() = RemoteAudioHub.register(host, ring)
    override fun stop() = RemoteAudioHub.unregister(host)
}

object AudioFactory {
    /** Redução de ruído do próprio Android (usada se a IA não estiver disponível). */
    fun platformNoiseSuppressor(rec: AudioRecord) {
        try {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.enabled = true
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun mic(device: AudioDeviceInfo?): AudioRecord {
        val fmt = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(max(min * 4, 16384))
            .build()
        if (device != null) rec.setPreferredDevice(device)
        return rec
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(29)
    fun playback(mp: MediaProjection): AudioRecord {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        return AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(32768)
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
    }
}

/** Mistura microfone + som do sistema e entrega ao codificador AAC. */
class AudioMixer(private val ctx: Context) {
    @Volatile var micChoice = "none"; private set
    @Volatile var denoise = true
    @Volatile private var mic: AudioInput? = null
    @Volatile private var system: AudioInput? = null
    @Volatile var micGain = 1f
    @Volatile var sysGain = 1f
    @Volatile var micLevel = 0f
    @Volatile var sysLevel = 0f
    @Volatile var encoder: AudioEncoder? = null
    /** Recebe o áudio do microfone (48 kHz estéreo) — usado pelas legendas automáticas. */
    @Volatile var micTap: ((ShortArray, Int) -> Unit)? = null
    @Volatile private var running = true
    /** O usuário quer o som do tablet (aplicado quando a captura de tela estiver ativa). */
    @Volatile var wantSystem = false

    fun start() {
        thread(name = "mixer", priority = Thread.MAX_PRIORITY) { loop() }
    }

    fun setMic(choice: String) {
        mic?.stop()
        mic = null
        micChoice = choice
        val inp: AudioInput? = when {
            choice == "none" -> null
            choice.startsWith("remote:") -> RemoteInput(choice.removePrefix("remote:"))
            else -> {
                val dev = Mics.device(ctx, choice)
                RecordInput({ AudioFactory.mic(dev) }, denoise)
            }
        }
        inp?.start()
        mic = inp
    }

    fun setSystem(mp: MediaProjection?) {
        system?.stop()
        system = null
        if (mp != null && Build.VERSION.SDK_INT >= 29) {
            val inp = RecordInput({ AudioFactory.playback(mp) })
            inp.start()
            system = inp
        }
    }

    private fun loop() {
        val n = AAC_FRAMES * 2
        val out = ShortArray(n)
        val tmp = ShortArray(n)
        val acc = IntArray(n)
        val period = AAC_FRAMES * 1_000_000_000L / SAMPLE_RATE
        var t0 = System.nanoTime()
        var k = 0L
        while (running) {
            val target = t0 + k * period
            val wait = target - System.nanoTime()
            if (wait > 0) {
                try { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } catch (_: InterruptedException) {}
            } else if (wait < -period * 20) {
                t0 = System.nanoTime(); k = 0; continue
            }
            java.util.Arrays.fill(acc, 0)
            val m = mic
            if (m is RecordInput && k % 20L == 0L) m.ring.setDelay(RemoteStatus.maxDelayMs())
            micLevel = mixIn(m, micGain, tmp, acc, micTap)
            sysLevel = mixIn(system, sysGain, tmp, acc)
            for (t in MediaAudio.tracks) mixIn(t, t.gain * MediaAudio.masterGain, tmp, acc)
            for (i in 0 until n) out[i] = acc[i].coerceIn(-32768, 32767).toShort()
            val enc = encoder
            if (enc != null) {
                try { enc.feed(out, n, (t0 + k * period) / 1000) } catch (_: Exception) {}
            }
            k++
        }
    }

    private fun mixIn(inp: AudioInput?, gain: Float, tmp: ShortArray, acc: IntArray, tap: ((ShortArray, Int) -> Unit)? = null): Float {
        if (inp == null) return 0f
        val got = inp.ring.read(tmp, tmp.size)
        if (tap != null && got > 0) try { tap(tmp, got) } catch (_: Exception) {}
        var peak = 0
        for (i in 0 until got) {
            val v = (tmp[i] * gain).toInt()
            acc[i] += v
            val a = abs(v)
            if (a > peak) peak = a
        }
        return min(1f, peak / 32768f)
    }

    fun release() {
        running = false
        mic?.stop(); system?.stop()
        mic = null; system = null
    }
}
