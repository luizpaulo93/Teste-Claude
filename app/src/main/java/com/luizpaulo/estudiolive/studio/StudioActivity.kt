package com.luizpaulo.estudiolive.studio

import android.app.PendingIntent
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.widget.ImageButton
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.Identity
import com.luizpaulo.estudiolive.engine.Captions
import com.luizpaulo.estudiolive.engine.Fonts
import com.luizpaulo.estudiolive.engine.MediaAudio
import com.luizpaulo.estudiolive.engine.Timers
import kotlin.concurrent.thread
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.content.res.Configuration
import android.provider.Settings
import android.util.Rational
import android.content.res.ColorStateList
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.engine.Engine
import com.luizpaulo.estudiolive.engine.RemoteStatus
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.linkKey
import com.luizpaulo.estudiolive.model.SourceType
import com.luizpaulo.estudiolive.model.isDynamicText
import com.luizpaulo.estudiolive.net.PhoneFinder
import com.luizpaulo.estudiolive.util.ImageLoader
import com.luizpaulo.estudiolive.util.Mics
import com.luizpaulo.estudiolive.util.Prefs
import com.luizpaulo.estudiolive.util.TextRenderer

private const val ACTION_PIP = "com.luizpaulo.estudiolive.PIP"
private const val PANEL_NONE = 0
private const val PANEL_SOURCES = 1
private const val PANEL_AUDIO = 2

