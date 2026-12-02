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
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.engine.Captions
import com.luizpaulo.estudiolive.engine.Timers
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.SourceType
import kotlin.math.abs

/**
 * Botão flutuante (arrastável) com o controle de tudo, organizado em seções:
 * cenas · elementos · tempo · camadas · webcam · gravar/live.
 * Recolhe sozinho quando você toca fora dele.
 */
class FloatingControls(private val svc: StudioService) {
    private val wm = svc.getSystemService(WindowManager::class.java)
    private val ui = Handler(Looper.getMainLooper())
    private val density = svc.resources.displayMetrics.density
    private var root: LinearLayout? = null
    private lateinit var lp: WindowManager.LayoutParams
    private lateinit var bubble: FrameLayout
    private lateinit var ring: GradientDrawable
    private lateinit var panel: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private lateinit var btnRec: ImageButton
    private lateinit var btnLive: ImageButton
    private lateinit var btnCam: ImageButton
    private lateinit var btnCc: TextView
    private val timerLabels = HashMap<String, TextView>()
    private var expanded = false
    private var bx = -1
    private var by = -1
    private var attached = false
    private val listener: () -> Unit = { if (expanded) build() }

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
    private val panelW get() = dp(340)

    // ---------- Posição (grudada na webcam, voltada para o centro) ----------

    fun anchorTo(x: Int, y: Int, w: Int, h: Int) {
        val (sw, sh) = screen()
        attached = true
        bx = if (x + w / 2 > sw / 2) x - bs - gap else x + w + gap
        by = y + h / 2 - bs / 2
        bx = bx.coerceIn(0, sw - bs)
        by = by.coerceIn(0, sh - bs)
        layoutWindow()
    }

    fun detach() {
        attached = false
    }

    private fun layoutWindow() {
        val r = root ?: return
        val (sw, sh) = screen()
        val toLeft = bx + bs / 2 > sw / 2
        val toUp = by + bs / 2 > sh / 2
        r.gravity = if (toLeft) Gravity.END else Gravity.START
        if (expanded) {
            val panelFirst = r.indexOfChild(panel) == 0
            if (toUp != panelFirst) {
                r.removeView(panel)
                val plp = LinearLayout.LayoutParams(panelW, -2).apply { if (toUp) bottomMargin = dp(6) else topMargin = dp(6) }
                if (toUp) r.addView(panel, 0, plp) else r.addView(panel, plp)
            }
        }
        r.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val rw = r.measuredWidth
        val rh = r.measuredHeight
        lp.x = (if (toLeft) bx + bs - rw else bx).coerceIn(0, maxOf(0, sw - rw))
        lp.y = (if (toUp && expanded) by + bs - rh else by).coerceIn(0, maxOf(0, sh - rh))
        try { wm.updateViewLayout(r, lp) } catch (_: Exception) {}
    }

    // ---------- Mostrar / esconder ----------

