package com.luizpaulo.estudiolive.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.linkKey
import com.luizpaulo.estudiolive.model.SourceType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/** Fontes incluídas no app (Google Fonts, licença OFL). */
object Fonts {
    data class F(val key: String, val label: String, val file: String?, val weight: Int = 0)

    val all = listOf(
        F("", "Padrão (negrito)", null),
        F("bebas", "Bebas Neue", "BebasNeue-Regular.ttf"),
        F("anton", "Anton", "Anton-Regular.ttf"),
        F("orbitron", "Orbitron (digital)", "Orbitron.ttf", 800),
        F("sharetech", "Share Tech Mono", "ShareTechMono-Regular.ttf"),
        F("poppins", "Poppins Bold", "Poppins-Bold.ttf"),
        F("poppinsx", "Poppins Extra Bold", "Poppins-ExtraBold.ttf"),
        F("poppinss", "Poppins SemiBold", "Poppins-SemiBold.ttf"),
        F("righteous", "Righteous", "Righteous-Regular.ttf"),
        F("press", "Press Start (retrô)", "PressStart2P-Regular.ttf"),
    )

    private val cache = ConcurrentHashMap<String, Typeface>()

    fun typeface(ctx: Context, key: String): Typeface = cache.getOrPut(key) {
        val f = all.firstOrNull { it.key == key }
        val path = f?.file?.let { "fonts/$it" }
        try {
            if (path == null) Typeface.DEFAULT_BOLD
            else if (f.weight > 0) Typeface.Builder(ctx.assets, path).setFontVariationSettings("'wght' ${f.weight}").build()
                ?: Typeface.createFromAsset(ctx.assets, path)
            else Typeface.createFromAsset(ctx.assets, path)
        } catch (e: Exception) {
            Typeface.DEFAULT_BOLD
        }
    }
}

/** Desenha texto com contorno e/ou brilho (estilo de destaque). */
object Styler {
    fun paint(ctx: Context, font: String, size: Float, color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.typeface(ctx, font)
        textSize = size
        this.color = color
    }

    fun draw(c: Canvas, text: String, x: Float, y: Float, p: Paint, outline: Boolean, glow: Boolean, glowColor: Int) {
        val size = p.textSize
        if (glow) {
            val g = Paint(p).apply { setShadowLayer(size * 0.35f, 0f, 0f, glowColor) }
            c.drawText(text, x, y, g)
            g.setShadowLayer(size * 0.12f, 0f, 0f, glowColor)
            c.drawText(text, x, y, g)
        } else if (!outline) {
            val s = Paint(p).apply { setShadowLayer(size * 0.06f, 0f, size * 0.035f, 0x99000000.toInt()) }
            c.drawText(text, x, y, s)
        }
        if (outline) {
            val o = Paint(p).apply {
                style = Paint.Style.STROKE
                strokeWidth = size * 0.09f
                strokeJoin = Paint.Join.ROUND
                color = Color.BLACK
            }
            c.drawText(text, x, y, o)
        }
        if (glow || outline) c.drawText(text, x, y, p)
    }

    /** Maior tamanho em que [text] cabe em largura e altura. */
    fun fit(p: Paint, text: String, maxW: Float, maxH: Float): Float {
        p.textSize = 100f
        val w = max(1f, p.measureText(text))
        val fm = p.fontMetrics
        val h = max(1f, fm.descent - fm.ascent)
        return min(100f * maxW / w, 100f * maxH / h)
    }
}

/** Estado dos cronômetros (um por camada). */
object Timers {
    private class T(var running: Boolean = false, var startedAt: Long = 0L, var accumulated: Long = 0L)
    private val map = ConcurrentHashMap<String, T>()

    private fun t(id: String) = map.getOrPut(id) { T() }

    fun elapsedMs(id: String): Long {
        val s = t(id)
        return s.accumulated + if (s.running) System.currentTimeMillis() - s.startedAt else 0L
    }

    fun isRunning(id: String) = t(id).running

    fun start(id: String) { val s = t(id); if (!s.running) { s.running = true; s.startedAt = System.currentTimeMillis() } }
    fun pause(id: String) { val s = t(id); if (s.running) { s.accumulated += System.currentTimeMillis() - s.startedAt; s.running = false } }
    fun toggle(id: String) = if (isRunning(id)) pause(id) else start(id)
    fun reset(id: String) { map[id] = T() }

    private fun fmt(ms: Long, forceHours: Boolean): String {
        val s = max(0L, ms / 1000)
        val h = s / 3600
        val m = (s / 60) % 60
        val sec = s % 60
        return if (h > 0 || forceHours) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
    }

