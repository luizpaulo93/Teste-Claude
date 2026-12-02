package com.luizpaulo.estudiolive.camera

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.util.Mics
import com.luizpaulo.estudiolive.util.Net
import com.luizpaulo.estudiolive.util.Prefs

class CameraSenderActivity : AppCompatActivity() {
    private lateinit var texture: TextureView
    private lateinit var pill: TextView
    private lateinit var dim: View
    /** A câmera vive no serviço (continua com o app fechado ou a tela apagada). */
    private val sender: CameraSender? get() = CameraService.instance?.sender
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var cameras: List<Pair<String, String>> = emptyList()
    private var camIndex = 0
    private var connected = false
    private var previewSurface: Surface? = null
    private var prevW = 0
    private var prevH = 0

    /** Liga a tela ao serviço da câmera (espera o serviço subir). */
    private fun attach() {
        val svc = CameraService.instance
        if (svc == null) { ui.postDelayed({ attach() }, 60); return }
        svc.onStatus = { ok -> runOnUiThread { connected = ok; updatePill() } }
        connected = svc.connected
        updatePill()
        applyEffects()
        if (previewSurface != null) svc.sender.processor.setPreview(previewSurface, prevW, prevH)
        startCamera(force = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyOrientation()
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
        camIndex = Prefs.camIndex(this).takeIf { it in cameras.indices }
            ?: cameras.indexOfFirst { it.second.startsWith("Traseira") }.coerceAtLeast(0)

        androidx.core.content.ContextCompat.startForegroundService(this, android.content.Intent(this, CameraService::class.java))

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                previewSurface = Surface(s)
                prevW = w; prevH = h
                attach()
            }

            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {
                prevW = w; prevH = h
                sender?.processor?.setPreview(previewSurface, w, h)
            }

            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                sender?.processor?.setPreview(null, 0, 0)
                previewSurface?.release()
                previewSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }

