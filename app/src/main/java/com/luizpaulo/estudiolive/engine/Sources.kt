package com.luizpaulo.estudiolive.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaFormat
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Display
import android.view.Surface
import com.luizpaulo.estudiolive.net.Proto
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

abstract class Source(val key: String) {
    var texId = 0
    var isOes = true
    val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    @Volatile var width = 16
    @Volatile var height = 9
    @Volatile var baseRotation = 0
    @Volatile var baseMirror = false
    @Volatile var ready = false
    @Volatile var pack = 0

    abstract fun start()
    open fun update() {}
    abstract fun release()
}

abstract class OesSource(key: String) : Source(key) {
    protected lateinit var surfaceTexture: SurfaceTexture
    protected lateinit var surface: Surface
    @Volatile private var frameAvailable = false
    @Volatile var lastFrameNs = 0L

    protected fun initOes() {
        texId = GlUtil.oesTexture()
        surfaceTexture = SurfaceTexture(texId)
        surfaceTexture.setOnFrameAvailableListener { frameAvailable = true }
        surface = Surface(surfaceTexture)
    }

    override fun update() {
        if (frameAvailable) {
            frameAvailable = false
            try {
                surfaceTexture.updateTexImage()
                surfaceTexture.getTransformMatrix(texMatrix)
                ready = true
                lastFrameNs = System.nanoTime()
            } catch (_: Exception) {
            }
        }
    }

    protected fun releaseOes() {
        ready = false
        try { surface.release() } catch (_: Exception) {}
        try { surfaceTexture.release() } catch (_: Exception) {}
        GlUtil.delete(texId)
    }
}

/** Tela do tablet (via MediaProjection). */
class ScreenSource(private val engine: Engine) : OesSource("screen") {
    override fun start() {
        initOes()
        attach()
    }

    fun attach() {
        val vd = engine.virtualDisplay ?: return
        val (w, h) = engine.captureSize()
        width = w; height = h
        surfaceTexture.setDefaultBufferSize(w, h)
        vd.surface = surface
    }

    fun resize(w: Int, h: Int) {
        width = w; height = h
        surfaceTexture.setDefaultBufferSize(w, h)
    }

    override fun update() {
        // Enquanto o app compartilhado está escondido, mantém a última imagem (em vez de preto).
        if (engine.screenVisible) super.update()
    }

    fun detach() {
        ready = false
    }

    override fun release() {
        try { engine.virtualDisplay?.surface = null } catch (_: Exception) {}
        releaseOes()
    }
}

/** Câmera do próprio tablet. Reabre sozinha se o sistema a desligar. */
class LocalCameraSource(private val ctx: Context, private val cameraId: String) : OesSource("cam:$cameraId") {
    private val thread = HandlerThread("cam-$cameraId").apply { start() }
    private val handler = Handler(thread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var released = false
    @Volatile private var lastOpenNs = 0L

    override fun start() {
        initOes()
        try {
            val cm = ctx.getSystemService(CameraManager::class.java)
            val ch = cm.getCameraCharacteristics(cameraId)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val size = chooseSize(map.getOutputSizes(SurfaceTexture::class.java), Size(1280, 720))
            surfaceTexture.setDefaultBufferSize(size.width, size.height)
            val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            if (sensor % 180 == 90) { width = size.height; height = size.width } else { width = size.width; height = size.height }
            val dm = ctx.getSystemService(DisplayManager::class.java)
            val rot = (dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0) * 90
            baseRotation = (360 - rot) % 360
            baseMirror = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } catch (_: Exception) {
        }
        handler.post { open() }
    }

    /** Chamado a cada quadro: se a câmera parou de mandar imagem, reabre. */
    fun watchdog(now: Long) {
        if (released) return
        if (now - maxOf(lastFrameNs, lastOpenNs) > 3_000_000_000L) {
            lastOpenNs = now
            handler.post { closeCamera(); open() }
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        session = null
        camera = null
    }

    @SuppressLint("MissingPermission")
    private fun open() {
        if (released) return
        lastOpenNs = System.nanoTime()
        try {
            val cm = ctx.getSystemService(CameraManager::class.java)
            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (released) { cam.close(); return }
                    camera = cam
                    try {
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (released) { s.close(); return }
                                session = s
                                try {
                                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                    req.addTarget(surface)
                                    s.setRepeatingRequest(req.build(), null, handler)
                                } catch (_: Exception) {
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        }, handler)
                    } catch (_: Exception) {
                    }
                }

                override fun onDisconnected(cam: CameraDevice) {
                    cam.close()
                    if (camera === cam) camera = null
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    cam.close()
                    if (camera === cam) camera = null
                }
            }, handler)
        } catch (_: Exception) {
        }
    }

    override fun release() {
        released = true
        handler.post { closeCamera() }
        thread.quitSafely()
        try { thread.join(1000) } catch (_: Exception) {}
        releaseOes()
    }
}

