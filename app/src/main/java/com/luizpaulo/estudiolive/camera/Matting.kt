package com.luizpaulo.estudiolive.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer

/**
 * Recorte profissional com Robust Video Matting (RVM, MobileNetV3).
 * Diferente de uma máscara "pessoa/fundo", o RVM calcula a transparência (alpha)
 * de cada pixel — inclusive fios de cabelo — e guarda memória entre os quadros
 * (estados recorrentes), o que deixa a borda estável, sem piscar.
 */
class Matting(ctx: Context) {
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var states: Array<OnnxTensor>? = null
    private var lastW = 0
    private var lastH = 0

    init {
        try {
            val e = OrtEnvironment.getEnvironment()
            env = e
            val bytes = ctx.assets.open(MODEL).use { it.readBytes() }
            // Acelerador XNNPACK (otimizado para processadores ARM). Se já travou antes, não usa.
            if (xnnAllowed(ctx)) {
                try {
                    markXnn(ctx, true)
                    val ox = OrtSession.SessionOptions()
                    ox.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    ox.setIntraOpNumThreads(1)
                    ox.addXnnpack(mapOf("intra_op_num_threads" to "4"))
                    session = e.createSession(bytes, ox)
                    Log.i(TAG, "RVM com XNNPACK")
                } catch (t: Throwable) {
                    markXnn(ctx, false)
                    session = null
                }
            }
            if (session == null) {
                val opts = OrtSession.SessionOptions()
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.setIntraOpNumThreads(4)
                session = e.createSession(bytes, opts)
            }
            Log.i(TAG, "RVM carregado")
        } catch (e: Throwable) {
            Log.w(TAG, "RVM indisponível: ${e.message}")
            session = null
        }
    }

    val available get() = session != null

    private fun zero(): OnnxTensor = OnnxTensor.createTensor(env!!, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1, 1, 1, 1))

    fun reset() {
        states?.forEach { try { it.close() } catch (_: Exception) {} }
        states = null
    }

    /**
     * src: imagem RGB 0..1 em formato CHW (w*h*3). Retorna a transparência (w*h) ou nulo.
     * ratio: quanto a rede reduz a imagem internamente (detalhe fino é recuperado pelo refinador).
     */
    fun run(src: FloatBuffer, w: Int, h: Int, ratio: Float): FloatArray? {
        val s = session ?: return null
        val env = env ?: return null
        try {
            if (w != lastW || h != lastH || states == null) {
                reset()
                states = Array(4) { zero() }
                lastW = w; lastH = h
            }
            val st = states!!
            src.rewind()
            val srcT = OnnxTensor.createTensor(env, src, longArrayOf(1, 3, h.toLong(), w.toLong()))
            val dr = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(ratio)), longArrayOf(1))
            val inputs = mapOf(
                "src" to srcT, "r1i" to st[0], "r2i" to st[1], "r3i" to st[2], "r4i" to st[3],
                "downsample_ratio" to dr
            )
            val res = s.run(inputs)
            val pha = (res.get("pha").get() as OnnxTensor).floatBuffer
            val out = FloatArray(w * h)
            pha.rewind()
            pha.get(out, 0, minOf(out.size, pha.remaining()))
            val next = Array(4) { i ->
                val t = res.get("r${i + 1}o").get() as OnnxTensor
                OnnxTensor.createTensor(env, t.floatBuffer, t.info.shape)
            }
            srcT.close(); dr.close()
            st.forEach { it.close() }
            res.close()
            states = next
            return out
        } catch (e: Throwable) {
            Log.e(TAG, "inferência", e)
            reset()
            return null
        }
    }

    fun close() {
        reset()
        try { session?.close() } catch (_: Exception) {}
        session = null
    }

    companion object {
        const val MODEL = "rvm.onnx"
        private const val TAG = "Matting"

        // Trava de segurança: marca antes de etapas arriscadas; se o app fechar no meio,
        // na próxima vez o recorte profissional fica desativado e usamos o rápido.
        private fun prefs(c: Context) = c.getSharedPreferences("matting", Context.MODE_PRIVATE)

        fun allowed(c: Context): Boolean {
            val p = prefs(c)
            // Travou usando o acelerador: desliga só o acelerador e tenta de novo sem ele.
            if (p.getString("xnnstate", null) != null) {
                p.edit().putBoolean("xnnDisabled", true).remove("xnnstate").remove("state").commit()
                return !p.getBoolean("disabled", false)
            }
            if (p.getBoolean("disabled", false)) return false
            if (p.getString("state", null) != null) {
                p.edit().putBoolean("disabled", true).putBoolean("justDisabled", true).remove("state").commit()
                return false
            }
            return true
        }

        fun xnnAllowed(c: Context) = !prefs(c).getBoolean("xnnDisabled", false)

        fun markXnn(c: Context, on: Boolean) {
            val e = prefs(c).edit()
            if (on) e.putString("xnnstate", "on") else e.remove("xnnstate")
            e.commit()
        }

        fun mark(c: Context, state: String?) {
            val e = prefs(c).edit()
            if (state == null) e.remove("state") else e.putString("state", state)
            e.commit()
        }

        /** O usuário escolheu "Profissional" de novo: tenta outra vez. */
        fun enable(c: Context) = prefs(c).edit().putBoolean("disabled", false).remove("state").commit()

        fun isDisabled(c: Context) = prefs(c).getBoolean("disabled", false)

        /** Retorna true uma única vez logo após a desativação automática. */
        fun consumeJustDisabled(c: Context): Boolean {
            val p = prefs(c)
            val v = p.getBoolean("justDisabled", false)
            if (v) p.edit().remove("justDisabled").apply()
            return v
        }
    }
}
