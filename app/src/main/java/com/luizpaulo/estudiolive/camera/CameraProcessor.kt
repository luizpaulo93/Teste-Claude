package com.luizpaulo.estudiolive.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.luizpaulo.estudiolive.engine.EglCore
import com.luizpaulo.estudiolive.engine.GlUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Processa a câmera do celular na GPU.
 *
 * Recorte sincronizado (como em ferramentas profissionais): cada quadro fica guardado
 * numa fila curta e só é enviado quando o recorte DAQUELE quadro (ou dos vizinhos,
 * interpolado) está pronto. Assim o recorte nunca "corre atrás" da pessoa. O atraso
 * é adaptativo (≈ tempo da IA) e o áudio é atrasado na mesma medida.
 */
class CameraProcessor(ctx: Context) {
    companion object {
        const val BG_NONE = 0
        const val BG_BLUR = 1
        const val BG_REMOVE = 2
        const val PACK_NONE = 0
        const val PACK_BOTTOM = 1 // cor em cima, máscara embaixo
        const val PACK_RIGHT = 2  // cor à esquerda, máscara à direita
        private const val TAG = "CameraProcessor"
        private const val MASK_SLOTS = 4

        private const val VS = """
attribute vec2 aPos;
varying vec2 vUv;
void main() { vUv = aPos; gl_Position = vec4(aPos * 2.0 - 1.0, 0.0, 1.0); }
"""
        private const val FS_CAM = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uM;
void main() { gl_FragColor = texture2D(uTex, (uM * vec4(vUv, 0.0, 1.0)).xy); }
"""
        private const val FS_COPY = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uFlipY;
void main() { gl_FragColor = texture2D(uTex, vec2(vUv.x, mix(vUv.y, 1.0 - vUv.y, uFlipY))); }
"""
        private const val FS_BLUR = """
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
        // Suavização de pele: filtro bilateral só nos tons de pele (preserva olhos, boca, cabelo).
        private const val FS_BEAUTY = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uOff[16];
uniform float uLevel;
uniform float uBright;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  vec3 sum = c;
  float wsum = 1.0;
  for (int i = 0; i < 16; i++) {
    vec3 s = texture2D(uTex, vUv + uOff[i]).rgb;
    vec3 d = s - c;
    float w = max(0.0, 1.0 - dot(d, d) * 28.0);
    sum += s * w;
    wsum += w;
  }
  vec3 sm = sum / wsum;
  float cb = -0.1687 * c.r - 0.3313 * c.g + 0.5 * c.b + 0.5;
  float cr = 0.5 * c.r - 0.4187 * c.g - 0.0813 * c.b + 0.5;
  float skin = (1.0 - smoothstep(0.06, 0.12, abs(cb - 0.40))) * (1.0 - smoothstep(0.06, 0.12, abs(cr - 0.60)));
  vec3 r = mix(c, sm, clamp(uLevel * (0.35 + 0.65 * skin), 0.0, 1.0));
  r = r + uBright * 0.22 * (1.0 - r) * (0.6 + 0.4 * skin);
  gl_FragColor = vec4(r, 1.0);
}
"""
        /*
         * Refinamento (filtro bilateral conjunto): ajusta a máscara da IA às bordas reais da
         * imagem em alta resolução. uT interpola entre as máscaras dos quadros vizinhos.
         */
        private const val FS_REFINE = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uImg;
uniform sampler2D uMaskA;
uniform sampler2D uMaskB;
uniform float uT;
uniform vec2 uMaskTexel;
void main() {
  vec3 c0 = texture2D(uImg, vUv).rgb;
  float sum = 0.0;
  float ws = 0.0;
  for (int y = -2; y <= 2; y++) {
    for (int x = -2; x <= 2; x++) {
      vec2 uv = vUv + vec2(float(x), float(y)) * uMaskTexel;
      vec2 mv = vec2(uv.x, 1.0 - uv.y);
      vec3 c = texture2D(uImg, uv).rgb;
      float m = mix(texture2D(uMaskA, mv).r, texture2D(uMaskB, mv).r, uT);
      vec3 d = c - c0;
      float w = exp(-dot(d, d) * 40.0 - float(x * x + y * y) * 0.22);
      sum += m * w;
      ws += w;
    }
  }
  float m = sum / ws;
  gl_FragColor = vec4(m, m, m, 1.0);
}
"""
        // Reduz e "apaga" a pessoa antes de desfocar (evita halo/silhueta no fundo desfocado).
        private const val FS_MASKDOWN = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform sampler2D uMask;
uniform vec2 uEdge;
void main() {
  vec3 c = texture2D(uTex, vUv).rgb;
  float k = 1.0 - smoothstep(uEdge.x, uEdge.y, texture2D(uMask, vUv).r);
  gl_FragColor = vec4(c * k, k);
}
"""
        // uMode: 0 = imagem; 1 = fundo desfocado; 2 = fundo cor sólida; 3 = só a máscara (transparência)
        private const val FS_COMP = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uFg;
uniform sampler2D uBg;
uniform sampler2D uMask;
uniform float uMode;
uniform float uHasMask;
uniform vec3 uSolid;
uniform vec2 uEdge;
void main() {
  vec4 fg = texture2D(uFg, vUv);
  float m = 1.0;
  if (uHasMask > 0.5) m = smoothstep(uEdge.x, uEdge.y, texture2D(uMask, vUv).r);
  if (uMode < 0.5) gl_FragColor = fg;
  else if (uMode < 1.5) {
    vec4 b = texture2D(uBg, vUv);
    vec3 bg = b.a > 0.03 ? b.rgb / b.a : fg.rgb;
    gl_FragColor = vec4(mix(bg, fg.rgb, m), 1.0);
  }
  else if (uMode < 2.5) gl_FragColor = vec4(mix(uSolid, fg.rgb, m), 1.0);
  else gl_FragColor = vec4(m, m, m, 1.0);
}
"""
    }

    private class Fbo(val w: Int, val h: Int) {
        val tex: Int
        val fb: Int

        init {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            tex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            val f = IntArray(1)
            GLES20.glGenFramebuffers(1, f, 0)
            fb = f[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        fun bind() {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
            GLES20.glViewport(0, 0, w, h)
        }

        fun release() {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fb), 0)
            GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    private val appCtx = ctx.applicationContext
    private val thread = HandlerThread("cam-proc").apply { start() }
    private val gl = Handler(thread.looper)
    private lateinit var egl: EglCore
    private var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var camTex = 0
    private lateinit var camST: SurfaceTexture
    lateinit var cameraSurface: Surface
        private set

    private var pCam = 0
    private var pCopy = 0
    private var pBlur = 0
    private var pBeauty = 0
    private var pComp = 0
    private var pRefine = 0
    private var pMaskDown = 0
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0)
    }

    // ---------- Ajustes ----------
    @Volatile var bgMode = BG_NONE
    @Volatile var beauty = 0f
    @Volatile var bright = 0f
    @Volatile var mirror = false
    /** Suavidade da borda (0 = nítida, 1 = degradê bem suave). */
    @Volatile var edge = 0.4f
    /** Intensidade do desfoque do fundo (0..1). */
    @Volatile var blurAmount = 0.6f
    /** Recorte profissional (RVM) ligado nas configurações. */
    @Volatile var proMatting = true
    /** Atraso atual da imagem (para atrasar o áudio igual). */
    @Volatile var delayNs = 0L
        private set
    /** Hora do último quadro recebido da câmera (para o vigia reabrir se travar). */
    @Volatile var lastCamFrameNs = 0L
        private set
    /** Avisado quando o atraso muda (ms), para sincronizar o áudio no tablet. */
    var onDelay: ((Int) -> Unit)? = null
    private var lastReportedDelayMs = -1
    /** Atraso desejado; o atraso real anda até ele aos poucos (sem pausar a imagem). */
    private var targetDelayNs = 0L

    // ---------- Estado da GPU ----------
    private var outW = 1280
    private var outH = 720
    private val stM = FloatArray(16)
    private val camM = FloatArray(16)
    private val fullM = FloatArray(16)
    private val mirrorM = FloatArray(16)
    private val tmpM = FloatArray(16)
    private var base: Fbo? = null
    private var smooth: Fbo? = null
    private var blurA: Fbo? = null
    private var blurB: Fbo? = null
    private var refined: Fbo? = null
    private var featherA: Fbo? = null
    private var featherB: Fbo? = null
    private var seg: Fbo? = null
    private var mat: Fbo? = null
    private val offsets = FloatArray(32)

    // Fila de quadros (para sincronizar com o recorte)
    private var ring: Array<Fbo> = emptyArray()
    private var ringTs = LongArray(0)
    private var ringIdx = LongArray(0)
    private var frameIdx = 0L
    private var lastOut = -1L

    // Máscaras recentes (cada uma ligada ao número do quadro de onde veio)
    private val maskTex = IntArray(MASK_SLOTS)
    private val maskIdx = LongArray(MASK_SLOTS) { -1L }
    private var maskW = 256
    private var maskH = 256
    private var latencyEma = 0.0
    private var intervalEma = 0.0
    private var lastArrival = 0L

    private var enc: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encPack = PACK_NONE
    private var prev: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prevSurface: Surface? = null
    private var prevW = 0
    private var prevH = 0

    // ---------- IA ----------
    private val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
    )
    private val segExec = Executors.newSingleThreadExecutor()
    @Volatile private var matting: Matting? = null
    @Volatile private var mattingLoading = false
    private var mattingFirstRun = true
    private val useMatting get() = proMatting && matting?.available == true
    @Volatile private var segBusy = false
    private var segBuf: ByteBuffer? = null
    private var segBmp: Bitmap? = null
    private var matBuf: ByteBuffer? = null
    private var matSrc: FloatBuffer? = null
    @Volatile private var released = false

    init {
        runSync {
            egl = EglCore()
            pbuf = egl.pbuffer()
            egl.makeCurrent(pbuf)
            pCam = GlUtil.program(VS, FS_CAM)
            pCopy = GlUtil.program(VS, FS_COPY)
            pBlur = GlUtil.program(VS, FS_BLUR)
            pBeauty = GlUtil.program(VS, FS_BEAUTY)
            pComp = GlUtil.program(VS, FS_COMP)
            pRefine = GlUtil.program(VS, FS_REFINE)
            pMaskDown = GlUtil.program(VS, FS_MASKDOWN)
            camTex = GlUtil.oesTexture()
            camST = SurfaceTexture(camTex)
            camST.setOnFrameAvailableListener({ drawFrame() }, gl)
            cameraSurface = Surface(camST)
            GLES20.glGenTextures(MASK_SLOTS, maskTex, 0)
            for (t in maskTex) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
            Matrix.setIdentityM(mirrorM, 0)
            Matrix.translateM(mirrorM, 0, 0.5f, 0f, 0f); Matrix.scaleM(mirrorM, 0, -1f, 1f, 1f); Matrix.translateM(mirrorM, 0, -0.5f, 0f, 0f)
            allocate()
        }
    }

    private fun runSync(block: () -> Unit) {
        val latch = CountDownLatch(1)
        gl.post {
            try { block() } catch (e: Exception) { Log.e(TAG, "gl", e) }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun allocate() {
        (listOf(base, smooth, blurA, blurB, refined, featherA, featherB, seg, mat) + ring.toList()).forEach { it?.release() }
        base = Fbo(outW, outH)
        smooth = Fbo(outW, outH)
        blurA = Fbo(maxOf(16, outW / 4), maxOf(16, outH / 4))
        blurB = Fbo(maxOf(16, outW / 4), maxOf(16, outH / 4))
        refined = Fbo(maxOf(16, outW / 2), maxOf(16, outH / 2))
        featherA = Fbo(maxOf(16, outW / 2), maxOf(16, outH / 2))
        featherB = Fbo(maxOf(16, outW / 2), maxOf(16, outH / 2))
        // Fila: até ~0,35 s de quadros (menos em 1080p para economizar memória)
        val k = if (outW * outH > 1_000_000) 8 else 11
        ring = Array(k) { Fbo(outW, outH) }
        ringTs = LongArray(k)
        ringIdx = LongArray(k) { -1L }
        // Entrada da IA profissional (RVM) e da rápida (ML Kit)
        val (mw, mh) = if (outW >= outH) 384 to 216 else 216 to 384
        mat = Fbo(mw, mh)
        matBuf = ByteBuffer.allocateDirect(mw * mh * 4).order(ByteOrder.nativeOrder())
        matSrc = ByteBuffer.allocateDirect(mw * mh * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val (sw, sh) = if (outW >= outH) 256 to 144 else 144 to 256
        seg = Fbo(sw, sh)
        segBuf = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder())
        segBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        resetSync()
        segExec.execute { matting?.reset() }
        val scale = minOf(outW, outH) / 720f
        for (i in 0 until 16) {
            val ang = (i % 8) * (Math.PI / 4) + if (i >= 8) Math.PI / 8 else 0.0
            val r = (if (i < 8) 3f else 6.5f) * scale
            offsets[2 * i] = (Math.cos(ang).toFloat() * r) / outW
            offsets[2 * i + 1] = (Math.sin(ang).toFloat() * r) / outH
        }
    }

    private fun resetSync() {
        for (i in maskIdx.indices) maskIdx[i] = -1L
        for (i in ringIdx.indices) ringIdx[i] = -1L
        lastOut = -1L
        latencyEma = 0.0
        intervalEma = 0.0
        lastArrival = 0L
        targetDelayNs = 0L
        setDelay(0L)
    }

    private fun setDelay(ns: Long) {
        delayNs = ns
        val ms = (ns / 1_000_000L).toInt()
        if (abs(ms - lastReportedDelayMs) >= 15 || (ms == 0 && lastReportedDelayMs != 0)) {
            lastReportedDelayMs = ms
            onDelay?.invoke(ms)
        }
    }

    fun configure(capW: Int, capH: Int, sensor: Int, displayRotation: Int, ow: Int, oh: Int) {
        runSync {
            camST.setDefaultBufferSize(capW, capH)
            var cw = if (sensor % 180 == 90) capH.toFloat() else capW.toFloat()
            var ch = if (sensor % 180 == 90) capW.toFloat() else capH.toFloat()
            val rot = (360 - displayRotation * 90) % 360
            if (rot % 180 == 90) { val t = cw; cw = ch; ch = t }
            if (ow != outW || oh != outH) { outW = ow; outH = oh; allocate() }
            val ra = outW.toFloat() / outH
            val ca = cw / ch
            var sx = 1f
            var sy = 1f
            if (ca > ra) sx = ra / ca else sy = ca / ra
            Matrix.setIdentityM(camM, 0)
            Matrix.translateM(camM, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(camM, 0, rot.toFloat(), 0f, 0f, 1f)
            Matrix.scaleM(camM, 0, sx, sy, 1f)
            Matrix.translateM(camM, 0, -0.5f, -0.5f, 0f)
        }
    }

    fun setEncoder(surface: Surface?, pack: Int) {
        runSync {
            if (enc != EGL14.EGL_NO_SURFACE) { egl.makeCurrent(pbuf); egl.destroy(enc); enc = EGL14.EGL_NO_SURFACE }
            encPack = pack
            if (surface != null) enc = egl.window(surface)
        }
    }

    fun setPreview(surface: Surface?, w: Int, h: Int) {
        runSync {
            if (surface !== prevSurface) {
                if (prev != EGL14.EGL_NO_SURFACE) { egl.makeCurrent(pbuf); egl.destroy(prev); prev = EGL14.EGL_NO_SURFACE }
                prevSurface = surface
                if (surface != null && surface.isValid) prev = egl.window(surface)
            }
            prevW = w; prevH = h
        }
    }

    // ---------- Primitivas de desenho ----------

    private fun drawQuad(prog: Int) {
        val a = GLES20.glGetAttribLocation(prog, "aPos")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(a)
    }

    private fun tex(unit: Int, target: Int, id: Int, prog: Int, name: String) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(target, id)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, name), unit)
    }

    private fun copy(src: Int, dst: Fbo, flipY: Boolean) {
        dst.bind()
        GLES20.glUseProgram(pCopy)
        tex(0, GLES20.GL_TEXTURE_2D, src, pCopy, "uTex")
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pCopy, "uFlipY"), if (flipY) 1f else 0f)
        drawQuad(pCopy)
    }

    private fun blur(src: Fbo, dst: Fbo, dx: Float, dy: Float) {
        dst.bind()
        GLES20.glUseProgram(pBlur)
        tex(0, GLES20.GL_TEXTURE_2D, src.tex, pBlur, "uTex")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pBlur, "uDir"), dx / src.w, dy / src.h)
        drawQuad(pBlur)
    }

    /** Faixa de transição da borda. Borda nítida = faixa estreita; suave = faixa larga. */
    private fun edgeRange(): Pair<Float, Float> {
        val e = edge.coerceIn(0f, 1f)
        val half = 0.08f + e * 0.40f
        val center = if (useMatting) 0.5f else 0.47f
        return (center - half).coerceAtLeast(0.01f) to (center + half).coerceAtMost(0.99f)
    }

    private fun composite(fg: Int, mask: Fbo?, mode: Int) {
        GLES20.glUseProgram(pComp)
        tex(0, GLES20.GL_TEXTURE_2D, fg, pComp, "uFg")
        tex(1, GLES20.GL_TEXTURE_2D, blurA?.tex ?: fg, pComp, "uBg")
        tex(2, GLES20.GL_TEXTURE_2D, mask?.tex ?: fg, pComp, "uMask")
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pComp, "uMode"), mode.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pComp, "uHasMask"), if (mask != null) 1f else 0f)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pComp, "uSolid"), 0.12f, 0.13f, 0.16f)
        val (e0, e1) = edgeRange()
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pComp, "uEdge"), e0, e1)
        drawQuad(pComp)
    }

    // ---------- Quadro a quadro ----------

    private fun drawFrame() {
        if (released) return
        try {
            egl.makeCurrent(pbuf)
            camST.updateTexImage()
            camST.getTransformMatrix(stM)
            val b = base ?: return
            val now = System.nanoTime()
            lastCamFrameNs = now

            // 1) câmera -> imagem em pé, na orientação e proporção de saída
            b.bind()
            GLES20.glUseProgram(pCam)
            Matrix.multiplyMM(fullM, 0, stM, 0, camM, 0)
            if (mirror) {
                Matrix.multiplyMM(tmpM, 0, fullM, 0, mirrorM, 0)
                System.arraycopy(tmpM, 0, fullM, 0, 16)
            }
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pCam, "uM"), 1, false, fullM, 0)
            tex(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex, pCam, "uTex")
            drawQuad(pCam)

            // 2) suavizar pele / iluminar
            var fg = b
            if (beauty > 0.01f || bright > 0.01f) {
                val s = smooth!!
                s.bind()
                GLES20.glUseProgram(pBeauty)
                tex(0, GLES20.GL_TEXTURE_2D, b.tex, pBeauty, "uTex")
                GLES20.glUniform2fv(GLES20.glGetUniformLocation(pBeauty, "uOff"), 16, offsets, 0)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBeauty, "uLevel"), beauty)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBeauty, "uBright"), bright)
                drawQuad(pBeauty)
                fg = s
            }

            val mode = bgMode
            if (mode == BG_NONE) {
                if (delayNs != 0L || lastOut >= 0) resetSync()
                output(fg.tex, null, BG_NONE, now)
                return
            }

            // 3) guarda o quadro na fila e pede o recorte dele
            val k = ring.size
            val idx = frameIdx++
            val slot = (idx % k).toInt()
            copy(fg.tex, ring[slot], false)
            ringTs[slot] = now
            ringIdx[slot] = idx
            requestSegmentation(ring[slot], idx, now)

            // Atraso anda no máximo 1,5 ms por quadro (imperceptível) até a meta
            val diff = targetDelayNs - delayNs
            if (delayNs != 0L && abs(diff) > 2_000_000L) setDelay(delayNs + diff.coerceIn(-1_500_000L, 1_500_000L))

            // 4) escolhe o quadro a enviar: o mais novo que já passou do atraso
            val target = now - delayNs
            var best = -1
            for (i in 0 until k) {
                val ii = ringIdx[i]
                if (ii > lastOut && ringTs[i] <= target && (best < 0 || ii > ringIdx[best])) best = i
            }
            if (best < 0) return
            val j = ringIdx[best]
            lastOut = j
            val frame = ring[best]

            // 5) máscara do mesmo quadro (interpolada entre os vizinhos)
            val mask = maskFor(frame, j)

            // 6) fundo desfocado sem halo
            if (mode == BG_BLUR) {
                val a = blurA!!
                val bb = blurB!!
                if (mask != null) {
                    a.bind()
                    GLES20.glUseProgram(pMaskDown)
                    tex(0, GLES20.GL_TEXTURE_2D, frame.tex, pMaskDown, "uTex")
                    tex(1, GLES20.GL_TEXTURE_2D, mask.tex, pMaskDown, "uMask")
                    val (e0, e1) = edgeRange()
                    GLES20.glUniform2f(GLES20.glGetUniformLocation(pMaskDown, "uEdge"), e0, e1)
                    drawQuad(pMaskDown)
                } else {
                    copy(frame.tex, a, false)
                }
                val s = 0.5f + blurAmount.coerceIn(0f, 1f) * 1.6f
                blur(a, bb, 1f * s, 0f); blur(bb, a, 0f, 1f * s)
                blur(a, bb, 2.5f * s, 0f); blur(bb, a, 0f, 2.5f * s)
                blur(a, bb, 4.5f * s, 0f); blur(bb, a, 0f, 4.5f * s)
                blur(a, bb, 7f * s, 0f); blur(bb, a, 0f, 7f * s)
            }
            output(frame.tex, mask, mode, ringTs[best] + delayNs)
        } catch (e: Exception) {
            Log.e(TAG, "frame", e)
        }
    }

    /** Monta a máscara do quadro j: mistura as máscaras dos quadros vizinhos, refina e suaviza a borda. */
    private fun maskFor(frame: Fbo, j: Long): Fbo? {
        var a = -1
        var b = -1
        for (i in 0 until MASK_SLOTS) {
            val mi = maskIdx[i]
            if (mi < 0) continue
            if (mi <= j && (a < 0 || mi > maskIdx[a])) a = i
            if (mi >= j && (b < 0 || mi < maskIdx[b])) b = i
        }
        if (a < 0 && b < 0) return null
        if (a < 0) a = b
        if (b < 0) b = a
        val t = if (maskIdx[b] > maskIdx[a]) ((j - maskIdx[a]).toFloat() / (maskIdx[b] - maskIdx[a])) else 0f

        val r = refined!!
        r.bind()
        GLES20.glUseProgram(pRefine)
        tex(0, GLES20.GL_TEXTURE_2D, frame.tex, pRefine, "uImg")
        tex(1, GLES20.GL_TEXTURE_2D, maskTex[a], pRefine, "uMaskA")
        tex(2, GLES20.GL_TEXTURE_2D, maskTex[b], pRefine, "uMaskB")
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pRefine, "uT"), t.coerceIn(0f, 1f))
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pRefine, "uMaskTexel"), 1f / maskW, 1f / maskH)
        drawQuad(pRefine)

        // Degradê da borda: quanto maior a suavidade, mais largo o desfoque da máscara.
        val radius = edge.coerceIn(0f, 1f) * 3.5f
        if (radius < 0.3f) return r
        val fa = featherA!!
        val fb = featherB!!
        blur(r, fb, radius, 0f)
        blur(fb, fa, 0f, radius)
        return fa
    }

    /** Envia ao codificador (vídeo para o estúdio) e à prévia do celular. */
    private var lastPts = 0L

    /** ptsNs: horário do quadro (captura + atraso fixo) — o tablet usa para exibir no ritmo certo. */
    private fun output(fg: Int, mask: Fbo?, mode: Int, ptsNs: Long) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (enc != EGL14.EGL_NO_SURFACE) {
            egl.makeCurrent(enc)
            when (encPack) {
                PACK_BOTTOM -> {
                    GLES20.glViewport(0, outH, outW, outH); composite(fg, mask, 0)
                    GLES20.glViewport(0, 0, outW, outH); composite(fg, mask, 3)
                }
                PACK_RIGHT -> {
                    GLES20.glViewport(0, 0, outW, outH); composite(fg, mask, 0)
                    GLES20.glViewport(outW, 0, outW, outH); composite(fg, mask, 3)
                }
                else -> {
                    GLES20.glViewport(0, 0, outW, outH)
                    composite(fg, mask, if (mode == BG_BLUR) 1 else 0)
                }
            }
            val pts = if (ptsNs > lastPts) ptsNs else lastPts + 1_000_000L
            lastPts = pts
            egl.setTime(enc, pts)
            egl.swap(enc)
        }
        if (prev != EGL14.EGL_NO_SURFACE && prevW > 0 && prevH > 0) {
            egl.makeCurrent(prev)
            GLES20.glViewport(0, 0, prevW, prevH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            var vw = prevW
            var vh = prevW * outH / outW
            if (vh > prevH) { vh = prevH; vw = prevH * outW / outH }
            GLES20.glViewport((prevW - vw) / 2, (prevH - vh) / 2, vw, vh)
            composite(fg, mask, mode)
            egl.swap(prev)
        }
        egl.makeCurrent(pbuf)
    }

    // ---------- IA (thread separada) ----------

    private fun ensureMatting() {
        if (!proMatting || matting != null || mattingLoading) return
        if (!Matting.allowed(appCtx)) { proMatting = false; return }
        mattingLoading = true
        segExec.execute {
            try {
                Matting.mark(appCtx, "loading")
                matting = Matting(appCtx)
            } catch (_: Throwable) {
            } finally {
                Matting.mark(appCtx, null)
                mattingLoading = false
            }
        }
    }

    /** Recebe uma máscara pronta (linhas de cima para baixo) do quadro idx. */
    private fun uploadMask(bytes: ByteBuffer, w: Int, h: Int, idx: Long, requestedAt: Long) {
        gl.post {
            try {
                if (!released && bgMode != BG_NONE) {
                    // usa o espaço da máscara mais antiga
                    var slot = 0
                    for (i in 1 until MASK_SLOTS) if (maskIdx[i] < maskIdx[slot]) slot = i
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex[slot])
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes)
                    maskIdx[slot] = idx
                    maskW = w; maskH = h
                    // Atraso adaptativo: tempo da IA + intervalo entre máscaras (+ folga)
                    val now = System.nanoTime()
                    val lat = (now - requestedAt).toDouble()
                    latencyEma = if (latencyEma == 0.0) lat else latencyEma * 0.85 + lat * 0.15
                    if (lastArrival != 0L) {
                        val iv = (now - lastArrival).toDouble()
                        intervalEma = if (intervalEma == 0.0) iv else intervalEma * 0.85 + iv * 0.15
                    }
                    lastArrival = now
                    val maxDelay = (ring.size - 2) * 33_000_000L
                    val target = (latencyEma + intervalEma * 0.6 + 10_000_000.0).toLong().coerceIn(0L, maxDelay)
                    // Só muda a meta se a diferença for relevante (evita oscilar)
                    if (delayNs == 0L) { targetDelayNs = target; setDelay(target) }
                    else if (abs(target - targetDelayNs) > 12_000_000L) targetDelayNs = target
                }
            } catch (e: Exception) {
                Log.e(TAG, "mask", e)
            }
            segBusy = false
        }
    }

    private fun requestSegmentation(frame: Fbo, idx: Long, now: Long) {
        if (segBusy) return
        ensureMatting()
        if (useMatting) requestMatting(frame, idx, now) else requestMlKit(frame, idx, now)
    }

    /** Recorte profissional (RVM). */
    private fun requestMatting(frame: Fbo, idx: Long, now: Long) {
        val m = mat ?: return
        val buf = matBuf ?: return
        val src = matSrc ?: return
        copy(frame.tex, m, true)
        buf.rewind()
        GLES20.glReadPixels(0, 0, m.w, m.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        segBusy = true
        val w = m.w
        val h = m.h
        segExec.execute {
            try {
                val n = w * h
                for (i in 0 until n) {
                    src.put(i, (buf.get(i * 4).toInt() and 0xff) / 255f)
                    src.put(n + i, (buf.get(i * 4 + 1).toInt() and 0xff) / 255f)
                    src.put(2 * n + i, (buf.get(i * 4 + 2).toInt() and 0xff) / 255f)
                }
                val first = mattingFirstRun
                if (first) Matting.mark(appCtx, "running")
                val alpha = matting?.run(src, w, h, 0.5f)
                if (first) { Matting.mark(appCtx, null); Matting.markXnn(appCtx, false); mattingFirstRun = false }
                if (alpha == null) { segBusy = false; return@execute }
                val bytes = ByteBuffer.allocateDirect(n)
                for (i in 0 until n) bytes.put(i, (alpha[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                uploadMask(bytes, w, h, idx, now)
            } catch (_: Throwable) {
                segBusy = false
            }
        }
    }

    /** Recorte rápido (ML Kit). */
    private fun requestMlKit(frame: Fbo, idx: Long, now: Long) {
        val s = seg ?: return
        val buf = segBuf ?: return
        val bmp = segBmp ?: return
        copy(frame.tex, s, true)
        buf.rewind()
        GLES20.glReadPixels(0, 0, s.w, s.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        segBusy = true
        try {
            segmenter.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener(segExec) { mask ->
                    try {
                        val mb = mask.buffer
                        mb.rewind()
                        val n = mask.width * mask.height
                        val bytes = ByteBuffer.allocateDirect(n)
                        val fb = mb.order(ByteOrder.nativeOrder()).asFloatBuffer()
                        for (i in 0 until n) bytes.put(i, (fb.get(i).coerceIn(0f, 1f) * 255f).toInt().toByte())
                        uploadMask(bytes, mask.width, mask.height, idx, now)
                    } catch (_: Throwable) {
                        segBusy = false
                    }
                }
                .addOnFailureListener(segExec) { segBusy = false }
        } catch (_: Throwable) {
            segBusy = false
        }
    }

    fun release() {
        released = true
        runSync {
            (listOf(base, smooth, blurA, blurB, refined, featherA, featherB, seg, mat) + ring.toList()).forEach { it?.release() }
            GLES20.glDeleteTextures(MASK_SLOTS, maskTex, 0)
            if (enc != EGL14.EGL_NO_SURFACE) egl.destroy(enc)
            if (prev != EGL14.EGL_NO_SURFACE) egl.destroy(prev)
            try { cameraSurface.release() } catch (_: Exception) {}
            try { camST.release() } catch (_: Exception) {}
            egl.destroy(pbuf)
            egl.release()
        }
        try { segmenter.close() } catch (_: Exception) {}
        segExec.execute { matting?.close() }
        segExec.shutdown()
        thread.quitSafely()
    }
}