/** Estado das câmeras de celular conectadas (para mostrar na interface). */
object RemoteStatus {
    val connected = ConcurrentHashMap<String, Boolean>()
    /** Atraso da imagem de cada celular (ms), para atrasar o microfone do tablet igual. */
    val delayMs = ConcurrentHashMap<String, Int>()

    fun maxDelayMs(): Int = delayMs.entries.filter { connected[it.key] == true }.maxOfOrNull { it.value } ?: 0
}

/** Câmera do celular recebida pela rede Wi‑Fi. */
class RemoteCameraSource(private val host: String) : OesSource("remote:$host") {
    @Volatile private var running = true
    private var socket: Socket? = null
    private var thread: Thread? = null
    private var decoder: MediaCodec? = null
    private var waitKey = true
    private var out: java.io.OutputStream? = null
    private var lastKeyReq = 0L
    private var frameW = 1280
    private var frameH = 720

    override fun start() {
        initOes()
        thread = Thread({ loop() }, "remote-$host").apply { start() }
    }

    private fun loop() {
        while (running) {
            try {
                val s = Socket()
                socket = s
                try { s.trafficClass = 0xB8 } catch (_: Exception) {}
                s.connect(InetSocketAddress(host, Proto.PORT), 4000)
                s.tcpNoDelay = true
                s.soTimeout = 5000 // se o celular sumir, reconecta
                s.keepAlive = true
                s.receiveBufferSize = 1 shl 20
                out = s.getOutputStream()
                RemoteStatus.connected[host] = true
                val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 1 shl 16))
                while (running) {
                    val type = inp.readUnsignedByte()
                    val len = inp.readInt()
                    val pts = inp.readLong()
                    if (len < 0 || len > 8_000_000) throw java.io.IOException("pacote inválido")
                    val data = ByteArray(len)
                    inp.readFully(data)
                    handle(type, pts, data)
                }
            } catch (_: Exception) {
            }
            RemoteStatus.connected[host] = false
            releaseDecoder()
            try { socket?.close() } catch (_: Exception) {}
            if (running) try { Thread.sleep(1500) } catch (_: InterruptedException) {}
        }
    }

    private fun handle(type: Int, pts: Long, data: ByteArray) {
        when (type) {
            Proto.INFO -> {
                val o = JSONObject(String(data))
                width = o.optInt("w", 1280)
                height = o.optInt("h", 720)
                frameW = o.optInt("fw", width)
                frameH = o.optInt("fh", height)
                baseRotation = o.optInt("rot", 0)
                pack = o.optInt("pack", 0)
            }
            Proto.CSD -> {
                releaseDecoder()
                val nals = Flv.nals(data)
                val sps = nals.firstOrNull { (it[0].toInt() and 0x1f) == 7 } ?: return
                val pps = nals.firstOrNull { (it[0].toInt() and 0x1f) == 8 } ?: return
                val sc = byteArrayOf(0, 0, 0, 1)
                val f = MediaFormat.createVideoFormat("video/avc", frameW, frameH)
                f.setByteBuffer("csd-0", ByteBuffer.wrap(sc + sps))
                f.setByteBuffer("csd-1", ByteBuffer.wrap(sc + pps))
                val d = MediaCodec.createDecoderByType("video/avc")
                d.configure(f, surface, null, 0)
                d.start()
                decoder = d
                waitKey = true
                startOutput(d)
            }
            Proto.VIDEO, Proto.VIDEO_KEY -> {
                val d = decoder ?: return
                if (waitKey) {
                    if (type != Proto.VIDEO_KEY) { requestKey(); return }
                    waitKey = false
                }
                val idx = d.dequeueInputBuffer(20_000)
                if (idx < 0) { waitKey = true; requestKey(); return } // quadro perdido: pede um completo
                if (idx >= 0) {
                    val b = d.getInputBuffer(idx) ?: return
                    b.clear()
                    if (b.capacity() < data.size) { d.queueInputBuffer(idx, 0, 0, pts, 0); return }
                    b.put(data)
                    d.queueInputBuffer(idx, 0, data.size, pts, 0)
                }
            }
            Proto.AUDIO -> RemoteAudioHub.push(host, data)
            Proto.DELAY -> if (data.size >= 4) RemoteStatus.delayMs[host] = java.nio.ByteBuffer.wrap(data).int
        }
    }

    /** Pede ao celular um quadro completo (no máximo 1 por segundo). */
    private fun requestKey() {
        val now = System.nanoTime()
        if (now - lastKeyReq < 1_000_000_000L) return
        lastKeyReq = now
        try { out?.write('K'.code); out?.flush() } catch (_: Exception) {}
    }

    @Volatile private var outRunning = false
    private var outThread: Thread? = null

    /**
     * Buffer de estabilização (jitter buffer): guarda ~70 ms de vídeo e mostra cada quadro
     * no tempo em que foi capturado. Pequenos atrasos do Wi‑Fi deixam de virar engasgos.
     * Se a rede piorar, o buffer cresce sozinho; quando melhora, volta a encolher.
     */
    private fun startOutput(d: MediaCodec) {
        outRunning = true
        outThread = Thread({
            val info = MediaCodec.BufferInfo()
            val pend = ArrayDeque<LongArray>() // [índice, horário de captura em ns]
            var offset = Long.MIN_VALUE
            val jitter = 70_000_000L
            while (outRunning) {
                try {
                    val o = d.dequeueOutputBuffer(info, 5_000)
                    if (o >= 0) pend.addLast(longArrayOf(o.toLong(), info.presentationTimeUs * 1000L))
                    val now = System.nanoTime()
                    if (offset == Long.MIN_VALUE && pend.isNotEmpty()) offset = now - pend.first()[1] + jitter
                    while (pend.isNotEmpty()) {
                        val f = pend.first()
                        val due = f[1] + offset
                        if (due > now) break
                        pend.removeFirst()
                        val late = now - due
                        if (late > 120_000_000L) offset += minOf(late, 160_000_000L) / 2 // rede piorou: mais buffer
                        d.releaseOutputBuffer(f[0].toInt(), true)
                    }
                    if (pend.size > 4) offset -= 4_000_000L // rede melhorou: encolhe devagar
                    if (pend.size > 7) { val f = pend.removeFirst(); d.releaseOutputBuffer(f[0].toInt(), false) }
                } catch (_: Exception) {
                    break
                }
            }
            for (f in pend) try { d.releaseOutputBuffer(f[0].toInt(), false) } catch (_: Exception) {}
        }, "remote-out-$host").apply { start() }
    }

    private fun releaseDecoder() {
        val d = decoder ?: return
        decoder = null
        outRunning = false
        try { outThread?.join(500) } catch (_: Exception) {}
        outThread = null
        try { d.stop() } catch (_: Exception) {}
        try { d.release() } catch (_: Exception) {}
    }

    override fun release() {
        running = false
        try { socket?.close() } catch (_: Exception) {}
        try { thread?.join(1500) } catch (_: Exception) {}
        RemoteStatus.connected.remove(host)
        RemoteStatus.delayMs.remove(host)
        releaseOes()
    }
}

/** Imagens, textos e cores. */
class BitmapSource(key: String, private val factory: () -> Bitmap?) : Source(key) {
    override fun start() {
        val bmp = try { factory() } catch (e: Exception) { null } ?: return
        isOes = false
        texId = GlUtil.texture(bmp)
        width = bmp.width
        height = bmp.height
        Matrix.setIdentityM(texMatrix, 0)
        Matrix.translateM(texMatrix, 0, 0f, 1f, 0f)
        Matrix.scaleM(texMatrix, 0, 1f, -1f, 1f)
        bmp.recycle()
        ready = true
    }

    override fun release() {
        ready = false
        GlUtil.delete(texId)
    }
}

fun chooseSize(sizes: Array<Size>?, target: Size): Size {
    if (sizes.isNullOrEmpty()) return target
    sizes.firstOrNull { it.width == target.width && it.height == target.height }?.let { return it }
    val wide = sizes.filter { it.width * 9 == it.height * 16 && it.width <= target.width }.maxByOrNull { it.width }
    if (wide != null) return wide
    return sizes.filter { it.width <= target.width }.maxByOrNull { it.width * it.height } ?: sizes.minBy { it.width * it.height }
}
