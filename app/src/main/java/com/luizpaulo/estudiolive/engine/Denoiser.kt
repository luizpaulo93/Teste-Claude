package com.luizpaulo.estudiolive.engine

/** Ponte com a biblioteca nativa RNNoise (rede neural de redução de ruído). */
object NativeDenoise {
    val available: Boolean = try {
        System.loadLibrary("estudio_native")
        true
    } catch (e: Throwable) {
        false
    }

    external fun nativeCreate(): Long
    external fun nativeProcess(handle: Long, buf: FloatArray)
    external fun nativeDestroy(handle: Long)
}

/** Remove ruído de fundo (ventilador, rua, chiado) de blocos de 10 ms em 48 kHz. */
class Denoiser {
    private val handle: Long = if (NativeDenoise.available) try { NativeDenoise.nativeCreate() } catch (e: Throwable) { 0L } else 0L
    private val f = FloatArray(FRAME)
    val active get() = handle != 0L

    fun process(buf: ShortArray) {
        if (handle == 0L) return
        for (i in 0 until FRAME) f[i] = buf[i].toFloat()
        NativeDenoise.nativeProcess(handle, f)
        for (i in 0 until FRAME) buf[i] = f[i].coerceIn(-32768f, 32767f).toInt().toShort()
    }

    fun release() {
        if (handle != 0L) NativeDenoise.nativeDestroy(handle)
    }

    companion object {
        const val FRAME = 480
    }
}
