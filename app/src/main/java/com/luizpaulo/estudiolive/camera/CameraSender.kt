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
import android.view.Surface
import com.luizpaulo.estudiolive.engine.AudioFactory
import com.luizpaulo.estudiolive.engine.Flv
import com.luizpaulo.estudiolive.engine.VideoEncoder
import com.luizpaulo.estudiolive.engine.chooseSize
import com.luizpaulo.estudiolive.net.ClientConn
import com.luizpaulo.estudiolive.net.Proto
import com.luizpaulo.estudiolive.util.Mics
import org.json.JSONObject
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Captura a câmera e o microfone do celular e envia ao estúdio pela rede. */
class CameraSender(private val ctx: Context, private val onStatus: (connected: Boolean, peer: String?) -> Unit) {
    private val camThread = HandlerThread("cam").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: VideoEncoder? = null
    private var previewSurface: Surface? = null
    @Volatile private var csd: ByteArray? = null
    @Volatile private var client: ClientConn? = null
    private var server: ServerSocket? = null
    @Volatile private var running = true
    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null

    private var sensor = 90
    private var front = false
    private var size = Size(1280, 720)
    @Volatile private var info = "{}"

    fun startServer() {
        thread(name = "server") {
            try {
                val ss = ServerSocket(Proto.PORT)
                ss.reuseAddress = true
                server = ss
                while (running) {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    client?.close()
                    val c = ClientConn(s) { encoder?.requestKeyFrame() }
                    client = c
                    c.send(Proto.INFO, 0, info.toByteArray())
                    csd?.let { c.send(Proto.CSD, 0, it) }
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

    @SuppressLint("MissingPermission")
    fun startCamera(cameraId: String, target: Size, texture: SurfaceTexture, displayRotation: Int): Size {
        stopCamera()
        val cm = ctx.getSystemService(CameraManager::class.java)
        val ch = cm.getCameraCharacteristics(cameraId)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        size = chooseSize(map.getOutputSizes(SurfaceTexture::class.java), target)
        sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        front = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        updateRotation(displayRotation)

        texture.setDefaultBufferSize(size.width, size.height)
        val ps = Surface(texture)
        previewSurface = ps
        val kbps = if (size.width >= 1920) 9000 else 5000
        val enc = VideoEncoder(size.width, size.height, kbps * 1000, 30, 1,
            onFormat = { f ->
                val c = Flv.csd(f)
                csd = c
                client?.send(Proto.CSD, 0, c)
            },
            onSample = { s -> client?.send(if (s.key) Proto.VIDEO_KEY else Proto.VIDEO, s.ptsUs, s.data) })
        encoder = enc
        val fps = bestFps(ch)

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                try {
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(ps, enc.inputSurface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                req.addTarget(ps)
                                req.addTarget(enc.inputSurface)
                                if (fps != null) req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                s.setRepeatingRequest(req.build(), null, camHandler)
                            } catch (_: Exception) {
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {}
                    }, camHandler)
                } catch (_: Exception) {
                }
            }

            override fun onDisconnected(cam: CameraDevice) { cam.close() }
            override fun onError(cam: CameraDevice, error: Int) { cam.close() }
        }, camHandler)
        return size
    }

    private fun bestFps(ch: CameraCharacteristics): Range<Int>? {
        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.filter { it.upper == 30 }.maxByOrNull { it.lower }
    }

    fun updateRotation(displayRotation: Int) {
        val deg = displayRotation * 90
        val rot = if (front) (sensor + deg) % 360 else (sensor - deg + 360) % 360
        info = JSONObject().put("w", size.width).put("h", size.height).put("rot", rot).put("front", front).toString()
        client?.send(Proto.INFO, 0, info.toByteArray())
    }

    fun stopCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        session = null
        camera = null
        encoder?.release()
        encoder = null
        previewSurface?.release()
        previewSurface = null
    }

    @SuppressLint("MissingPermission")
    fun startMic(choice: String) {
        stopMic()
        if (choice == "none") return
        audioRunning = true
        audioThread = thread(name = "phone-mic") {
            var rec: android.media.AudioRecord? = null
            try {
                rec = AudioFactory.mic(Mics.device(ctx, choice))
                rec.startRecording()
                val buf = ShortArray(1024)
                while (audioRunning) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) continue
                    val bytes = ByteArray(n * 2)
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        bytes[2 * i] = v.toByte()
                        bytes[2 * i + 1] = (v shr 8).toByte()
                    }
                    client?.send(Proto.AUDIO, System.nanoTime() / 1000, bytes)
                }
            } catch (_: Exception) {
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
            }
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
        client?.close()
        try { server?.close() } catch (_: Exception) {}
        camThread.quitSafely()
    }
}