    fun show() {
        if (root != null) return
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (bx < 0) { bx = dp(16); by = dp(120) }
        lp.x = bx; lp.y = by

        val r = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        // Tocou fora: recolhe o painel
        r.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE && expanded) setExpanded(false)
            false
        }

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
        r.addView(bubble, LinearLayout.LayoutParams(bs, bs))

        panel = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(Color.parseColor("#F515171C")) }
            setPadding(dp(14), dp(10), dp(14), dp(12))
            visibility = View.GONE
            elevation = dp(8).toFloat()
        }
        val head = LinearLayout(svc).apply { gravity = Gravity.CENTER_VERTICAL }
        status = TextView(svc).apply { textSize = 13f; setTextColor(Color.parseColor("#9A9DA6")) }
        head.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(iconBtn(R.drawable.ic_close, true, "Recolher", 30) { setExpanded(false) })
        panel.addView(head)

        body = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(object : ScrollView(svc) {
            override fun onMeasure(w: Int, h: Int) {
                val max = (screen().second * 0.55f).toInt()
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST))
            }
        }.apply { isVerticalScrollBarEnabled = false; addView(body) })

        val bar = LinearLayout(svc).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        btnRec = iconBtn(R.drawable.ic_rec, false, "Gravar") { StudioControl.toggle(svc, StudioControl.REC) }
        btnLive = iconBtn(R.drawable.ic_live, true, "Transmitir") { StudioControl.toggle(svc, StudioControl.LIVE) }
        btnCc = chip("CC", false) { svc.setCaptions(!Captions.enabled) }
        btnCam = iconBtn(R.drawable.ic_pip, true, "Janelinha da webcam") {
            if (svc.floating.isShowing) svc.floating.hide() else svc.floating.show()
        }
        val open = iconBtn(R.drawable.ic_full, true, "Abrir o app") {
            svc.startActivity(Intent(svc, StudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        val close = iconBtn(R.drawable.ic_close, true, "Fechar controles") { svc.hideOverlays() }
        for (v in listOf(btnRec, btnLive, btnCc, btnCam, open, close)) {
            bar.addView(v, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        }
        panel.addView(bar)
        r.addView(panel, LinearLayout.LayoutParams(panelW, -2).apply { topMargin = dp(6) })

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
        if (on) build()
        layoutWindow()
    }

    // ---------- Peças visuais ----------

    private fun chip(text: String, on: Boolean, click: () -> Unit) = TextView(svc).apply {
        this.text = text
        textSize = 14f
        gravity = Gravity.CENTER
        maxLines = 1
        typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setTextColor(if (on) Color.BLACK else Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(if (on) Color.parseColor("#FFD54F") else Color.parseColor("#2A2D35"))
        }
        setPadding(dp(14), dp(9), dp(14), dp(9))
        setOnClickListener { click(); ui.postDelayed({ if (expanded) build() }, 120) }
    }

    private fun iconBtn(res: Int, tint: Boolean, desc: String, sizeDp: Int = 44, click: () -> Unit) = ImageButton(svc).apply {
        setImageResource(res)
        imageTintList = if (tint) ColorStateList.valueOf(Color.WHITE) else null
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#2A2D35")) }
        val pad = dp(sizeDp / 4)
        setPadding(pad, pad, pad, pad)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = desc
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        setOnClickListener { click(); ui.postDelayed({ refresh() }, 250) }
    }

    private fun title(t: String) = TextView(svc).apply {
        text = t.uppercase()
        textSize = 11f
        letterSpacing = 0.08f
        setTextColor(Color.parseColor("#8A8D96"))
        setPadding(dp(2), dp(12), 0, dp(6))
    }

    private fun scrollRow(views: List<View>): View {
        val row = LinearLayout(svc)
        views.forEach { row.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }) }
        return HorizontalScrollView(svc).apply { isHorizontalScrollBarEnabled = false; addView(row) }
    }

    private fun grid(cols: Int, views: List<View>): View {
        val g = GridLayout(svc).apply { columnCount = cols }
        for (v in views) {
            g.addView(v, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                width = 0; setMargins(0, 0, dp(6), dp(6))
            })
        }
        return g
    }

    // ---------- Seções ----------

    private fun build() {
        body.removeAllViews()
        timerLabels.clear()
        val layers = Studio.current().layers

        body.addView(title("Cenas"))
        body.addView(scrollRow(Studio.scenes.mapIndexed { i, sc ->
            chip(sc.name, i == Studio.currentIndex) { Studio.selectScene(i) }
        }))

        // Elementos temporários: toque mostra, toque de novo esconde (amarelo = na tela)
        val groups = Studio.groups()
        val lone = Studio.loneTemps()
        if (groups.isNotEmpty() || lone.isNotEmpty()) {
            body.addView(title("Elementos"))
            val chips = groups.map { g -> chip(g, Studio.isGroupShowing(g)) { Studio.trigger(g) } } +
                lone.map { l -> chip(short(l.name), Studio.isShowing(l)) { Studio.toggle(l) } }
            body.addView(grid(3, chips))
        }

        // Tempo: pausar / reiniciar
        val timers = layers.filter { it.type == SourceType.TIMER && it.timerMode != "clock" }
        if (timers.isNotEmpty()) {
            body.addView(title("Tempo"))
            for (t in timers) {
                val row = LinearLayout(svc).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, 0, dp(6)) }
                val lbl = TextView(svc).apply { textSize = 14f; setTextColor(Color.WHITE); maxLines = 1 }
                timerLabels[t.id] = lbl
                row.addView(lbl, LinearLayout.LayoutParams(0, -2, 1f))
                val running = Timers.isRunning(t.id)
                row.addView(chip(if (running) "⏸" else "▶", running) { Timers.toggle(t.id) }, LinearLayout.LayoutParams(dp(52), -2).apply { marginEnd = dp(6) })
                row.addView(chip("↺", false) {
                    Timers.reset(t.id)
                    if (t.temp && Studio.isShowing(t)) Timers.start(t.id)
                }, LinearLayout.LayoutParams(dp(52), -2))
                body.addView(row)
            }
        }

        // Camadas: aparecer / sumir
        val main = layers.filter { !it.temp && it.type != SourceType.CAPTIONS && it.type != SourceType.TIMER }.asReversed()
        if (main.isNotEmpty()) {
            body.addView(title("Camadas"))
            body.addView(grid(2, main.map { l ->
                chip((if (l.visible) "● " else "○ ") + short(l.name), l.visible) {
                    Studio.updateLayer(l.id) { it.copy(visible = !it.visible) }
                }
            }))
        }

        // Webcam: cantos e tamanho
        val cam = StudioControl.cameraLayer()
        if (cam != null) {
            body.addView(title("Webcam"))
            body.addView(grid(6, listOf(
                chip("↖", false) { corner(cam, 0) }, chip("↗", false) { corner(cam, 1) },
                chip("↙", false) { corner(cam, 2) }, chip("↘", false) { corner(cam, 3) },
                chip("−", false) { scale(cam, 0.87f) }, chip("+", false) { scale(cam, 1.15f) },
            )))
        }
        refresh()
        layoutWindow()
    }

    private fun short(s: String) = s.removePrefix("Nome: ").let { if (it.length > 18) it.take(17) + "…" else it }

    private fun corner(l: Layer, c: Int) {
        val m = 0.02f
        val x = if (c == 0 || c == 2) m else 1f - l.w - m
        val y = if (c == 0 || c == 1) m else 1f - l.h - m
        Studio.updateLayer(l.id) { it.copy(x = x, y = y) }
    }

    private fun scale(l: Layer, f: Float) {
        Studio.updateLayer(l.id) {
            val nw = (it.w * f).coerceIn(0.08f, 1f)
            val nh = nw * it.h / it.w
            val right = it.x + it.w / 2 > 0.5f
            val bottom = it.y + it.h / 2 > 0.5f
            val nx = if (right) it.x + it.w - nw else it.x
            val ny = if (bottom) it.y + it.h - nh else it.y
            it.copy(x = nx, y = ny, w = nw, h = nh)
        }
    }

    // ---------- Atualização contínua ----------

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 500)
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
        val cc = Captions.enabled
        btnCc.setTextColor(if (cc) Color.BLACK else Color.WHITE)
        (btnCc.background as? GradientDrawable)?.setColor(Color.parseColor(if (cc) "#FFD54F" else "#2A2D35"))
        status.text = e.statusText() ?: "Pronto"
        status.setTextColor(Color.parseColor(if (rec || live) "#FF6B6E" else "#9A9DA6"))
        val layers = Studio.current().layers
        for ((id, tv) in timerLabels) {
            val l = layers.firstOrNull { it.id == id } ?: continue
            tv.text = "${short(l.name)}   ${Timers.text(l)}"
        }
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
}
