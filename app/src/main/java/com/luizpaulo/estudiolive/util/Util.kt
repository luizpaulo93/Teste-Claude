package com.luizpaulo.estudiolive.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.util.AttributeSet
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import java.net.Inet4Address
import java.net.NetworkInterface

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun resolution(c: Context) = p(c).getInt("res", 720)
    fun setResolution(c: Context, v: Int) = p(c).edit().putInt("res", v).apply()
    /** Resolução da gravação (altura): 720, 1080 ou 1440. */
    fun recRes(c: Context) = p(c).getInt("recres", 1080)
    fun setRecRes(c: Context, v: Int) = p(c).edit().putInt("recres", v).apply()
    /** Tamanho do arquivo: 0 = leve, 1 = equilibrado, 2 = máxima qualidade. */
    fun recQuality(c: Context) = p(c).getInt("recq", 1)
    /** Quadros por segundo da gravação (menos quadros = mais bytes para cada quadro, imagem mais limpa). */
    fun recFps(c: Context) = p(c).getInt("recfps", 24)
    fun setRecFps(c: Context, v: Int) = p(c).edit().putInt("recfps", v).apply()
    fun setRecQuality(c: Context, v: Int) = p(c).edit().putInt("recq", v).apply()
    fun bitrateKbps(c: Context) = p(c).getInt("kbps", 4500)
    fun setBitrateKbps(c: Context, v: Int) = p(c).edit().putInt("kbps", v).apply()
    fun server(c: Context) = p(c).getString("server", "rtmp://a.rtmp.youtube.com/live2")!!
    fun setServer(c: Context, v: String) = p(c).edit().putString("server", v).apply()
    fun key(c: Context) = p(c).getString("key", "")!!
    fun setKey(c: Context, v: String) = p(c).edit().putString("key", v).apply()
    // YouTube (conta conectada)
    fun ytConnected(c: Context) = p(c).getBoolean("ytconn", false)
    fun setYtConnected(c: Context, v: Boolean) = p(c).edit().putBoolean("ytconn", v).apply()
    fun ytChannel(c: Context) = p(c).getString("ytchan", "")!!
    fun setYtChannel(c: Context, v: String) = p(c).edit().putString("ytchan", v).apply()
    /** Formatos do estúdio: "h" (horizontal), "v" (vertical) ou "hv" (os dois). */
    fun formats(c: Context) = p(c).getString("formats", "h")!!
    fun setFormats(c: Context, v: String) = p(c).edit().putString("formats", v).apply()
    /** Última escolha de saída quando os dois formatos estão ligados: "h", "v" ou "hv". */
    fun targets(c: Context) = p(c).getString("targets", "hv")!!
    fun setTargets(c: Context, v: String) = p(c).edit().putString("targets", v).apply()
    /** Live vertical (Instagram ou outro servidor RTMP/RTMPS). */
    fun igServer(c: Context) = p(c).getString("igServer", "rtmps://live-upload.instagram.com:443/rtmp/")!!
    fun setIgServer(c: Context, v: String) = p(c).edit().putString("igServer", v).apply()
    fun igKey(c: Context) = p(c).getString("igKey", "")!!
    fun setIgKey(c: Context, v: String) = p(c).edit().putString("igKey", v).apply()

    fun useManualKey(c: Context) = p(c).getBoolean("manualkey", false)
    fun setUseManualKey(c: Context, v: Boolean) = p(c).edit().putBoolean("manualkey", v).apply()
    fun ytTitle(c: Context) = p(c).getString("yttitle", "")!!
    fun setYtTitle(c: Context, v: String) = p(c).edit().putString("yttitle", v).apply()
    fun ytDesc(c: Context) = p(c).getString("ytdesc", "")!!
    fun setYtDesc(c: Context, v: String) = p(c).edit().putString("ytdesc", v).apply()
    fun ytPrivacy(c: Context) = p(c).getString("ytpriv", "unlisted")!!
    fun setYtPrivacy(c: Context, v: String) = p(c).edit().putString("ytpriv", v).apply()
    fun ytKids(c: Context) = p(c).getBoolean("ytkids", false)
    fun setYtKids(c: Context, v: Boolean) = p(c).edit().putBoolean("ytkids", v).apply()
    fun ytThumb(c: Context) = p(c).getBoolean("ytthumb", false)
    fun setYtThumb(c: Context, v: Boolean) = p(c).edit().putBoolean("ytthumb", v).apply()
    fun ytStreamId(c: Context) = p(c).getString("ytstream", "")!!
    fun setYtStreamId(c: Context, v: String) = p(c).edit().putString("ytstream", v).apply()
    fun ytBroadcast(c: Context) = p(c).getString("ytbcast", "")!!
    fun setYtBroadcast(c: Context, v: String) = p(c).edit().putString("ytbcast", v).apply()
    fun mic(c: Context) = p(c).getString("mic", "default")!!
    fun setMic(c: Context, v: String) = p(c).edit().putString("mic", v).apply()
    fun sysAudio(c: Context) = p(c).getBoolean("sys", false)
    fun setSysAudio(c: Context, v: Boolean) = p(c).edit().putBoolean("sys", v).apply()
    fun lastHost(c: Context) = p(c).getString("host", "")!!
    fun setLastHost(c: Context, v: String) = p(c).edit().putString("host", v).apply()
    fun camQuality(c: Context) = p(c).getInt("camq", 720)
    fun setCamQuality(c: Context, v: Int) = p(c).edit().putInt("camq", v).apply()
    fun camVertical(c: Context) = p(c).getBoolean("camv", false)
    fun setCamVertical(c: Context, v: Boolean) = p(c).edit().putBoolean("camv", v).apply()
    fun camBg(c: Context) = p(c).getInt("cambg", 0)
    fun setCamBg(c: Context, v: Int) = p(c).edit().putInt("cambg", v).apply()
    fun camBeauty(c: Context) = p(c).getFloat("cambeauty", 0f)
    fun setCamBeauty(c: Context, v: Float) = p(c).edit().putFloat("cambeauty", v).apply()
    fun camBright(c: Context) = p(c).getFloat("cambright", 0f)
    fun setCamBright(c: Context, v: Float) = p(c).edit().putFloat("cambright", v).apply()
    fun camEdge(c: Context) = p(c).getFloat("camedge", 0.4f)
    fun setCamEdge(c: Context, v: Float) = p(c).edit().putFloat("camedge", v).apply()
    fun camBlur(c: Context) = p(c).getFloat("camblur", 0.6f)
    fun setCamBlur(c: Context, v: Float) = p(c).edit().putFloat("camblur", v).apply()
    fun camPro(c: Context) = p(c).getBoolean("campro", true)
    fun setCamPro(c: Context, v: Boolean) = p(c).edit().putBoolean("campro", v).apply()
    fun camMirror(c: Context) = p(c).getBoolean("cammirror", false)
    fun setCamMirror(c: Context, v: Boolean) = p(c).edit().putBoolean("cammirror", v).apply()
    fun camDenoise(c: Context) = p(c).getBoolean("camdn", true)
    fun setCamDenoise(c: Context, v: Boolean) = p(c).edit().putBoolean("camdn", v).apply()
    fun denoise(c: Context) = p(c).getBoolean("dn", true)
    fun setDenoise(c: Context, v: Boolean) = p(c).edit().putBoolean("dn", v).apply()
    fun camIndex(c: Context) = p(c).getInt("camidx", -1)
    fun setCamIndex(c: Context, v: Int) = p(c).edit().putInt("camidx", v).apply()
    fun lastColor(c: Context) = p(c).getInt("lastcolor", 0xFF1F2228.toInt())
    fun setLastColor(c: Context, v: Int) = p(c).edit().putInt("lastcolor", v).apply()
    fun captions(c: Context) = p(c).getBoolean("captions", false)
    fun setCaptions(c: Context, v: Boolean) = p(c).edit().putBoolean("captions", v).apply()
    fun camMic(c: Context) = p(c).getString("cammic", "default")!!
    fun setCamMic(c: Context, v: String) = p(c).edit().putString("cammic", v).apply()
}

