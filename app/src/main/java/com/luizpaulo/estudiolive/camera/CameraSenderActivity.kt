package com.luizpaulo.estudiolive.camera

import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.net.PhoneAnnouncer
import com.luizpaulo.estudiolive.util.Mics
import com.luizpaulo.estudiolive.util.Net
import com.luizpaulo.estudiolive.util.Prefs
import kotlin.math.max

class CameraSenderActivity : AppCompatActivity() {
    private lateinit var texture: TextureView
    private lateinit var pill: TextView
    private lateinit var dim: View
    private lateinit var sender: CameraSender
    private lateinit var announcer: PhoneAnnouncer
    private var cameras: List<Pair<String, String>> = emptyList()
    private var camIndex = 0
    private var previewSize = Size(1280, 720)
    private var connected = false
    private var peer: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val c = WindowCompat.getInsetsController(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())

        texture = findViewById(R.id.texture)
        pill = findViewById(R.id.pill)
        dim = findViewById(R.id.dim)

        val cm = getSystemService(CameraManager::class.java)
        cameras = try {
            cm.cameraIdList.map { id ->
                id to when (cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "Frontal"
                    CameraCharacteristics.LENS_FACING_BACK -> "Traseira"
                    else -> "Externa"
                } + " ($id)"
            }
        } catch (e: Exception) {
            emptyList()
        }
        camIndex = cameras.indexOfFirst { it.second.startsWith("Traseira") }.coerceAtLeast(0)

        sender = CameraSender(this) { ok, who -> runOnUiThread { connected = ok; peer = who; updatePill() } }
        sender.startServer()
        sender.startMic(Prefs.camMic(this))
        announcer = PhoneAnnouncer(this, "Celular " + Build.MODEL)
        announcer.start()

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = startCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = configureTransform()
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }

        findViewById<View>(R.id.btnSwitch).setOnClickListener {
            if (cameras.size > 1) { camIndex = (camIndex + 1) % cameras.size; startCamera() }
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.btnDim).setOnClickListener { setDim(true) }
        dim.setOnClickListener { setDim(false) }
        updatePill()
    }

    private fun setDim(on: Boolean) {
        dim.visibility = if (on) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (on) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (on) Toast.makeText(this, "Toque para acender", Toast.LENGTH_SHORT).show()
    }

    private fun updatePill() {
        pill.text = if (connected) "●  Conectado ao estúdio"
        else "IP: " + (Net.localIps().joinToString("  ·  ").ifEmpty { "sem rede" })
        pill.setTextColor(if (connected) 0xFF4ADE80.toInt() else 0xFFFFFFFF.toInt())
    }

    private fun displayRotation(): Int {
        @Suppress("DEPRECATION")
        return windowManager.defaultDisplay.rotation
    }

    private fun startCamera() {
        val st = texture.surfaceTexture ?: return
        if (cameras.isEmpty()) return
        val q = Prefs.camQuality(this)
        val target = if (q >= 1080) Size(1920, 1080) else Size(1280, 720)
        previewSize = try {
            sender.startCamera(cameras[camIndex].first, target, st, displayRotation())
        } catch (e: Exception) {
            Toast.makeText(this, "Erro na câmera: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        configureTransform()
    }

    /** Ajusta a prévia para a rotação da tela (mesma técnica do exemplo Camera2 do Google). */
    private fun configureTransform() {
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        if (vw == 0f || vh == 0f) return
        val rotation = displayRotation()
        val m = Matrix()
        val view = RectF(0f, 0f, vw, vh)
        val buf = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val cx = view.centerX()
        val cy = view.centerY()
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            buf.offset(cx - buf.centerX(), cy - buf.centerY())
            m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL)
            val s = max(vh / previewSize.height, vw / previewSize.width)
            m.postScale(s, s, cx, cy)
            m.postRotate(90f * (rotation - 2), cx, cy)
        } else if (rotation == Surface.ROTATION_180) {
            m.postRotate(180f, cx, cy)
        }
        texture.setTransform(m)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        sender.updateRotation(displayRotation())
        texture.post { configureTransform() }
    }

    private fun showSettings() {
        val dp = resources.displayMetrics.density
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (12 * dp).toInt(), (22 * dp).toInt(), (28 * dp).toInt())
        }
        fun title(t: String) = TextView(this).apply { text = t; textSize = 14f; setTextColor(0xFF9A9DA6.toInt()); setPadding(0, (12 * dp).toInt(), 0, 0) }
        fun spinner(items: List<String>, sel: Int, onSel: (Int) -> Unit) = Spinner(this).apply {
            adapter = ArrayAdapter(this@CameraSenderActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(sel.coerceAtLeast(0), false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                var first = true
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (first) { first = false; return }
                    onSel(pos)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        body.addView(title("Câmera"))
        body.addView(spinner(cameras.map { it.second }, camIndex) { camIndex = it; startCamera() })
        val qualities = listOf(720, 1080)
        body.addView(title("Qualidade"))
        body.addView(spinner(listOf("720p", "1080p"), qualities.indexOf(Prefs.camQuality(this))) {
            Prefs.setCamQuality(this, qualities[it]); startCamera()
        })
        val mics = Mics.list(this) + ("none" to "Sem microfone")
        body.addView(title("Microfone"))
        body.addView(spinner(mics.map { it.second }, mics.indexOfFirst { it.first == Prefs.camMic(this) }) {
            Prefs.setCamMic(this, mics[it].first); sender.startMic(mics[it].first)
        })
        val sheet = BottomSheetDialog(this)
        sheet.setContentView(body)
        sheet.show()
    }

    override fun onDestroy() {
        announcer.stop()
        sender.release()
        super.onDestroy()
    }
}
