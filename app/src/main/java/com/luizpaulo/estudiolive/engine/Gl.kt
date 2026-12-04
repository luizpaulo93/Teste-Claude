package com.luizpaulo.estudiolive.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EglCore {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext

    init {
        val v = IntArray(2)
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw RuntimeException("eglInitialize falhou")
        config = choose(8) ?: choose(0) ?: throw RuntimeException("Sem configuração EGL")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
    }

    private fun choose(alpha: Int): EGLConfig? {
        val attr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, alpha,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        return if (EGL14.eglChooseConfig(display, attr, 0, cfgs, 0, 1, n, 0) && n[0] > 0) cfgs[0] else null
    }

    fun window(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)

    fun pbuffer(): EGLSurface = EGL14.eglCreatePbufferSurface(
        display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
    )

    fun makeCurrent(s: EGLSurface) = EGL14.eglMakeCurrent(display, s, s, context)
    fun swap(s: EGLSurface) = EGL14.eglSwapBuffers(display, s)
    fun setTime(s: EGLSurface, ns: Long) = EGLExt.eglPresentationTimeANDROID(display, s, ns)
    fun destroy(s: EGLSurface) {
        if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, s)
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }
}

object GlUtil {
    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("Shader: $log")
        }
        return s
    }

    fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun params(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun oesTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        params(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        return t[0]
    }

    fun texture(bmp: Bitmap): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        params(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return t[0]
    }

    fun delete(tex: Int) {
        if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
    }
}

class Renderer {
    private class Prog(fs: String) {
        val id = GlUtil.program(VS, fs)
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val uRect = GLES20.glGetUniformLocation(id, "uRect")
        val uLayerM = GLES20.glGetUniformLocation(id, "uLayerM")
        val uST = GLES20.glGetUniformLocation(id, "uST")
        val uPack = GLES20.glGetUniformLocation(id, "uPack")
        val uRound = GLES20.glGetUniformLocation(id, "uRound")
        val uKey = GLES20.glGetUniformLocation(id, "uKey")
        val uSpill = GLES20.glGetUniformLocation(id, "uSpill")
        val uTint = GLES20.glGetUniformLocation(id, "uTint")
        val uTex = GLES20.glGetUniformLocation(id, "uTex")
        val uAA = GLES20.glGetUniformLocation(id, "uAA")
    }

