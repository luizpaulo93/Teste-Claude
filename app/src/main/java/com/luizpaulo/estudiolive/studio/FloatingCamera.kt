package com.luizpaulo.estudiolive.studio

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.engine.Engine
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.SourceType
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Janelinha flutuante que É a webcam: a posição e o tamanho dela na tela
 * são a posição e o tamanho da câmera na gravação/transmissão.
 */
class FloatingCamera(private val svc: StudioService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val ui = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var controls: LinearLayout
    private lateinit var badge: TextView
    private lateinit var btnRec: ImageButton
    private lateinit var btnLive: ImageButton
    private var layerId: String? = null
    private var aspect = 16f / 9f // largura/altura da janela (em pixels de tela)
    private val density = svc.resources.displayMetrics.density

    val isShowing get() = root != null

    private fun notifyControls() {
        if (root != null) svc.controls.anchorTo(lp.x, lp.y, lp.width, lp.height)
    }

    private var touching = false
    private var lastRect: List<Float>? = null

    /**
     * Se a cena mudar e a webcam for outra camada, a janelinha passa a mostrar essa.
     * Se a posição/tamanho da webcam mudar por fora (botões do popup ou do app),
     * a janelinha acompanha.
     */
    private val studioListener: () -> Unit = {
        val cam = StudioControl.cameraLayer()
        val rect = cam?.let { listOf(it.x, it.y, it.w, it.h) }
        if (root != null && !touching && (cam?.id != layerId || rect != lastRect)) {
            layerId = cam?.id
            lastRect = rect
            svc.engine.floatLayerId = cam?.id
            if (cam != null) {
                layerToWindow(cam)
                try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
                notifyControls()
            }
        }
    }

    private fun dp(v: Int) = (v * density).toInt()

    private fun screen(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val d = svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    // ---------- Conversão tela <-> cena ----------
    // A tela do tablet ocupa a camada "Tela do tablet" (normalmente a cena inteira).
    // Levamos em conta o corte dessa camada e o recorte automático (preencher).

    private data class Mapping(val ox: Float, val oy: Float, val sx: Float, val sy: Float)

    private fun mapping(): Mapping {
        val (sw, sh) = screen()
        val e = svc.engine
        val scr = Studio.current().layers.firstOrNull { it.type == SourceType.SCREEN && it.visible }
            ?: return Mapping(0f, 0f, 1f, 1f)
        val fxc = 1f - scr.cropL - scr.cropR
        val fyc = 1f - scr.cropT - scr.cropB
        val ca = (sw * fxc) / (sh * fyc)
        val ra = (scr.w * e.canvasW) / (scr.h * e.canvasH)
        var fx = 1f
        var fy = 1f
        if (scr.fill) { if (ca > ra) fx = ra / ca else fy = ca / ra }
        // u_tela -> x_cena:  x = scr.x + ((u - cropL)/fxc - (1-fx)/2) / fx * scr.w
        val sx = scr.w / (fxc * fx)
        val sy = scr.h / (fyc * fy)
        val ox = scr.x - scr.cropL * sx - (1f - fx) / 2f / fx * scr.w
        val oy = scr.y - scr.cropT * sy - (1f - fy) / 2f / fy * scr.h
        return Mapping(ox, oy, sx, sy)
    }

    private fun layerToWindow(l: Layer) {
        val (sw, sh) = screen()
        val m = mapping()
        val u0 = (l.x - m.ox) / m.sx
        val v0 = (l.y - m.oy) / m.sy
        val uw = l.w / m.sx
        val vh = l.h / m.sy
        lp.x = (u0 * sw).toInt()
        lp.y = (v0 * sh).toInt()
        lp.width = max(dp(90), (uw * sw).toInt())
        lp.height = max(dp(60), (vh * sh).toInt())
        aspect = lp.width.toFloat() / lp.height
    }

    private fun windowToLayer(save: Boolean) {
        val id = layerId ?: return
        val (sw, sh) = screen()
        val m = mapping()
        val x = m.ox + lp.x.toFloat() / sw * m.sx
        val y = m.oy + lp.y.toFloat() / sh * m.sy
        val w = lp.width.toFloat() / sw * m.sx
        val h = lp.height.toFloat() / sh * m.sy
        Studio.updateLayer(id, save = save, notify = save) { it.copy(x = x, y = y, w = w, h = h) }
    }

    // ---------- Mostrar / esconder ----------

    fun show() {
        if (root != null) return
        val cam = StudioControl.cameraLayer()
        layerId = cam?.id
        svc.engine.floatLayerId = cam?.id

        lp = WindowManager.LayoutParams(
            dp(240), dp(135),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (cam != null) layerToWindow(cam) else {
            val (sw, sh) = screen()
            lp.width = dp(260); lp.height = lp.width * 9 / 16
            lp.x = sw - lp.width - dp(16); lp.y = sh - lp.height - dp(80)
            aspect = 16f / 9f
        }

        val r = FrameLayout(svc)
        val sv = SurfaceView(svc)
        sv.setZOrderOnTop(true)
        sv.holder.setFormat(PixelFormat.TRANSLUCENT)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { svc.engine.setPreview(Engine.FLOAT, h.surface, w, hh) }
            override fun surfaceDestroyed(h: SurfaceHolder) { svc.engine.setPreview(Engine.FLOAT, null, 0, 0) }
        })
        r.addView(sv, FrameLayout.LayoutParams(-1, -1))

        // Botão de fechar sempre visível
        r.addView(ImageButton(svc).apply {
            setImageResource(R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#B3000000")) }
            setPadding(dp(5), dp(5), dp(5), dp(5))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "Fechar"
            setOnClickListener { hide() }
        }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(5), dp(5), 0) })

        badge = TextView(svc).apply {
            textSize = 10f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.pill)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            visibility = View.GONE
        }
        r.addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(4), dp(4), 0, 0) })

        controls = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundResource(R.drawable.bar_bg)
            visibility = View.GONE
        }
        fun icon(res: Int, click: () -> Unit) = ImageButton(svc).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            setOnClickListener { click(); showControls() }
            controls.addView(this, LinearLayout.LayoutParams(dp(34), dp(34)))
        }
        btnRec = icon(R.drawable.ic_rec) { StudioControl.toggle(svc, StudioControl.REC); refresh() }
        btnRec.imageTintList = null
        btnLive = icon(R.drawable.ic_live) { StudioControl.toggle(svc, StudioControl.LIVE); refresh() }
        btnLive.imageTintList = null
        icon(R.drawable.ic_full) {
            svc.startActivity(Intent(svc, StudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        icon(R.drawable.ic_close) { hide() }
        r.addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(4) })

        setupTouch(r)
        try {
            wm.addView(r, lp)
            root = r
            ui.post(tick)
            Studio.addListener(studioListener)
            notifyControls()
        } catch (e: Exception) {
            svc.engine.floatLayerId = null
        }
    }

    fun hide() {
        val r = root ?: return
        root = null
        Studio.removeListener(studioListener)
        svc.controls.detach()
        ui.removeCallbacks(tick)
        ui.removeCallbacks(hideControls)
        try { wm.removeView(r) } catch (_: Exception) {}
        svc.engine.setPreview(Engine.FLOAT, null, 0, 0)
        svc.engine.floatLayerId = null
    }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 700)
        }
    }

    private fun refresh() {
        if (root == null) return
        val e = svc.engine
        val rec = e.recorder != null
        val live = e.rtmp != null
        btnRec.setImageResource(if (rec) R.drawable.ic_stop else R.drawable.ic_rec)
        btnLive.setImageResource(if (live) R.drawable.ic_live_stop else R.drawable.ic_live)
        val parts = mutableListOf<String>()
        if (live) parts += if (e.rtmp?.live == true) "AO VIVO" else "CONECTANDO"
        if (rec) parts += "REC"
        badge.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
        badge.text = "● " + parts.joinToString(" · ")
        badge.setTextColor(if (parts.isEmpty()) Color.WHITE else Color.parseColor("#FF6B6E"))
    }

    private val hideControls = Runnable { if (root != null) controls.visibility = View.GONE }

    private fun showControls() {
        controls.visibility = View.VISIBLE
        ui.removeCallbacks(hideControls)
        ui.postDelayed(hideControls, 4000)
    }

    // ---------- Arrastar (posição) e pinça (tamanho) ----------

    private fun setupTouch(v: View) {
        var startX = 0f
        var startY = 0f
        var winX = 0
        var winY = 0
        var moved = false
        var scaling = false
        val scale = ScaleGestureDetector(svc, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { scaling = true; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val (sw, _) = screen()
                val cx = lp.x + lp.width / 2
                val cy = lp.y + lp.height / 2
                val nw = (lp.width * d.scaleFactor).toInt().coerceIn(dp(90), sw)
                lp.width = nw
                lp.height = (nw / aspect).toInt()
                lp.x = cx - lp.width / 2
                lp.y = cy - lp.height / 2
                apply(false)
                moved = true
                return true
            }
        })
        v.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    startX = e.rawX; startY = e.rawY; winX = lp.x; winY = lp.y
                    moved = false; scaling = false
                }
                MotionEvent.ACTION_MOVE -> if (!scaling && e.pointerCount == 1) {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (moved || abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                        lp.x = winX + dx.toInt()
                        lp.y = winY + dy.toInt()
                        apply(false)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    touching = false
                    if (moved) apply(true) else svc.controls.toggle()
                    lastRect = StudioControl.cameraLayer()?.let { listOf(it.x, it.y, it.w, it.h) }
                }
                MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    if (moved) apply(true)
                }
            }
            true
        }
    }

    private fun apply(save: Boolean) {
        val r = root ?: return
        val (sw, sh) = screen()
        lp.x = lp.x.coerceIn(-lp.width / 2, sw - lp.width / 2)
        lp.y = lp.y.coerceIn(-lp.height / 2, sh - lp.height / 2)
        try { wm.updateViewLayout(r, lp) } catch (_: Exception) {}
        windowToLayer(save)
        notifyControls()
    }

    /** Se a orientação da tela mudar, reposiciona a janelinha a partir da camada. */
    fun onDisplayChanged() {
        val r = root ?: return
        val l = Studio.current().layers.firstOrNull { it.id == layerId } ?: return
        layerToWindow(l)
        try { wm.updateViewLayout(r, lp) } catch (_: Exception) {}
        notifyControls()
    }

    @Suppress("unused")
    private fun clamp01(v: Float) = min(1f, max(0f, v))
}