object Net {
    fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (e: Exception) {
        emptyList()
    }
}

object Mics {
    /** Lista de microfones: (código, nome). */
    fun list(c: Context): List<Pair<String, String>> {
        val am = c.getSystemService(AudioManager::class.java)
        val out = mutableListOf("default" to "Microfone do aparelho")
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            val label = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> null
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Fone com fio"
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB: ${d.productName}"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth: ${d.productName}"
                AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_REMOTE_SUBMIX, AudioDeviceInfo.TYPE_FM_TUNER -> null
                else -> d.productName?.toString()
            } ?: continue
            out += "dev:${d.id}" to label
        }
        return out
    }

    fun device(c: Context, choice: String): AudioDeviceInfo? {
        if (!choice.startsWith("dev:")) return null
        val id = choice.removePrefix("dev:").toIntOrNull() ?: return null
        val am = c.getSystemService(AudioManager::class.java)
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
    }
}

object TextRenderer {
    fun render(text: String, size: Float, color: Int, bg: Int, ctx: Context? = null, font: String = "",
               outline: Boolean = false, glow: Boolean = false, accent: Int = color): Bitmap {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            typeface = if (ctx != null) com.luizpaulo.estudiolive.engine.Fonts.typeface(ctx, font) else Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val lines = (if (text.isEmpty()) " " else text).split("\n")
        val pad = size * 0.35f
        val lineH = p.fontSpacing
        val w = (lines.maxOf { p.measureText(it) } + pad * 2).toInt().coerceAtLeast(2)
        val h = (lineH * lines.size + pad * 2).toInt().coerceAtLeast(2)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (bg ushr 24 != 0) {
            val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = bg }
            c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), size * 0.25f, size * 0.25f, bp)
        }
        var y = pad - p.ascent()
        for (line in lines) {
            com.luizpaulo.estudiolive.engine.Styler.draw(c, line, pad, y, p, outline, glow || false, accent)
            y += lineH
        }
        return bmp
    }
}