        findViewById<View>(R.id.btnSwitch).setOnClickListener {
            if (cameras.size > 1) { camIndex = (camIndex + 1) % cameras.size; Prefs.setCamIndex(this, camIndex); startCamera(force = true) }
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (CameraService.instance?.connected == true) {
                    // Ligado ao estúdio: não derruba a câmera, só sai da tela.
                    Toast.makeText(this@CameraSenderActivity, "A câmera continua enviando para o estúdio.", Toast.LENGTH_SHORT).show()
                    moveTaskToBack(true)
                } else {
                    stopService(android.content.Intent(this@CameraSenderActivity, CameraService::class.java))
                    finish()
                }
            }
        })
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.btnDim).setOnClickListener { setDim(true) }
        dim.setOnClickListener { setDim(false) }
        updatePill()
        if (Matting.consumeJustDisabled(this)) {
            Toast.makeText(this, "O recorte profissional travou neste celular e foi desligado. Usando o recorte rápido.", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyOrientation() {
        requestedOrientation = if (Prefs.camVertical(this)) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    private fun applyEffects() {
        val sender = sender ?: return
        sender.setEffects(Prefs.camBg(this), Prefs.camBeauty(this), Prefs.camBright(this), Prefs.camMirror(this),
            Prefs.camEdge(this), Prefs.camBlur(this), Prefs.camPro(this) && !Matting.isDisabled(this))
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

    /** Abre a câmera. Ao voltar para o app (force = false) e ela já estiver rodando, só continua. */
    private fun startCamera(force: Boolean = true) {
        val sender = sender ?: return
        if (cameras.isEmpty()) return
        val id = cameras[camIndex].first
        val q = Prefs.camQuality(this)
        val v = Prefs.camVertical(this)
        if (!force && sender.isRunning(id, q, v)) return
        try {
            sender.startCamera(id, q, v, displayRotation())
        } catch (e: Exception) {
            Toast.makeText(this, "Erro na câmera: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        texture.post { sender?.updateRotation(displayRotation()) }
    }

    private fun showSettings() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(8), px(22), px(28))
        }
        fun title(t: String) = TextView(this).apply {
            text = t; textSize = 13f; setTextColor(0xFF9A9DA6.toInt()); setPadding(0, px(14), 0, px(4))
        }
        fun toggle(labels: List<String>, sel: Int, onSel: (Int) -> Unit): View {
            val g = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
            val ids = labels.map { l ->
                val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                b.id = View.generateViewId(); b.text = l; b.isAllCaps = false
                g.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                b.id
            }
            g.check(ids[sel.coerceIn(0, ids.size - 1)])
            g.addOnButtonCheckedListener { _, id, checked -> if (checked) onSel(ids.indexOf(id)) }
            return g
        }
        fun slider(value: Float, onChange: (Float) -> Unit) = SeekBar(this).apply {
            max = 100; progress = (value * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p / 100f) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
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

        body.addView(title("Orientação"))
        body.addView(toggle(listOf("Horizontal", "Vertical"), if (Prefs.camVertical(this)) 1 else 0) {
            Prefs.setCamVertical(this, it == 1)
            applyOrientation()
            texture.postDelayed({ startCamera() }, 400)
        })

        body.addView(title("Fundo"))
        body.addView(toggle(listOf("Normal", "Desfocar", "Remover"), Prefs.camBg(this)) {
            Prefs.setCamBg(this, it); applyEffects()
        })

        body.addView(title("Recorte"))
        body.addView(toggle(listOf("Profissional", "Rápido"), if (Prefs.camPro(this) && !Matting.isDisabled(this)) 0 else 1) {
            val pro = it == 0
            Prefs.setCamPro(this, pro)
            if (pro) Matting.enable(this)
            applyEffects()
        })
        body.addView(title("Suavidade da borda do recorte"))
        body.addView(slider(Prefs.camEdge(this)) { Prefs.setCamEdge(this, it); applyEffects() })
        body.addView(title("Intensidade do desfoque"))
        body.addView(slider(Prefs.camBlur(this)) { Prefs.setCamBlur(this, it); applyEffects() })

        body.addView(title("Suavizar pele"))
        body.addView(slider(Prefs.camBeauty(this)) { Prefs.setCamBeauty(this, it); applyEffects() })
        body.addView(title("Iluminar rosto"))
        body.addView(slider(Prefs.camBright(this)) { Prefs.setCamBright(this, it); applyEffects() })

        body.addView(MaterialSwitch(this).apply {
            text = "Espelhar imagem"
            isChecked = Prefs.camMirror(this@CameraSenderActivity)
            setOnCheckedChangeListener { _, on -> Prefs.setCamMirror(this@CameraSenderActivity, on); applyEffects() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })

        body.addView(title("Câmera"))
        body.addView(spinner(cameras.map { it.second }, camIndex) { camIndex = it; Prefs.setCamIndex(this, it); startCamera() })
        val qualities = listOf(720, 1080)
        body.addView(title("Qualidade"))
        body.addView(toggle(listOf("720p", "1080p"), qualities.indexOf(Prefs.camQuality(this)).coerceAtLeast(0)) {
            Prefs.setCamQuality(this, qualities[it]); startCamera()
        })

        val mics = Mics.list(this) + ("none" to "Sem microfone")
        body.addView(title("Microfone"))
        body.addView(spinner(mics.map { it.second }, mics.indexOfFirst { it.first == Prefs.camMic(this) }) {
            Prefs.setCamMic(this, mics[it].first)
            sender?.startMic(mics[it].first, Prefs.camDenoise(this))
        })
        body.addView(MaterialSwitch(this).apply {
            text = "Redução de ruído (IA)"
            isChecked = Prefs.camDenoise(this@CameraSenderActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setCamDenoise(this@CameraSenderActivity, on)
                sender?.startMic(Prefs.camMic(this@CameraSenderActivity), on)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(10) })

        val sheet = BottomSheetDialog(this)
        sheet.setContentView(android.widget.ScrollView(this).apply { addView(body) })
        sheet.window?.setDimAmount(0f)
        sheet.show()
    }

    override fun onDestroy() {
        CameraService.instance?.onStatus = null
        sender?.processor?.setPreview(null, 0, 0)
        super.onDestroy()
    }
}
