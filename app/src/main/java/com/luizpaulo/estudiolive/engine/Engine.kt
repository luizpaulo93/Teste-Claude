package com.luizpaulo.estudiolive.engine

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.SourceType
import com.luizpaulo.estudiolive.model.isDynamicText
import com.luizpaulo.estudiolive.net.LanShare
import com.luizpaulo.estudiolive.util.ImageLoader
import com.luizpaulo.estudiolive.util.Prefs
import com.luizpaulo.estudiolive.util.TextRenderer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Coração do estúdio: compõe as cenas em OpenGL, mostra a prévia,
 * codifica (H.264 + AAC) e entrega para transmissão e gravação.
 */
class Engine(private val ctx: Context) {
    private val glThread = HandlerThread("estudio-gl").apply { start() }
    private val gl = Handler(glThread.looper)
    private lateinit var egl: EglCore
    private lateinit var renderer: Renderer
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private val sources = HashMap<String, Source>()

    @Volatile var program: List<Layer> = emptyList()
    /** Cena do formato vertical (cenas e elementos próprios, independentes do horizontal). */
    @Volatile var programV: List<Layer> = emptyList()
    @Volatile var selectedId: String? = null
    @Volatile var showSelection = true
    /** Modo de corte: as alças cortam a imagem em vez de redimensionar. */
    @Volatile var cropMode = false
    /** Linhas-guia de alinhamento (só na prévia). -1 = sem guia. */
    @Volatile var guideX = -1f
    @Volatile var guideY = -1f
    private var encodeTick = false
    @Volatile var canvasW = 1280; private set
    @Volatile var canvasH = 720; private set
    // Declarados antes do init (setResolution usa isEncoding, que olha as saídas).
    val chH = Chain(false)
    val chV = Chain(true)
    /** Formatos ligados no estúdio: "h", "v" ou "hv". */
    @Volatile var formats = "h"
    /** Formato que está sendo editado na prévia (com alças). */
    @Volatile var editV = false

    private class Preview(var surface: Surface?, var egl: EGLSurface, var w: Int, var h: Int)
    private val previews = HashMap<String, Preview>()
    /** Camada mostrada sozinha na janelinha flutuante (a webcam). Nulo = cena inteira. */
    @Volatile var floatLayerId: String? = null
    @Volatile private var running = true

    val audio = AudioMixer(ctx)
    @Volatile var projection: MediaProjection? = null; private set
    @Volatile var virtualDisplay: VirtualDisplay? = null; private set
    /** No modo "um único app": falso quando o app compartilhado sai da frente. */
    @Volatile var screenVisible = true

    private var audioEnc: AudioEncoder? = null
    @Volatile var audioFormat: MediaFormat? = null
    private val sinks = CopyOnWriteArrayList<MediaSink>()

    private val placeholders = HashMap<String, Triple<Int, Int, Int>>()
    private val flipM = FloatArray(16).also {
        Matrix.setIdentityM(it, 0); Matrix.translateM(it, 0, 0f, 1f, 0f); Matrix.scaleM(it, 0, 1f, -1f, 1f)
    }
    private val tmpM = FloatArray(16)
    private val outM = FloatArray(16)
    private var nextFrameNs = 0L
    private val frame = Runnable { drawFrame() }

    init {
        setResolution(Prefs.resolution(ctx))
        gl.post {
            egl = EglCore()
            pbuffer = egl.pbuffer()
            egl.makeCurrent(pbuffer)
            renderer = Renderer()
        }
        audio.start()
        audio.denoise = Prefs.denoise(ctx)
        audio.setMic(Prefs.mic(ctx))
        audio.wantSystem = Prefs.sysAudio(ctx)
    }

    val isEncoding get() = chH.busy || chV.busy

    fun setResolution(h: Int) {
        if (isEncoding) return
        canvasH = if (h >= 1080) 1080 else 720
        canvasW = canvasH * 16 / 9
    }

    // ---------- Fontes ----------

    fun syncSources(all: List<Layer>) {
        gl.post {
            val need = LinkedHashMap<String, Layer>()
            for (l in all) need.putIfAbsent(l.sourceKey, l)
            val gone = sources.keys - need.keys
            for (k in gone) sources.remove(k)?.let { s -> try { s.release() } catch (_: Exception) {} }
            for ((k, l) in need) {
                if (k in sources) continue
                val s = createSource(l) ?: continue
                try { s.start() } catch (e: Exception) { Log.e(TAG, "fonte $k", e) }
                sources[k] = s
                // Vídeo novo: reavalia no próximo quadro se ele deve tocar (a cena já pode estar no ar)
                if (s is VideoSource) lastProgram = null
            }
        }
    }