    private val oes = Prog(FS_OES)
    private val tex2d = Prog(FS_2D)
    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0)
    }
    private val white = GlUtil.texture(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) })
    private val ident = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    fun draw(isOes: Boolean, tex: Int, x: Float, y: Float, w: Float, h: Float, texM: FloatArray, r: Float, g: Float, b: Float, a: Float) =
        draw(isOes, tex, x, y, w, h, ident, texM, 0, r, g, b, a)

    /** layerM: giro/corte/espelho da camada; stM: matriz da textura; pack: transparência empacotada (câmera sem fundo). */
    fun draw(isOes: Boolean, tex: Int, x: Float, y: Float, w: Float, h: Float, layerM: FloatArray, stM: FloatArray, pack: Int, r: Float, g: Float, b: Float, a: Float,
             roundX: Float = 0f, roundY: Float = 0f, key: FloatArray? = null, aaX: Float = 0f, aaY: Float = 0f, aaTaps: Int = 0) {
        val p = if (isOes) oes else tex2d
        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (isOes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(p.uTex, 0)
        GLES20.glUniform4f(p.uRect, x, y, w, h)
        GLES20.glUniformMatrix4fv(p.uLayerM, 1, false, layerM, 0)
        GLES20.glUniformMatrix4fv(p.uST, 1, false, stM, 0)
        GLES20.glUniform1f(p.uPack, pack.toFloat())
        GLES20.glUniform3f(p.uRound, roundX.coerceAtMost(0.5f), roundY.coerceAtMost(0.5f), if (roundX > 0f && roundY > 0f) 1f else 0f)
        if (key != null) {
            GLES20.glUniform4f(p.uKey, key[0], key[1], key[2], key[3])
            GLES20.glUniform1f(p.uSpill, key[4])
        } else {
            GLES20.glUniform4f(p.uKey, 0f, 0f, 0f, -1f)
            GLES20.glUniform1f(p.uSpill, 0f)
        }
        GLES20.glUniform4f(p.uTint, r, g, b, a)
        if (p.uAA >= 0) GLES20.glUniform3f(p.uAA, aaX, aaY, aaTaps.toFloat())
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p.aPos)
    }

    fun solid(x: Float, y: Float, w: Float, h: Float, r: Float, g: Float, b: Float, a: Float) =
        draw(false, white, x, y, w, h, ident, r * a, g * a, b * a, a)

    companion object {
        const val VS = """
attribute vec2 aPos;
uniform vec4 uRect;
varying vec2 vUv;
void main() {
  gl_Position = vec4(2.0 * (uRect.x + aPos.x * uRect.z) - 1.0, 1.0 - 2.0 * (uRect.y + (1.0 - aPos.y) * uRect.w), 0.0, 1.0);
  vUv = aPos;
}
"""
        const val FS_OES = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uLayerM;
uniform mat4 uST;
uniform float uPack;
uniform vec4 uTint;
uniform vec3 uRound;
float roundMask() {
  if (uRound.z < 0.5) return 1.0;
  vec2 d = max(abs(vUv - 0.5) - (0.5 - uRound.xy), 0.0) / uRound.xy;
  return 1.0 - smoothstep(0.88, 1.0, length(d));
}
uniform vec4 uKey;      // xy = cor-chave em CbCr, z = sensibilidade, w = suavidade (w < 0: desligado)
uniform float uSpill;
vec4 chromaKey(vec4 c) {
  if (uKey.w < 0.0) return c;
  vec3 rgb = c.a > 0.001 ? c.rgb / c.a : c.rgb;
  vec2 cc = vec2(-0.1687 * rgb.r - 0.3313 * rgb.g + 0.5 * rgb.b, 0.5 * rgb.r - 0.4187 * rgb.g - 0.0813 * rgb.b);
  float d = distance(cc, uKey.xy);
  float a = smoothstep(uKey.z, uKey.z + uKey.w, d);
  // tira o "reflexo" da cor-chave nas bordas (cabelo, contornos)
  float near = 1.0 - smoothstep(uKey.z, uKey.z + uKey.w + 0.18, d);
  float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
  rgb = mix(rgb, vec3(luma), near * uSpill);
  return vec4(rgb * a * c.a, a * c.a);
}
uniform vec3 uAA;         // imagem reduzida (ex.: tela 2560 px → vídeo 1920 px): xy = passo entre amostras, z = amostras por eixo (2..4)
vec4 tap(vec2 uv) { return texture2D(uTex, (uST * vec4((uLayerM * vec4(uv, 0.0, 1.0)).xy, 0.0, 1.0)).xy); }
void main() {
  vec2 c = (uLayerM * vec4(vUv, 0.0, 1.0)).xy;
  if (uPack < 0.5) {
    vec4 t;
    if (uAA.z > 1.5) {
      // Redução de qualidade (filtro de caixa): k×k amostras espalhadas pela área de cada pixel do vídeo
      vec4 acc = vec4(0.0);
      float n = 0.0;
      for (int i = 0; i < 4; i++) {
        if (float(i) >= uAA.z) break;
        for (int j = 0; j < 4; j++) {
          if (float(j) >= uAA.z) break;
          vec2 o = (vec2(float(i), float(j)) - (uAA.z - 1.0) * 0.5) * uAA.xy;
          acc += tap(vUv + o);
          n += 1.0;
        }
      }
      t = acc / n;
    } else {
      t = texture2D(uTex, (uST * vec4(c, 0.0, 1.0)).xy);
    }
    gl_FragColor = chromaKey(t) * uTint * roundMask();
    return;
  }
  c = clamp(c, 0.003, 0.997);
  vec2 cu; vec2 au;
  if (uPack < 1.5) { cu = vec2(c.x, 0.5 + 0.5 * c.y); au = vec2(c.x, 0.5 * c.y); }
  else { cu = vec2(0.5 * c.x, c.y); au = vec2(0.5 + 0.5 * c.x, c.y); }
  vec3 col = texture2D(uTex, (uST * vec4(cu, 0.0, 1.0)).xy).rgb;
  float a = texture2D(uTex, (uST * vec4(au, 0.0, 1.0)).xy).r;
  a = clamp((a - 0.06) / 0.88, 0.0, 1.0);
  gl_FragColor = vec4(col * a, a) * uTint * roundMask();
}
"""
        const val FS_2D = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform mat4 uLayerM;
uniform mat4 uST;
uniform float uPack;
uniform vec4 uTint;
uniform vec3 uRound;
float roundMask() {
  if (uRound.z < 0.5) return 1.0;
  vec2 d = max(abs(vUv - 0.5) - (0.5 - uRound.xy), 0.0) / uRound.xy;
  return 1.0 - smoothstep(0.88, 1.0, length(d));
}
uniform vec4 uKey;      // xy = cor-chave em CbCr, z = sensibilidade, w = suavidade (w < 0: desligado)
uniform float uSpill;
vec4 chromaKey(vec4 c) {
  if (uKey.w < 0.0) return c;
  vec3 rgb = c.a > 0.001 ? c.rgb / c.a : c.rgb;
  vec2 cc = vec2(-0.1687 * rgb.r - 0.3313 * rgb.g + 0.5 * rgb.b, 0.5 * rgb.r - 0.4187 * rgb.g - 0.0813 * rgb.b);
  float d = distance(cc, uKey.xy);
  float a = smoothstep(uKey.z, uKey.z + uKey.w, d);
  // tira o "reflexo" da cor-chave nas bordas (cabelo, contornos)
  float near = 1.0 - smoothstep(uKey.z, uKey.z + uKey.w + 0.18, d);
  float luma = dot(rgb, vec3(0.299, 0.587, 0.114));
  rgb = mix(rgb, vec3(luma), near * uSpill);
  return vec4(rgb * a * c.a, a * c.a);
}
void main() { gl_FragColor = chromaKey(texture2D(uTex, (uST * uLayerM * vec4(vUv, 0.0, 1.0)).xy)) * uTint * roundMask(); }
"""
    }
}