class StudioActivity : AppCompatActivity() {
    private lateinit var preview: SurfaceView
    private lateinit var previewBox: com.luizpaulo.estudiolive.util.AspectFrameLayout
    private lateinit var btnFormat: MaterialButton
    private lateinit var bar: View
    private lateinit var pill: TextView
    private lateinit var sceneBar: LinearLayout
    private lateinit var btnLive: MaterialButton
    private lateinit var btnRec: MaterialButton
    private lateinit var btnShare: MaterialButton
    private val ui = Handler(Looper.getMainLooper())
    private var engine: Engine? = null
    private var holderSurface: SurfaceHolder? = null
    private var surfW = 0
    private var surfH = 0
    private var clean = false
    private var inPip = false
    private var pipState: String? = null

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getStringExtra("a")) {
                "rec" -> toggleRec()
                "live" -> pipLive()
            }
        }
    }
    private lateinit var side: View
    private lateinit var sideBody: LinearLayout
    private lateinit var sideTitle: TextView
    private var panel = PANEL_NONE
    private var audioMeters: Runnable? = null
    private var sourcesBody: LinearLayout? = null
    private var afterProjection: (() -> Unit)? = null
    private var projectionFailed: (() -> Unit)? = null

    private val listener: () -> Unit = { refresh() }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) {
            StudioService.instance?.onProjectionResult(r.resultCode, data)
            val next = afterProjection
            ui.postDelayed({ next?.invoke() }, 300)
        } else {
            projectionFailed?.invoke()
        }
        afterProjection = null
        projectionFailed = null
    }

    private val imagePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importMedia(uri) { addImage(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_studio)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Studio.init(this)

        preview = findViewById(R.id.preview)
        previewBox = findViewById(R.id.previewBox)
        btnFormat = findViewById(R.id.btnFormat)
        btnFormat.setOnClickListener { formatDialog() }
        // A prévia fica acima da barra de botões (nada escondido atrás dela).
        findViewById<View>(R.id.bar).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePreviewPadding(); fitBar() }
        findViewById<View>(R.id.root).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitBar() }
        bar = findViewById(R.id.bar)
        pill = findViewById(R.id.pill)
        sceneBar = findViewById(R.id.sceneBar)
        btnLive = findViewById(R.id.btnLive)
        btnRec = findViewById(R.id.btnRec)
        btnShare = findViewById(R.id.btnShare)

        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {
                holderSurface = h; surfW = w; surfH = hh
                engine?.setPreview(h.surface, w, hh)
            }

            override fun surfaceDestroyed(h: SurfaceHolder) {
                holderSurface = null
                engine?.setPreview(null, 0, 0)
            }
        })
        setupTouch()

        findViewById<View>(R.id.btnSources).setOnClickListener { showSources() }
        findViewById<View>(R.id.btnAudio).setOnClickListener { showAudio() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.btnQuality).setOnClickListener { qualityDialog() }
        androidx.appcompat.widget.TooltipCompat.setTooltipText(findViewById(R.id.btnQuality), "Qualidade da gravação e da live")
        btnRec.setOnClickListener { toggleRec() }
        btnShare.setOnClickListener { if (engine?.lan == null) startShare() else shareDialog() }
        pill.setOnClickListener { if (engine?.lan != null) shareDialog() }
        btnLive.setOnClickListener { toggleLive() }
        side = findViewById(R.id.sidePanel)
        sideBody = findViewById(R.id.sideBody)
        sideTitle = findViewById(R.id.sideTitle)
        findViewById<View>(R.id.sideClose).setOnClickListener { closePanel() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (clean) { setClean(false); return }
                if (panel != PANEL_NONE) { closePanel(); return }
                val e = engine
                if (e != null && e.isEncoding) {
                    Toast.makeText(this@StudioActivity, "Continua rodando em segundo plano.", Toast.LENGTH_SHORT).show()
                    moveTaskToBack(true)
                } else {
                    stopService(Intent(this@StudioActivity, StudioService::class.java))
                    finish()
                }
            }
        })

        ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.startForegroundService(this, Intent(this, StudioService::class.java))
        waitEngine()
        askOverlay(force = false)
    }

    /** Pede a permissão "Sobrepor a outros apps" para a webcam flutuante. */
    private fun askOverlay(force: Boolean) {
        if (Settings.canDrawOverlays(this)) return
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        if (!force && prefs.getBoolean("askedOverlay", false)) return
        prefs.edit().putBoolean("askedOverlay", true).apply()
        MaterialAlertDialogBuilder(this)
            .setTitle("Webcam flutuante")
            .setMessage("Ao sair do app, a sua câmera fica numa janelinha por cima dos outros apps. Onde você colocar a janelinha e o tamanho dela é onde a câmera aparece na gravação.\n\nPara isso, permita \"Sobrepor a outros apps\" (ou \"Exibir sobre outros apps\").")
            .setPositiveButton("Permitir") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }
            }
            .setNegativeButton(if (force) "Usar janela simples" else "Agora não") { _, _ -> if (force) enterPip() }
            .show()
    }

    override fun onDestroy() {
        try { unregisterReceiver(pipReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun waitEngine() {
        val svc = StudioService.instance
        if (svc == null) { ui.postDelayed({ waitEngine() }, 60); return }
        engine = svc.engine
        applyFormats(Prefs.formats(this))
        protectOldMedia()
        holderSurface?.let { engine?.setPreview(it.surface, surfW, surfH) }
        refresh()
    }

    override fun onStart() {
        super.onStart()
        StudioService.instance?.hideOverlays()
        pipState = null
        Studio.addListener(listener)
        ui.post(poll)
        refresh()
    }

    override fun onStop() {
        // Saiu do app com o estúdio aberto: aparece a webcam flutuante.
        if (!isChangingConfigurations && !isFinishing && !inPip && Settings.canDrawOverlays(this)) {
            StudioService.instance?.showOverlays()
        }
        Studio.removeListener(listener)
        ui.removeCallbacks(poll)
        super.onStop()
    }

    private val poll = object : Runnable {
        override fun run() {
            val e = engine
            val st = e?.statusText()
            pill.visibility = if (st != null && !clean) View.VISIBLE else View.GONE
            pill.text = if (inPip) compactStatus(e) else st ?: ""
            pill.textSize = if (inPip) 10f else 13f
            val state = "${e?.rtmp != null}|${e?.recorder != null}|${e?.isEncoding == true}"
            if (state != pipState) {
                pipState = state
                try { setPictureInPictureParams(pipParams()) } catch (_: Exception) {}
            }
            val live = e?.rtmp != null
            btnLive.text = if (live) "Encerrar" else "Ao vivo"
            btnLive.backgroundTintList = ColorStateList.valueOf(if (live) Color.parseColor("#3A3D45") else Color.parseColor("#FF4D4F"))
            btnRec.setIconResource(if (e?.recorder != null) R.drawable.ic_stop else R.drawable.ic_rec)
            btnShare.iconTint = ColorStateList.valueOf(Color.parseColor(if (e?.lan != null) "#FFD54F" else "#EDEDED"))
            shareRefresh?.invoke()
            if (StudioService.instance == null && engine != null) { finish(); return }
            if (e != null) autoAspect(e)
            if (sourcesBody != null && panel == PANEL_SOURCES) {
                val sig = sourcesSig()
                if (sig != lastSourcesSig) fillSources()
                val layers = Studio.current().layers
                for ((id, tv) in timerViews) layers.firstOrNull { it.id == id }?.let { tv.text = label(it) }
            }
            ui.postDelayed(this, 500)
        }
    }

    private val lastAspect = HashMap<String, Float>()

    /**
     * Mesma proporção da imagem da fonte nos dois formatos (nunca esticada). Se a caixa estiver
     * com outra proporção (a fonte girou, mudou de tamanho, foi copiada…), ela é corrigida
     * mantendo a largura e o centro. Cortar continua valendo (o corte entra na proporção).
     */
    private fun autoAspect(e: Engine) {
        if (e.interacting) return
        for (vert in booleanArrayOf(false, true)) for (l in Studio.layersOf(vert)) {
            if (l.fill || l.type.isDynamicText) continue
            if (l.type != SourceType.REMOTE_CAMERA && l.type != SourceType.LOCAL_CAMERA && l.type != SourceType.SCREEN &&
                l.type != SourceType.IMAGE && l.type != SourceType.VIDEO) continue
            if (l.w > 1.001f || l.h > 1.001f || l.w <= 0f || l.h <= 0f) continue // fundo que cobre a tela
            val a = e.contentAspect(l, vert) ?: continue
            val ratio = if (vert) 9f / 16f else 16f / 9f
            val af = a / ratio
            if (kotlin.math.abs((l.w / l.h) / af - 1f) < 0.02f) continue
            Studio.updateLayerFor(l.id, vert) {
                var w = it.w
                var h = w / af
                if (h > 1f) { h = 1f; w = af }
                if (w > 1f) { w = 1f; h = 1f / af }
                val cx = it.x + it.w / 2f
                val cy = it.y + it.h / 2f
                it.copy(x = (cx - w / 2f).coerceIn(0f, 1f - w), y = (cy - h / 2f).coerceIn(0f, 1f - h), w = w, h = h)
            }
        }
    }

    /** Tela do tablet girou: cabe inteira (sem esticar) na área que ocupava. */
    private fun fitScreenIn(l: Layer, vertical: Boolean, a: Float) {
        val r = if (vertical) 9f / 16f else 16f / 9f
        val af = a / r // proporção em frações da tela do estúdio
        Studio.updateLayerFor(l.id, vertical) {
            if (it.w >= 0.98f || it.h >= 0.98f) {
                val w = if (af >= 1f) 1f else af
                val h = if (af >= 1f) 1f / af else 1f
                it.copy(x = (1f - w) / 2f, y = (1f - h) / 2f, w = w, h = h)
            } else {
                val area = it.w * it.h
                var w = kotlin.math.sqrt(area * af)
                var h = kotlin.math.sqrt(area / af)
                val k = minOf(1f, 1f / w, 1f / h)
                w *= k; h *= k
                val cx = it.x + it.w / 2f
                val cy = it.y + it.h / 2f
                it.copy(x = (cx - w / 2f).coerceIn(0f, 1f - w), y = (cy - h / 2f).coerceIn(0f, 1f - h), w = w, h = h)
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---------- Cenas ----------

    private fun refresh() {
        sceneBar.removeAllViews()
        Studio.scenes.forEachIndexed { i, sc ->
            val b = MaterialButton(this)
            b.text = sc.name
            b.isAllCaps = false
            b.textSize = 13f
            b.insetTop = 0; b.insetBottom = 0
            b.minHeight = dp(36); b.minimumHeight = dp(36)
            b.cornerRadius = dp(18)
            b.setPadding(dp(14), 0, dp(14), 0)
            val sel = i == Studio.currentIndex
            b.backgroundTintList = ColorStateList.valueOf(if (sel) Color.WHITE else Color.parseColor("#2A2D35"))
            b.setTextColor(if (sel) Color.BLACK else Color.parseColor("#EDEDED"))
            b.setOnClickListener { Studio.selectSceneBoth(i) } // troca a cena nos dois formatos
            b.setOnLongClickListener { sceneMenu(i); true }
            sceneBar.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(6) })
        }
        val add = MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle)
        add.setIconResource(R.drawable.ic_add)
        add.iconTint = ColorStateList.valueOf(Color.parseColor("#EDEDED"))
        add.contentDescription = "Nova cena"
        add.setOnClickListener { Studio.addScene() }
        sceneBar.addView(add)
        if (panel == PANEL_SOURCES) fillSources()
    }

    private fun sceneMenu(i: Int) {
        MaterialAlertDialogBuilder(this)
            .setTitle(Studio.scenes[i].name)
            .setItems(arrayOf("Renomear", "Duplicar", "Excluir")) { _, w ->
                when (w) {
                    0 -> prompt("Nome da cena", Studio.scenes[i].name) { Studio.renameScene(i, it) }
                    1 -> Studio.duplicateScene(i)
                    2 -> if (!Studio.deleteScene(i)) toast("É preciso ter pelo menos uma cena.")
                }
            }.show()
    }

    private fun prompt(title: String, value: String, ok: (String) -> Unit) {
        val e = EditText(this).apply { setText(value); setSelection(value.length) }
        val box = LinearLayout(this).apply { setPadding(dp(22), dp(8), dp(22), 0); addView(e, LinearLayout.LayoutParams(-1, -2)) }
        MaterialAlertDialogBuilder(this).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> val t = e.text.toString().trim(); if (t.isNotEmpty()) ok(t) }
            .setNegativeButton("Cancelar", null).show()
    }

    // ---------- Toque na prévia: selecionar, mover, redimensionar ----------

    private var dragId: String? = null
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var handle = -1
    private var startLayer: Layer? = null
    private var scaling = false
    private var moved = false
    private var cropMode = false
        set(v) { field = v; engine?.cropMode = v }

    private fun setupTouch() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                scaling = true
                return Studio.selected() != null
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                val sel = Studio.selected() ?: return false
                val f = d.scaleFactor
                Studio.updateLayer(sel.id, save = false, notify = false) {
                    val nw = (it.w * f).coerceIn(0.05f, 3f)
                    val nh = (it.h * f).coerceIn(0.05f, 3f)
                    val cx = it.x + it.w / 2
                    val cy = it.y + it.h / 2
                    capCam(it.copy(x = cx - nw / 2, y = cy - nh / 2, w = nw, h = nh))
                }
                moved = true
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) {
                if (clean || moved || scaling) return
                val rg = touchRegion ?: return
                val hit = Studio.hitTest((e.x - rg.x) / rg.w, (e.y - rg.y) / rg.h) ?: return
                Studio.select(hit.id)
                elementMenu(hit)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (clean) { setClean(false); return true }
                Studio.selected()?.let { toggleFull(it) }
                return true
            }
        })
        preview.setOnTouchListener { v, e ->
            if (inPip) return@setOnTouchListener false
            gestures.onTouchEvent(e)
            if (clean) return@setOnTouchListener true
            scale.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) pickRegion(v, e.x, e.y)
            val rg = touchRegion
            val nx = if (rg != null && rg.w > 0) (e.x - rg.x) / rg.w else e.x / v.width
            val ny = if (rg != null && rg.h > 0) (e.y - rg.y) / rg.h else e.y / v.height
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    engine?.interacting = true
                    scaling = false; moved = false
                    downX = nx; downY = ny; lastX = nx; lastY = ny
                    val sel = Studio.selected()
                    handle = if (sel != null && sel.visible) hitHandle(sel, nx, ny, rg?.w ?: v.width, rg?.h ?: v.height) else -1
                    if (handle >= 0) {
                        startLayer = sel
                        dragId = sel!!.id
                    } else {
                        val hit = Studio.hitTest(nx, ny)
                        if (hit?.id != Studio.selectedId) cropMode = false
                        Studio.select(hit?.id)
                        dragId = hit?.id
                        startLayer = hit
                    }
                }
                MotionEvent.ACTION_MOVE -> if (!scaling && e.pointerCount == 1) {
                    val id = dragId
                    val s0 = startLayer
                    if (id != null && s0 != null) {
                        val dx = nx - downX
                        val dy = ny - downY
                        Studio.updateLayer(id, save = false, notify = false) {
                            when {
                                handle >= 0 && cropMode -> cropDrag(s0, handle, dx, dy)
                                handle >= 0 -> resizeDrag(s0, handle, dx, dy)
                                else -> snap(it.copy(x = s0.x + dx, y = s0.y + dy), nx - lastX, ny - lastY)
                            }
                        }
                        moved = true
                    }
                    lastX = nx; lastY = ny
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    engine?.interacting = false
                    if (moved) Studio.save()
                    dragId = null
                    engine?.guideX = -1f
                    engine?.guideY = -1f
                }
            }
            true
        }
    }

    /** Qual alça (0..7) está sob o dedo, ou -1. */
    private fun hitHandle(l: Layer, nx: Float, ny: Float, vw: Int, vh: Int): Int {
        val tx = dp(26).toFloat() / vw
        val ty = dp(26).toFloat() / vh
        val pts = Engine.handlePoints(l)
        var best = -1
        var bestD = Float.MAX_VALUE
        for (i in pts.indices) {
            val ddx = (pts[i].first - nx) / tx
            val ddy = (pts[i].second - ny) / ty
            val d = ddx * ddx + ddy * ddy
            if (d <= 1f && d < bestD) { best = i; bestD = d }
        }
        return best
    }

    /** Redimensiona pelas alças. Cantos mantêm a proporção; bordas esticam um lado. */
    private fun resizeDrag(s: Layer, h: Int, dx: Float, dy: Float): Layer {
        val min = 0.04f
        val ratio = s.h / s.w
        var x0 = s.x; var y0 = s.y; var x1 = s.x + s.w; var y1 = s.y + s.h
        when (h) {
            0 -> { val w = (s.w - dx).coerceAtLeast(min); x0 = x1 - w; y0 = y1 - w * ratio }
            2 -> { val w = (s.w + dx).coerceAtLeast(min); x1 = x0 + w; y0 = y1 - w * ratio }
            4 -> { val w = (s.w + dx).coerceAtLeast(min); x1 = x0 + w; y1 = y0 + w * ratio }
            6 -> { val w = (s.w - dx).coerceAtLeast(min); x0 = x1 - w; y1 = y0 + w * ratio }
            1 -> y0 = minOf(s.y + dy, y1 - min)
            5 -> y1 = maxOf(s.y + s.h + dy, y0 + min)
            7 -> x0 = minOf(s.x + dx, x1 - min)
            3 -> x1 = maxOf(s.x + s.w + dx, x0 + min)
        }
        return capCam(s.copy(x = x0, y = y0, w = x1 - x0, h = y1 - y0))
    }

    /** Câmeras nunca ficam maiores que a cena do estúdio e não saem dela. */
    private fun capCam(l: Layer): Layer {
        if (l.type != SourceType.REMOTE_CAMERA && l.type != SourceType.LOCAL_CAMERA) return l
        if (l.w <= 0f || l.h <= 0f) return l
        val k = minOf(1f, 1f / l.w, 1f / l.h)
        val w = l.w * k
        val h = l.h * k
        return l.copy(w = w, h = h, x = l.x.coerceIn(0f, 1f - w), y = l.y.coerceIn(0f, 1f - h))
    }

    /** Corta a imagem pelas alças: a camada encolhe sem deformar o conteúdo. */
    private fun cropDrag(s: Layer, h: Int, dx: Float, dy: Float): Layer {
        val fx = 1f - s.cropL - s.cropR
        val fy = 1f - s.cropT - s.cropB
        var l = s
        if (h == 0 || h == 6 || h == 7) {
            val d = dx.coerceIn(-s.cropL * s.w / fx, s.w - 0.04f)
            l = l.copy(x = s.x + d, w = l.w - d, cropL = (s.cropL + d / s.w * fx).coerceAtLeast(0f))
        }
        if (h == 2 || h == 3 || h == 4) {
            val d = (-dx).coerceIn(-s.cropR * s.w / fx, s.w - 0.04f)
            l = l.copy(w = l.w - d, cropR = (s.cropR + d / s.w * fx).coerceAtLeast(0f))
        }
        if (h == 0 || h == 1 || h == 2) {
            val d = dy.coerceIn(-s.cropT * s.h / fy, s.h - 0.04f)
            l = l.copy(y = s.y + d, h = l.h - d, cropT = (s.cropT + d / s.h * fy).coerceAtLeast(0f))
        }
        if (h == 4 || h == 5 || h == 6) {
            val d = (-dy).coerceIn(-s.cropB * s.h / fy, s.h - 0.04f)
            l = l.copy(h = l.h - d, cropB = (s.cropB + d / s.h * fy).coerceAtLeast(0f))
        }
        return l
    }

    private fun resetCrop(l: Layer) {
        val fx = 1f - l.cropL - l.cropR
        val fy = 1f - l.cropT - l.cropB
        val fullW = l.w / fx
        val fullH = l.h / fy
        Studio.updateLayer(l.id) {
            it.copy(x = l.x - l.cropL * fullW, y = l.y - l.cropT * fullH, w = fullW, h = fullH, cropL = 0f, cropT = 0f, cropR = 0f, cropB = 0f)
        }
    }

    /** Ajusta a camada à proporção original da imagem (mantém a largura). */
    private fun fitAspectIn(l: Layer, vertical: Boolean, a: Float) {
        val ratio = if (vertical) 9f / 16f else 16f / 9f
        Studio.updateLayerFor(l.id, vertical) {
            var w = it.w
            var h = w * ratio / a
            if (h > 1f) { h = 1f; w = a / ratio }
            it.copy(w = w, h = h)
        }
    }

    private fun fitAspect(l: Layer) {
        val a = engine?.contentAspect(l) ?: run { toast("Aguardando imagem da fonte…"); return }
        val ratio = if (Studio.editV) 9f / 16f else 16f / 9f // largura/altura da tela em edição
        Studio.updateLayer(l.id) {
            var w = it.w
            var h = w * ratio / a
            if (h > 1f) { h = 1f; w = a / ratio }
            it.copy(w = w, h = h)
        }
    }

    /** Ímã suave nas bordas da tela. */
    /** Ímã nas bordas e no centro da cena, com linhas-guia (só na prévia). */
    @Suppress("UNUSED_PARAMETER")
    private fun snap(l: Layer, dx: Float, dy: Float): Layer {
        val t = 0.010f
        var x = l.x
        var y = l.y
        var gx = -1f
        var gy = -1f
        when {
            kotlin.math.abs(x + l.w / 2 - 0.5f) < t -> { x = 0.5f - l.w / 2; gx = 0.5f }
            kotlin.math.abs(x) < t -> { x = 0f; gx = 0f }
            kotlin.math.abs(x + l.w - 1f) < t -> { x = 1f - l.w; gx = 1f }
        }
        when {
            kotlin.math.abs(y + l.h / 2 - 0.5f) < t -> { y = 0.5f - l.h / 2; gy = 0.5f }
            kotlin.math.abs(y) < t -> { y = 0f; gy = 0f }
            kotlin.math.abs(y + l.h - 1f) < t -> { y = 1f - l.h; gy = 1f }
        }
        engine?.guideX = gx
        engine?.guideY = gy
        return l.copy(x = x, y = y)
    }

    private fun toggleFull(l: Layer) {
        val isFull = l.x == 0f && l.y == 0f && l.w == 1f && l.h == 1f
        Studio.updateLayer(l.id) {
            if (isFull) it.copy(x = 0.6f, y = 0.6f, w = 0.36f, h = 0.36f) else it.copy(x = 0f, y = 0f, w = 1f, h = 1f)
        }
    }

    // ---------- Tela limpa (para o Meet) ----------

    /** As cenas rolam de lado e ocupam só o espaço que sobra: os botões sempre aparecem. */
    private fun fitBar() {
        if (!::bar.isInitialized) return
        val scroll = findViewById<com.luizpaulo.estudiolive.util.MaxHScrollView>(R.id.sceneScroll) ?: return
        val parentW = (bar.parent as? View)?.width ?: 0
        if (parentW <= 0) return
        val g = bar as android.view.ViewGroup
        val lp = bar.layoutParams as android.view.ViewGroup.MarginLayoutParams
        var others = bar.paddingStart + bar.paddingEnd
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i)
            if (c === scroll || c.visibility == View.GONE) continue
            val m = c.layoutParams as? android.view.ViewGroup.MarginLayoutParams
            others += c.measuredWidth + (m?.leftMargin ?: 0) + (m?.rightMargin ?: 0)
        }
        val max = (parentW - lp.leftMargin - lp.rightMargin - others - dp(4)).coerceAtLeast(dp(90))
        if (scroll.maxWidthPx != max) {
            scroll.maxWidthPx = max
            scroll.post { scroll.requestLayout() }
        }
    }

    private fun updatePreviewPadding() {
        if (!::previewBox.isInitialized || !::bar.isInitialized) return
        val pad = if (bar.visibility == View.VISIBLE && bar.height > 0) bar.height + dp(20) else 0
        if (previewBox.paddingBottom != pad) previewBox.setPadding(0, 0, 0, pad)
    }

    private fun setClean(on: Boolean) {
        clean = on
        engine?.showSelection = !on
        bar.visibility = if (on || inPip) View.GONE else View.VISIBLE
        updatePreviewPadding()
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
            toast("Toque duas vezes para voltar")
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
        poll.run()
    }

    // ---------- Prévia flutuante (picture-in-picture) ----------

    private fun compactStatus(e: Engine?): String {
        val parts = mutableListOf<String>()
        if (e?.rtmp != null) parts += if (e.rtmp?.live == true) "AO VIVO" else "CONECTANDO"
        if (e?.recorder != null) parts += "REC"
        return "● " + parts.joinToString(" · ")
    }

    private fun pipAction(code: Int, a: String, icon: Int, title: String): RemoteAction {
        val pi = PendingIntent.getBroadcast(
            this, code, Intent(ACTION_PIP).setPackage(packageName).putExtra("a", a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return RemoteAction(Icon.createWithResource(this, icon), title, title, pi)
    }

    private fun pipParams(): PictureInPictureParams {
        val e = engine
        val rec = e?.recorder != null
        val live = e?.rtmp != null
        val b = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        b.setActions(listOf(
            pipAction(10, "rec", if (rec) R.drawable.ic_stop else R.drawable.ic_rec, if (rec) "Parar gravação" else "Gravar"),
            pipAction(11, "live", if (live) R.drawable.ic_live_stop else R.drawable.ic_live, if (live) "Encerrar transmissão" else "Transmitir"),
        ))
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(!Settings.canDrawOverlays(this))
            b.setSeamlessResizeEnabled(false)
        }
        return b.build()
    }

    private fun enterPip() {
        try {
            if (!enterPictureInPictureMode(pipParams())) toast("Ative \"Picture-in-picture\" para o app nas configurações do Android.")
        } catch (e: Exception) {
            toast("Este aparelho não permite prévia flutuante.")
        }
    }

    /** Botão de transmissão da janelinha (sem diálogos). */
    private fun pipLive() {
        StudioControl.toggle(this, StudioControl.LIVE)
        ui.postDelayed({ poll.run() }, 300)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && !Settings.canDrawOverlays(this)) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        closePanel()
        bar.visibility = if (inPip || clean) View.GONE else View.VISIBLE
        engine?.showSelection = !inPip && !clean
        poll.run()
    }

    // ---------- Fontes ----------

    /** Abre o painel lateral (desliza da direita). */
    private fun openPanel(mode: Int, title: String) {
        audioMeters?.let { ui.removeCallbacks(it) }
        audioMeters = null
        panel = mode
        sideTitle.text = title
        sideBody.removeAllViews()
        sideBody.setPadding(dp(16), dp(4), dp(16), dp(20))
        if (side.visibility != View.VISIBLE) {
            side.visibility = View.VISIBLE
            side.translationX = dp(380).toFloat()
            side.animate().translationX(0f).setDuration(180).start()
        }
    }

    private fun closePanel() {
        if (panel == PANEL_NONE) return
        panel = PANEL_NONE
        sourcesBody = null
        audioMeters?.let { ui.removeCallbacks(it) }
        audioMeters = null
        side.animate().translationX(dp(380).toFloat()).setDuration(160).withEndAction { side.visibility = View.GONE }.start()
    }

    private fun showSources() {
        if (panel == PANEL_SOURCES) { closePanel(); return }
        openPanel(PANEL_SOURCES, "Fontes")
        sourcesBody = sideBody
        fillSources()
    }

    private fun fillSources() {
        val body = sourcesBody ?: return
        body.removeAllViews()
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = Studio.current().name
            textSize = 17f
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(MaterialButton(this).apply {
            text = "Adicionar"
            setIconResource(R.drawable.ic_add)
            isAllCaps = false
            setOnClickListener { addSourceMenu() }
        })
        body.addView(header)
        val groups = Studio.groups()
        if (groups.isNotEmpty()) {
            val row = LinearLayout(this)
            for (g in groups) {
                val on = Studio.isGroupShowing(g)
                row.addView(miniBtn((if (on) "■ " else "▶ ") + g, on) { Studio.trigger(g); ui.postDelayed({ fillSources() }, 80) },
                    LinearLayout.LayoutParams(-2, dp(38)).apply { marginEnd = dp(6) })
            }
            body.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row); setPadding(0, dp(8), 0, 0) })
        }

        timerViews.clear()
        lastSourcesSig = sourcesSig()
        val layers = Studio.viewLayers().asReversed()
        if (layers.isEmpty()) {
            body.addView(TextView(this).apply {
                text = "Nenhuma fonte nesta cena."
                setTextColor(Color.parseColor("#9A9DA6"))
                setPadding(0, dp(16), 0, dp(8))
            })
        }
        for (l in layers) {
            val sel = l.id == Studio.selectedId
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(2), dp(4), dp(2))
                setBackgroundResource(if (sel) R.drawable.row_sel else R.drawable.row_bg)
                setOnClickListener { cropMode = false; Studio.select(if (sel) null else l.id) }
                setOnLongClickListener { Studio.select(l.id); elementMenu(l); true }
            }
            val name = TextView(this).apply {
                text = label(l)
                setTextColor(if (l.visible) Color.WHITE else Color.parseColor("#777A82"))
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            if (l.type == SourceType.TIMER) timerViews[l.id] = name
            row.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            // Atalhos rápidos na própria linha
            if (l.type == SourceType.TIMER && l.timerMode != "clock") {
                val run = Timers.isRunning(l.linkKey)
                row.addView(miniBtn(if (run) "⏸" else "▶", run) { Timers.toggle(l.linkKey); fillSources() }, LinearLayout.LayoutParams(dp(40), dp(34)).apply { marginEnd = dp(4) })
                row.addView(miniBtn("↺", false) {
                    Timers.reset(l.linkKey)
                    if (l.temp && Studio.isShowing(l)) Timers.start(l.linkKey)
                    fillSources()
                }, LinearLayout.LayoutParams(dp(40), dp(34)).apply { marginEnd = dp(4) })
            }
            if (l.temp) {
                val on = Studio.isShowing(l)
                row.addView(miniBtn(if (on) "Ocultar" else "Mostrar", on) { Studio.toggle(l); ui.postDelayed({ fillSources() }, 80) },
                    LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(2) })
            } else {
                row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                    setIconResource(if (l.visible) R.drawable.ic_eye else R.drawable.ic_eye_off)
                    iconTint = ColorStateList.valueOf(Color.parseColor("#EDEDED"))
                    setOnClickListener { Studio.updateLayer(l.id) { it.copy(visible = !it.visible) } }
                })
            }
            body.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            if (sel) body.addView(layerActions(l))
        }
    }

    private val timerViews = HashMap<String, TextView>()
    private var lastSourcesSig = ""

    /** Muda quando algum elemento aparece/some ou um cronômetro pausa/continua. */
    private fun sourcesSig(): String = Studio.current().layers.joinToString(",") {
        "${it.id}:${if (it.temp && Studio.isShowing(it)) 1 else 0}${if (it.type == SourceType.TIMER && Timers.isRunning(it.linkKey)) 1 else 0}" +
            (if (it.type == SourceType.VIDEO) com.luizpaulo.estudiolive.engine.VideoStatus.text[it.param] ?: "" else "")
    }

    /** Botão pequeno em forma de pílula (amarelo = ligado). */
    private fun miniBtn(t: String, on: Boolean, f: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 13f
        gravity = Gravity.CENTER
        maxLines = 1
        setTextColor(if (on) Color.BLACK else Color.WHITE)
        typeface = if (on) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(17).toFloat()
            setColor(if (on) Color.parseColor("#FFD54F") else Color.parseColor("#2A2D35"))
        }
        setPadding(dp(12), 0, dp(12), 0)
        setOnClickListener { f() }
    }

    private fun label(l: Layer): String = (if (l.temp) "⏱ " else "") + when (l.type) {
        SourceType.TIMER -> l.name + "  " + Timers.text(l)
        SourceType.REMOTE_CAMERA -> l.name + if (RemoteStatus.connected[l.param] == true) "" else "  (aguardando)"
        SourceType.VIDEO -> l.name + (com.luizpaulo.estudiolive.engine.VideoStatus.text[l.param]?.let { "  ($it)" } ?: "  (abrindo)")
        else -> l.name
    }

    /**
     * Ações da camada selecionada: uma linha só com o essencial.
     * O resto fica em "Mais" (posição, ordem, giro, efeitos).
     * Mover e redimensionar continuam direto na prévia (arrastar / alças / pinça).
     */
    private fun layerActions(l: Layer): View {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2), dp(8), dp(2), dp(2)) }
        fun add(icon: Int, t: String, on: Boolean = false, f: (View) -> Unit) {
            lateinit var v: View
            v = iconAction(icon, t, on) { f(v) }
            row.addView(v, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) })
        }

        val edit: (() -> Unit)? = when (l.type) {
            SourceType.TIMER -> { { timerDialog(l, l.temp) } }
            SourceType.LOWER_THIRD -> { { lowerThirdDialog(l) } }
            SourceType.CAPTIONS -> { { captionsDialog(l) } }
            SourceType.VIDEO -> { { videoDialog(l) } }
            SourceType.TEXT -> { { textDialog(l) } }
            SourceType.REMOTE_CAMERA -> { { remoteDialog(l) } }
            SourceType.SCREEN -> { { if (engine?.projection == null) requestProjection({}) else switchScreen() } }
            SourceType.COLOR -> { {
                pickColor("Cor de fundo", l.color) { c -> Prefs.setLastColor(this, c); Studio.updateLayer(l.id, sources = true) { it.copy(color = c, name = "Fundo ${hex(c)}") } }
            } }
            else -> null
        }
        val editName = when {
            l.type == SourceType.SCREEN -> if (engine?.projection == null) "Espelhar a tela" else "Trocar app/tela"
            l.type == SourceType.REMOTE_CAMERA -> "Endereço (IP) da câmera"
            else -> "Editar"
        }
        val editIcon = when (l.type) {
            SourceType.SCREEN -> R.drawable.ic_cast
            SourceType.REMOTE_CAMERA -> R.drawable.ic_a_ip
            else -> R.drawable.ic_a_edit
        }
        if (edit != null) add(editIcon, editName, l.type == SourceType.SCREEN && engine?.projection == null) { edit() }
        if (!l.type.isDynamicText) add(R.drawable.ic_a_crop, "Cortar", cropMode) {
            cropMode = !cropMode
            if (cropMode) toast("Arraste as alças amarelas para cortar")
            fillSources()
        }
        add(R.drawable.ic_a_front, "Trazer para a frente") { Studio.moveLayerTo(l.id, top = true) }
        add(R.drawable.ic_a_more, "Mais opções") { moreMenu(l, it) }
        add(R.drawable.ic_a_delete, "Remover") { Studio.removeLayer(l.id) }
        return row
    }

    /** Gira 90° e troca largura/altura da caixa (em pixels), para a imagem girar sem achatar. */
    private fun rotate90(l: Layer) {
        val k = if (Studio.editV) 9f / 16f else 16f / 9f // largura/altura da tela em edição
        Studio.updateLayer(l.id) {
            var nw = it.h / k
            var nh = it.w * k
            val s = minOf(1f, 1f / nw, 1f / nh)
            nw *= s; nh *= s
            val cx = it.x + it.w / 2f
            val cy = it.y + it.h / 2f
            it.copy(rotation = (it.rotation + 90) % 360,
                x = (cx - nw / 2f).coerceIn(0f, 1f - nw), y = (cy - nh / 2f).coerceIn(0f, 1f - nh), w = nw, h = nh)
        }
    }

    /** Botão redondo de ícone (amarelo = ligado). Segurar mostra o nome. */
    private fun iconAction(icon: Int, desc: String, on: Boolean, f: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(if (on) Color.BLACK else Color.WHITE)
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(21).toFloat()
            setColor(Color.parseColor(if (on) "#FFD54F" else "#2A2D35"))
        }
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = desc
        androidx.appcompat.widget.TooltipCompat.setTooltipText(this, desc)
        setOnClickListener { f() }
    }

    /** Uma ação do menu "Mais": ícone, nome e explicação (usada na ajuda). */
    private class Act(val icon: Int, val name: String, val help: String, val on: Boolean = false, val run: () -> Unit)

    private fun moreActions(l: Layer): List<Act> {
        val a = ArrayList<Act>()
        a += Act(R.drawable.ic_a_corner, "Próximo canto", "Leva o elemento para o próximo canto da cena (↘ ↙ ↖ ↗), encostado na borda.") { nextCorner(l) }
        a += Act(R.drawable.ic_a_full, "Tela toda", "Ocupa a cena inteira. Toque de novo para voltar ao tamanho anterior.") { toggleFull(l) }
        a += Act(R.drawable.ic_a_aspect, "Proporção", "Ajusta a caixa à proporção real da imagem (sem esticar).") { fitAspect(l) }
        a += Act(R.drawable.ic_a_fill, if (l.fill) "Esticar" else "Preencher",
            "Preencher: a imagem cobre a caixa toda, cortando as sobras. Esticar: mostra a imagem inteira dentro da caixa.", l.fill) {
            Studio.updateLayer(l.id) { it.copy(fill = !it.fill) }
        }
        if (l.hasCrop) a += Act(R.drawable.ic_a_uncrop, "Tirar corte", "Desfaz o corte e mostra a imagem inteira de novo.") { resetCrop(l) }
        a += Act(R.drawable.ic_a_rotate, "Girar 90°", "Gira o elemento um quarto de volta (a caixa vira de deitada para em pé, ou o contrário).") { rotate90(l) }
        a += Act(R.drawable.ic_a_mirror, "Espelhar", "Inverte a imagem como num espelho (esquerda ↔ direita).", l.mirror) {
            Studio.updateLayer(l.id) { it.copy(mirror = !it.mirror) }
        }
        a += Act(R.drawable.ic_a_round, "Cantos", "Arredonda os cantos (cada toque arredonda mais; no fim volta a reto).", l.corner > 0.01f) {
            val steps = listOf(0f, 0.08f, 0.18f, 0.5f)
            val i = steps.indexOfFirst { kotlin.math.abs(it - l.corner) < 0.01f }
            Studio.updateLayer(l.id) { it.copy(corner = steps[(i + 1) % steps.size]) }
        }
        a += Act(R.drawable.ic_a_opacity, "Opacidade", "Deixa o elemento mais transparente, desfocado, ou ajusta o tamanho fino.") { looksDialog(l) }
        if (l.type == SourceType.VIDEO || l.type == SourceType.IMAGE || l.type == SourceType.SCREEN ||
            l.type == SourceType.LOCAL_CAMERA || l.type == SourceType.REMOTE_CAMERA)
            a += Act(R.drawable.ic_a_chroma, "Chroma key", "Remove uma cor (ex.: fundo verde) só deste elemento, deixando-o transparente.", l.chroma) { chromaDialog(l) }
        a += Act(R.drawable.ic_a_appear, "Aparição", "Faz o elemento entrar e sair com animação, por atalho (temporário).", l.temp) { appearDialog(l) }
        a += Act(R.drawable.ic_a_up, "Subir camada", "Passa o elemento uma camada para cima (fica na frente do de cima).") { Studio.moveLayer(l.id, 1) }
        a += Act(R.drawable.ic_a_down, "Descer camada", "Passa o elemento uma camada para baixo.") { Studio.moveLayer(l.id, -1) }
        a += Act(R.drawable.ic_a_back, "Para trás", "Manda o elemento para o fundo, atrás de todos.") { Studio.moveLayerTo(l.id, top = false) }
        a += Act(R.drawable.ic_a_send, "Outro formato", "Copia o elemento para o formato ${if (Studio.editV) "horizontal" else "vertical"}, na posição equivalente.") {
            Studio.reuseInOther(l.id); toast("Enviado para o outro formato")
        }
        return a
    }

    /** "Mais": grade de ícones com nome, e um botão de ajuda que explica cada um. */
    private fun moreMenu(l: Layer, anchor: View) {
        val acts = moreActions(l)
        lateinit var d: androidx.appcompat.app.AlertDialog
        val grid = android.widget.GridLayout(this).apply { columnCount = 4; setPadding(dp(12), dp(8), dp(12), dp(4)) }
        for (a in acts) {
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(10), dp(4), dp(8))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(Color.parseColor(if (a.on) "#3A3320" else "#24262D"))
                }
                setOnClickListener { d.dismiss(); a.run() }
            }
            tile.addView(ImageView(this).apply {
                setImageResource(a.icon)
                imageTintList = ColorStateList.valueOf(Color.parseColor(if (a.on) "#FFD54F" else "#FFFFFF"))
            }, LinearLayout.LayoutParams(dp(26), dp(26)))
            tile.addView(TextView(this).apply {
                text = a.name; textSize = 11.5f; gravity = Gravity.CENTER; maxLines = 2
                setTextColor(Color.parseColor("#D7D9DE")); setPadding(0, dp(6), 0, 0)
            })
            grid.addView(tile, android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED),
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
            ).apply { width = 0; setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
        d = MaterialAlertDialogBuilder(this).setTitle(label(l))
            .setView(android.widget.ScrollView(this).apply { addView(grid) })
            .setNeutralButton("? O que cada ícone faz") { _, _ -> iconHelp(l) }
            .setNegativeButton("Fechar", null)
            .create()
        d.show()
    }

    /** Explica cada ícone (os da linha principal e os do "Mais"). */
    private fun iconHelp(l: Layer) {
        val main = listOf(
            Triple(R.drawable.ic_a_edit, "Editar", "Muda o conteúdo: texto, cronômetro, vídeo, cor…"),
            Triple(R.drawable.ic_cast, "Espelhar / trocar", "Na tela do tablet: começa o espelhamento ou escolhe outro app/tela."),
            Triple(R.drawable.ic_a_ip, "Endereço da câmera", "Na câmera do celular: conecta pelo IP."),
            Triple(R.drawable.ic_a_crop, "Cortar", "Mostra alças amarelas para cortar as bordas da imagem."),
            Triple(R.drawable.ic_a_front, "Trazer para a frente", "Coloca o elemento na frente de todos."),
            Triple(R.drawable.ic_a_more, "Mais opções", "Abre as outras ferramentas."),
            Triple(R.drawable.ic_a_delete, "Remover", "Apaga o elemento deste formato."),
        )
        val list = vbox()
        fun row(icon: Int, name: String, help: String) {
            val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            r.addView(ImageView(this).apply {
                setImageResource(icon); imageTintList = ColorStateList.valueOf(Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.parseColor("#2A2D35")) }
                scaleType = ImageView.ScaleType.CENTER
            }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
            r.addView(TextView(this).apply {
                text = android.text.SpannableStringBuilder().apply {
                    append(name, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0)
                    append("\n"); append(help)
                }
                setTextColor(Color.parseColor("#D7D9DE")); textSize = 13.5f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            list.addView(r)
        }
        for ((i, n, h) in main) row(i, n, h)
        for (a in moreActions(l)) row(a.icon, a.name, a.help)
        MaterialAlertDialogBuilder(this).setTitle("O que cada ícone faz")
            .setView(android.widget.ScrollView(this).apply { addView(list) })
            .setPositiveButton("Entendi", null)
            .show()
    }

    /** Opacidade, desfoque e tamanho fino, ao vivo. */
    private fun looksDialog(l: Layer) {
        val box = vbox()
        fun slider(title: String, value: Float, set: (Layer, Float) -> Layer) {
            box.addView(label(title))
            box.addView(SeekBar(this).apply {
                max = 100; progress = (value * 100).toInt().coerceIn(0, 100)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) {
                        if (u) Studio.updateLayer(l.id, save = false, notify = false) { set(it, p / 100f) }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) {}
                    override fun onStopTrackingTouch(sb: SeekBar) {}
                })
            })
        }
        slider("Opacidade", l.opacity) { it, v -> it.copy(opacity = v.coerceAtLeast(0.05f)) }
        slider("Desfoque", l.blur) { it, v -> it.copy(blur = v) }
        slider("Tamanho", l.w) { it, v ->
            val nw = v.coerceAtLeast(0.02f)
            val nh = nw * it.h / it.w
            it.copy(x = it.x + it.w / 2 - nw / 2, y = it.y + it.h / 2 - nh / 2, w = nw, h = nh)
        }
        dialog("Ajustes de ${l.name}", box) { Studio.save() }
    }

    // ---------- Transmitir para a rede ----------

    private var shareRefresh: (() -> Unit)? = null

    private fun startShare() {
        val e = engine ?: return
        if (com.luizpaulo.estudiolive.net.LanShare.localIp() == null) {
            toast("Conecte o tablet a uma rede Wi-Fi (ou ligue o roteador do tablet)")
            return
        }
        chooseTargets("Transmitir na rede") { ts ->
            val go = {
                var ok = true
                for (v in ts) ok = (engine?.startLan(v) == true) && ok
                if (engine?.lan != null) shareDialog() else toast("Não foi possível iniciar a transmissão na rede")
            }
            // Como na gravação: se a cena tem a tela do tablet, escolhe primeiro o app (ou a tela inteira).
            if (StudioControl.hasScreen() && e.projection == null) requestProjection(go, { go() }) else go()
        }
    }

    /** IP + QR code para os outros aparelhos, troca de cena e botão de finalizar. */
    private fun shareDialog() {
        val e = engine ?: return
        val box = vbox().apply { gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(TextView(this).apply {
            text = "No outro aparelho, conectado ao mesmo Wi-Fi, abra o navegador e digite o endereço ou leia o QR code:"
            setTextColor(Color.parseColor("#B8BBC4")); textSize = 14f
            setPadding(0, dp(4), 0, dp(10))
        })
        val active = listOf(e.chH, e.chV).filter { it.lan != null }
        val qrRow = LinearLayout(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
        for (c in active) {
            val url = c.lanUrl ?: "Sem Wi-Fi"
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(8), 0, dp(8), 0) }
            if (active.size > 1) col.addView(TextView(this).apply {
                text = if (c.v) "▯ Vertical" else "▭ Horizontal"
                setTextColor(Color.parseColor("#B8BBC4")); textSize = 13f; gravity = Gravity.CENTER
            })
            col.addView(TextView(this).apply {
                text = url.removePrefix("http://")
                setTextColor(Color.WHITE); textSize = if (active.size > 1) 20f else 26f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextIsSelectable(true)
            })
            if (url.startsWith("http")) {
                val sz = if (active.size > 1) 180 else 220
                col.addView(ImageView(this).apply {
                    setImageBitmap(com.luizpaulo.estudiolive.net.LanShare.qr(url, 512))
                    background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.WHITE) }
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }, LinearLayout.LayoutParams(dp(sz), dp(sz)).apply { topMargin = dp(8); bottomMargin = dp(8) })
            }
            qrRow.addView(col)
        }
        box.addView(qrRow)
        val viewers = TextView(this).apply { setTextColor(Color.parseColor("#9A9DA6")); textSize = 13f; gravity = Gravity.CENTER }
        box.addView(viewers)
        box.addView(TextView(this).apply {
            text = "CENA QUE ELES VEEM"; textSize = 11f; letterSpacing = 0.08f
            setTextColor(Color.parseColor("#8A8D96")); setPadding(0, dp(14), 0, dp(6))
        })
        val sceneRow = LinearLayout(this)
        box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(sceneRow) })
        var lastIdx = -1
        fun fillScenes() {
            lastIdx = Studio.currentIndex
            sceneRow.removeAllViews()
            Studio.scenes.forEachIndexed { i, sc ->
                sceneRow.addView(miniBtn(sc.name, i == Studio.currentIndex) { Studio.selectSceneBoth(i); fillScenes() },
                    LinearLayout.LayoutParams(-2, dp(38)).apply { marginEnd = dp(6) })
            }
        }
        fillScenes()
        box.addView(TextView(this).apply {
            text = "Vai só a imagem da cena: sem som e sem legenda."
            setTextColor(Color.parseColor("#777A82")); textSize = 12f
            setPadding(0, dp(12), 0, dp(4))
        })
        val d = MaterialAlertDialogBuilder(this).setTitle("Transmitindo na rede")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Fechar", null)
            .setNegativeButton("Finalizar") { _, _ -> engine?.stopLan(); toast("Transmissão na rede finalizada") }
            .create()
        shareRefresh = {
            val l = engine?.lan
            if (l == null) { if (d.isShowing) d.dismiss() } else {
                val n = (engine?.chH?.lan?.viewers ?: 0) + (engine?.chV?.lan?.viewers ?: 0)
                viewers.text = if (n == 0) "Aguardando aparelhos…" else if (n == 1) "1 aparelho assistindo" else "$n aparelhos assistindo"
                if (lastIdx != Studio.currentIndex) fillScenes()
            }
        }
        d.setOnDismissListener { shareRefresh = null }
        shareRefresh?.invoke()
        d.show()
    }

    private fun resize(l: Layer, f: Float) {
        if (l.type == SourceType.REMOTE_CAMERA || l.type == SourceType.LOCAL_CAMERA) {
            Studio.updateLayer(l.id) { val k = f; capCam(it.copy(x = it.x + it.w * (1 - k) / 2, y = it.y + it.h * (1 - k) / 2, w = it.w * k, h = it.h * k)) }
            return
        }
        Studio.updateLayer(l.id) {
            val nw = (it.w * f).coerceIn(0.05f, 1f)
            val nh = (it.h * f).coerceIn(0.05f, 1f)
            val cx = it.x + it.w / 2
            val cy = it.y + it.h / 2
            it.copy(x = (cx - nw / 2).coerceIn(-0.2f, 1f - nw + 0.2f), y = (cy - nh / 2).coerceIn(-0.2f, 1f - nh + 0.2f), w = nw, h = nh)
        }
    }

    /** Leva a camada para o próximo canto: ↘ ↙ ↖ ↗ */
    private fun nextCorner(l: Layer) {
        val m = 0f
        val right = l.x + l.w / 2 > 0.5f
        val bottom = l.y + l.h / 2 > 0.5f
        val (nx, ny) = when {
            right && bottom -> m to 1f - l.h - m
            !right && bottom -> m to m
            !right && !bottom -> 1f - l.w - m to m
            else -> 1f - l.w - m to 1f - l.h - m
        }
        Studio.updateLayer(l.id) { it.copy(x = nx, y = ny) }
    }

    private fun defaultRect(): FloatArray =
        if (Studio.current().layers.none { it.visible }) floatArrayOf(0f, 0f, 1f, 1f)
        else floatArrayOf(0.62f, 0.6f, 0.35f, 0.35f)

    private fun addSourceMenu() {
        val items = arrayOf(
            "Tela do tablet", "Câmera do celular", "Câmera do tablet",
            "Fundo: imagem ou vídeo", "Vídeo (abertura / encerramento)", "Vídeo overlay (chroma key)", "Imagem ou overlay (PNG)",
            "Texto", "Nome na tela", "Cronômetro", "Contagem rápida (temporária)",
            "Legendas automáticas", "Cor de fundo",
        )
        MaterialAlertDialogBuilder(this).setTitle("Adicionar").setItems(items) { _, w ->
            when (w) {
                0 -> addScreen()
                1 -> remoteDialog(null)
                2 -> localCameraDialog()
                3 -> { pendingMediaBg = true; mediaPicker.launch(arrayOf("image/*", "video/*")) }
                4 -> { pendingMediaBg = false; pendingChroma = false; mediaPicker.launch(arrayOf("video/*")) }
                5 -> { pendingMediaBg = false; pendingChroma = true; mediaPicker.launch(arrayOf("video/*", "image/*")) }
                6 -> imagePicker.launch(arrayOf("image/*"))
                7 -> textDialog(null)
                8 -> lowerThirdDialog(null)
                9 -> timerDialog(null, quick = false)
                10 -> timerDialog(null, quick = true)
                11 -> captionsDialog(null)
                12 -> colorDialog()
            }
        }.show()
    }

    // ---------- Vídeo, cronômetro, nome na tela, legendas ----------

    private var pendingMediaBg = false
    private var pendingChroma = false
    private val mediaPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val bg = pendingMediaBg
            importMedia(uri) { local -> addMedia(local, bg) }
        }
    }

    /**
     * Guarda uma cópia do vídeo/imagem dentro do app: se o arquivo for apagado da galeria,
     * a cena continua funcionando.
     */
    private fun importMedia(uri: Uri, done: (Uri) -> Unit) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        if (uri.scheme == "file") { done(uri); return }
        toast("Salvando no app…")
        Thread {
            val local = copyToApp(uri)
            runOnUiThread {
                if (local == null) toast("Não consegui salvar uma cópia; usando o arquivo original.")
                done(local ?: uri)
            }
        }.start()
    }

    private fun copyToApp(uri: Uri): Uri? = try {
        val dir = java.io.File(filesDir, "media").apply { mkdirs() }
        val mime = contentResolver.getType(uri) ?: ""
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (mime.startsWith("video")) "mp4" else "jpg"
        val f = java.io.File(dir, "m_" + Integer.toHexString(uri.toString().hashCode()) + "." + ext)
        if (!f.exists() || f.length() == 0L) {
            val tmp = java.io.File(dir, f.name + ".tmp")
            contentResolver.openInputStream(uri)!!.use { inp -> tmp.outputStream().use { inp.copyTo(it, 1 shl 16) } }
            tmp.renameTo(f)
        }
        Uri.fromFile(f)
    } catch (e: Exception) {
        null
    }

    /** Cenas antigas: copia para o app os vídeos/imagens que ainda apontam para a galeria. */
    private fun protectOldMedia() {
        val olds = Studio.allLayers()
            .filter { (it.type == SourceType.VIDEO || it.type == SourceType.IMAGE) && it.param.startsWith("content://") }
            .map { it.param }.distinct()
        if (olds.isEmpty()) return
        Thread {
            for (p in olds) {
                val local = copyToApp(Uri.parse(p)) ?: continue
                runOnUiThread { Studio.replaceParam(p, local.toString()) }
            }
        }.start()
    }

    private fun addMedia(uri: Uri, asBackground: Boolean) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val mime = contentResolver.getType(uri) ?: ""
        if (pendingChroma) {
            // Overlay com chroma key: por cima de tudo, ocupando a cena; o verde vira transparente.
            pendingChroma = false
            val l = if (mime.startsWith("video"))
                Layer(type = SourceType.VIDEO, name = "Overlay (chroma)", param = uri.toString(), loop = true, restart = false, chroma = true)
            else Layer(type = SourceType.IMAGE, name = "Overlay (chroma)", param = uri.toString(), chroma = true)
            Studio.addLayer(l)
            chromaDialog(l)
            return
        }
        if (mime.startsWith("video")) {
            if (asBackground) {
                Studio.addLayer(Layer(type = SourceType.VIDEO, name = "Fundo em vídeo", param = uri.toString(), loop = true, restart = false, volume = 0f), atBottom = true)
            } else {
                val l = Layer(type = SourceType.VIDEO, name = "Vídeo", param = uri.toString(), loop = false, restart = true)
                Studio.addLayer(l)
                videoDialog(l)
            }
        } else if (asBackground) {
            Studio.addLayer(Layer(type = SourceType.IMAGE, name = "Fundo em imagem", param = uri.toString()), atBottom = true)
        } else {
            addImage(uri)
        }
    }

    private val anims = listOf("left" to "Da esquerda", "right" to "Da direita", "up" to "De baixo", "fade" to "Aparecer", "zoom" to "Zoom")

    private fun spinnerOf(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(sel.coerceIn(0, maxOf(0, items.size - 1)))
    }

    private fun fontSpinner(sel: String) = spinnerOf(Fonts.all.map { it.label }, Fonts.all.indexOfFirst { it.key == sel })

    private class ColorRef(var value: Int)

    private fun colorButton(title: String, ref: ColorRef) = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
        isAllCaps = false
        fun upd() {
            text = "$title  ${hex(ref.value)}"
            val dot = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(ref.value); setStroke(dp(1), Color.GRAY); setSize(dp(18), dp(18))
            }
            setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
            compoundDrawablePadding = dp(8)
        }
        upd()
        setOnClickListener { pickColor(title, ref.value) { c -> ref.value = c; upd() } }
    }

    private fun switch(t: String, on: Boolean) = MaterialSwitch(this).apply { text = t; isChecked = on }

    /** Como o elemento fica na tela: 0 = some sozinho após X s · 1 = fica até ocultar · 2 = fixo (sempre na tela). */
    private val stayModes = listOf("Some sozinho depois do tempo", "Fica até eu ocultar (atalho)", "Fixo — sempre na tela")
    private fun stayModeOf(l: Layer?): Int = when {
        l == null -> 0
        !l.temp -> 2
        l.duration <= 0f -> 1
        else -> 0
    }

    private fun dialog(title: String, box: LinearLayout, ok: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title).setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("OK") { _, _ -> ok() }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun vbox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(4), dp(22), 0) }

    private fun parseTime(t: String): Int? {
        val parts = t.trim().split(":").map { it.trim().toIntOrNull() ?: return null }
        return when (parts.size) {
            1 -> parts[0] * 60 // só minutos
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun fmtTime(s: Int) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)

    /** Cronômetro (ENEM, regressivo, progressivo ou relógio). quick = contagem rápida temporária. */
    private fun timerDialog(existing: Layer?, quick: Boolean) {
        val isQuick = existing?.temp ?: quick
        val box = vbox()
        val modes = listOf("down" to "Regressivo", "up" to "Cronômetro", "clock" to "Relógio")
        val (mode, modeIds) = group(modes.map { it.second }, modes.indexOfFirst { it.first == (existing?.timerMode ?: "down") }.coerceAtLeast(0))
        val time = EditText(this).apply {
            hint = "Tempo (ex.: 5:30:00, 10:00 ou 45)"
            setText(fmtTime(existing?.timerSecs ?: if (isQuick) 60 else 5 * 3600 + 30 * 60))
        }
        val presets = LinearLayout(this)
        val presetList = if (isQuick) listOf(10, 30, 60, 120, 300, 600) else listOf(300, 600, 1800, 3600, 5 * 3600, 5 * 3600 + 30 * 60)
        for (p in presetList) presets.addView(MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            text = if (p < 60) "${p}s" else if (p < 3600) "${p / 60} min" else fmtTime(p); isAllCaps = false; minWidth = 0; minimumWidth = 0
            setOnClickListener { time.setText(fmtTime(p)) }
        })
        val labelField = EditText(this).apply { hint = "Rótulo (opcional, ex.: ENEM 2026)"; setText(existing?.text ?: if (isQuick) "" else "TEMPO DE PROVA") }
        val font = fontSpinner(existing?.font ?: "orbitron")
        val color = ColorRef(existing?.color ?: Color.WHITE)
        val accent = ColorRef(existing?.accent ?: Color.parseColor("#FF4D4F"))
        val outline = switch("Contorno", existing?.outline ?: false)
        val glow = switch("Brilho (neon)", existing?.glow ?: true)
        val shortcut = EditText(this).apply { hint = "Atalho (ex.: Contagem)"; setText(existing?.group ?: "Contagem") }

        if (!isQuick) { box.addView(label("Modo")); box.addView(mode) }
        box.addView(label("Tempo")); box.addView(time)
        box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(presets) })
        box.addView(labelField); box.addView(label("Fonte")); box.addView(font)
        box.addView(colorButton("Cor", color)); box.addView(colorButton("Destaque", accent))
        box.addView(outline); box.addView(glow)
        if (isQuick) {
            box.addView(label("Atalho na bolinha")); box.addView(shortcut)
            box.addView(TextView(this).apply {
                text = "Ao disparar, entra na tela, conta até zero e sai sozinho."
                textSize = 12f; setTextColor(Color.parseColor("#9A9DA6"))
            })
        }
        dialog(if (isQuick) "Contagem rápida" else "Cronômetro", box) {
            val secs = parseTime(time.text.toString())?.coerceIn(1, 24 * 3600) ?: 60
            val m = if (isQuick) "down" else modes[modeIds.indexOf(mode.checkedButtonId).coerceAtLeast(0)].first
            val f = Fonts.all[font.selectedItemPosition].key
            val g = shortcut.text.toString().trim().ifEmpty { "Contagem" }
            if (existing == null) {
                val l = if (isQuick) Layer(type = SourceType.TIMER, name = "Contagem ${fmtTime(secs)}", timerMode = "down", timerSecs = secs,
                    text = labelField.text.toString(), font = f, color = color.value, accent = accent.value, outline = outline.isChecked, glow = glow.isChecked,
                    x = 0.72f, y = 0.04f, w = 0.25f, h = 0.14f, temp = true, anim = "zoom", group = g, fill = false)
                else Layer(type = SourceType.TIMER, name = "Cronômetro", timerMode = m, timerSecs = secs,
                    text = labelField.text.toString(), font = f, color = color.value, accent = accent.value, outline = outline.isChecked, glow = glow.isChecked,
                    x = 0.2f, y = 0.32f, w = 0.6f, h = 0.36f, fill = false)
                Studio.addLayer(l)
            } else {
                Studio.updateLayer(existing.id) {
                    it.copy(timerMode = m, timerSecs = secs, text = labelField.text.toString(), font = f, color = color.value, accent = accent.value,
                        outline = outline.isChecked, glow = glow.isChecked, group = if (it.temp) g else it.group,
                        name = if (it.temp) "Contagem ${fmtTime(secs)}" else it.name)
                }
            }
        }
    }

    /** Nome na tela (nome + cargo), entra com animação e sai sozinho. */
    private fun lowerThirdDialog(existing: Layer?) {
        val box = vbox()
        val name = EditText(this).apply { hint = "Nome"; setText(existing?.text ?: "") }
        val sub = EditText(this).apply { hint = "Cargo ou assunto (opcional)"; setText(existing?.sub ?: "") }
        val font = fontSpinner(existing?.font ?: "poppinsx")
        val color = ColorRef(existing?.color ?: Color.WHITE)
        val accent = ColorRef(existing?.accent ?: Color.parseColor("#FF4D4F"))
        val bg = switch("Fundo escuro", (existing?.bgColor ?: 0xCC111318.toInt()) != 0)
        val dur = EditText(this).apply { hint = "Tempo na tela (s)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(((existing?.duration ?: 6f).toInt().let { if (it <= 0) 6 else it }).toString()) }
        val stay = spinnerOf(stayModes, stayModeOf(existing))
        stay.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { dur.isEnabled = pos == 0; dur.alpha = if (pos == 0) 1f else 0.4f }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        val anim = spinnerOf(anims.map { it.second }, anims.indexOfFirst { it.first == (existing?.anim ?: "left") })
        val shortcut = EditText(this).apply { hint = "Atalho (ex.: Nome)"; setText(existing?.group ?: "Nome") }
        box.addView(name); box.addView(sub)
        box.addView(label("Fonte")); box.addView(font)
        box.addView(colorButton("Texto", color)); box.addView(colorButton("Destaque", accent)); box.addView(bg)
        box.addView(label("Na tela")); box.addView(stay)
        box.addView(label("Tempo na tela (segundos)")); box.addView(dur)
        box.addView(label("Animação")); box.addView(anim)
        box.addView(label("Atalho na bolinha")); box.addView(shortcut)
        dialog("Nome na tela", box) {
            val n = name.text.toString().trim()
            if (n.isEmpty()) return@dialog
            val f = Fonts.all[font.selectedItemPosition].key
            val b = if (bg.isChecked) 0xCC111318.toInt() else 0
            val mode = stay.selectedItemPosition
            val d = if (mode == 1) 0f else (dur.text.toString().toFloatOrNull()?.coerceIn(1f, 600f) ?: 6f)
            val isTemp = mode != 2
            val a = anims[anim.selectedItemPosition].first
            val g = shortcut.text.toString().trim().ifEmpty { "Nome" }
            if (existing == null) {
                Studio.addLayer(Layer(type = SourceType.LOWER_THIRD, name = "Nome: $n", text = n, sub = sub.text.toString().trim(), font = f,
                    color = color.value, accent = accent.value, bgColor = b, x = 0.04f, y = 0.74f, w = 0.42f, h = 0.13f,
                    temp = isTemp, visible = true, duration = d, anim = a, group = g, fill = false))
            } else {
                Studio.updateLinked(existing.id) {
                    it.copy(name = "Nome: $n", text = n, sub = sub.text.toString().trim(), font = f, color = color.value, accent = accent.value,
                        bgColor = b, temp = isTemp, visible = if (!isTemp) true else it.visible, duration = d, anim = a, group = g)
                }
            }
        }
    }

    /** Estilo das legendas automáticas. */
    private fun captionsDialog(existing: Layer?) {
        val box = vbox()
        val font = fontSpinner(existing?.font ?: "poppinss")
        // Tamanho do texto ajustável (atualiza ao vivo quando a legenda já existe)
        var ts = (existing?.textSize ?: 56f).coerceIn(24f, 120f)
        val sizeLabel = label("Tamanho do texto: ${ts.toInt()}")
        fun fitBox(l: Layer, t: Float): Layer {
            val need = (t * 1.5f / 1080f / 0.78f).coerceAtMost(0.5f)
            if (l.h >= need) return l
            val bottom = l.y + l.h
            return l.copy(h = need, y = (bottom - need).coerceAtLeast(0f))
        }
        val size = SeekBar(this).apply {
            max = 96; progress = (ts - 24f).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) {
                    ts = 24f + p
                    sizeLabel.text = "Tamanho do texto: ${ts.toInt()}"
                    if (u && existing != null) Studio.updateLayer(existing.id, save = false, notify = false) { fitBox(it.copy(textSize = ts), ts) }
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { if (existing != null) Studio.save() }
            })
        }
        val color = ColorRef(existing?.color ?: Color.WHITE)
        val bg = switch("Fundo escuro atrás do texto", (existing?.bgColor ?: 0xB3000000.toInt()) != 0)
        val outline = switch("Contorno", existing?.outline ?: false)
        box.addView(label("Fonte")); box.addView(font)
        box.addView(sizeLabel); box.addView(size)
        box.addView(colorButton("Cor", color)); box.addView(bg); box.addView(outline)
        box.addView(TextView(this).apply {
            text = "A legenda aparece em uma linha, enquanto você fala (reconhecimento de voz do Android). " +
                "Na gravação, um arquivo .srt é salvo em Documentos/EstudioLive."
            textSize = 12f; setTextColor(Color.parseColor("#9A9DA6")); setPadding(0, dp(10), 0, 0)
        })
        dialog("Legendas automáticas", box) {
            val f = Fonts.all[font.selectedItemPosition].key
            val b = if (bg.isChecked) 0xB3000000.toInt() else 0
            if (existing == null) {
                Studio.addLayer(Layer(type = SourceType.CAPTIONS, name = "Legendas", font = f, textSize = ts, color = color.value, bgColor = b,
                    outline = outline.isChecked, x = 0.06f, y = 0.80f, w = 0.88f, h = 0.13f, fill = false).let { fitBox(it, ts) })
                StudioService.instance?.setCaptions(true)
            } else {
                Studio.updateLayer(existing.id) { fitBox(it.copy(font = f, textSize = ts, color = color.value, bgColor = b, outline = outline.isChecked), ts) }
            }
        }
    }

    /** Opções do vídeo: repetir, reiniciar, ir para a próxima cena, volume. */
    private fun videoDialog(l: Layer) {
        val box = vbox()
        val loop = switch("Repetir (loop)", l.loop)
        val restart = switch("Começar do início ao entrar na cena", l.restart)
        val next = switch("Ao terminar, ir para a próxima cena", l.onEnd == "next")
        val vol = SeekBar(this).apply { max = 100; progress = (l.volume * 100).toInt() }
        box.addView(loop); box.addView(restart); box.addView(next)
        box.addView(label("Volume do vídeo na gravação/live")); box.addView(vol)
        dialog("Vídeo", box) {
            val f: (Layer) -> Layer = {
                it.copy(loop = loop.isChecked, restart = restart.isChecked, onEnd = if (next.isChecked && !loop.isChecked) "next" else "", volume = vol.progress / 100f)
            }
            Studio.updateLayer(l.id, f = f)
            // Repetir/volume valem para o vídeo nos dois formatos (é o mesmo vídeo tocando)
            Studio.linkedIn(!Studio.editV, l)?.let { Studio.updateLayerFor(it.id, !Studio.editV, f = f) }
        }
    }

    /** Chroma key: escolhe a cor a remover e ajusta, vendo o resultado na hora. */
    private fun chromaDialog(l: Layer) {
        val box = vbox()
        val on = switch("Chroma key ligado", true)
        val key = ColorRef(l.keyColor)
        val keyBtn = colorButton("Cor removida", key)
        fun live(f: (Layer) -> Layer) = Studio.updateLayer(l.id, save = false, notify = false, f = f)
        live { it.copy(chroma = true) }
        val presets = LinearLayout(this)
        for ((name, c) in listOf("Verde puro" to 0xFF00FF00.toInt(), "Verde chroma" to 0xFF00B140.toInt(), "Azul" to 0xFF0047BB.toInt())) {
            presets.addView(MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = name; isAllCaps = false; minWidth = 0; minimumWidth = 0
                setOnClickListener { key.value = c; keyBtn.text = "Cor removida  ${hex(c)}"; live { it.copy(keyColor = c) } }
            })
        }
        // O botão de cor abre o seletor; ao escolher, aplica na hora
        keyBtn.setOnClickListener { pickColor("Cor removida", key.value) { c -> key.value = c; live { it.copy(keyColor = c) }; keyBtn.text = "Cor removida  ${hex(c)}" } }
        fun slider(title: String, value: Float, set: (Layer, Float) -> Layer): List<View> {
            val sb = SeekBar(this).apply {
                max = 100; progress = (value * 100).toInt()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { if (u) live { set(it, p / 100f) } }
                    override fun onStartTrackingTouch(s: SeekBar) {}
                    override fun onStopTrackingTouch(s: SeekBar) {}
                })
            }
            return listOf(label(title), sb)
        }
        box.addView(on)
        box.addView(keyBtn)
        box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(presets) })
        slider("Sensibilidade (quanto da cor é removida)", l.keySim) { it, v -> it.copy(keySim = v) }.forEach { box.addView(it) }
        slider("Suavidade da borda", l.keySmooth) { it, v -> it.copy(keySmooth = v) }.forEach { box.addView(it) }
        slider("Remover reflexo da cor", l.keySpill) { it, v -> it.copy(keySpill = v) }.forEach { box.addView(it) }
        on.setOnCheckedChangeListener { _, c -> live { it.copy(chroma = c) } }
        box.addView(TextView(this).apply {
            text = "Dica: deixe esta camada por cima (Para frente). O que estiver nas camadas de baixo — tela, webcam — aparece onde era verde."
            textSize = 12f; setTextColor(Color.parseColor("#9A9DA6")); setPadding(0, dp(10), 0, 0)
        })
        MaterialAlertDialogBuilder(this).setTitle("Chroma key").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("OK") { _, _ -> Studio.save() }
            .setOnCancelListener { Studio.save() }
            .show()
    }

    /** Transforma qualquer camada em elemento temporário (aparece, fica e some). */
    private fun appearDialog(l: Layer) {
        val box = vbox()
        val stay = spinnerOf(stayModes, stayModeOf(l))
        val dur = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(l.duration.toInt().let { if (it <= 0) 6 else it }.toString()) }
        stay.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { dur.isEnabled = pos == 0; dur.alpha = if (pos == 0) 1f else 0.4f }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        val anim = spinnerOf(anims.map { it.second }, anims.indexOfFirst { it.first == l.anim })
        val shortcut = android.widget.AutoCompleteTextView(this).apply {
            hint = "Atalho (ex.: Abertura)"; setText(l.group); threshold = 0
            setAdapter(ArrayAdapter(this@StudioActivity, android.R.layout.simple_dropdown_item_1line, Studio.groups()))
            setOnFocusChangeListener { _, f -> if (f) showDropDown() }
        }
        box.addView(label("Na tela")); box.addView(stay)
        box.addView(label("Tempo na tela (segundos)")); box.addView(dur)
        box.addView(label("Animação")); box.addView(anim)
        box.addView(label("Atalho na bolinha (vários elementos podem usar o mesmo)")); box.addView(shortcut)
        dialog("Aparição", box) {
            val mode = stay.selectedItemPosition
            val d = if (mode == 1) 0f else (dur.text.toString().toFloatOrNull()?.coerceIn(1f, 3600f) ?: 6f)
            Studio.updateLinked(l.id) {
                it.copy(temp = mode != 2, visible = if (mode == 2) true else it.visible, duration = d,
                    anim = anims[anim.selectedItemPosition].first, group = shortcut.text.toString().trim())
            }
        }
    }

    private fun requestProjection(then: () -> Unit, failed: () -> Unit = {}) {
        if (engine?.projection != null) { then(); return }
        afterProjection = then
        projectionFailed = failed
        projectionLauncher.launch(StudioControl.captureIntent(this))
    }

    /** Ao adicionar a tela, o espelhamento começa na hora (sem gravar), para ajustar e cortar. */
    private fun addScreen() {
        val existing = Studio.current().layers.firstOrNull { it.type == SourceType.SCREEN }
        if (existing != null) Studio.select(existing.id)
        else Studio.addLayer(Layer(type = SourceType.SCREEN, name = "Tela do tablet", x = 0f, y = 0f, w = 1f, h = 1f), atBottom = true)
        if (engine?.projection == null) requestProjection({ toast("Espelhando. Ajuste e corte à vontade.") })
    }

    /** Escolher de novo o app ou a tela inteira. */
    private fun switchScreen() {
        StudioService.instance?.stopProjection()
        ui.postDelayed({ requestProjection({ toast("Espelhamento trocado") }) }, 300)
    }

    private fun needsProjection(): Boolean =
        Studio.allLayers().any { it.type == SourceType.SCREEN } || (engine?.audio?.wantSystem == true && Build.VERSION.SDK_INT >= 29)

    /** Pede a captura de tela (se a cena usar) e então executa a ação. */
    private fun withProjection(action: () -> Unit) {
        val e = engine ?: return
        if (!needsProjection() || e.projection != null) { action(); return }
        requestProjection(action, action)
    }

    private fun releaseProjectionIfIdle() {
        val e = engine ?: return
        if (e.rtmp == null && e.recorder == null && !StudioControl.hasScreen()) StudioService.instance?.stopProjection()
    }

    private fun remoteDialog(existing: Layer?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val ip = EditText(this).apply {
            hint = "IP do celular"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(existing?.param ?: Prefs.lastHost(this@StudioActivity))
        }
        val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searching = TextView(this).apply {
            text = "Procurando celulares na rede…"
            setTextColor(Color.parseColor("#9A9DA6"))
            setPadding(0, dp(12), 0, dp(4))
        }
        box.addView(searching)
        box.addView(found)
        box.addView(ip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val seen = HashSet<String>()
        val finder = PhoneFinder(this) { name, host ->
            if (seen.add(host)) {
                searching.text = "Encontrados:"
                found.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "$name  ·  $host"; isAllCaps = false
                    setOnClickListener { ip.setText(host) }
                })
            }
        }
        finder.start()
        MaterialAlertDialogBuilder(this)
            .setTitle("Câmera do celular")
            .setView(box)
            .setPositiveButton(if (existing == null) "Adicionar" else "Salvar") { _, _ ->
                val host = ip.text.toString().trim()
                if (host.isEmpty()) return@setPositiveButton
                Prefs.setLastHost(this, host)
                if (existing == null) {
                    val r = defaultRect()
                    Studio.addLayer(Layer(type = SourceType.REMOTE_CAMERA, name = "Celular", param = host, x = r[0], y = r[1], w = r[2], h = r[3], corner = 0.08f))
                } else {
                    Studio.updateLayer(existing.id, sources = true) { it.copy(param = host) }
                }
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { finder.stop() }
            .show()
    }

    private fun localCameraDialog() {
        val cm = getSystemService(CameraManager::class.java)
        val ids = try { cm.cameraIdList.toList() } catch (e: Exception) { emptyList() }
        if (ids.isEmpty()) { toast("Nenhuma câmera encontrada."); return }
        val labels = ids.map { id ->
            when (cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> "Frontal"
                CameraCharacteristics.LENS_FACING_BACK -> "Traseira"
                else -> "Externa"
            } + " ($id)"
        }
        MaterialAlertDialogBuilder(this).setTitle("Câmera do tablet").setItems(labels.toTypedArray()) { _, w ->
            val r = defaultRect()
            Studio.addLayer(Layer(type = SourceType.LOCAL_CAMERA, name = "Câmera " + labels[w].substringBefore(" ("), param = ids[w], x = r[0], y = r[1], w = r[2], h = r[3], corner = 0.08f))
        }.show()
    }

    private fun addImage(uri: Uri) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val (iw, ih) = try { ImageLoader.bounds(this, uri) } catch (e: Exception) { 0 to 0 }
        if (iw <= 0 || ih <= 0) { toast("Não consegui abrir a imagem."); return }
        val w = 0.4f
        val h = (w * 16f / 9f * ih / iw).coerceAtMost(1f)
        Studio.addLayer(Layer(type = SourceType.IMAGE, name = "Imagem", param = uri.toString(), x = 0.05f, y = 0.05f, w = w, h = h, fill = false))
    }

    private val textColors = listOf("Branco" to Color.WHITE, "Preto" to Color.BLACK, "Amarelo" to Color.parseColor("#FFD54F"), "Vermelho" to Color.parseColor("#FF5252"))
    private val textSizes = listOf("Pequeno" to 40f, "Médio" to 64f, "Grande" to 96f, "Enorme" to 140f)

    private fun textDialog(existing: Layer?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val input = EditText(this).apply {
            hint = "Texto"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(existing?.text ?: "")
        }
        val size = Spinner(this).apply {
            adapter = ArrayAdapter(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, textSizes.map { it.first })
            setSelection(textSizes.indexOfFirst { it.second == (existing?.textSize ?: 64f) }.coerceAtLeast(0))
        }
        val color = Spinner(this).apply {
            adapter = ArrayAdapter(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, textColors.map { it.first })
            setSelection(textColors.indexOfFirst { it.second == (existing?.color ?: Color.WHITE) }.coerceAtLeast(0))
        }
        val bg = MaterialSwitch(this).apply { text = "Fundo escuro"; isChecked = (existing?.bgColor ?: 0) != 0 }
        var customColor: Int? = existing?.color?.takeIf { c -> textColors.none { it.second == c } }
        val other = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            text = customColor?.let { "Cor: ${hex(it)}" } ?: "Outra cor…"
            setOnClickListener { pickColor("Cor do texto", customColor ?: Color.WHITE) { c -> customColor = c; text = "Cor: ${hex(c)}" } }
        }
        box.addView(input)
        box.addView(size)
        box.addView(color)
        box.addView(other)
        box.addView(bg)
        MaterialAlertDialogBuilder(this).setTitle("Texto").setView(box)
            .setPositiveButton("OK") { _, _ ->
                val t = input.text.toString()
                if (t.isBlank()) return@setPositiveButton
                val ts = textSizes[size.selectedItemPosition].second
                val c = customColor ?: textColors[color.selectedItemPosition].second
                val b = if (bg.isChecked) 0xB3000000.toInt() else 0
                val bmp = TextRenderer.render(t, ts, c, b)
                val w = bmp.width / 1280f
                val h = bmp.height / 720f
                bmp.recycle()
                if (existing == null) {
                    Studio.addLayer(Layer(type = SourceType.TEXT, name = "Texto: " + t.lines().first().take(18), text = t, textSize = ts, color = c, bgColor = b, x = 0.05f, y = 0.8f, w = w, h = h, fill = false))
                } else {
                    Studio.updateLayer(existing.id, sources = true) {
                        it.copy(name = "Texto: " + t.lines().first().take(18), text = t, textSize = ts, color = c, bgColor = b, w = w, h = h)
                    }
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun hex(c: Int) = String.format("#%06X", 0xFFFFFF and c)

    /** Fundo de cor: sempre atrás de tudo e ocupando a cena inteira. */
    private fun colorDialog() {
        pickColor("Cor de fundo", Prefs.lastColor(this)) { c ->
            Prefs.setLastColor(this, c)
            Studio.addLayer(Layer(type = SourceType.COLOR, name = "Fundo ${hex(c)}", color = c, x = 0f, y = 0f, w = 1f, h = 1f), atBottom = true)
        }
    }

    /** Seletor de cor livre: matiz, saturação, brilho, código #HEX e atalhos. */
    private fun pickColor(title: String, initial: Int, onPick: (Int) -> Unit) {
        val hsv = FloatArray(3)
        Color.colorToHSV(initial, hsv)
        var updating = false
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val swatch = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(initial) }
        }
        val hexField = EditText(this).apply { setText(hex(initial)); textSize = 16f }
        fun bar(max: Int, value: Int) = SeekBar(this).apply { this.max = max; progress = value }
        val hue = bar(360, hsv[0].toInt())
        val sat = bar(100, (hsv[1] * 100).toInt())
        val bri = bar(100, (hsv[2] * 100).toInt())
        hue.progressDrawable = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) }
        ).apply { cornerRadius = dp(6).toFloat() }
        fun apply(fromHex: Boolean) {
            val c = Color.HSVToColor(hsv)
            (swatch.background as android.graphics.drawable.GradientDrawable).setColor(c)
            if (!fromHex) { updating = true; hexField.setText(hex(c)); updating = false }
        }
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {
                if (!u) return
                hsv[0] = hue.progress.toFloat(); hsv[1] = sat.progress / 100f; hsv[2] = bri.progress / 100f
                apply(false)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        }
        hue.setOnSeekBarChangeListener(listener); sat.setOnSeekBarChangeListener(listener); bri.setOnSeekBarChangeListener(listener)
        fun setColor(c: Int) {
            Color.colorToHSV(c, hsv)
            hue.progress = hsv[0].toInt(); sat.progress = (hsv[1] * 100).toInt(); bri.progress = (hsv[2] * 100).toInt()
            apply(false)
        }
        hexField.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                if (updating) return
                val t = e.toString().trim().removePrefix("#")
                if (t.length == 6) try {
                    val c = Color.parseColor("#$t")
                    Color.colorToHSV(c, hsv)
                    hue.progress = hsv[0].toInt(); sat.progress = (hsv[1] * 100).toInt(); bri.progress = (hsv[2] * 100).toInt()
                    apply(true)
                } catch (_: Exception) {}
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val presets = listOf("#000000", "#FFFFFF", "#1F2228", "#3A3D45", "#0D2A4A", "#1E3A8A", "#00B140", "#0047BB",
            "#FF4D4F", "#FFD54F", "#F97316", "#8B5CF6", "#EC4899", "#14B8A6")
        val row = LinearLayout(this)
        for (p in presets) {
            val c = Color.parseColor(p)
            row.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(c); setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
                setOnClickListener { setColor(c) }
            }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(8) })
        }
        box.addView(swatch, LinearLayout.LayoutParams(-1, dp(56)))
        box.addView(hexField)
        box.addView(label("Matiz")); box.addView(hue)
        box.addView(label("Saturação")); box.addView(sat)
        box.addView(label("Brilho")); box.addView(bri)
        box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row); setPadding(0, dp(14), 0, 0) })
        MaterialAlertDialogBuilder(this).setTitle(title).setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Usar cor") { _, _ -> onPick(Color.HSVToColor(hsv)) }
            .setNegativeButton("Cancelar", null).show()
    }

    // ---------- Áudio ----------

    private fun showAudio() {
        val e = engine ?: return
        if (panel == PANEL_AUDIO) { closePanel(); return }
        openPanel(PANEL_AUDIO, "Áudio")
        val body = sideBody

        fun title(t: String) = TextView(this).apply { text = t; textSize = 15f; setTextColor(Color.WHITE); setPadding(0, dp(12), 0, dp(6)) }
        fun meter() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(Color.parseColor("#4ADE80"))
        }
        fun volume(initial: Float, set: (Float) -> Unit) = SeekBar(this).apply {
            max = 200; progress = (initial * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { set(p / 100f) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }

        val options = Mics.list(this).toMutableList()
        Studio.allLayers().filter { it.type == SourceType.REMOTE_CAMERA }.map { it.param }.distinct().forEach {
            options += "remote:$it" to "Celular ($it)"
        }
        options += "none" to "Sem microfone"
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@StudioActivity, android.R.layout.simple_spinner_dropdown_item, options.map { it.second })
            setSelection(options.indexOfFirst { it.first == e.audio.micChoice }.coerceAtLeast(0), false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val c = options[pos].first
                    if (c != e.audio.micChoice) { e.audio.setMic(c); Prefs.setMic(this@StudioActivity, c) }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        val micMeter = meter()
        val sysMeter = meter()
        val sys = MaterialSwitch(this).apply {
            text = "Som do tablet (vídeos, jogos, apps)"
            isChecked = e.audio.wantSystem
            setOnCheckedChangeListener { b, on ->
                if (on && Build.VERSION.SDK_INT < 29) { toast("Precisa de Android 10 ou mais novo."); b.isChecked = false; return@setOnCheckedChangeListener }
                e.audio.wantSystem = on
                Prefs.setSysAudio(this@StudioActivity, on)
                if (!on) { e.audio.setSystem(null); return@setOnCheckedChangeListener }
                val mp = e.projection
                if (mp != null) e.audio.setSystem(mp)
                else if (e.isEncoding) requestProjection({})
            }
        }

        body.addView(title("Microfone"))
        body.addView(spinner)
        body.addView(MaterialSwitch(this).apply {
            text = "Redução de ruído (IA)"
            isChecked = e.audio.denoise
            setOnCheckedChangeListener { _, on ->
                e.audio.denoise = on
                Prefs.setDenoise(this@StudioActivity, on)
                e.audio.setMic(e.audio.micChoice)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        body.addView(micMeter, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })
        body.addView(volume(e.audio.micGain) { e.audio.micGain = it })
        body.addView(sys, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        body.addView(sysMeter, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })
        body.addView(volume(e.audio.sysGain) { e.audio.sysGain = it })

        val capStatus = TextView(this).apply { textSize = 12f; setTextColor(Color.parseColor("#9A9DA6")) }
        body.addView(MaterialSwitch(this).apply {
            text = "Legendas automáticas"
            isChecked = Prefs.captions(this@StudioActivity)
            setOnCheckedChangeListener { _, on ->
                StudioService.instance?.setCaptions(on)
                if (on && Studio.allLayers().none { it.type == SourceType.CAPTIONS }) captionsDialog(null)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        body.addView(capStatus)
        body.addView(title("Som dos vídeos"))
        body.addView(volume(MediaAudio.masterGain) { MediaAudio.masterGain = it })
        val meters = object : Runnable {
            override fun run() {
                capStatus.text = if (Captions.enabled) "Reconhecimento: ${Captions.status}" else ""
                micMeter.progress = (e.audio.micLevel * 100).toInt()
                sysMeter.progress = (e.audio.sysLevel * 100).toInt()
                ui.postDelayed(this, 80)
            }
        }
        audioMeters = meters
        ui.post(meters)
    }

    // ---------- Conta do YouTube ----------

    private var pendingYt: ((String) -> Unit)? = null
    private val ytAuthLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val action = pendingYt
        pendingYt = null
        try {
            val res = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(r.data)
            val t = res.accessToken
            if (t != null) action?.invoke(t) else toast("Conexão cancelada.")
        } catch (e: Exception) {
            longToast(YouTubeLive.describe(e))
        }
    }

    private fun longToast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    /** Garante o acesso à conta (pede login/permissão só quando precisa). */
    private fun withYouTube(onError: () -> Unit = {}, action: (String) -> Unit) {
        YouTubeLive.authorize(this,
            onToken = action,
            onNeedUi = { pi ->
                pendingYt = action
                ytAuthLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            },
            onError = { longToast(it); onError() })
    }

    private fun connectYouTube(onDone: () -> Unit) {
        withYouTube { t ->
            thread {
                val title = try {
                    YouTubeApi.channelTitle(t)
                } catch (e: Exception) {
                    runOnUiThread { longToast(e.message ?: "Erro ao ler o canal") }
                    return@thread
                }
                runOnUiThread {
                    Prefs.setYtConnected(this, true)
                    Prefs.setYtChannel(this, title ?: "Seu canal")
                    Prefs.setUseManualKey(this, false)
                    toast("YouTube conectado: ${title ?: ""}")
                    onDone()
                }
            }
        }
    }

    // ---------- Ajustes ----------

    private fun label(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(Color.parseColor("#9A9DA6")); setPadding(0, dp(14), 0, dp(4))
    }

    private fun group(labels: List<String>, sel: Int): Pair<MaterialButtonToggleGroup, List<Int>> {
        val g = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        val ids = labels.map { t ->
            val b = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            b.id = View.generateViewId(); b.text = t; b.isAllCaps = false
            g.addView(b, LinearLayout.LayoutParams(0, -2, 1f)); b.id
        }
        g.check(ids[sel.coerceIn(0, ids.size - 1)])
        return g to ids
    }

    private fun showSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        val (recQ, recQIds) = group(listOf("Econômica", "Equilibrada", "Máxima"), Prefs.recQuality(this))
        val recHint = TextView(this).apply {
            textSize = 12f; setTextColor(Color.parseColor("#9A9DA6")); setPadding(0, dp(4), 0, 0)
            text = "Econômica: 720p · 30 qps · 5 Mb/s (10 min ≈ 380 MB)\n" +
                "Equilibrada: 1080p · 30 qps · 7 Mb/s (10 min ≈ 530 MB)\n" +
                "Máxima: 1440p (2560×1440) · 60 qps · 12 Mb/s (10 min ≈ 900 MB)\n" +
                "Com a tela parada o arquivo costuma ficar menor."
        }
        val (res, resIds) = group(listOf("720p", "1080p"), if (Prefs.resolution(this) >= 1080) 1 else 0)
        val kbps = EditText(this).apply { hint = "Qualidade da live (kbps)"; inputType = InputType.TYPE_CLASS_NUMBER; setText(Prefs.bitrateKbps(this@StudioActivity).toString()) }

        // Conta do YouTube
        val account = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE) }
        val accountBtn = MaterialButton(this).apply { isAllCaps = false }
        fun refreshAccount() {
            if (Prefs.ytConnected(this)) {
                account.text = "● ${Prefs.ytChannel(this)}"
                accountBtn.text = "Desconectar"
            } else {
                account.text = "Nenhuma conta conectada"
                accountBtn.text = "Conectar conta do YouTube"
            }
        }
        accountBtn.setOnClickListener {
            if (Prefs.ytConnected(this)) {
                Prefs.setYtConnected(this, false); Prefs.setYtChannel(this, ""); refreshAccount()
            } else connectYouTube { refreshAccount() }
        }
        refreshAccount()

        // Chave manual (outras plataformas)
        val manual = MaterialSwitch(this).apply { text = "Usar chave manual (Twitch, Facebook, outros)"; isChecked = Prefs.useManualKey(this@StudioActivity) }
        val server = EditText(this).apply { hint = "Servidor RTMP"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; setText(Prefs.server(this@StudioActivity)) }
        val key = EditText(this).apply { hint = "Chave de transmissão"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; setText(Prefs.key(this@StudioActivity)) }
        fun refreshManual() { val v = if (manual.isChecked) View.VISIBLE else View.GONE; server.visibility = v; key.visibility = v }
        manual.setOnCheckedChangeListener { _, _ -> refreshManual() }
        refreshManual()

        box.addView(label("Conta do YouTube"))
        box.addView(account)
        box.addView(accountBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        box.addView(label("Qualidade da gravação"))
        box.addView(recQ)
        box.addView(recHint)
        box.addView(label("Resolução do estúdio (prévia e rede)"))
        box.addView(res)
        box.addView(manual, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        box.addView(server)
        box.addView(key)

        MaterialAlertDialogBuilder(this).setTitle("Ajustes").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Salvar") { _, _ ->
                val r = if (resIds.indexOf(res.checkedButtonId) == 1) 1080 else 720
                Prefs.setResolution(this, r)
                Prefs.setRecQuality(this, recQIds.indexOf(recQ.checkedButtonId).coerceAtLeast(0))
                Prefs.setBitrateKbps(this, kbps.text.toString().toIntOrNull()?.coerceIn(500, 20000) ?: 4500)
                Prefs.setUseManualKey(this, manual.isChecked)
                Prefs.setServer(this, server.text.toString().trim().ifEmpty { "rtmp://a.rtmp.youtube.com/live2" })
                Prefs.setKey(this, key.text.toString().trim())
                val e = engine
                if (e != null) {
                    if (e.isEncoding && (r == 720) != (e.canvasH == 720)) toast("A resolução muda quando parar de transmitir/gravar.")
                    e.setResolution(r)
                }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // ---------- Nova live no YouTube ----------

    private var thumbPreview: ImageView? = null
    private var thumbSwitch: MaterialSwitch? = null
    private val thumbPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        thread {
            val ok = YouTubeLive.saveThumb(this, uri)
            runOnUiThread {
                if (!ok) { toast("Não consegui abrir a imagem."); return@runOnUiThread }
                thumbPreview?.setImageBitmap(BitmapFactory.decodeFile(YouTubeLive.thumbFile(this).absolutePath))
                thumbPreview?.visibility = View.VISIBLE
                thumbSwitch?.isChecked = true
            }
        }
    }

    private fun showGoLive() {
        val o = YouTubeLive.lastOptions(this)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(4), dp(22), 0) }
        val title = EditText(this).apply { hint = "Título"; setText(o.title); setSelection(text.length) }
        val desc = EditText(this).apply {
            hint = "Descrição (opcional)"; setText(o.description)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; maxLines = 4
        }
        val privacyValues = listOf("public", "unlisted", "private")
        val (privacy, privacyIds) = group(listOf("Público", "Não listado", "Privado"), privacyValues.indexOf(o.privacy).coerceAtLeast(1))
        val (kids, kidsIds) = group(listOf("Não", "Sim"), if (o.kids) 1 else 0)
        val preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            val f = YouTubeLive.thumbFile(this@StudioActivity)
            if (f.exists()) setImageBitmap(BitmapFactory.decodeFile(f.absolutePath)) else visibility = View.GONE
        }
        val sendThumb = MaterialSwitch(this).apply { text = "Enviar capa"; isChecked = o.thumb }
        val pick = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Escolher capa"; isAllCaps = false
            setOnClickListener { thumbPicker.launch(arrayOf("image/*")) }
        }
        thumbPreview = preview
        thumbSwitch = sendThumb

        box.addView(TextView(this).apply {
            text = "Canal: ${Prefs.ytChannel(this@StudioActivity)}"; textSize = 13f; setTextColor(Color.parseColor("#9A9DA6"))
        })
        box.addView(title)
        box.addView(desc)
        box.addView(label("Visibilidade"))
        box.addView(privacy)
        box.addView(label("Conteúdo feito para crianças?"))
        box.addView(kids)
        box.addView(label("Capa"))
        box.addView(preview, LinearLayout.LayoutParams(dp(224), dp(126)))
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(pick)
        row.addView(sendThumb, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        box.addView(row)

        MaterialAlertDialogBuilder(this).setTitle("Nova live no YouTube")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Iniciar live") { _, _ ->
                val opt = YouTubeLive.Options(
                    title = title.text.toString().trim().ifEmpty { o.title },
                    description = desc.text.toString().trim(),
                    privacy = privacyValues[privacyIds.indexOf(privacy.checkedButtonId).coerceAtLeast(0)],
                    kids = kidsIds.indexOf(kids.checkedButtonId) == 1,
                    thumb = sendThumb.isChecked && YouTubeLive.thumbFile(this).exists(),
                )
                Prefs.setYtTitle(this, opt.title)
                Prefs.setYtDesc(this, opt.description)
                Prefs.setYtPrivacy(this, opt.privacy)
                Prefs.setYtKids(this, opt.kids)
                Prefs.setYtThumb(this, opt.thumb)
                startYouTubeLive(opt)
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { thumbPreview = null; thumbSwitch = null }
            .show()
    }

    private fun startYouTubeLive(opt: YouTubeLive.Options) {
        val e = engine ?: return
        val progress = MaterialAlertDialogBuilder(this).setTitle("YouTube").setMessage("Conectando…").setCancelable(false).create()
        progress.show()
        withYouTube(onError = { progress.dismiss() }) { t ->
            YouTubeLive.prepare(this, t, opt,
                onProgress = { msg -> if (progress.isShowing) progress.setMessage(msg) else longToast(msg) },
                onDone = { server, key ->
                    progress.dismiss()
                    withProjection {
                        e.startStream(server, key)
                        poll.run()
                        toast("Ao vivo! A live aparece no YouTube em alguns segundos.")
                        runAfterHorizontal()
                    }
                },
                onError = { msg -> progress.dismiss(); longToast(msg) })
        }
    }

    // ---------- Transmitir e gravar ----------

    /** Segurar o dedo num elemento: configurações ou reaproveitar no outro formato. */
    private fun elementMenu(l: Layer) {
        val other = if (Studio.editV) "horizontal" else "vertical"
        MaterialAlertDialogBuilder(this).setTitle(label(l))
            .setItems(arrayOf("${if (Studio.editV) "▭" else "▯"}  Mandar para o $other", "⚙  Configurações (camadas)")) { _, i ->
                when (i) {
                    0 -> { Studio.reuseInOther(l.id); toast("Enviado para o formato $other") }
                    1 -> { Studio.select(l.id); if (panel != PANEL_SOURCES) showSources() else fillSources() }
                }
            }
            .show()
    }

    /** Qualidade usada na gravação e na live do YouTube. */
    private fun qualityDialog() {
        val opts = arrayOf(
            "Econômica — 720p · 30 qps · 5 Mb/s",
            "Equilibrada — 1080p · 30 qps · 7 Mb/s",
            "Máxima — 1440p (2560×1440) · 60 qps · 12 Mb/s",
        )
        val busy = engine?.recorder != null || engine?.rtmp != null
        MaterialAlertDialogBuilder(this).setTitle("Qualidade (gravação e live)")
            .setSingleChoiceItems(opts, Prefs.recQuality(this)) { d, i ->
                Prefs.setRecQuality(this, i)
                d.dismiss()
                toast(if (busy) "Vale a partir da próxima gravação/live" else opts[i].substringBefore(" —") + " selecionada")
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    // ---------- Dois formatos ----------

    private var touchRegion: com.luizpaulo.estudiolive.engine.PreviewRegion? = null

    /** Qual formato foi tocado na prévia (com os dois lado a lado, passa a editar esse). */
    private fun pickRegion(v: View, x: Float, y: Float) {
        val f = engine?.formats ?: "h"
        val rs = Engine.previewRegions(v.width, v.height, f)
        val r = rs.minByOrNull {
            val dx = maxOf(it.x - x, 0f, x - (it.x + it.w)); val dy = maxOf(it.y - y, 0f, y - (it.y + it.h))
            dx * dx + dy * dy
        }
        touchRegion = r
        if (f == "hv" && r != null && r.vertical != Studio.editV) {
            cropMode = false
            Studio.editV = r.vertical
            fillSources()
        }
    }

    private fun applyFormats(f: String) {
        Prefs.setFormats(this, f)
        engine?.formats = f
        previewBox.ratio = 0f // ocupa a área toda; o motor distribui os formatos dentro
        when (f) {
            "v" -> Studio.editV = true
            "h" -> Studio.editV = false
        }
        btnFormat.setIconResource(R.drawable.ic_formats)
        fillSources()
    }

    /** Só horizontal, só vertical ou os dois lado a lado (as cenas e elementos são os mesmos). */
    private fun formatDialog() {
        val opts = listOf("h" to "▭  Só horizontal (16:9)", "v" to "▯  Só vertical (9:16)", "hv" to "▭▯  Os dois, lado a lado")
        val cur = opts.indexOfFirst { it.first == (engine?.formats ?: Prefs.formats(this)) }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this).setTitle("Formatos do estúdio")
            .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), cur) { d, i -> applyFormats(opts[i].first); d.dismiss() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    /** Com os dois formatos ligados, pergunta qual usar (cada um sai com seu próprio arquivo/IP/live). */
    private fun chooseTargets(title: String, then: (List<Boolean>) -> Unit) {
        when (engine?.formats ?: "h") {
            "v" -> then(listOf(true))
            "hv" -> {
                val opts = listOf("hv" to "▭▯  Os dois", "h" to "▭  Só horizontal", "v" to "▯  Só vertical")
                MaterialAlertDialogBuilder(this).setTitle(title)
                    .setItems(opts.map { it.second }.toTypedArray()) { _, i ->
                        val t = opts[i].first
                        Prefs.setTargets(this, t)
                        then(StudioControl.targetsOf(t))
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            else -> then(listOf(false))
        }
    }

    private fun runAfterHorizontal() {
        val a = afterHorizontalLive
        afterHorizontalLive = null
        a?.invoke()
    }

    /** Live vertical: URL e chave do Instagram (ou de outro serviço). A chave do Instagram muda a cada live. */
    private fun instagramDialog(then: (String, String) -> Unit) {
        val box = vbox()
        box.addView(TextView(this).apply {
            text = "No computador, entre em instagram.com → Criar (+) → Vídeo ao vivo → escolha título e público → copie a URL e a chave aqui.\n" +
                "Depois que a transmissão começar, toque em \"Transmitir ao vivo\" no Instagram.\n" +
                "A chave muda a cada live. Precisa de conta profissional."
            setTextColor(Color.parseColor("#B8BBC4")); textSize = 13f
            setPadding(0, 0, 0, dp(8))
        })
        val server = android.widget.EditText(this).apply { setText(Prefs.igServer(this@StudioActivity)); hint = "URL do servidor (rtmps://…)"; isSingleLine = true }
        val key = android.widget.EditText(this).apply { setText(Prefs.igKey(this@StudioActivity)); hint = "Chave de transmissão"; isSingleLine = true }
        box.addView(label("URL do servidor")); box.addView(server)
        box.addView(label("Chave")); box.addView(key)
        MaterialAlertDialogBuilder(this).setTitle("Live vertical (Instagram)")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Iniciar") { _, _ ->
                val sv = server.text.toString().trim()
                val k = key.text.toString().trim()
                if (sv.isEmpty() || k.isEmpty()) { toast("Cole a URL e a chave do Instagram"); return@setPositiveButton }
                Prefs.setIgServer(this, sv); Prefs.setIgKey(this, k)
                then(sv, k)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun toggleLive() {
        val e = engine ?: return
        if (e.rtmp != null) {
            MaterialAlertDialogBuilder(this).setTitle("Encerrar transmissão?")
                .setPositiveButton("Encerrar") { _, _ ->
                    e.stopStream()
                    YouTubeLive.end(this)
                    releaseProjectionIfIdle()
                    poll.run()
                }
                .setNegativeButton("Continuar", null).show()
            return
        }
        chooseTargets("Fazer live") { ts ->
            val goV = { if (true in ts) instagramDialog { server, key -> withProjection { e.startStream(server, key, v = true); poll.run() } } }
            if (false in ts) startHorizontalLive(goV) else goV()
        }
    }

    /** Live do formato horizontal (YouTube). [after] roda depois que ela começar. */
    private var afterHorizontalLive: (() -> Unit)? = null

    private fun startHorizontalLive(after: () -> Unit) {
        val e = engine ?: return
        afterHorizontalLive = after
        when {
            Prefs.useManualKey(this) && Prefs.key(this).isNotEmpty() ->
                withProjection { e.startStream(Prefs.server(this), Prefs.key(this)); poll.run(); runAfterHorizontal() }
            Prefs.ytConnected(this) && !Prefs.useManualKey(this) -> showGoLive()
            else -> MaterialAlertDialogBuilder(this)
                .setTitle("Fazer live")
                .setMessage("Conecte sua conta do YouTube para criar a live direto pelo app: título, visibilidade, público infantil e capa.")
                .setPositiveButton("Conectar YouTube") { _, _ -> connectYouTube { showGoLive() } }
                .setNeutralButton("Chave manual") { _, _ -> showSettings() }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun toggleRec() {
        val e = engine ?: return
        if (e.recorder != null) {
            e.stopRecording()
            releaseProjectionIfIdle()
            toast("Vídeo salvo em Filmes/EstudioLive")
            poll.run()
        } else {
            chooseTargets("Gravar") { ts ->
                withProjection {
                    val both = ts.size > 1
                    var ok = true
                    for (v in ts) ok = e.startRecording(v, if (both) (if (v) "_vertical" else "_horizontal") else "") && ok
                    if (!ok) toast("Não foi possível iniciar a gravação.")
                    poll.run()
                }
            }
        }
    }
}