    fun remainingMs(l: Layer): Long = l.timerSecs * 1000L - elapsedMs(l.linkKey)

    fun text(l: Layer): String = when (l.timerMode) {
        "clock" -> SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        "up" -> fmt(elapsedMs(l.linkKey), false)
        else -> {
            val left = l.timerSecs * 1000L - elapsedMs(l.linkKey)
            if (left <= 0 && isRunning(l.linkKey)) pause(l.linkKey)
            fmt(left + 999, l.timerSecs >= 3600) // arredonda para cima (00:01 até o último segundo)
        }
    }
}

/** Texto atual das legendas automáticas. */
object Captions {
    @Volatile var enabled = false
    @Volatile private var committed = ""
    @Volatile private var partial = ""
    @Volatile private var lastUpdate = 0L
    @Volatile var status = ""

    fun update(partialText: String) {
        partial = partialText
        lastUpdate = System.currentTimeMillis()
    }

    fun commit(finalText: String) {
        if (finalText.isNotBlank()) committed = (committed + " " + finalText.trim()).trim().takeLast(400)
        partial = ""
        lastUpdate = System.currentTimeMillis()
    }

    fun clear() { committed = ""; partial = ""; lastUpdate = 0L }

    /** Uma linha com as palavras mais recentes (vai "rolando" conforme você fala). */
    fun line(maxChars: Int): String {
        if (!enabled) return ""
        if (System.currentTimeMillis() - lastUpdate > 3500) return ""
        val all = (committed + " " + partial).trim()
        if (all.length <= maxChars) return all
        val tail = all.takeLast(maxChars)
        val cut = tail.indexOf(' ')
        return if (cut in 0..(maxChars / 3)) tail.substring(cut + 1) else tail
    }

    /** Últimas linhas para mostrar (some depois de alguns segundos de silêncio). */
    fun lines(maxChars: Int, maxLines: Int = 2): List<String> {
        if (!enabled) return emptyList()
        if (System.currentTimeMillis() - lastUpdate > 3500) return emptyList()
        val all = (committed + " " + partial).trim()
        if (all.isEmpty()) return emptyList()
        val words = all.split(Regex("\\s+"))
        val out = ArrayList<String>()
        var line = StringBuilder()
        for (w in words) {
            if (line.isNotEmpty() && line.length + 1 + w.length > maxChars) { out += line.toString(); line = StringBuilder() }
            if (line.isNotEmpty()) line.append(' ')
            line.append(w)
        }
        if (line.isNotEmpty()) out += line.toString()
        return out.takeLast(maxLines)
    }
}

/**
 * Fonte de texto que muda sozinha (cronômetro, nome na tela, legenda).
 * Desenha o texto no tamanho exato da caixa da camada — nada fica esticado.
 */
class DynamicTextSource(private val ctx: Context, key: String) : Source(key) {
    private var contentKey = ""
    private var bmp: Bitmap? = null

    override fun start() {
        isOes = false
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        Matrix.setIdentityM(texMatrix, 0)
        Matrix.translateM(texMatrix, 0, 0f, 1f, 0f)
        Matrix.scaleM(texMatrix, 0, 1f, -1f, 1f)
    }

