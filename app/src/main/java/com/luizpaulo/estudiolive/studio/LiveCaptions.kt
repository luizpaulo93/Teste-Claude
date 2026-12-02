package com.luizpaulo.estudiolive.studio

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.luizpaulo.estudiolive.engine.Captions
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Legendas automáticas ao vivo com o reconhecimento de voz do próprio Android
 * (o mesmo motor da "Legenda instantânea"). Mostra as palavras enquanto você fala.
 *
 * Android 13+: o áudio do nosso microfone é enviado direto ao reconhecedor numa sessão
 * contínua (sem cortes). Se o aparelho não aceitar, usa o modo clássico com reinício automático.
 */
class LiveCaptions(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var rec: SpeechRecognizer? = null
    private var out: OutputStream? = null
    private val queue = LinkedBlockingQueue<ByteArray>(400)
    private var writer: Thread? = null
    @Volatile private var running = false
    private var onDevice = true
    private var feedAudio = Build.VERSION.SDK_INT >= 33
    private var segStart = 0L
    private var lastPartial = ""

    // Legenda em arquivo (.srt) durante a gravação
    private val srt = StringBuilder()
    private var srtIndex = 0
    @Volatile private var recStart = 0L

    fun start() = main.post {
        if (running) return@post
        running = true
        Captions.enabled = true
        begin()
    }

    fun stop() = main.post {
        running = false
        Captions.enabled = false
        end()
        Captions.clear()
        Captions.status = ""
    }

    /** Áudio do microfone (48 kHz estéreo) → 16 kHz mono para o reconhecedor. */
    fun feed(stereo: ShortArray, n: Int) {
        if (!running || !feedAudio || out == null) return
        val frames = n / 2
        val outN = frames / 3
        val bytes = ByteArray(outN * 2)
        for (i in 0 until outN) {
            var acc = 0
            for (k in 0 until 3) {
                val f = (i * 3 + k) * 2
                acc += (stereo[f] + stereo[f + 1]) / 2
            }
            val v = acc / 3
            bytes[2 * i] = v.toByte()
            bytes[2 * i + 1] = (v shr 8).toByte()
        }
        queue.offer(bytes)
    }

    private fun intent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }

    private fun begin() {
        end()
        if (!running) return
        try {
            val useOnDevice = onDevice && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
            if (!useOnDevice && !SpeechRecognizer.isRecognitionAvailable(ctx)) {
                Captions.status = "Reconhecimento de voz indisponível neste aparelho"
                return
            }
            val r = if (useOnDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            else SpeechRecognizer.createSpeechRecognizer(ctx)
            val i = intent()
            if (feedAudio && Build.VERSION.SDK_INT >= 33) {
                val pipe = ParcelFileDescriptor.createPipe()
                i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                i.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                val os = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
                out = os
                queue.clear()
                writer = thread(name = "captions-audio") {
                    try {
                        while (running && out === os) {
                            val b = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                            os.write(b)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            r.setRecognitionListener(listener)
            rec = r
            r.startListening(i)
            Captions.status = (if (useOnDevice) "no aparelho" else "online") + if (feedAudio) " · contínuo" else ""
        } catch (e: Exception) {
            Log.e(TAG, "begin", e)
            fallback()
        }
    }

    private fun end() {
        try { rec?.destroy() } catch (_: Exception) {}
        rec = null
        val o = out
        out = null
        try { o?.close() } catch (_: Exception) {}
        writer = null
    }

    /** Se o modo atual não funcionar no aparelho: tenta online, depois o modo clássico. */
    private fun fallback() {
        when {
            onDevice -> onDevice = false
            feedAudio -> feedAudio = false
            else -> { main.postDelayed({ if (running) begin() }, 2000); return }
        }
        main.postDelayed({ if (running) begin() }, 300)
    }

    private fun restartSoon(ms: Long = 60) = main.postDelayed({ if (running) begin() }, ms)

    private fun finalText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        Captions.commit(t)
        val start = if (segStart > 0) segStart else SystemClock.elapsedRealtime() - 1500
        addSrt(t, start, SystemClock.elapsedRealtime())
        segStart = 0
        lastPartial = ""
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(b: Bundle?) {
            val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (t.isBlank()) return
            if (segStart == 0L) segStart = SystemClock.elapsedRealtime()
            lastPartial = t
            Captions.update(t)
        }

        override fun onSegmentResults(b: Bundle) {
            val t = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: lastPartial
            finalText(t)
        }

        override fun onEndOfSegmentedSession() {
            if (running) restartSoon()
        }

        override fun onResults(b: Bundle?) {
            val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: lastPartial
            finalText(t)
            if (running) restartSoon()
        }

        override fun onError(error: Int) {
            if (!running) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restartSoon()
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> restartSoon(500)
                12, 13 -> { // idioma não suportado / pacote de idioma ainda não baixado
                    if (Build.VERSION.SDK_INT >= 33 && onDevice) {
                        try { rec?.triggerModelDownload(intent()) } catch (_: Exception) {}
                        Captions.status = "baixando português para uso no aparelho… usando online"
                    }
                    fallback()
                }
                else -> fallback()
            }
        }
    }

    // ---------- Arquivo de legenda ----------

    fun recordingStarted() {
        synchronized(srt) { srt.setLength(0); srtIndex = 0 }
        recStart = SystemClock.elapsedRealtime()
    }

    private fun addSrt(text: String, startMs: Long, endMs: Long) {
        val base = recStart
        if (base == 0L) return
        val a = (startMs - base).coerceAtLeast(0)
        val b = (endMs - base).coerceAtLeast(a + 800)
        synchronized(srt) {
            srt.append(++srtIndex).append('\n')
                .append(ts(a)).append(" --> ").append(ts(b)).append('\n')
                .append(text).append("\n\n")
        }
    }

    private fun ts(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000)

    /** Salva a legenda em Documentos/EstudioLive com o mesmo nome do vídeo. */
    fun recordingStopped(videoName: String) {
        recStart = 0L
        val content = synchronized(srt) { srt.toString() }
        if (content.isBlank()) return
        val name = videoName.removeSuffix(".mp4") + ".srt"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/EstudioLive")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Files.getContentUri("external"), v) ?: return
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
            } else {
                val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return
                java.io.File(dir, name).writeText(content)
            }
        } catch (e: Exception) {
            Log.e(TAG, "srt", e)
        }
    }

    companion object {
        private const val TAG = "LiveCaptions"
    }
}
