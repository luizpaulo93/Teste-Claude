package com.luizpaulo.estudiolive.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import com.luizpaulo.estudiolive.engine.AudioFactory
import com.luizpaulo.estudiolive.engine.Denoiser
import com.luizpaulo.estudiolive.engine.Flv
import com.luizpaulo.estudiolive.engine.VideoEncoder
import com.luizpaulo.estudiolive.engine.chooseSize
import com.luizpaulo.estudiolive.net.ClientConn
import com.luizpaulo.estudiolive.net.Proto
import com.luizpaulo.estudiolive.util.Mics
import org.json.JSONObject
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Captura câmera e microfone do celular, aplica os efeitos e envia ao estúdio pela rede. */
class CameraSender(private val ctx: Context, private val onStatus: (connected: Boolean, peer: String?) -> Unit) {
    private val camThread = HandlerThread("cam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: VideoEncoder? = null
    val processor = CameraProcessor(ctx)
    @Volatile private var csd: ByteArray? = null
    @Volatile private var client: ClientConn? = null
    private var server: ServerSocket? = null
    @Volatile private var running = true
    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null
    @Volatile private var info = "{}"

    private var quality = 720
    private var vertical = false
    private var displayRotation = 0
    private var capSize = Size(1280, 720)
    private var sensor = 90
    private var cameraId: String? = null
    @Volatile private var delayMs = 0

    init {
        processor.onDelay = { ms ->
            delayMs = ms
            client?.send(Proto.DELAY, 0, java.nio.ByteBuffer.allocate(4).putInt(ms).array())
        }
    }

    fun startServer() {
        thread(name = "server") {
            try {
                val ss = ServerSocket(Proto.PORT)
                ss.reuseAddress = true
                server = ss
                while (running) {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    try { s.trafficClass = 0xB8 } catch (_: Exception) {} // prioridade de vídeo no Wi‑Fi (WMM)
                    try { s.sendBufferSize = 1 shl 20 } catch (_: Exception) {}
                    client?.close()
                    val c = ClientConn(s) { encoder?.requestKeyFrame() }
                    client = c
                    c.send(Proto.INFO, 0, info.toByteArray())
                    csd?.let { c.send(Proto.CSD, 0, it) }
                    c.send(Proto.DELAY, 0, java.nio.ByteBuffer.allocate(4).putInt(delayMs).array())
                    encoder?.requestKeyFrame()
                    onStatus(true, c.address)
                    thread(name = "watch") {
                        while (c.alive) Thread.sleep(500)
                        if (client === c) onStatus(false, null)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Tamanho de saída conforme orientação e qualidade (sem fundo usa 720p, pois envia a transparência junto). */
    private fun outputSize(): Size {
        val q = if (processor.bgMode == CameraProcessor.BG_REMOVE) 720 else quality
        val long = if (q >= 1080) 1920 else 1280
        val short = if (q >= 1080) 1080 else 720
        return if (vertical) Size(short, long) else Size(long, short)
    }

    private var lastRestartNs = 0L
    private var targetBps = 5_000_000
    private var calmChecks = 0

    /**
     * Taxa adaptativa: se a rede apertar (fila crescendo), baixa a qualidade por alguns
     * segundos em vez de travar a imagem; quando a rede folga, sobe de volta aos poucos.
     */
    fun adaptBitrate() {
        val enc = encoder ?: return
        val q = client?.queued ?: return
        val cur = enc.bitrate
        when {
            q > 8 -> { enc.setBitrate((cur * 0.7).toInt().coerceAtLeast(targetBps / 5)); calmChecks = 0 }
            q <= 1 -> {
                calmChecks++
                if (calmChecks >= 4 && cur < targetBps) enc.setBitrate((cur * 1.15).toInt().coerceAtMost(targetBps))
            }
            else -> calmChecks = 0
        }
    }

    /** A câmera já está aberta com estes ajustes? (ao voltar para o app, não reinicia) */
    fun isRunning(id: String, quality: Int, vertical: Boolean) =
        camera != null && cameraId == id && this.quality == quality && this.vertical == vertical

    /** Chamado a cada segundo: se a câmera parou de mandar imagem por 3 s, reabre. */
    fun watchdog() {
        val id = cameraId ?: return
        val now = System.nanoTime()
        val last = maxOf(processor.lastCamFrameNs, lastRestartNs)
        if (now - last > 3_000_000_000L) {
            lastRestartNs = now
            android.util.Log.w("CameraSender", "câmera parada — reabrindo")
            try { startCamera(id, quality, vertical, displayRotation) } catch (_: Exception) {}
        }
    }

    @Synchronized
    @SuppressLint("MissingPermission")
    fun startCamera(id: String, quality: Int, vertical: Boolean, displayRotation: Int) {
        lastRestartNs = System.nanoTime()
        stopCamera()
        this.quality = quality
        this.vertical = vertical
        this.displayRotation = displayRotation
        cameraId = id
        val cm = ctx.getSystemService(CameraManager::class.java)
        val ch = cm.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        capSize = chooseSize(map.getOutputSizes(SurfaceTexture::class.java), if (quality >= 1080) Size(1920, 1080) else Size(1280, 720))
        sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        reconfigure()
        val fps = bestFps(ch)
        val target = processor.cameraSurface

        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                try {
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                req.addTarget(target)
                                if (fps != null) req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                                s.setRepeatingRequest(req.build(), null, camHandler)
                            } catch (_: Exception) {
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {}
                    }, camHandler)
                } catch (_: Exception) {
                }
            }

            override fun onDisconnected(cam: CameraDevice) { cam.close(); if (camera === cam) camera = null }
            override fun onError(cam: CameraDevice, error: Int) { cam.close(); if (camera === cam) camera = null }
        }, camHandler)
    }

    /** Recria o codificador quando muda orientação, qualidade ou o modo "sem fundo". */
    private fun reconfigure() {
        val out = outputSize()
        processor.configure(capSize.width, capSize.height, sensor, displayRotation, out.width, out.height)
        val packed = processor.bgMode == CameraProcessor.BG_REMOVE
        val pack = when {
            !packed -> CameraProcessor.PACK_NONE
            vertical -> CameraProcessor.PACK_RIGHT
            else -> CameraProcessor.PACK_BOTTOM
        }
        val fw = if (pack == CameraProcessor.PACK_RIGHT) out.width * 2 else out.width
        val fh = if (pack == CameraProcessor.PACK_BOTTOM) out.height * 2 else out.height
        processor.setEncoder(null, CameraProcessor.PACK_NONE)
        encoder?.release()
        csd = null
        info = JSONObject().put("w", out.width).put("h", out.height).put("fw", fw).put("fh", fh)
            .put("rot", 0).put("pack", pack).toString()
        client?.send(Proto.INFO, 0, info.toByteArray())
        val kbps = when {
            packed -> 6000
            out.width >= 1920 || out.height >= 1920 -> 9000
            else -> 5000
        }
        targetBps = kbps * 1000
        val enc = VideoEncoder(fw, fh, kbps * 1000, 30, 2,
            onFormat = { f ->
                val c = Flv.csd(f)
                csd = c
                client?.send(Proto.CSD, 0, c)
            },
            onSample = { s -> client?.send(if (s.key) Proto.VIDEO_KEY else Proto.VIDEO, s.ptsUs, s.data) })
        encoder = enc
        processor.setEncoder(enc.inputSurface, pack)
    }

    fun setEffects(bg: Int, beauty: Float, bright: Float, mirror: Boolean, edge: Float, blur: Float, pro: Boolean = true) {
        processor.proMatting = pro
        processor.edge = edge
        processor.blurAmount = blur
        val packChanged = (bg == CameraProcessor.BG_REMOVE) != (processor.bgMode == CameraProcessor.BG_REMOVE)
        processor.bgMode = bg
        processor.beauty = beauty
        processor.bright = bright
        processor.mirror = mirror
        if (packChanged && cameraId != null) reconfigure()
    }

    fun updateRotation(rotation: Int) {
        if (rotation == displayRotation || cameraId == null) return
        displayRotation = rotation
        reconfigure()
    }

    private fun bestFps(ch: CameraCharacteristics): Range<Int>? {
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
    }

    fun stopCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        session = null
        camera = null
    }