    private fun createSource(l: Layer): Source? = when (l.type) {
        SourceType.SCREEN -> ScreenSource(this)
        SourceType.REMOTE_CAMERA -> RemoteCameraSource(l.param)
        SourceType.LOCAL_CAMERA -> LocalCameraSource(ctx, l.param)
        SourceType.IMAGE -> BitmapSource(l.sourceKey) { ImageLoader.load(ctx, Uri.parse(l.param)) }
        SourceType.TEXT -> BitmapSource(l.sourceKey) {
            TextRenderer.render(l.text, l.textSize, l.color, l.bgColor, ctx, l.font, l.outline, l.glow, l.accent)
        }
        SourceType.COLOR -> BitmapSource(l.sourceKey) {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(l.color) }
        }
        SourceType.VIDEO -> VideoSource(ctx, l.param).also { v ->
            v.onEnded = { val cur = program.firstOrNull { it.sourceKey == v.key }; if (cur != null) onVideoEnd?.invoke(cur) }
        }
        SourceType.TIMER, SourceType.LOWER_THIRD, SourceType.CAPTIONS -> DynamicTextSource(ctx, l.sourceKey)
    }

    /** Avisado quando um vídeo (sem repetição) termina — para ir à próxima cena, se configurado. */
    @Volatile var onVideoEnd: ((Layer) -> Unit)? = null

    // ---------- Elementos temporários (entram, ficam um tempo e saem) ----------

    private val tempShow = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
    private val ANIM_NS = 450_000_000L

    /** Mostra o elemento por [seconds] s (0 = até mandar esconder). Se já está na tela sem tempo, esconde. */
    fun showTemp(id: String, seconds: Float) {
        val now = System.nanoTime()
        val cur = tempShow[id]
        // Já está na tela (entrando ou parado): só renova o tempo, sem repetir a animação de entrada.
        val start = if (cur != null && now < cur[1] - ANIM_NS) cur[0] else now
        val end = if (seconds <= 0f) Long.MAX_VALUE else now + ANIM_NS + (seconds * 1e9).toLong()
        tempShow[id] = longArrayOf(start, end)
    }

    fun hideTemp(id: String) { tempShow[id]?.let { it[1] = minOf(it[1], System.nanoTime() + ANIM_NS) } }
    /** Está na tela e não está saindo. */
    fun isTempShowing(id: String): Boolean {
        val st = tempShow[id] ?: return false
        return st[1] == Long.MAX_VALUE || System.nanoTime() < st[1] - ANIM_NS
    }

    private fun ease(t: Float) = 1f - (1f - t) * (1f - t) * (1f - t)

    /** Progresso de entrada/saída (0 = fora, 1 = no lugar) ou -1 se não está na tela. */
    private fun tempProgress(l: Layer, now: Long): Float {
        if (!l.temp) return 1f
        val st = tempShow[l.id] ?: return -1f
        if (now >= st[1]) { tempShow.remove(l.id); return -1f }
        val tin = ((now - st[0]).toFloat() / ANIM_NS).coerceIn(0f, 1f)
        val tout = if (st[1] == Long.MAX_VALUE) 1f else ((st[1] - now).toFloat() / ANIM_NS).coerceIn(0f, 1f)
        return ease(minOf(tin, tout))
    }

    // ---------- Desfoque por camada ----------

    private var blurProg = 0
    private var blurA: IntArray? = null // [fbo, tex]
    private var blurB: IntArray? = null
    private val BW = 640
    private val BH = 360
    private val fullQuad = java.nio.ByteBuffer.allocateDirect(32).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0)
    }
    private val identM = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val viewport = IntArray(4)

    private fun fbo(w: Int = BW, h: Int = BH): IntArray {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        return intArrayOf(f[0], t[0])
    }

    private fun blurPass(srcTex: Int, dst: IntArray, dx: Float, dy: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dst[0])
        GLES20.glViewport(0, 0, BW, BH)
        GLES20.glUseProgram(blurProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProg, "uTex"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(blurProg, "uDir"), dx / BW, dy / BH)
        val a = GLES20.glGetAttribLocation(blurProg, "aPos")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 8, fullQuad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(a)
    }

    /** Desenha a camada desfocada: renderiza numa textura menor, desfoca e devolve à cena. */
    private val fbBinding = IntArray(1)

    // ---------- Transições ----------
    // Troca de cena: a cena anterior é "fotografada" e some suavemente sobre a nova.
    // Mudança grande de posição/tamanho (ex.: botão de canto): a camada desliza até o lugar novo.

    /** Desenhando o formato vertical agora (troca largura/altura da tela). */
    private var drawV = false
    private fun cw() = if (drawV) canvasH else canvasW
    private fun ch() = if (drawV) canvasW else canvasH

    @Volatile var sceneKey: String = ""
    @Volatile var sceneKeyV: String = ""
    /** Verdadeiro enquanto o dedo está arrastando/redimensionando na prévia (sem animação). */
    @Volatile var interacting = false

    /** Estado da transição de cena de um formato (cada formato tem suas próprias cenas). */
    private class Fade { var key = ""; var last: List<Layer> = emptyList(); var start = 0L; var fbo: IntArray? = null; var size = 0 }
    private val fadeH = Fade()
    private val fadeV = Fade()
    private val shownRect = HashMap<String, FloatArray>()
    private val rectAnim = HashMap<String, FloatArray>()
    private val rectStart = HashMap<String, Long>()
    private val animRect = FloatArray(4)

    private fun easeIO(t: Float): Float {
        val k = t.coerceIn(0f, 1f)
        return if (k < 0.5f) 4f * k * k * k else 1f - (-2f * k + 2f).let { it * it * it } / 2f
    }

    /** Detecta troca de cena e guarda a imagem da cena que está saindo. */
    private fun checkSceneChange(st: Fade, key: String, layers: List<Layer>, vert: Boolean, now: Long) {
        if (key == st.key) { st.last = layers; return }
        val prev = st.last
        val first = st.key.isEmpty()
        st.key = key
        st.last = layers
        if (first || prev.isEmpty()) return
        try {
            val w = if (vert) canvasH else canvasW
            val h = if (vert) canvasW else canvasH
            if (st.size != canvasH) {
                st.fbo?.let { GLES20.glDeleteFramebuffers(1, intArrayOf(it[0]), 0); GLES20.glDeleteTextures(1, intArrayOf(it[1]), 0) }
                st.fbo = null
                st.size = canvasH
            }
            val f = st.fbo ?: fbo(w, h).also { st.fbo = it }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            drawV = vert
            drawScene(prev.filter { it.type != SourceType.CAPTIONS }, false, w.toFloat(), h.toFloat(), fade = false)
            drawV = false
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            st.start = now
        } catch (e: Exception) {
            Log.e(TAG, "transição", e)
            drawV = false
            st.start = 0L
        }
    }

    /** Desenha a cena anterior por cima, sumindo (≈0,4 s). */
    private fun drawFade(now: Long) {
        val st = if (drawV) fadeV else fadeH
        if (st.start == 0L) return
        val t = (now - st.start) / SCENE_FADE_NS.toFloat()
        if (t >= 1f) { st.start = 0L; return }
        val f = st.fbo ?: return
        val a = 1f - easeIO(t)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        renderer.draw(false, f[1], 0f, 0f, 1f, 1f, identM, identM, 0, a, a, a, a)
    }

    /** Posição exibida da camada: desliza suavemente quando ela pula para outro lugar. */
    private fun movedRect(l: Layer, now: Long): FloatArray {
        val id = if (drawV) l.id + "|v" else l.id
        val cur = shownRect.getOrPut(id) { floatArrayOf(l.x, l.y, l.w, l.h) }
        var a = rectAnim[id]
        val tx = a?.get(4) ?: cur[0]; val ty = a?.get(5) ?: cur[1]; val tw = a?.get(6) ?: cur[2]; val th = a?.get(7) ?: cur[3]
        if (tx != l.x || ty != l.y || tw != l.w || th != l.h) {
            val jump = maxOf(kotlin.math.abs(l.x - cur[0]), kotlin.math.abs(l.y - cur[1]), kotlin.math.abs(l.w - cur[2]), kotlin.math.abs(l.h - cur[3]))
            if (jump > 0.03f && !interacting) {
                a = floatArrayOf(cur[0], cur[1], cur[2], cur[3], l.x, l.y, l.w, l.h)
                rectAnim[id] = a
                rectStart[id] = now
            } else {
                rectAnim.remove(id)
                cur[0] = l.x; cur[1] = l.y; cur[2] = l.w; cur[3] = l.h
                a = null
            }
        }
        if (a != null) {
            val t = (now - (rectStart[id] ?: now)) / MOVE_NS.toFloat()
            if (t >= 1f) {
                rectAnim.remove(id)
                cur[0] = a[4]; cur[1] = a[5]; cur[2] = a[6]; cur[3] = a[7]
            } else {
                val e = easeIO(t)
                for (i in 0..3) cur[i] = a[i] + (a[4 + i] - a[i]) * e
            }
        }
        animRect[0] = cur[0]; animRect[1] = cur[1]; animRect[2] = cur[2]; animRect[3] = cur[3]
        return animRect
    }

    private fun drawBlurred(l: Layer, s: Source, x: Float, y: Float, w: Float, h: Float, o: Float, rx: Float, ry: Float) {
        if (blurProg == 0) {
            blurProg = GlUtil.program(BLUR_VS, BLUR_FS)
            blurA = fbo(); blurB = fbo()
        }
        val a = blurA!!
        val b = blurB!!
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, fbBinding, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, a[0])
        GLES20.glViewport(0, 0, BW, BH)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        renderer.draw(s.isOes, s.texId, 0f, 0f, 1f, 1f, tmpM, s.texMatrix, s.pack, 1f, 1f, 1f, 1f, key = keyFor(l))
        val k = 0.6f + l.blur.coerceIn(0f, 1f) * 3.2f
        for (r in floatArrayOf(1f, 2.5f, 4.5f)) {
            blurPass(a[1], b, r * k, 0f)
            blurPass(b[1], a, 0f, r * k)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbBinding[0])
        GLES20.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        renderer.draw(false, a[1], x, y, w, h, identM, identM, 0, o, o, o, o, rx, ry)
    }

    private val keyBuf = FloatArray(5)

    /** Parâmetros do chroma key da camada (ou nulo se desligado). */
    private fun keyFor(l: Layer): FloatArray? {
        if (!l.chroma) return null
        val r = ((l.keyColor shr 16) and 0xff) / 255f
        val g = ((l.keyColor shr 8) and 0xff) / 255f
        val b = (l.keyColor and 0xff) / 255f
        keyBuf[0] = -0.1687f * r - 0.3313f * g + 0.5f * b
        keyBuf[1] = 0.5f * r - 0.4187f * g - 0.0813f * b
        keyBuf[2] = 0.05f + l.keySim.coerceIn(0f, 1f) * 0.60f // mesma faixa do OBS (padrão ≈ 0,38)
        keyBuf[3] = 0.01f + l.keySmooth.coerceIn(0f, 1f) * 0.20f
        keyBuf[4] = l.keySpill.coerceIn(0f, 1f)
        return keyBuf
    }

    /** Desenha uma camada com animação de entrada/saída e desfoque, se houver. */
    private fun drawLayer(l: Layer, s: Source, now: Long, editing: Boolean) {
        var p = tempProgress(l, now)
        if (p < 0f) {
            if (!editing) return
            p = 1f // na prévia, mostra apagadinho para você posicionar
        }
        val r = movedRect(l, now)
        var x = r[0]
        var y = r[1]
        var w = r[2]
        var h = r[3]
        var o = l.opacity
        val showingPreviewGhost = l.temp && !tempShow.containsKey(l.id)
        if (l.temp && !showingPreviewGhost) {
            when (l.anim) {
                "left" -> x -= (1f - p) * (r[0] + r[2] + 0.02f)
                "right" -> x += (1f - p) * (1f - r[0] + 0.02f)
                "up" -> y += (1f - p) * (1f - r[1] + 0.02f)
                "zoom" -> { val k = 0.6f + 0.4f * p; x += w * (1f - k) / 2; y += h * (1f - k) / 2; w *= k; h *= k }
            }
            o *= p
        }
        if (showingPreviewGhost) o *= 0.3f
        if (o <= 0.001f) return
        layerMatrix(l, s)
        val (rx, ry) = roundFor(l)
        if (l.blur > 0.01f) drawBlurred(l, s, x, y, w, h, o, rx, ry)
        else {
            // Imagem bem maior que o espaço no vídeo (tela do tablet reduzida): suaviza a redução
            var aaX = 0f
            var aaY = 0f
            var taps = 0
            if (s.isOes && s.pack == 0 && s.width > 0 && s.height > 0) {
                val outW = w * curVpW
                val outH = h * curVpH
                if (outW > 1f && outH > 1f) {
                    val srcW = s.width * (1f - l.cropL - l.cropR)
                    val srcH = s.height * (1f - l.cropT - l.cropB)
                    val ratio = maxOf(srcW, srcH) / maxOf(outW, outH)
                    if (ratio > 1.05f) {
                        taps = kotlin.math.ceil(ratio + 0.5f).toInt().coerceIn(2, 4)
                        aaX = 1f / (taps * outW)
                        aaY = 1f / (taps * outH)
                    }
                }
            }
            renderer.draw(s.isOes, s.texId, x, y, w, h, tmpM, s.texMatrix, s.pack, o, o, o, o, rx, ry, keyFor(l), aaX, aaY, taps)
        }
    }

    private var lastProgram: List<Layer>? = null

    /** Antes de desenhar: atualiza textos dinâmicos e liga/desliga os vídeos conforme a cena. */
    private var lastProgramV: List<Layer>? = null
    private var lastVideoCheck = 0L

    private fun prepare(layersH: List<Layer>, layersV: List<Layer>) {
        // Contagem rápida: fica na tela até chegar a zero (mesmo se pausar) e sai 1,5 s depois.
        val now = System.nanoTime()
        val changed = layersH !== lastProgram || layersV !== lastProgramV
        val layers = if (layersV.isEmpty()) layersH else layersH + layersV
        for (l in layers) {
            if (!l.temp || l.type != SourceType.TIMER || l.timerMode != "down") continue
            val st = tempShow[l.id] ?: continue
            if (st[1] == Long.MAX_VALUE && Timers.remainingMs(l) <= 0L) st[1] = now + 1_500_000_000L + ANIM_NS
        }
        for (l in layers) {
            if (!l.type.isDynamicText || !l.visible) continue
            (sources[l.sourceKey] as? DynamicTextSource)?.sync(l)
        }
        // De tempos em tempos confere se os vídeos no ar estão rodando
        if (now - lastVideoCheck > 1_500_000_000L) {
            lastVideoCheck = now
            val keys = layers.filter { it.type == SourceType.VIDEO && it.visible }.map { it.sourceKey }.toSet()
            for (k in keys) (sources[k] as? VideoSource)?.ensurePlaying()
        }
        if (changed) {
            lastProgram = layersH
            lastProgramV = layersV
            // O mesmo vídeo pode estar nos dois formatos (cópias): repete se qualquer um pedir,
            // e o volume é o maior entre eles.
            val onAir = layers.filter { it.type == SourceType.VIDEO && it.visible }.groupBy { it.sourceKey }
            for ((k, s) in sources) {
                if (s !is VideoSource) continue
                val ls = onAir[k]
                if (ls == null) { s.setActive(false, true, true, 1f); continue }
                s.setActive(true, ls.any { it.loop }, ls.first().restart, ls.maxOf { it.volume })
            }
        }
    }

    // ---------- Captura de tela ----------

    fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        val w = dm.widthPixels
        val h = dm.heightPixels
        // Captura em até 2560 px no lado maior: texto e traços mais nítidos.
        val scale = min(1f, 2560f / max(w, h))
        return ((w * scale).toInt() and 1.inv()) to ((h * scale).toInt() and 1.inv())
    }

    fun setProjection(mp: MediaProjection) {
        gl.post {
            virtualDisplay?.release()
            projection = mp
            screenVisible = true
            val (w, h) = captureSize()
            virtualDisplay = try {
                mp.createVirtualDisplay(
                    "EstudioLive", w, h, ctx.resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null
                )
            } catch (e: Exception) {
                Log.e(TAG, "virtual display", e); null
            }
            (sources["screen"] as? ScreenSource)?.attach()
            if (audio.wantSystem) audio.setSystem(mp)
        }
    }

    fun onProjectionStopped() {
        capSize = null
        gl.post {
            (sources["screen"] as? ScreenSource)?.detach()
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            projection = null
        }
        audio.setSystem(null)
    }

    /** Tamanho do que está sendo capturado (um app ou a tela), informado pelo Android 14+. */
    @Volatile private var capSize: Pair<Int, Int>? = null

    /** Tamanho da captura: o do conteúdo capturado (se o Android informou) ou o da tela. */
    fun captureSize(): Pair<Int, Int> = capSize ?: screenSize()

    /**
     * O conteúdo capturado mudou de tamanho (ex.: tablet girou para em pé, ou o app compartilhado
     * mudou de orientação): a captura passa a ter a mesma orientação, sem esticar.
     */
    fun onCapturedResize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val scale = min(1f, 2560f / max(width, height))
        val w = (width * scale).toInt() and 1.inv()
        val h = (height * scale).toInt() and 1.inv()
        capSize = w to h
        gl.post {
            val vd = virtualDisplay ?: return@post
            try {
                vd.resize(w, h, ctx.resources.displayMetrics.densityDpi)
                (sources["screen"] as? ScreenSource)?.resize(w, h)
            } catch (_: Exception) {
            }
        }
    }

    fun onDisplayChanged() {
        if (capSize != null && android.os.Build.VERSION.SDK_INT >= 34) return // o Android avisa o tamanho certo
        gl.post {
            val vd = virtualDisplay ?: return@post
            val (w, h) = screenSize()
            try {
                vd.resize(w, h, ctx.resources.displayMetrics.densityDpi)
                (sources["screen"] as? ScreenSource)?.resize(w, h)
            } catch (_: Exception) {
            }
        }
    }

    // ---------- Prévia ----------

    fun setPreview(surface: Surface?, w: Int, h: Int) = setPreview(MAIN, surface, w, h)

    /** key = MAIN (tela do app) ou FLOAT (janelinha flutuante). */
    fun setPreview(key: String, surface: Surface?, w: Int, h: Int) {
        val latch = CountDownLatch(1)
        gl.post {
            try {
                val p = previews[key]
                if (p == null || surface !== p.surface) {
                    if (p != null && p.egl != EGL14.EGL_NO_SURFACE) {
                        egl.makeCurrent(pbuffer)
                        egl.destroy(p.egl)
                    }
                    previews.remove(key)
                    if (surface != null && surface.isValid) previews[key] = Preview(surface, egl.window(surface), w, h)
                } else {
                    p.w = w; p.h = h
                }
            } catch (e: Exception) {
                Log.e(TAG, "preview", e)
                previews.remove(key)
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    // ---------- Desenho ----------

    private fun drawFrame() {
        if (!running) return
        val now = System.nanoTime()
        try {
            render(now)
        } catch (e: Exception) {
            Log.e(TAG, "render", e)
        }
        val period = 1_000_000_000L / PREVIEW_FPS
        if (nextFrameNs == 0L || now - nextFrameNs > period * 4) nextFrameNs = now
        nextFrameNs += period
        val delay = max(0L, (nextFrameNs - System.nanoTime()) / 1_000_000)
        gl.postDelayed(frame, delay)
    }

    private fun render(now: Long) {
        egl.makeCurrent(pbuffer)
        for (s in sources.values) {
            s.update()
            if (s is LocalCameraSource) s.watchdog(now)
        }
        val layers = program
        val fm0 = formats
        val useV = chV.busy || fm0.contains('v')
        val vProg = if (useV) programV else emptyList()
        prepare(layers, vProg)
        checkSceneChange(fadeH, sceneKey, layers, false, now)
        if (useV) checkSceneChange(fadeV, sceneKeyV, vProg, true, now)
        // Prévia a 60 quadros/s (mais responsiva); gravação e live a 30.
        encodeTick = !encodeTick
        val fm = fm0
        val vLayers = vProg
        for (c in chains) {
            val lanO = c.lanOut
            for (out in arrayOf(c.streamOut, c.recOut, lanO)) {
                if (out == null || out.surface == EGL14.EGL_NO_SURFACE) continue
                // Gravação a 60 quadros/s usa todos os quadros; o resto (30) usa um sim, um não
                val fast = (out === c.recOut && c.recFps > FPS) || (out === c.streamOut && c.streamFps > FPS)
                if (!fast && !encodeTick) continue
                if (out === c.recOut && c.recFps < FPS) {
                    // Gravação com menos quadros por segundo: cada quadro recebe mais bytes
                    if (now - c.lastRecNs < 1_000_000_000L / c.recFps - 6_000_000L) continue
                    c.lastRecNs = now
                }
                egl.makeCurrent(out.surface)
                GLES20.glViewport(0, 0, out.w, out.h)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                drawV = c.v
                val base = if (c.v) vLayers else layers
                // Na rede vai só a cena: sem legendas.
                val ls = if (out === lanO) base.filter { it.type != SourceType.CAPTIONS } else base
                drawScene(ls, false, out.w.toFloat(), out.h.toFloat())
                drawV = false
                if (out === c.recOut) updateRoi(c, out, ls, now)
                egl.setTime(out.surface, now)
                egl.swap(out.surface)
            }
        }
        for ((key, p) in previews) {
            if (p.w <= 0 || p.h <= 0) continue
            try {
                egl.makeCurrent(p.egl)
                GLES20.glViewport(0, 0, p.w, p.h)
                val solo = if (key == FLOAT) layers.firstOrNull { it.id == floatLayerId } else null
                if (solo != null) {
                    // Janelinha flutuante: só a webcam, com fundo transparente.
                    GLES20.glClearColor(0f, 0f, 0f, 0f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    drawSolo(solo)
                } else {
                    // Janelinha: fundo da cor do painel, para cada tela (16:9 / 9:16) aparecer recortada
                    if (key == FLOAT) GLES20.glClearColor(0.082f, 0.09f, 0.11f, 1f) else GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    // Tela do app: os formatos ligados lado a lado. Janelinha: o formato em edição.
                    for (r in previewRegions(p.w, p.h, fm)) {
                        GLES20.glViewport(r.x, p.h - r.y - r.h, r.w, r.h)
                        drawV = r.vertical
                        val edit = key == MAIN && showSelection
                        val sel = edit && r.vertical == (if (fm == "hv") editV else fm == "v")
                        if (key == FLOAT) {
                            GLES20.glEnable(GLES20.GL_BLEND)
                            renderer.solid(0f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)
                        }
                        drawScene(if (r.vertical) vLayers else layers, sel, r.w.toFloat(), r.h.toFloat(), editing = edit, outline = key == FLOAT)
                        drawV = false
                    }
                }
                egl.swap(p.egl)
            } catch (e: Exception) {
                Log.e(TAG, "preview $key", e)
            }
        }
    }

    /** Raio dos cantos em coordenadas da camada (x, y). */
    private fun roundFor(l: Layer): Pair<Float, Float> {
        if (l.corner <= 0f) return 0f to 0f
        val wpx = l.w * cw()
        val hpx = l.h * ch()
        if (wpx <= 0f || hpx <= 0f) return 0f to 0f
        val r = l.corner * min(wpx, hpx)
        return r / wpx to r / hpx
    }

    private fun drawSolo(l: Layer) {
        val s = sources[l.sourceKey]
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        if (s == null || !s.ready) {
            renderer.solid(0f, 0f, 1f, 1f, 0.13f, 0.14f, 0.17f, 1f)
        } else {
            layerMatrix(l, s)
            val (rx, ry) = roundFor(l)
            renderer.draw(s.isOes, s.texId, 0f, 0f, 1f, 1f, tmpM, s.texMatrix, s.pack, 1f, 1f, 1f, 1f, rx, ry, keyFor(l))
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    /**
     * [editing] = prévia do app (mostra fontes ainda sem imagem, elementos escondidos em fantasma
     * e o contorno de cada elemento); [selection] = este é o formato em edição (alças).
     */
    private var curVpW = 1920f
    private var curVpH = 1080f

    private fun drawScene(layers: List<Layer>, selection: Boolean, vpW: Float, vpH: Float, fade: Boolean = true, editing: Boolean = selection, outline: Boolean = false) {
        curVpW = vpW
        curVpH = vpH
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        val now = System.nanoTime()
        for (l in layers) {
            if (!l.visible) continue
            val s = sources[l.sourceKey]
            if (s == null || !s.ready) {
                // Só na prévia: mostra onde a fonte vai aparecer enquanto não há imagem.
                if (editing || outline) drawPlaceholder(l, vpW, vpH)
                continue
            }
            drawLayer(l, s, now, editing)
        }
        if (fade) drawFade(now)
        if (outline) {
            // Miniatura: borda da tela para acompanhar os dois formatos
            val ox = 1.5f / vpW
            val oy = 1.5f / vpH
            renderer.solid(0f, 0f, 1f, oy, 1f, 1f, 1f, 0.35f)
            renderer.solid(0f, 1f - oy, 1f, oy, 1f, 1f, 1f, 0.35f)
            renderer.solid(0f, 0f, ox, 1f, 1f, 1f, 1f, 0.35f)
            renderer.solid(1f - ox, 0f, ox, 1f, 1f, 1f, 1f, 0.35f)
        }
        if (editing) {
            // Contorno discreto de cada elemento (onde está cada coisa, nos dois formatos)
            val ox = 1f / vpW
            val oy = 1f / vpH
            for (l in layers) {
                if (!l.visible || l.id == selectedId) continue
                if (l.x <= 0.001f && l.y <= 0.001f && l.x + l.w >= 0.999f && l.y + l.h >= 0.999f) continue
                renderer.solid(l.x, l.y, l.w, oy, 1f, 1f, 1f, 0.22f)
                renderer.solid(l.x, l.y + l.h - oy, l.w, oy, 1f, 1f, 1f, 0.22f)
                renderer.solid(l.x, l.y, ox, l.h, 1f, 1f, 1f, 0.22f)
                renderer.solid(l.x + l.w - ox, l.y, ox, l.h, 1f, 1f, 1f, 0.22f)
            }
            if (!selection) {
                // Formato que não está em edição: só a borda da tela, mais apagada
                renderer.solid(0f, 0f, 1f, 1.5f * oy, 1f, 1f, 1f, 0.2f)
                renderer.solid(0f, 1f - 1.5f * oy, 1f, 1.5f * oy, 1f, 1f, 1f, 0.2f)
                renderer.solid(0f, 0f, 1.5f * ox, 1f, 1f, 1f, 1f, 0.2f)
                renderer.solid(1f - 1.5f * ox, 0f, 1.5f * ox, 1f, 1f, 1f, 1f, 0.2f)
            }
        }
        if (selection) {
            // Contorno da cena (guia — não aparece na live nem na gravação)
            val ox = 1.5f / vpW
            val oy = 1.5f / vpH
            renderer.solid(0f, 0f, 1f, oy, 1f, 1f, 1f, 0.35f)
            renderer.solid(0f, 1f - oy, 1f, oy, 1f, 1f, 1f, 0.35f)
            renderer.solid(0f, 0f, ox, 1f, 1f, 1f, 1f, 0.35f)
            renderer.solid(1f - ox, 0f, ox, 1f, 1f, 1f, 1f, 0.35f)
            val gx = guideX
            val gy = guideY
            if (gx >= 0f) renderer.solid((gx - ox).coerceIn(0f, 1f - 2 * ox), 0f, 2 * ox, 1f, 0.2f, 0.85f, 1f, 0.9f)
            if (gy >= 0f) renderer.solid(0f, (gy - oy).coerceIn(0f, 1f - 2 * oy), 1f, 2 * oy, 0.2f, 0.85f, 1f, 0.9f)
            val sel = layers.firstOrNull { it.id == selectedId && it.visible }
            if (sel != null) {
                val tx = 3f / vpW
                val ty = 3f / vpH
                val r = 1f; val g = 0.42f; val b = 0.43f
                renderer.solid(sel.x, sel.y, sel.w, ty, r, g, b, 1f)
                renderer.solid(sel.x, sel.y + sel.h - ty, sel.w, ty, r, g, b, 1f)
                renderer.solid(sel.x, sel.y, tx, sel.h, r, g, b, 1f)
                renderer.solid(sel.x + sel.w - tx, sel.y, tx, sel.h, r, g, b, 1f)
                // Alças: 4 cantos + 4 bordas (amarelas no modo corte)
                val hw = 14f / vpW
                val hh = 14f / vpH
                val crop = cropMode
                for ((hx, hy) in handlePoints(sel)) {
                    renderer.solid(hx - hw / 2 - tx, hy - hh / 2 - ty, hw + 2 * tx, hh + 2 * ty, 0f, 0f, 0f, 0.6f)
                    if (crop) renderer.solid(hx - hw / 2, hy - hh / 2, hw, hh, 1f, 0.84f, 0.2f, 1f)
                    else renderer.solid(hx - hw / 2, hy - hh / 2, hw, hh, 1f, 1f, 1f, 1f)
                }
            }
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawPlaceholder(l: Layer, vpW: Float, vpH: Float) {
        val label = when (l.type) {
            SourceType.SCREEN -> "Tela do tablet"
            SourceType.REMOTE_CAMERA -> "Câmera do celular"
            SourceType.LOCAL_CAMERA -> "Câmera"
            else -> return
        }
        renderer.solid(l.x, l.y, l.w, l.h, 0.13f, 0.14f, 0.17f, 1f)
        val (tex, bw, bh) = placeholders.getOrPut(label) {
            val bmp = TextRenderer.render(label, 30f, 0xFF8A8D96.toInt(), 0)
            val t = Triple(GlUtil.texture(bmp), bmp.width, bmp.height)
            bmp.recycle(); t
        }
        var lw = bw / vpW
        var lh = bh / vpH
        if (lw > l.w * 0.9f) { val k = l.w * 0.9f / lw; lw *= k; lh *= k }
        renderer.draw(false, tex, l.x + (l.w - lw) / 2, l.y + (l.h - lh) / 2, lw, lh, flipM, 1f, 1f, 1f, 1f)
    }

    /**
     * Matriz da camada (aplicada às coordenadas da tela): preencher → cortar → espelhar → girar.
     * O corte é medido na imagem como ela aparece (já girada/espelhada).
     */
    /**
     * Giro automático: a caixa do elemento mantém o formato (deitada ou em pé) que você escolheu.
     * Se a imagem da tela/câmera virar para a outra orientação (tablet ou celular girou),
     * ela gira 90° para caber na caixa, sem esticar.
     */
    private fun autoRot(l: Layer, s: Source, vertical: Boolean): Int {
        if (l.type != SourceType.SCREEN && l.type != SourceType.REMOTE_CAMERA && l.type != SourceType.LOCAL_CAMERA) return 0
        if (s.width <= 0 || s.height <= 0 || l.w <= 0f || l.h <= 0f) return 0
        val rot = (((s.baseRotation + l.rotation) % 360) + 360) % 360
        var cw = s.width.toFloat()
        var chh = s.height.toFloat()
        if (rot % 180 == 90) { val t = cw; cw = chh; chh = t }
        val canW = if (vertical) canvasH else canvasW
        val canH = if (vertical) canvasW else canvasH
        val boxA = (l.w * canW) / (l.h * canH)
        val contA = cw / chh
        // só gira quando a diferença de orientação é clara (evita ficar trocando em caixas quase quadradas)
        return if ((boxA > 1.1f && contA < 0.91f) || (boxA < 0.91f && contA > 1.1f)) 90 else 0
    }

    private fun layerMatrix(l: Layer, s: Source) {
        val rot = (((s.baseRotation + l.rotation + autoRot(l, s, drawV)) % 360) + 360) % 360
        val mirror = l.mirror xor s.baseMirror
        var cw = s.width.toFloat()
        var ch = s.height.toFloat()
        if (rot % 180 == 90) { val t = cw; cw = ch; ch = t }
        val fx = (1f - l.cropL - l.cropR).coerceAtLeast(0.02f)
        val fy = (1f - l.cropT - l.cropB).coerceAtLeast(0.02f)
        cw *= fx
        ch *= fy
        var sx = 1f
        var sy = 1f
        if (l.fill && cw > 0 && ch > 0 && l.w > 0 && l.h > 0) {
            val ra = (l.w * cw()) / (l.h * ch())
            val ca = cw / ch
            if (ca > ra) sx = ra / ca else sy = ca / ra
        }
        Matrix.setIdentityM(tmpM, 0)
        // girar
        Matrix.translateM(tmpM, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(tmpM, 0, rot.toFloat(), 0f, 0f, 1f)
        if (mirror) Matrix.scaleM(tmpM, 0, -1f, 1f, 1f)
        Matrix.translateM(tmpM, 0, -0.5f, -0.5f, 0f)
        // cortar (v cresce para cima: o corte de baixo é o deslocamento)
        Matrix.translateM(tmpM, 0, l.cropL, l.cropB, 0f)
        Matrix.scaleM(tmpM, 0, fx, fy, 1f)
        // preencher
        Matrix.translateM(tmpM, 0, 0.5f, 0.5f, 0f)
        Matrix.scaleM(tmpM, 0, sx, sy, 1f)
        Matrix.translateM(tmpM, 0, -0.5f, -0.5f, 0f)
    }

    /** Proporção (largura/altura) da imagem da fonte, já considerando giro e corte da camada. */
    fun contentAspect(l: Layer, vertical: Boolean = editV): Float? {
        val s = sources[l.sourceKey] ?: return null
        if (s.width <= 0 || s.height <= 0) return null
        val rot = (((s.baseRotation + l.rotation + autoRot(l, s, vertical)) % 360) + 360) % 360
        var a = s.width.toFloat() / s.height
        if (rot % 180 == 90) a = 1f / a
        return a * (1f - l.cropL - l.cropR) / (1f - l.cropT - l.cropB).coerceAtLeast(0.02f)
    }

    // ---------- Codificação e saídas ----------
    // Transmissão e gravação têm codificadores de vídeo separados:
    //  - transmissão: H.264, taxa constante, resolução da transmissão (o que o YouTube aceita)
    //  - gravação: HEVC (H.265) quando o aparelho tem, taxa variável e resolução maior,
    //    para texto nítido com arquivo pequeno.

    internal class VOut(val enc: VideoEncoder, val w: Int, val h: Int, val label: String) {
        @Volatile var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    }

    /**
     * Uma "linha de saída" por formato: horizontal (16:9) e vertical (9:16).
     * Cada uma tem sua live, sua gravação (arquivo próprio) e sua transmissão na rede (IP próprio).
     * O áudio é um só, compartilhado.
     */
    inner class Chain(val v: Boolean) {
        val tag = if (v) 1 else 0
        val name get() = if (v) "Vertical" else "Horizontal"
        val w get() = if (v) canvasH else canvasW
        val h get() = if (v) canvasW else canvasH
        @Volatile internal var streamOut: VOut? = null
        @Volatile internal var recOut: VOut? = null
        @Volatile internal var lanOut: VOut? = null
        @Volatile var rtmp: RtmpOutput? = null; internal set
        @Volatile var recorder: Mp4Output? = null; internal set
        @Volatile var lan: LanShare? = null; internal set
        @Volatile var videoFormat: MediaFormat? = null
        @Volatile var recFormat: MediaFormat? = null
        @Volatile internal var recBudget: RecBudget? = null
        @Volatile internal var recFps = FPS
        @Volatile internal var streamFps = FPS
        @Volatile var streamW = 0
        @Volatile var streamH = 0
        internal var lastRecNs = 0L
        val recLabel get() = recOut?.label ?: ""
        @Volatile internal var bytes = 0L
        val recBytes get() = bytes
        val busy get() = streamOut != null || recOut != null || lanOut != null
        fun requestKeyFrame() { streamOut?.enc?.requestKeyFrame() }
        val lanUrl: String? get() {
            val s = lan ?: return null
            val ip = LanShare.localIp() ?: return null
            return if (s.port == 80) "http://$ip" else "http://$ip:${s.port}"
        }
    }

    fun chain(v: Boolean) = if (v) chV else chH
    private val chains get() = arrayOf(chH, chV)

    // Atalhos "algum dos formatos" (para botões e status)
    val rtmp: RtmpOutput? get() = chH.rtmp ?: chV.rtmp
    val recorder: Mp4Output? get() = chH.recorder ?: chV.recorder
    val lan: LanShare? get() = chH.lan ?: chV.lan
    val lanUrl: String? get() = chH.lanUrl ?: chV.lanUrl

    private fun ensureAudio() {
        if (audioEnc != null) return
        val ae = AudioEncoder(onFormat = { audioFormat = it }, onSample = { dispatch(it) })
        audioEnc = ae
        audio.encoder = ae
    }

    private fun releaseAudioIfIdle() {
        if (chains.any { it.streamOut != null || it.recOut != null }) return
        audio.encoder = null
        audioEnc?.release()
        audioEnc = null
        audioFormat = null
    }

    private fun attach(out: VOut) {
        val latch = CountDownLatch(1)
        gl.post {
            try { out.surface = egl.window(out.enc.inputSurface) } catch (e: Exception) { Log.e(TAG, "enc surface", e) }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    private fun detach(out: VOut) {
        val latch = CountDownLatch(1)
        gl.post {
            if (out.surface != EGL14.EGL_NO_SURFACE) {
                egl.makeCurrent(pbuffer)
                egl.destroy(out.surface)
                out.surface = EGL14.EGL_NO_SURFACE
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        out.enc.release()
    }

    private fun dispatch(s: Sample) {
        if (s.video) {
            if (s.rec) chain(s.ch == 1).bytes += s.data.size
        } else {
            if (chH.recorder != null) chH.bytes += s.data.size
            if (chV.recorder != null) chV.bytes += s.data.size
        }
        if (s.video) {
            if (s.rec) chain(s.ch == 1).recBudget?.onSample(s.data.size, s.ptsUs)
        } else {
            chH.recBudget?.onSample(s.data.size, s.ptsUs)
            chV.recBudget?.onSample(s.data.size, s.ptsUs)
        }
        for (k in sinks) {
            try { k.onSample(s) } catch (e: Exception) { Log.e(TAG, "sink", e) }
        }
    }

    /**
     * Orçamento de tamanho da gravação: MB por minuto conforme a opção escolhida.
     * Leve ≈ 60 MB / 10 min · Equilibrado ≈ 100 MB / 10 min · Máxima ≈ 200 MB / 10 min.
     */
    private fun recBudgetBytesPerSec(): Double {
        val mbPerMin = doubleArrayOf(6.0, 10.0, 20.0)[Prefs.recQuality(ctx).coerceIn(0, 2)]
        return mbPerMin * 1_000_000.0 / 60.0
    }

    /**
     * Controle de orçamento: tela parada gasta quase nada e a "sobra" fica guardada para
     * os momentos de movimento; se passar do orçamento, a taxa baixa até voltar à meta.
     */
    internal inner class RecBudget(private val enc: VideoEncoder, private val bytesPerSec: Double) {
        private val videoBps = ((bytesPerSec - 12_000.0) * 8).coerceAtLeast(300_000.0) // desconta o áudio (96 kbps)
        private var startUs = -1L
        private var lastCheckUs = 0L
        @Volatile var totalBytes = 0L
            private set

        fun onSample(size: Int, ptsUs: Long) {
            if (startUs < 0) { startUs = ptsUs; lastCheckUs = ptsUs }
            totalBytes += size
            if (ptsUs - lastCheckUs < 2_000_000L) return
            lastCheckUs = ptsUs
            val elapsed = (ptsUs - startUs) / 1_000_000.0
            val allowed = bytesPerSec * elapsed + bytesPerSec * 10 // 10 s de folga no começo
            val bank = allowed - totalBytes
            val k = (bank / (bytesPerSec * 30)).coerceIn(-0.75, 1.0) // até 2x com sobra; até 25% se estourar
            val target = (videoBps * (1.0 + k)).toInt().coerceIn(250_000, (videoBps * 2.2).toInt())
            if (kotlin.math.abs(target - enc.bitrate) > enc.bitrate / 10) enc.setBitrate(target)
        }
    }

    private val roiState = HashMap<VideoEncoder, Pair<List<Layer>, Long>>()

    /**
     * Regiões de interesse da gravação: a tela do tablet e os textos recebem mais qualidade
     * (traços e letras nítidos, sem ruído em volta) e a câmera um pouco menos — o tamanho
     * do arquivo continua o mesmo, só muda onde os bytes são gastos.
     */
    private fun updateRoi(c: Chain, out: VOut, layers: List<Layer>, now: Long) {
        val enc = out.enc
        if (!enc.roiOn) return
        if (roiState.size > 4) roiState.clear()
        val st = roiState[enc]
        if (st != null && st.first === layers && now - st.second < 2_000_000_000L) return
        roiState[enc] = layers to now
        val sharp = ArrayList<IntArray>()
        val soft = ArrayList<IntArray>()
        for (l in layers) {
            if (!l.visible) continue
            val q = when (l.type) {
                SourceType.SCREEN, SourceType.IMAGE -> -6
                SourceType.TEXT, SourceType.TIMER, SourceType.LOWER_THIRD, SourceType.CAPTIONS -> -4
                SourceType.REMOTE_CAMERA, SourceType.LOCAL_CAMERA -> 4
                else -> 0
            }
            if (q == 0) continue
            val left = ((l.x * out.w).toInt().coerceIn(0, out.w) / 16) * 16
            val top = ((l.y * out.h).toInt().coerceIn(0, out.h) / 16) * 16
            val right = (((l.x + l.w) * out.w).toInt().coerceIn(0, out.w) + 15) / 16 * 16
            val bottom = (((l.y + l.h) * out.h).toInt().coerceIn(0, out.h) + 15) / 16 * 16
            if (right - left < 16 || bottom - top < 16) continue
            val r = intArrayOf(left, top, right.coerceAtMost(out.w), bottom.coerceAtMost(out.h), q)
            if (q < 0) sharp += r else soft += r
        }
        // A câmera costuma ficar por cima da tela: vai por último para valer na área dela
        enc.setRoi(sharp + soft)
    }

    /** Avisado ao começar (true) e terminar (false) a gravação, com o nome do arquivo. */
    @Volatile var onRecState: ((Boolean, String) -> Unit)? = null

    /** Codificador da gravação: HEVC de hardware se houver, senão H.264 (perfil High). */
    /**
     * Qualidade da gravação (taxa de dados fixa, sem limite de tamanho):
     * Econômica 720p · 30 qps · 5 Mb/s — Equilibrada 1080p · 30 qps · 7 Mb/s —
     * Máxima 1440p (2560×1440) · 60 qps · 12 Mb/s.
     */
    private fun recPreset(): Triple<Int, Int, Int> = when (Prefs.recQuality(ctx)) {
        0 -> Triple(720, 30, 5_000_000)
        2 -> Triple(1440, 60, 12_000_000)
        else -> Triple(1080, 30, 7_000_000)
    }

    /** Codificador da gravação: HEVC de hardware se houver, senão H.264 (perfil High). */
    private fun createRecEncoder(c: Chain): VOut {
        val (wanted, fps, bps) = recPreset()
        c.recFps = fps
        c.lastRecNs = 0L
        c.recBudget = null
        for (h in listOf(wanted, 1080, 720).filter { it <= wanted }.distinct()) {
            val long = h * 16 / 9
            val ew = if (c.v) h else long
            val eh = if (c.v) long else h
            // Se baixou de resolução, baixa a taxa na mesma proporção
            val rate = (bps.toLong() * h / wanted).toInt()
            val hevc = VideoEncoder.hardwareEncoder(VideoEncoder.HEVC, ew, eh, fps)
            if (hevc != null) {
                try {
                    val enc = VideoEncoder(ew, eh, rate, fps, 10,
                        onFormat = { c.recFormat = it }, onSample = { it.ch = c.tag; dispatch(it) },
                        mime = VideoEncoder.HEVC, cbr = false, codecName = hevc, rec = true)
                    return VOut(enc, ew, eh, "HEVC ${h}p${if (fps > 30) "60" else ""}")
                } catch (e: Exception) {
                    Log.e(TAG, "hevc", e)
                }
            }
            val avc = VideoEncoder.hardwareEncoder(VideoEncoder.MIME, ew, eh, fps) ?: if (h <= 1080) null else continue
            try {
                val enc = VideoEncoder(ew, eh, rate, fps, 10,
                    onFormat = { c.recFormat = it }, onSample = { it.ch = c.tag; dispatch(it) },
                    mime = VideoEncoder.MIME, cbr = false, codecName = avc, rec = true)
                return VOut(enc, ew, eh, "H.264 ${h}p${if (fps > 30) "60" else ""}")
            } catch (e: Exception) {
                Log.e(TAG, "avc", e)
            }
        }
        throw IllegalStateException("Sem codificador de vídeo")
    }

    // ---------- Transmitir para a rede (outros aparelhos no mesmo Wi-Fi) ----------
    // Só a imagem da cena (sem som e sem legendas), H.264 com a mesma qualidade da câmera do celular.

    /** Liga o compartilhamento de um formato. Devolve false se não conseguiu. */
    @Synchronized
    fun startLan(v: Boolean = false): Boolean {
        val c = chain(v)
        if (c.lan != null) return true
        val share = LanShare(ctx) { c.lanOut?.enc?.requestKeyFrame() }
        if (!share.start()) return false
        return try {
            val bps = if (canvasH >= 1080) 9_000_000 else 5_000_000
            val out = try {
                val enc = VideoEncoder(c.w, c.h, bps, FPS, 1,
                    onFormat = { share.onFormat(it) }, onSample = { share.onVideo(it) }, cbr = false)
                VOut(enc, c.w, c.h, "H.264 ${canvasH}p")
            } catch (e: Exception) {
                val w = if (c.v) 720 else 1280
                val h = if (c.v) 1280 else 720
                val enc = VideoEncoder(w, h, 5_000_000, FPS, 1,
                    onFormat = { share.onFormat(it) }, onSample = { share.onVideo(it) }, cbr = false)
                VOut(enc, w, h, "H.264 720p")
            }
            attach(out)
            c.lanOut = out
            c.lan = share
            true
        } catch (e: Exception) {
            Log.e(TAG, "lan", e)
            share.stop()
            false
        }
    }

    /** v = null: para os dois formatos. */
    @Synchronized
    fun stopLan(v: Boolean? = null) {
        for (c in chains) {
            if (v != null && c.v != v) continue
            val s = c.lan ?: continue
            c.lan = null
            s.stop()
            c.lanOut?.let { c.lanOut = null; detach(it) }
        }
    }

    @Synchronized
    fun startStream(server: String, key: String, v: Boolean = false) {
        val c = chain(v)
        if (c.rtmp != null) return
        ensureAudio()
        // Mesma qualidade escolhida para a gravação (Econômica / Equilibrada / Máxima)
        val (ph, pfps, pbps) = recPreset()
        var out: VOut? = null
        var kbps = pbps / 1000
        for (h in listOf(ph, 1080, 720).filter { it <= ph }.distinct()) {
            val long = h * 16 / 9
            val ew = if (c.v) h else long
            val eh = if (c.v) long else h
            val fps = if (h == ph) pfps else FPS
            val rate = (pbps.toLong() * h / ph).toInt()
            try {
                val enc = VideoEncoder(ew, eh, rate, fps, 2,
                    onFormat = { c.videoFormat = it }, onSample = { it.ch = c.tag; dispatch(it) })
                out = VOut(enc, ew, eh, "H.264 ${h}p${if (fps > 30) "60" else ""}")
                c.streamFps = fps
                c.streamW = ew; c.streamH = eh
                kbps = rate / 1000
                break
            } catch (e: Exception) {
                Log.e(TAG, "stream ${ew}x$eh", e)
            }
        }
        if (out == null) { releaseAudioIfIdle(); return }
        attach(out)
        c.streamOut = out
        val r = RtmpOutput(this, c, server, key, kbps)
        c.rtmp = r
        sinks.add(r)
        r.start()
    }

    @Synchronized
    fun stopStream(v: Boolean? = null) {
        for (c in chains) {
            if (v != null && c.v != v) continue
            val r = c.rtmp ?: continue
            c.rtmp = null
            sinks.remove(r)
            r.stop()
            c.streamOut?.let { c.streamOut = null; detach(it) }
            c.videoFormat = null
        }
        releaseAudioIfIdle()
    }

    @Synchronized
    fun startRecording(v: Boolean = false, suffix: String = ""): Boolean {
        val c = chain(v)
        if (c.recorder != null) return true
        return try {
            val m = Mp4Output(ctx, this, c, suffix)
            m.open()
            ensureAudio()
            c.bytes = 0L
            val out = createRecEncoder(c)
            attach(out)
            c.recOut = out
            c.recorder = m
            sinks.add(m)
            try { onRecState?.invoke(true, m.fileName) } catch (_: Exception) {}
            true
        } catch (e: Exception) {
            Log.e(TAG, "rec", e)
            releaseAudioIfIdle()
            false
        }
    }

    @Synchronized
    fun stopRecording(v: Boolean? = null) {
        for (c in chains) {
            if (v != null && c.v != v) continue
            val m = c.recorder ?: continue
            c.recorder = null
            sinks.remove(m)
            c.recOut?.let { c.recOut = null; detach(it) }
            c.recBudget = null
            c.recFormat = null
            m.close()
            try { onRecState?.invoke(false, m.fileName) } catch (_: Exception) {}
        }
        releaseAudioIfIdle()
    }

    fun statusText(): String? {
        val parts = mutableListOf<String>()
        val both = chains.count { it.busy } > 1
        for (c in chains) {
            val tag = if (both) (if (c.v) "▯ " else "▭ ") else ""
            c.rtmp?.let { parts += "●  $tag" + it.statusText() }
            c.recorder?.let { parts += "●  $tag" + it.statusText() }
            c.lan?.let { l ->
                val n = l.viewers
                parts += "●  ${tag}Na rede  " + (c.lanUrl?.removePrefix("http://") ?: "sem Wi-Fi") + "  ·  " +
                    (if (n == 1) "1 aparelho" else "$n aparelhos")
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("     ")
    }

    fun release() {
        stopLan(null)
        stopStream(null)
        stopRecording(null)
        audio.release()
        running = false
        val latch = CountDownLatch(1)
        gl.post {
            for (s in sources.values) try { s.release() } catch (_: Exception) {}
            sources.clear()
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            for (p in previews.values) egl.destroy(p.egl)
            previews.clear()
            egl.destroy(pbuffer)
            egl.release()
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        glThread.quitSafely()
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
    }

    // Só começa a desenhar depois que todos os campos acima existem.
    init {
        gl.post(frame)
    }

    companion object {
        const val FPS = 30
        const val PREVIEW_FPS = 60
        private const val SCENE_FADE_NS = 420_000_000L
        private const val MOVE_NS = 380_000_000L

        private const val BLUR_VS = """
attribute vec2 aPos;
varying vec2 vUv;
void main() { vUv = aPos; gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0); }
"""
        private const val BLUR_FS = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uDir;
void main() {
  vec4 c = texture2D(uTex, vUv) * 0.227027;
  c += texture2D(uTex, vUv + uDir * 1.384615) * 0.316216;
  c += texture2D(uTex, vUv - uDir * 1.384615) * 0.316216;
  c += texture2D(uTex, vUv + uDir * 3.230769) * 0.070270;
  c += texture2D(uTex, vUv - uDir * 3.230769) * 0.070270;
  gl_FragColor = c;
}
"""
        const val MAIN = "main"
        const val FLOAT = "float"

        private const val GAP = 0.05f

        /** Proporção (largura/altura) de uma prévia de formato único. */
        fun previewAspect(formats: String) = if (formats == "v") 9f / 16f else 16f / 9f

        /**
         * Onde cada formato aparece dentro da prévia (coordenadas da tela, origem no alto à esquerda).
         * Com os dois: lado a lado (tablet deitado) ou um em cima do outro (tablet em pé),
         * o que deixar as telas maiores.
         */
        fun previewRegions(pw: Int, ph: Int, formats: String): List<PreviewRegion> {
            val W = pw.toFloat(); val H = ph.toFloat()
            fun fit(a: Float): Pair<Float, Float> { var w = W; var h = w / a; if (h > H) { h = H; w = h * a }; return w to h }
            when (formats) {
                "h", "v" -> {
                    val (w, h) = fit(previewAspect(formats))
                    return listOf(PreviewRegion(((W - w) / 2).toInt(), ((H - h) / 2).toInt(), w.toInt(), h.toInt(), formats == "v"))
                }
            }
            // Lado a lado: mesma altura u → larguras u·16/9 e u·9/16
            val sideU = minOf(H, W / (16f / 9f + GAP + 9f / 16f))
            // Em cima/embaixo: horizontal com largura t (altura t·9/16) e vertical com altura t (largura t·9/16)
            val stackT = minOf(W, H / (9f / 16f + GAP + 1f))
            val sideArea = sideU * sideU * (16f / 9f + 9f / 16f)
            val stackArea = stackT * stackT * (9f / 16f) * 2f
            return if (sideArea >= stackArea) {
                val u = sideU
                val total = u * (16f / 9f + GAP + 9f / 16f)
                val x0 = (W - total) / 2f
                val y0 = ((H - u) / 2f).toInt()
                listOf(
                    PreviewRegion(x0.toInt(), y0, (u * 16f / 9f).toInt(), u.toInt(), false),
                    PreviewRegion((x0 + u * (16f / 9f + GAP)).toInt(), y0, (u * 9f / 16f).toInt(), u.toInt(), true),
                )
            } else {
                val t = stackT
                val total = t * (9f / 16f + GAP + 1f)
                val y0 = (H - total) / 2f
                listOf(
                    PreviewRegion(((W - t) / 2f).toInt(), y0.toInt(), t.toInt(), (t * 9f / 16f).toInt(), false),
                    PreviewRegion(((W - t * 9f / 16f) / 2f).toInt(), (y0 + t * (9f / 16f + GAP)).toInt(), (t * 9f / 16f).toInt(), t.toInt(), true),
                )
            }
        }

        /** Posições das 8 alças: TL, T, TR, R, BR, B, BL, L. */
        fun handlePoints(l: Layer): List<Pair<Float, Float>> {
            val x0 = l.x; val y0 = l.y; val x1 = l.x + l.w; val y1 = l.y + l.h
            val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2
            return listOf(x0 to y0, cx to y0, x1 to y0, x1 to cy, x1 to y1, cx to y1, x0 to y1, x0 to cy)
        }
        private const val TAG = "Engine"
    }
}

/** Área de um formato dentro da prévia (coordenadas da tela). */
class PreviewRegion(val x: Int, val y: Int, val w: Int, val h: Int, val vertical: Boolean)
