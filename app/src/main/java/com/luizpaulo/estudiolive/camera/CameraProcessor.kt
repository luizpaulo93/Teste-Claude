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

/**
 * Processa a câmera do celular na GPU:
 *  - gira/corta para horizontal ou vertical
 *  - suaviza a pele e ilumina
 *  - recorta a pessoa com IA (ML Kit) para desfocar ou remover o fundo
 *  - ao remover o fundo, envia a transparência junto (metade da imagem = cor, outra metade = máscara)
 */
class CameraProcessor(ctx: Context) {
    companion object {
        const val BG_NONE = 0
        const val BG_BLUR = 1
        const val BG_REMOVE = 2
        const val PACK_NONE = 0
        const val PACK_BOTTOM = 1 // cor em cima, máscara embaixo
        const val PACK_RIGHT = 2  // cor à esquerda, máscara à direita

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
        // Suavização de pele: média ponderada por semelhança de cor (filtro "bilateral"),
        // aplicada só nos tons de pele, preservando contornos (olhos, boca, cabelo).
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
         * Refinamento da máscara (filtro bilateral conjunto, como no Google Meet):
         * a máscara da IA (baixa resolução) é ajustada às bordas reais da imagem em alta
         * resolução — fios de cabelo e contornos são respeitados — e suavizada no tempo.
         */
        private const val FS_REFINE = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uImg;
uniform sampler2D uMask;
uniform sampler2D uPrev;
uniform vec2 uMaskTexel;
uniform float uBlend;
void main() {
  vec3 c0 = texture2D(uImg, vUv).rgb;
  float sum = 0.0;
  float ws = 0.0;
  for (int y = -2; y <= 2; y++) {
    for (int x = -2; x <= 2; x++) {
      vec2 uv = vUv + vec2(float(x), float(y)) * uMaskTexel;
      vec3 c = texture2D(uImg, uv).rgb;
      float m = texture2D(uMask, vec2(uv.x, 1.0 - uv.y)).r;
      vec3 d = c - c0;
      float w = exp(-dot(d, d) * 40.0 - float(x * x + y * y) * 0.22);
      sum += m * w;
      ws += w;
    }
  }
  float m = sum / ws;
  float p = texture2D(uPrev, vUv).r;
  m = mix(p, m, uBlend);
  gl_FragColor = vec4(m, m, m, 1.0);
}
"""
        // Reduz e "apaga" a pessoa antes de desfocar (evita o halo/silhueta no fundo desfocado).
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

    // Ajustes (podem mudar a qualquer momento)
    @Volatile var bgMode = BG_NONE
    @Volatile var beauty = 0f
    @Volatile var bright = 0f
    @Volatile var mirror = false
    /** Suavidade da borda do recorte (0 = nítida, 1 = bem suave). */
    @Volatile var edge = 0.4f
    /** Intensidade do desfoque do fundo (0..1). */
    @Volatile var blurAmount = 0.6f

    private var outW = 1280
    private var outH = 720
    private val stM = FloatArray(16)
    private val camM = FloatArray(16)
    private val fullM = FloatArray(16)
    private var base: Fbo? = null
    private var smooth: Fbo? = null
    private var blurA: Fbo? = null
    private var blurB: Fbo? = null
    private var seg: Fbo? = null
    private var maskTex = 0
    private var hasMask = false
    private var maskW = 256
    private var maskH = 256
    private var refA: Fbo? = null
    private var refB: Fbo? = null
    private var refFirst = true
    private val offsets = FloatArray(32)

    private var enc: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encPack = PACK_NONE
    private var prev: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prevSurface: Surface? = null
    private var prevW = 0
    private var prevH = 0

    private val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
    )
    private val segExec = Executors.newSingleThreadExecutor()
    @Volatile private var matting: Matting? = null
    private var mat: Fbo? = null
    private var matBuf: ByteBuffer? = null
    private var matSrc: FloatBuffer? = null
    @Volatile private var mattingLoading = false
    private var mattingFirstRun = true
    private val appCtx = ctx.applicationContext
    /** Recorte profissional (RVM) ligado nas configurações. */
    @Volatile var proMatting = true
    private val useMatting get() = proMatting && matting?.available == true

    /** Carrega o RVM só quando o fundo é desfocado/removido (e se não travou antes). */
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
    @Volatile private var segBusy = false
    private var segBuf: ByteBuffer? = null
    private var segBmp: Bitmap? = null
    private var frameCount = 0L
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
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            maskTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            allocate()
        }
    }

    private fun runSync(block: () -> Unit) {
        val latch = CountDownLatch(1)
        gl.post {
            try { block() } catch (e: Exception) { android.util.Log.e("CameraProcessor", "gl", e) }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun allocate() {
        listOf(base, smooth, blurA, blurB, seg, refA, refB).forEach { it?.release() }
        refA = Fbo(maxOf(16, outW / 2), maxOf(16, outH / 2))
        refB = Fbo(maxOf(16, outW / 2), maxOf(16, outH / 2))
        refFirst = true
        base = Fbo(outW, outH)
        smooth = Fbo(outW, outH)
        blurA = Fbo(maxOf(16, outW / 4), maxOf(16, outH / 4))
        blurB = Fbo(maxOf(16, outW / 4), maxOf(16, outH / 4))
        mat?.release()
        val (mw, mh) = if (outW >= outH) 512 to 288 else 288 to 512
        mat = Fbo(mw, mh)
        matBuf = ByteBuffer.allocateDirect(mw * mh * 4).order(ByteOrder.nativeOrder())
        matSrc = ByteBuffer.allocateDirect(mw * mh * 3 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        segExec.execute { matting?.reset() }
        val (sw, sh) = if (outW >= outH) 256 to 144 else 144 to 256
        seg = Fbo(sw, sh)
        segBuf = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder())
        segBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        hasMask = false
        // Amostras da suavização: dois anéis (raio ~3 e ~6 px em 720p).
        val scale = minOf(outW, outH) / 720f
        for (i in 0 until 16) {
            val ang = (i % 8) * (Math.PI / 4) + if (i >= 8) Math.PI / 8 else 0.0
            val r = (if (i < 8) 3f else 6.5f) * scale
            offsets[2 * i] = (Math.cos(ang).toFloat() * r) / outW
            offsets[2 * i + 1] = (Math.sin(ang).toFloat() * r) / outH
        }
    }

    /**
     * Configura a câmera: tamanho capturado, orientação do sensor, rotação da tela e tamanho de saída.
     * A imagem da câmera chega "em pé" na orientação natural do aparelho; giramos conforme a tela.
     */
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

    // ---------- Desenho ----------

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

    private fun edgeRange(): Pair<Float, Float> {
        val soft = 0.04f + edge.coerceIn(0f, 1f) * 0.30f
        val center = if (useMatting) 0.5f else 0.46f
        return (center - soft).coerceAtLeast(0.01f) to (center + soft).coerceAtMost(0.99f)
    }

    private fun composite(fg: Int, mode: Int) {
        GLES20.glUseProgram(pComp)
        tex(0, GLES20.GL_TEXTURE_2D, fg, pComp, "uFg")
        tex(1, GLES20.GL_TEXTURE_2D, blurA?.tex ?: fg, pComp, "uBg")
        tex(2, GLES20.GL_TEXTURE_2D, refined()?.tex ?: maskTex, pComp, "uMask")
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pComp, "uMode"), mode.toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pComp, "uHasMask"), if (hasMask) 1f else 0f)
        val (e0, e1) = edgeRange()
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pComp, "uEdge"), e0, e1)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pComp, "uSolid"), 0.12f, 0.13f, 0.16f)
        drawQuad(pComp)
    }

    /** Última máscara refinada (alterna entre refA e refB). */
    private var refIsA = true
    private fun refined(): Fbo? = if (!hasMask) null else if (refIsA) refA else refB

    private fun refine(fg: Fbo) {
        val dst = (if (refIsA) refB else refA) ?: return
        val prev = (if (refIsA) refA else refB) ?: return
        dst.bind()
        GLES20.glUseProgram(pRefine)
        tex(0, GLES20.GL_TEXTURE_2D, fg.tex, pRefine, "uImg")
        tex(1, GLES20.GL_TEXTURE_2D, maskTex, pRefine, "uMask")
        tex(2, GLES20.GL_TEXTURE_2D, prev.tex, pRefine, "uPrev")
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pRefine, "uMaskTexel"), 1f / maskW, 1f / maskH)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pRefine, "uBlend"), if (refFirst) 1f else if (useMatting) 0.85f else 0.6f)
        drawQuad(pRefine)
        refFirst = false
        refIsA = !refIsA
    }

    private fun drawFrame() {
        if (released) return
        try {
            egl.makeCurrent(pbuf)
            camST.updateTexImage()
            camST.getTransformMatrix(stM)
            val b = base ?: return
            frameCount++

            // 1) câmera -> imagem em pé, na orientação e proporção de saída
            b.bind()
            GLES20.glUseProgram(pCam)
            Matrix.multiplyMM(fullM, 0, stM, 0, camM, 0)
            if (mirror) {
                val m = FloatArray(16)
                Matrix.setIdentityM(m, 0)
                Matrix.translateM(m, 0, 0.5f, 0f, 0f); Matrix.scaleM(m, 0, -1f, 1f, 1f); Matrix.translateM(m, 0, -0.5f, 0f, 0f)
                val t = FloatArray(16)
                Matrix.multiplyMM(t, 0, fullM, 0, m, 0)
                System.arraycopy(t, 0, fullM, 0, 16)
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

            // 3) recorte da pessoa (IA) e fundo desfocado
            val mode = bgMode
            if (mode == BG_NONE && hasMask) { hasMask = false; refFirst = true }
            if (mode != BG_NONE) {
                requestSegmentation(fg)
                if (hasMask) refine(fg)
                if (mode == BG_BLUR) {
                    val a = blurA!!
                    val bb = blurB!!
                    val ref = refined()
                    if (ref != null) {
                        a.bind()
                        GLES20.glUseProgram(pMaskDown)
                        tex(0, GLES20.GL_TEXTURE_2D, fg.tex, pMaskDown, "uTex")
                        tex(1, GLES20.GL_TEXTURE_2D, ref.tex, pMaskDown, "uMask")
                        val (e0, e1) = edgeRange()
                        GLES20.glUniform2f(GLES20.glGetUniformLocation(pMaskDown, "uEdge"), e0, e1)
                        drawQuad(pMaskDown)
                    } else {
                        copy(fg.tex, a, false)
                    }
                    val k = 0.5f + blurAmount.coerceIn(0f, 1f) * 1.6f
                    blur(a, bb, 1f * k, 0f); blur(bb, a, 0f, 1f * k)
                    blur(a, bb, 2.5f * k, 0f); blur(bb, a, 0f, 2.5f * k)
                    blur(a, bb, 4.5f * k, 0f); blur(bb, a, 0f, 4.5f * k)
                    blur(a, bb, 7f * k, 0f); blur(bb, a, 0f, 7f * k)
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            // 4) saída para o codificador (vídeo enviado ao estúdio)
            if (enc != EGL14.EGL_NO_SURFACE) {
                egl.makeCurrent(enc)
                when (encPack) {
                    PACK_BOTTOM -> {
                        GLES20.glViewport(0, outH, outW, outH); composite(fg.tex, 0)
                        GLES20.glViewport(0, 0, outW, outH); composite(fg.tex, 3)
                    }
                    PACK_RIGHT -> {
                        GLES20.glViewport(0, 0, outW, outH); composite(fg.tex, 0)
                        GLES20.glViewport(outW, 0, outW, outH); composite(fg.tex, 3)
                    }
                    else -> {
                        GLES20.glViewport(0, 0, outW, outH)
                        composite(fg.tex, if (mode == BG_BLUR) 1 else 0)
                    }
                }
                egl.setTime(enc, System.nanoTime())
                egl.swap(enc)
            }

            // 5) prévia na tela do celular
            if (prev != EGL14.EGL_NO_SURFACE && prevW > 0 && prevH > 0) {
                egl.makeCurrent(prev)
                GLES20.glViewport(0, 0, prevW, prevH)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                var vw = prevW
                var vh = prevW * outH / outW
                if (vh > prevH) { vh = prevH; vw = prevH * outW / outH }
                GLES20.glViewport((prevW - vw) / 2, (prevH - vh) / 2, vw, vh)
                composite(fg.tex, mode)
                egl.swap(prev)
            }
        } catch (e: Exception) {
            android.util.Log.e("CameraProcessor", "frame", e)
        }
    }

    private fun uploadMask(bytes: ByteBuffer, w: Int, h: Int) {
        gl.post {
            if (!released) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes)
                maskW = w; maskH = h
                hasMask = true
            }
            segBusy = false
        }
    }

    /** Recorte com o RVM: lê a imagem, roda a rede numa thread separada e envia a transparência para a GPU. */
    private fun requestMatting(fg: Fbo) {
        val m = mat ?: return
        val buf = matBuf ?: return
        val src = matSrc ?: return
        copy(fg.tex, m, true)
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
            if (mattingFirstRun) Matting.mark(appCtx, "running")
            val alpha = try { matting?.run(src, w, h, 0.5f) } catch (_: Throwable) { null }
            if (mattingFirstRun) { Matting.mark(appCtx, null); mattingFirstRun = false }
            if (alpha == null) { segBusy = false; return@execute }
            val bytes = ByteBuffer.allocateDirect(n)
            for (i in 0 until n) bytes.put(i, (alpha[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
            uploadMask(bytes, w, h)
          } catch (_: Throwable) {
            segBusy = false
          }
        }
    }

    private fun requestSegmentation(fg: Fbo) {
        if (segBusy) return
        ensureMatting()
        if (useMatting) { requestMatting(fg); return }
        val s = seg ?: return
        val buf = segBuf ?: return
        val bmp = segBmp ?: return
        copy(fg.tex, s, true)
        buf.rewind()
        GLES20.glReadPixels(0, 0, s.w, s.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        segBusy = true
        segmenter.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener(segExec) { mask ->
                val mb = mask.buffer
                mb.rewind()
                val n = mask.width * mask.height
                val bytes = ByteBuffer.allocateDirect(n)
                val fb = mb.order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until n) bytes.put((fb.get(i).coerceIn(0f, 1f) * 255f).toInt().toByte())
                bytes.rewind()
                val w = mask.width
                val h = mask.height
                gl.post {
                    if (!released) {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
                        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, bytes)
                        maskW = w; maskH = h
                        hasMask = true
                    }
                    segBusy = false
                }
            }
            .addOnFailureListener(segExec) { segBusy = false }
    }

    fun release() {
        released = true
        runSync {
            listOf(base, smooth, blurA, blurB, seg, refA, refB, mat).forEach { it?.release() }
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