    /** Chamado a cada quadro com a camada atual: redesenha só quando o conteúdo muda. */
    fun sync(l: Layer) {
        val bw = (l.w * 1920).toInt().coerceIn(8, 2560)
        val bh = (l.h * 1080).toInt().coerceIn(8, 1600)
        val content = when (l.type) {
            SourceType.TIMER -> Timers.text(l)
            SourceType.CAPTIONS -> Captions.line(maxChars(l, bw, bh))
            else -> ""
        }
        val k = "$bw|$bh|$content|${l.text}|${l.sub}|${l.font}|${l.color}|${l.accent}|${l.bgColor}|${l.outline}|${l.glow}|${l.textSize}"
        if (k == contentKey) return
        contentKey = k
        val b = bmp?.takeIf { it.width == bw && it.height == bh } ?: Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { bmp?.recycle(); bmp = it }
        b.eraseColor(Color.TRANSPARENT)
        val c = Canvas(b)
        when (l.type) {
            SourceType.TIMER -> drawTimer(c, l, content, bw.toFloat(), bh.toFloat())
            SourceType.LOWER_THIRD -> drawLowerThird(c, l, bw.toFloat(), bh.toFloat())
            SourceType.CAPTIONS -> drawCaptions(c, l, content, bw.toFloat(), bh.toFloat())
            else -> {}
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        width = bw; height = bh
        ready = true
    }

    private fun maxChars(l: Layer, bw: Int, bh: Int): Int {
        val size = captionSize(l, bh.toFloat())
        val p = Styler.paint(ctx, l.font, size, Color.WHITE)
        val avg = max(1f, p.measureText("abcdefghij mnopqrst") / 19f)
        return ((bw * 0.92f) / avg).toInt().coerceIn(12, 80)
    }

    /** Tamanho do texto da legenda (controle deslizante), limitado à altura da caixa. */
    private fun captionSize(l: Layer, bh: Float) = (l.textSize * 1.5f).coerceAtMost(bh * 0.78f)

    private fun drawTimer(c: Canvas, l: Layer, time: String, w: Float, h: Float) {
        val label = l.text.trim()
        val labelH = if (label.isNotEmpty()) h * 0.24f else 0f
        if (label.isNotEmpty()) {
            val lp = Styler.paint(ctx, l.font, 10f, l.accent)
            lp.textSize = Styler.fit(lp, label, w * 0.94f, labelH * 0.92f)
            val x = (w - lp.measureText(label)) / 2
            Styler.draw(c, label, x, labelH * 0.82f, lp, l.outline, l.glow, l.accent)
        }
        // Mede com "8" no lugar dos dígitos: o texto não "pula" de tamanho a cada segundo.
        val probe = time.replace(Regex("[0-9]"), "8")
        val p = Styler.paint(ctx, l.font, 10f, l.color)
        p.textSize = Styler.fit(p, probe, w * 0.94f, (h - labelH) * 0.92f)
        val fm = p.fontMetrics
        val y = labelH + ((h - labelH) - (fm.descent - fm.ascent)) / 2 - fm.ascent
        val x = (w - p.measureText(probe)) / 2
        Styler.draw(c, time, x, y, p, l.outline, l.glow, l.accent)
    }

    private fun drawLowerThird(c: Canvas, l: Layer, w: Float, h: Float) {
        val pad = h * 0.14f
        val bar = h * 0.07f
        if (l.bgColor ushr 24 != 0) {
            val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = l.bgColor }
            c.drawRoundRect(RectF(0f, 0f, w, h), h * 0.12f, h * 0.12f, bp)
        }
        val ap = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = l.accent }
        c.drawRoundRect(RectF(pad * 0.6f, pad, pad * 0.6f + bar, h - pad), bar / 2, bar / 2, ap)
        val x = pad * 0.6f + bar + pad * 0.8f
        val hasSub = l.sub.isNotBlank()
        val titleH = if (hasSub) (h - 2 * pad) * 0.62f else (h - 2 * pad)
        val tp = Styler.paint(ctx, l.font, 10f, l.color)
        tp.textSize = Styler.fit(tp, l.text.ifBlank { " " }, w - x - pad, titleH)
        val tfm = tp.fontMetrics
        Styler.draw(c, l.text, x, pad - tfm.ascent * 0.92f, tp, l.outline, l.glow, l.accent)
        if (hasSub) {
            val sp = Styler.paint(ctx, "poppinss", 10f, (l.color and 0x00FFFFFF) or 0xCC000000.toInt())
            sp.textSize = min(Styler.fit(sp, l.sub, w - x - pad, (h - 2 * pad) * 0.34f), tp.textSize * 0.6f)
            Styler.draw(c, l.sub, x, h - pad - sp.fontMetrics.descent, sp, false, false, l.accent)
        }
    }

    private fun drawCaptions(c: Canvas, l: Layer, text: String, w: Float, h: Float) {
        if (text.isBlank()) return
        val lines = text.split("\n")
        val p = Styler.paint(ctx, l.font, captionSize(l, h), l.color)
        p.textAlign = Paint.Align.CENTER
        val lh = p.fontSpacing
        val total = lh * lines.size
        var y = h - total - h * 0.04f
        val bgPad = p.textSize * 0.28f
        for (line in lines) {
            if (l.bgColor ushr 24 != 0) {
                val tw = p.measureText(line)
                val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = l.bgColor }
                c.drawRoundRect(RectF(w / 2 - tw / 2 - bgPad, y, w / 2 + tw / 2 + bgPad, y + lh), bgPad, bgPad, bp)
            }
            Styler.draw(c, line, w / 2, y - p.fontMetrics.ascent + (lh - (p.fontMetrics.descent - p.fontMetrics.ascent)) / 2, p, l.outline, l.glow, l.accent)
            y += lh
        }
    }

    override fun release() {
        ready = false
        GlUtil.delete(texId)
        bmp?.recycle()
        bmp = null
    }
}
