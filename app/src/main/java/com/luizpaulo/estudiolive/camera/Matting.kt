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
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var states: Array<OnnxTensor>? = null
    private var lastW = 0
    private var lastH = 0

    init {
        try {
            val bytes = ctx.assets.open(MODEL).use { it.readBytes() }
            val opts = OrtSession.SessionOptions()
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(4)
            try { opts.addXnnpack(mapOf("intra_op_num_threads" to "4")) } catch (_: Throwable) {}
            session = env.createSession(bytes, opts)
            Log.i(TAG, "RVM carregado")
        } catch (e: Throwable) {
            Log.w(TAG, "RVM indisponível: ${e.message}")
            session = null
        }
    }

    val available get() = session != null

    private fun zero(): OnnxTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1, 1, 1, 1))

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
    }
}