object ImageLoader {
    fun bounds(c: Context, uri: Uri): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        return o.outWidth to o.outHeight
    }

    fun load(c: Context, uri: Uri, max: Int = 2048): Bitmap? = try {
        val (w, h) = bounds(c, uri)
        var sample = 1
        while (w / sample > max || h / sample > max) sample *= 2
        val o = BitmapFactory.Options().apply { inSampleSize = sample }
        c.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
    } catch (e: Exception) {
        null
    }
}

/** Mantém a proporção 16:9 dentro do espaço disponível. */
class AspectFrameLayout @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : FrameLayout(c, a) {
    /** Largura/altura. */
    var ratio = 16f / 9f
        set(v) { if (field != v) { field = v; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        if (ratio <= 0f) { // 0 = ocupa todo o espaço
            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            return
        }
        var tw = w
        var th = (w / ratio).toInt()
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED && th > h) {
            th = h
            tw = (h * ratio).toInt()
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY)
        )
    }
}

/** Rolagem horizontal com largura máxima. */
class MaxHScrollView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : HorizontalScrollView(c, a) {
    var maxWidthPx = (c.resources.displayMetrics.widthPixels * 0.38f).toInt()
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = MeasureSpec.getSize(widthMeasureSpec)
        val limited = MeasureSpec.makeMeasureSpec(minOf(size, maxWidthPx), MeasureSpec.AT_MOST)
        super.onMeasure(limited, heightMeasureSpec)
    }
}

fun formatTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
    else "%02d:%02d".format(s / 60, s % 60)
}