    @SuppressLint("MissingPermission")
    fun startMic(choice: String, denoise: Boolean) {
        stopMic()
        if (choice == "none") return
        audioRunning = true
        audioThread = thread(name = "phone-mic") {
          val dn = if (denoise) Denoiser() else null
          while (audioRunning) {
            var rec: android.media.AudioRecord? = null
            try {
                rec = AudioFactory.mic(Mics.device(ctx, choice))
                if (denoise && dn?.active != true) AudioFactory.platformNoiseSuppressor(rec)
                rec.startRecording()
                val frame = ShortArray(Denoiser.FRAME)
                var filled = 0
                // Fila para atrasar o som na mesma medida da imagem (sincronia labial)
                val pending = ArrayDeque<Pair<Long, ByteArray>>()
                while (audioRunning) {
                    val n = rec.read(frame, filled, frame.size - filled)
                    if (n < 0) break
                    filled += n
                    if (filled < frame.size) continue
                    filled = 0
                    dn?.process(frame)
                    val bytes = ByteArray(frame.size * 2)
                    for (i in frame.indices) {
                        val v = frame[i].toInt()
                        bytes[2 * i] = v.toByte()
                        bytes[2 * i + 1] = (v shr 8).toByte()
                    }
                    val now = System.nanoTime()
                    pending.addLast(now to bytes)
                    val cutoff = now - processor.delayNs
                    while (pending.isNotEmpty() && (pending.first().first <= cutoff || pending.size > 60)) {
                        val (t, b) = pending.removeFirst()
                        client?.send(Proto.AUDIO, t / 1000, b)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
            }
            // O Android interrompeu o microfone (outro app, troca de fone…): reabre.
            if (audioRunning) try { Thread.sleep(400) } catch (_: InterruptedException) {}
          }
          dn?.release()
        }
    }

    fun stopMic() {
        audioRunning = false
        audioThread?.join(500)
        audioThread = null
    }

    fun release() {
        running = false
        stopMic()
        stopCamera()
        processor.setEncoder(null, CameraProcessor.PACK_NONE)
        encoder?.release()
        client?.close()
        try { server?.close() } catch (_: Exception) {}
        processor.release()
        camThread.quitSafely()
    }
}
