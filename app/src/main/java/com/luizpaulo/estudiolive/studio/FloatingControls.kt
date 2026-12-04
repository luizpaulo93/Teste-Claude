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
import android.widget.SeekBar
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.luizpaulo.estudiolive.engine.Engine
import android.widget.TextView
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.engine.Captions
import com.luizpaulo.estudiolive.engine.Timers
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.linkKey
import com.luizpaulo.estudiolive.model.SourceType
import kotlin.math.abs

/**
 * Botão flutuante (arrastável) com o controle de tudo:
 * prévia da cena completa · cenas · elementos · tempo · camadas · webcam · gravar/live.
 * Mover o botão NÃO mexe na câmera do vídeo. Recolhe sozinho quando você toca fora dele.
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
    private lateinit var btnShare: ImageButton
    private lateinit var preview: SurfaceView
    private lateinit var qrBox: LinearLayout
    private var qrUrl: String? = null
    private var wantQr = false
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

    /** Altura da prévia na proporção da cena (16:9 ou vertical), sem passar de 35% da tela. */
    private fun previewH(): Int {
        val e = svc.engine
        val inner = panelW - dp(28)
        // Formato duplo: as duas miniaturas lado a lado (mesma altura)
        val ratio = when (e.formats) {
            "v" -> 16f / 9f
            "hv" -> 1f / (16f / 9f + 0.05f + 9f / 16f)
            else -> 9f / 16f
        }
        return (inner * ratio).toInt().coerceAtMost((screen().second * if (e.formats == "v") 0.45f else 0.35f).toInt())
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

        // Toque no endereço (quando transmitindo na rede): mostra o QR code para os alunos.
        status.setOnClickListener { toggleQr() }
        qrBox = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(4))
        }
        panel.addView(qrBox, LinearLayout.LayoutParams(-1, -2))

        // Prévia da cena completa (exatamente o que vai para a gravação/live)
        preview = SurfaceView(svc).apply {
            setZOrderMediaOverlay(true)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {}
                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { svc.engine.setPreview(Engine.FLOAT, h.surface, w, hh) }
                override fun surfaceDestroyed(h: SurfaceHolder) { svc.engine.setPreview(Engine.FLOAT, null, 0, 0) }
            })
        }
        panel.addView(preview, LinearLayout.LayoutParams(-1, previewH()).apply { topMargin = dp(6); bottomMargin = dp(2) })

        body = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(object : ScrollView(svc) {
            override fun onMeasure(w: Int, h: Int) {
                val max = (screen().second * 0.42f).toInt()
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.AT_MOST))
            }
        }.apply { isVerticalScrollBarEnabled = false; addView(body) })

        val bar = LinearLayout(svc).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        btnRec = iconBtn(R.drawable.ic_rec, false, "Gravar") { StudioControl.toggle(svc, StudioControl.REC) }
        btnLive = iconBtn(R.drawable.ic_live, true, "Transmitir") { StudioControl.toggle(svc, StudioControl.LIVE) }
        // Transmitir para a rede: liga; com ela ligada, o mesmo botão finaliza.
        btnShare = iconBtn(R.drawable.ic_cast, true, "Transmitir para a rede") {
            val e = svc.engine
            if (e.lan != null) e.stopLan()
            else if (com.luizpaulo.estudiolive.net.LanShare.localIp() == null) android.widget.Toast.makeText(svc, "Conecte o tablet a um Wi-Fi", android.widget.Toast.LENGTH_SHORT).show()
            else { wantQr = true; StudioControl.launch(svc, StudioControl.LAN, "", "") }
        }
        btnCc = chip("CC", false) { svc.setCaptions(!Captions.enabled) }
        val open = iconBtn(R.drawable.ic_full, true, "Abrir o app") {
            svc.startActivity(Intent(svc, StudioActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        val close = iconBtn(R.drawable.ic_close, true, "Fechar controles") { svc.hideOverlays() }
        for (v in listOf(btnRec, btnLive, btnShare, btnCc, open, close)) {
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
        svc.engine.setPreview(Engine.FLOAT, null, 0, 0)
    }

    fun toggle() {
        if (root != null) setExpanded(!expanded)
    }

    private fun setExpanded(on: Boolean) {
        expanded = on
        panel.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            svc.engine.floatLayerId = null
            preview.layoutParams = (preview.layoutParams as LinearLayout.LayoutParams).apply { height = previewH() }
            build()
        }
        layoutWindow()
    }

    private fun toggleQr() {
        val e = svc.engine
        val url = e.lanUrl
        if (qrBox.visibility == View.VISIBLE || url == null) { hideQr(); return }
        qrBox.removeAllViews()
        val active = listOf(e.chH, e.chV).filter { it.lanUrl != null }
        val row = LinearLayout(svc).apply { gravity = Gravity.CENTER_HORIZONTAL }
        for (c in active) {
            val u = c.lanUrl ?: continue
            val col = LinearLayout(svc).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(4), 0, dp(4), 0) }
            val sz = if (active.size > 1) 140 else 200
            col.addView(ImageView(svc).apply {
                setImageBitmap(com.luizpaulo.estudiolive.net.LanShare.qr(u, 480))
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.WHITE) }
                setPadding(dp(6), dp(6), dp(6), dp(6))
                setOnClickListener { hideQr() }
            }, LinearLayout.LayoutParams(dp(sz), dp(sz)))
            col.addView(TextView(svc).apply {
                text = (if (active.size > 1) (if (c.v) "▯ " else "▭ ") else "") + u.removePrefix("http://")
                textSize = if (active.size > 1) 13f else 18f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0)
            })
            row.addView(col)
        }
        qrBox.addView(row)
        qrUrl = url
        qrBox.visibility = View.VISIBLE
        layoutWindow()
    }

    private fun hideQr() {
        if (qrBox.visibility == View.GONE) return
        qrBox.visibility = View.GONE
        qrUrl = null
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

        // Formato duplo: escolhe qual estúdio controlar (cada um tem suas cenas e elementos)
        val dual = svc.engine.formats == "hv"
        if (!dual && Studio.both) Studio.both = false
        if (dual) {
            // Qual estúdio os controles mexem: horizontal, vertical ou os dois ao mesmo tempo
            body.addView(title("Controlar"))
            body.addView(grid(3, listOf(
                chip("▭ Horizontal", !Studio.both && !Studio.editV) { Studio.both = false; Studio.editV = false },
                chip("▯ Vertical", !Studio.both && Studio.editV) { Studio.both = false; Studio.editV = true },
                chip("▭▯ Os dois", Studio.both) { Studio.both = true },
            )))
        }
        body.addView(title("Cenas"))
        body.addView(scrollRow(Studio.scenes.mapIndexed { i, sc ->
            chip(sc.name, i == Studio.currentIndex) { if (Studio.both) Studio.selectSceneBoth(i) else Studio.selectScene(i) }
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
                val running = Timers.isRunning(t.linkKey)
                row.addView(chip(if (running) "⏸" else "▶", running) { Timers.toggle(t.linkKey) }, LinearLayout.LayoutParams(dp(52), -2).apply { marginEnd = dp(6) })
                row.addView(chip("↺", false) {
                    Timers.reset(t.linkKey)
                    if (t.temp && Studio.isShowing(t)) Timers.start(t.linkKey)
                }, LinearLayout.LayoutParams(dp(52), -2))
                body.addView(row)
            }
        }

        // Camadas: aparecer / sumir
        val main = Studio.viewLayers().filter { !it.temp && it.type != SourceType.CAPTIONS && it.type != SourceType.TIMER }.asReversed()
        if (main.isNotEmpty()) {
            body.addView(title("Camadas"))
            body.addView(grid(2, main.map { l ->
                chip((if (l.visible) "● " else "○ ") + short(l.name), l.visible) {
                    val v = !l.visible
                    Studio.updateLinked(l.id) { it.copy(visible = v) }
                }
            }))
        }

        // Webcam: um botão leva para o próximo canto; a barra ajusta o tamanho fino.
        val cam = StudioControl.cameraLayer()
        if (cam != null) {
            val cv = Studio.view(cam)
            body.addView(title("Webcam"))
            val row = LinearLayout(svc).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(chip("Canto " + cornerArrow(cv), false) { nextCorner(cam.id) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            row.addView(SeekBar(svc).apply {
                max = 100
                val mw = maxW(cv)
                progress = (((cv.w - 0.08f) / (mw - 0.08f).coerceAtLeast(0.01f)) * 100).toInt().coerceIn(0, 100)
                var r = right(cv)
                var b = bottom(cv)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, u: Boolean) {
                        if (u) {
                            Studio.updateLayer(cam.id, save = false, notify = false) {
                                resized(it, 0.08f + p / 100f * (maxW(it) - 0.08f), r, b)
                            }
                            if (Studio.both) otherCam(cam)?.let { o ->
                                Studio.updateLayerFor(o.id, !Studio.editV, save = false, notify = false) {
                                    resized(it, 0.08f + p / 100f * (maxW(it) - 0.08f), right(it), bottom(it))
                                }
                            }
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) {
                        svc.engine.interacting = true
                        // O canto é decidido no início do gesto e não muda durante o arraste.
                        Studio.current().layers.firstOrNull { it.id == cam.id }?.let { Studio.view(it) }?.let { r = right(it); b = bottom(it) }
                    }
                    override fun onStopTrackingTouch(sb: SeekBar) { svc.engine.interacting = false; Studio.save() }
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(row)
        }
        refresh()
        layoutWindow()
    }

    private fun short(s: String) = s.removePrefix("Nome: ").let { if (it.length > 18) it.take(17) + "…" else it }

    // Lado mais próximo da borda da cena (estável mesmo quando a câmera fica grande)
    private fun right(l: Layer) = (1f - (l.x + l.w)) < l.x
    private fun bottom(l: Layer) = (1f - (l.y + l.h)) < l.y
    /** Maior largura possível sem a câmera sair da cena (respeita a proporção). */
    private fun maxW(l: Layer) = if (l.h <= 0f) 1f else minOf(1f, l.w / l.h)
    private fun cornerArrow(l: Layer) = when {
        right(l) && bottom(l) -> "↘"
        !right(l) && bottom(l) -> "↙"
        !right(l) -> "↖"
        else -> "↗"
    }

    /** Próximo canto: ↘ → ↙ → ↖ → ↗ → ↘ (encostada na quina da cena do estúdio) */
    /** Próximo canto; no modo "os dois", a webcam do outro formato vai para o mesmo canto. */
    private fun nextCorner(id: String) {
        val cam = Studio.current().layers.firstOrNull { it.id == id } ?: return
        val target = cornerAfter(cam)
        moveToCorner(id, Studio.editV, target)
        if (Studio.both) otherCam(cam)?.let { moveToCorner(it.id, !Studio.editV, target) }
    }

    private fun otherCam(cam: Layer): Layer? {
        val v = !Studio.editV
        return Studio.linkedIn(v, cam) ?: Studio.layersOf(v).lastOrNull { it.type == cam.type && it.visible }
    }

    /** 0 = ↘, 1 = ↙, 2 = ↖, 3 = ↗ */
    private fun cornerAfter(l: Layer): Int = when {
        right(l) && bottom(l) -> 1
        !right(l) && bottom(l) -> 2
        !right(l) -> 3
        else -> 0
    }

    private fun moveToCorner(id: String, vertical: Boolean, c: Int) {
        Studio.updateLayerFor(id, vertical) { l ->
            val (nx, ny) = when (c) {
                0 -> 1f - l.w to 1f - l.h
                1 -> 0f to 1f - l.h
                2 -> 0f to 0f
                else -> 1f - l.w to 0f
            }
            l.copy(x = nx, y = ny)
        }
    }

    private fun nextCornerOld(id: String) {
        val m = 0f
        Studio.updateLayer(id) { l ->
            val (nx, ny) = when {
                right(l) && bottom(l) -> m to 1f - l.h - m
                !right(l) && bottom(l) -> m to m
                !right(l) -> 1f - l.w - m to m
                else -> 1f - l.w - m to 1f - l.h - m
            }
            l.copy(x = nx, y = ny)
        }
    }

    /**
     * Novo tamanho mantendo a proporção, com a quina da câmera travada na quina da cena
     * em que ela está (ex.: no canto ↗, o canto superior direito da webcam fica preso lá).
     */
    private fun resized(l: Layer, nw0: Float, r: Boolean, b: Boolean): Layer {
        val nw = nw0.coerceIn(0.08f, maxW(l))
        val nh = (nw * l.h / l.w).coerceAtMost(1f)
        val nx = if (r) 1f - nw else 0f
        val ny = if (b) 1f - nh else 0f
        return l.copy(x = nx, y = ny, w = nw, h = nh)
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
        val busy = rec || live || e.lan != null
        ring.setStroke(dp(if (busy) 3 else 2), Color.parseColor(if (busy) "#FF4D4F" else "#55FFFFFF"))
        if (!expanded) return
        btnRec.setImageResource(if (rec) R.drawable.ic_stop else R.drawable.ic_rec)
        btnLive.setImageResource(if (live) R.drawable.ic_live_stop else R.drawable.ic_live)
        btnLive.imageTintList = if (live) null else ColorStateList.valueOf(Color.WHITE)
        val lanOn = e.lan != null
        if (!lanOn && qrUrl != null) hideQr()
        // Acabou de ligar pelo popup (talvez depois de escolher o app): mostra o QR code.
        if (lanOn && wantQr) { wantQr = false; if (qrBox.visibility != View.VISIBLE) toggleQr() }
        btnShare.imageTintList = ColorStateList.valueOf(if (lanOn) Color.BLACK else Color.WHITE)
        (btnShare.background as? GradientDrawable)?.setColor(Color.parseColor(if (lanOn) "#FFD54F" else "#2A2D35"))
        btnShare.contentDescription = if (lanOn) "Finalizar transmissão na rede" else "Transmitir para a rede"
        val cc = Captions.enabled
        btnCc.setTextColor(if (cc) Color.BLACK else Color.WHITE)
        (btnCc.background as? GradientDrawable)?.setColor(Color.parseColor(if (cc) "#FFD54F" else "#2A2D35"))
        status.text = (e.statusText() ?: "Pronto") + if (lanOn && qrUrl == null) "   ▸ QR" else ""
        status.setTextColor(Color.parseColor(if (busy) "#FF6B6E" else "#9A9DA6"))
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
