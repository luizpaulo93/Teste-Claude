package com.luizpaulo.estudiolive.studio

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.util.formatTime
import kotlin.math.abs

/** Botão flutuante (arrastável) com o controle de cenas, gravação e transmissão. */
class FloatingControls(private val svc: StudioService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val ui = Handler(Looper.getMainLooper())
    private val density = svc.resources.displayMetrics.density
    private var root: LinearLayout? = null
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var bubble: FrameLayout
    private lateinit var ring: GradientDrawable
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private lateinit var scenes: LinearLayout
    private lateinit var quick: LinearLayout
    private lateinit var btnRec: ImageButton
    private lateinit var btnLive: ImageButton
    private lateinit var btnCam: ImageButton
    private var expanded = false
    private var bx = -1 // posição da bolinha na tela
    private var by = -1
    private var attached = false // acompanhando a webcam
    private val listener: () -> Unit = { if (expanded) fillScenes() }

    val isShowing get() = root != null

    private fun dp(v: Int) = (v * density).toInt()

    private fun screen(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        return dm.widthPixels to dm.heightPixels
    }

    private val bs get() = dp(52)
    private val gap get() = dp(8)

    /**
     * Gruda a bolinha ao lado da webcam, sempre do lado voltado para o centro da tela.
     * Chamado pela webcam sempre que ela se move ou muda de tamanho.
     */
    fun anchorTo(x: Int, y: Int, w: Int, h: Int) {
        val (sw, sh) = screen()
        attached = true
        val camCenterX = x + w / 2
        bx = if (camCenterX > sw / 2) x - bs - gap else x + w + gap
        by = y + h / 2 - bs / 2
        bx = bx.coerceIn(0, sw - bs)
        by = by.coerceIn(0, sh - bs)
        layoutWindow()
    }

    /** A webcam foi escondida: a bolinha fica livre para arrastar. */
    fun detach() {
        attached = false
    }

    /** Posiciona a janela para que a bolinha fique em (bx, by) e o menu abra para o centro. */
    private fun layoutWindow() {
        val r = root ?: return
        val (sw, sh) = screen()
        val toLeft = bx + bs / 2 > sw / 2
        val toUp = by + bs / 2 > sh / 2
        r.gravity = if (toLeft) Gravity.END else Gravity.START
        if (expanded) {
            val wantPanelFirst = toUp
            val panelFirst = r.indexOfChild(panel) == 0
            if (wantPanelFirst != panelFirst) {
                r.removeView(panel)
                val plp = LinearLayout.LayoutParams(-2, -2).apply {
                    if (wantPanelFirst) bottomMargin = dp(6) else topMargin = dp(6)
                }
                if (wantPanelFirst) r.addView(panel, 0, plp) else r.addView(panel, plp)
            }
        }
        r.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val rw = r.measuredWidth
        val rh = r.measuredHeight
        lp.x = (if (toLeft) bx + bs - rw else bx).coerceIn(0, maxOf(0, sw - rw))
        lp.y = (if (toUp && expanded) by + bs - rh else by).coerceIn(0, maxOf(0, sh - rh))
        try { wm.updateViewLayout(r, lp) } catch (_: Exception) {}
    }

    fun show() {
        if (root != null) return
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (bx < 0) { bx = dp(16); by = dp(120) }
        lp.x = bx
        lp.y = by

        val r = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }

        // Bolinha
        bubble = FrameLayout(svc)
        ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#E615171C"))
            setStroke(dp(2), Color.parseColor("#55FFFFFF"))
        }
        bubble.background = ring
        bubble.elevation = dp(6).toFloat()
        bubble.addView(ImageView(svc).apply {
            setImageResource(R.drawable.ic_tune)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }, FrameLayout.LayoutParams(-1, -1))
        r.addView(bubble, LinearLayout.LayoutParams(dp(52), dp(52)))

        // Painel
        panel = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.parseColor("#F215171C")) }
            setPadding(dp(10), dp(8), dp(10), dp(10))
            visibility = View.GONE
            elevation = dp(6).toFloat()
        }
        status = TextView(svc).apply { textSize = 12f; setTextColor(Color.parseColor("#9A9DA6")); setPadding(dp(4), 0, 0, dp(6)) }
        panel.addView(status)
        scenes = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(HorizontalScrollView(svc).apply {
            isHorizontalScrollBarEnabled = false
            addView(scenes)
        }, LinearLayout.LayoutParams(dp(260), -2))
        // Atalhos: elementos temporários, cronômetro e legendas
        quick = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        panel.addView(HorizontalScrollView(svc).apply {
            isHorizontalScrollBarEnabled = false
            addView(quick)
        }, LinearLayout.LayoutParams(dp(260), -2))

        val row = LinearLayout(svc).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        fun icon(res: Int, tint: Boolean, desc: String, click: () -> Unit) = ImageButton(svc).apply {
            setImageResource(res)
            imageTintList = if (tint) ColorStateList.valueOf(Color.WHITE) else null
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#2A2D35")) }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = desc
            setOnClickListener { click(); ui.postDelayed({ refresh() }, 250) }
            row.addView(this, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(8) })
        }
        btnRec = icon(R.drawable.ic_rec, false, "Gravar") { StudioControl.toggle(svc, StudioControl.REC) }
        btnLive = icon(R.drawable.ic_live, false, "Transmitir") { StudioControl.toggle(svc, StudioControl.LIVE) }
        btnCam = icon(R.drawable.ic_pip, true, "Webcam") {
            if (svc.floating.isShowing) svc.floating.hide() else svc.floating.show()
        }
        icon(R.drawable.ic_full, true, "Abrir o app") {
            svc.startActivity(Intent(svc, StudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        icon(R.drawable.ic_close, true, "Fechar") { svc.hideOverlays() }
        panel.addView(row)
        r.addView(panel, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })

        setupTouch()
        try {
            wm.addView(r, lp)
            root = r
            Studio.addListener(listener)
            ui.post(tick)
            layoutWindow()
        } catch (_: Exception) {
        }
    }

    fun hide() {
        val r = root ?: return
        root = null
        expanded = false
        Studio.removeListener(listener)
        ui.removeCallbacks(tick)
        try { wm.removeView(r) } catch (_: Exception) {}
    }

    fun toggle() {
        if (root != null) setExpanded(!expanded)
    }

    private fun setExpanded(on: Boolean) {
        expanded = on
        panel.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            fillScenes()
            refresh()
        }
        layoutWindow()
    }

    private fun chip(text: String, on: Boolean, click: () -> Unit) = TextView(svc).apply {
        this.text = text
        textSize = 13f
        setTextColor(if (on) Color.BLACK else Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(if (on) Color.parseColor("#FFD54F") else Color.parseColor("#3A2A2D"))
            setStroke(dp(1), Color.parseColor("#66FF6B6E"))
        }
        setPadding(dp(12), dp(7), dp(12), dp(7))
        setOnClickListener { click(); ui.postDelayed({ fillScenes() }, 150) }
    }

    private fun fillQuick() {
        quick.removeAllViews()
        val lp = { LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) } }
        for (g in Studio.groups()) quick.addView(chip("▶ $g", false) { Studio.trigger(g) }, lp())
        val timer = Studio.current().layers.firstOrNull {
            it.type == com.luizpaulo.estudiolive.model.SourceType.TIMER && !it.temp && it.timerMode != "clock"
        }
        if (timer != null) {
            val running = com.luizpaulo.estudiolive.engine.Timers.isRunning(timer.id)
            quick.addView(chip(if (running) "⏸ Tempo" else "▶ Tempo", running) { com.luizpaulo.estudiolive.engine.Timers.toggle(timer.id) }, lp())
            quick.addView(chip("↺ Tempo", false) { com.luizpaulo.estudiolive.engine.Timers.reset(timer.id) }, lp())
        }
        val cc = com.luizpaulo.estudiolive.engine.Captions.enabled
        quick.addView(chip("CC Legendas", cc) { svc.setCaptions(!cc) }, lp())
    }

    private fun fillScenes() {
        fillQuick()
        scenes.removeAllViews()
        Studio.scenes.forEachIndexed { i, sc ->
            val sel = i == Studio.currentIndex
            scenes.addView(TextView(svc).apply {
                text = sc.name
                textSize = 13f
                typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (sel) Color.BLACK else Color.parseColor("#EDEDED"))
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (sel) Color.WHITE else Color.parseColor("#2A2D35"))
                }
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setOnClickListener { Studio.selectScene(i) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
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
        ring.setStroke(dp(if (rec || live) 3 else 2), Color.parseColor(if (rec || live) "#FF4D4F" else "#55FFFFFF"))
        if (!expanded) return
        btnRec.setImageResource(if (rec) R.drawable.ic_stop else R.drawable.ic_rec)
        btnLive.setImageResource(if (live) R.drawable.ic_live_stop else R.drawable.ic_live)
        btnLive.imageTintList = if (live) null else ColorStateList.valueOf(Color.WHITE)
        btnCam.alpha = if (svc.floating.isShowing) 1f else 0.45f
        status.text = e.statusText() ?: "Pronto"
        status.setTextColor(Color.parseColor(if (rec || live) "#FF6B6E" else "#9A9DA6"))
    }

    private fun setupTouch() {
        var sx = 0f
        var sy = 0f
        var wx = 0
        var wy = 0
        var moved = false
        bubble.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; wx = bx; wy = by; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - sx
                    val dy = e.rawY - sy
                    // Grudada na webcam ela só acompanha; solta, dá para arrastar.
                    if (!attached && (moved || abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        moved = true
                        val (sw, sh) = screen()
                        bx = (wx + dx.toInt()).coerceIn(0, sw - bs)
                        by = (wy + dy.toInt()).coerceIn(0, sh - bs)
                        layoutWindow()
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) setExpanded(!expanded)
            }
            true
        }
    }

    @Suppress("unused")
    private fun formatted(ms: Long) = formatTime(ms)
}
