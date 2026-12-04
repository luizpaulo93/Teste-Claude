package com.luizpaulo.estudiolive.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class SourceType { SCREEN, REMOTE_CAMERA, LOCAL_CAMERA, IMAGE, TEXT, COLOR, VIDEO, TIMER, LOWER_THIRD, CAPTIONS }

/** Camadas cujo conteúdo muda sozinho (relógio, legenda, nome animado). */
val SourceType.isDynamicText get() = this == SourceType.TIMER || this == SourceType.LOWER_THIRD || this == SourceType.CAPTIONS

data class Layer(
    val id: String = newId(),
    val type: SourceType,
    val name: String,
    val param: String = "",
    val text: String = "",
    val textSize: Float = 64f,
    val color: Int = 0xFFFFFFFF.toInt(),
    val bgColor: Int = 0,
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 1f,
    val h: Float = 1f,
    val rotation: Int = 0,
    val mirror: Boolean = false,
    val fill: Boolean = true,
    val visible: Boolean = true,
    val opacity: Float = 1f,
    val cropL: Float = 0f,
    val cropT: Float = 0f,
    val cropR: Float = 0f,
    val cropB: Float = 0f,
    /** Cantos arredondados: fração do menor lado (0 = reto, 0.5 = círculo/pílula). */
    val corner: Float = 0f,
    // ---- estilo de texto ----
    val font: String = "",
    val accent: Int = 0xFFFF4D4F.toInt(),
    val outline: Boolean = false,
    val glow: Boolean = false,
    /** Segunda linha (ex.: cargo no "nome na tela"). */
    val sub: String = "",
    // ---- elementos temporários ----
    /** Aparece só quando disparado, fica [duration] s e some. */
    val temp: Boolean = false,
    val duration: Float = 6f,
    /** Animação: fade, left, right, up, zoom. */
    val anim: String = "left",
    /** Atalho que dispara o elemento (vários elementos podem ter o mesmo atalho). */
    val group: String = "",
    // ---- desfoque (0 = foco, 1 = bem desfocado) ----
    val blur: Float = 0f,
    // ---- vídeo ----
    val loop: Boolean = true,
    val restart: Boolean = true,
    /** Ao terminar (sem repetir): "" = fica no último quadro; "next" = vai para a próxima cena. */
    val onEnd: String = "",
    val volume: Float = 1f,
    // ---- cronômetro ----
    /** down = contagem regressiva, up = cronômetro, clock = hora atual. */
    val timerMode: String = "down",
    val timerSecs: Int = 5 * 3600 + 30 * 60,
    // ---- chroma key (remove uma cor: o que está atrás aparece) ----
    val chroma: Boolean = false,
    val keyColor: Int = 0xFF00FF00.toInt(),
    /** Sensibilidade (quanto de cor parecida é removida), 0..1. */
    val keySim: Float = 0.55f,
    /** Suavidade da borda, 0..1. */
    val keySmooth: Float = 0.3f,
    /** Remoção do reflexo da cor nas bordas, 0..1. */
    val keySpill: Float = 0.6f,
    // ----- Formato vertical (9:16): posição/tamanho próprios e se aparece -----
    /** -1 = automático (calculado a partir do horizontal). */
    val vx: Float = -1f,
    val vy: Float = -1f,
    val vw: Float = -1f,
    val vh: Float = -1f,
    val vVisible: Boolean = true,
    /** Cópia em outro formato: id do elemento original (cronômetro e aparições ficam sincronizados). */
    val link: String = "",
) {
    val hasCrop get() = cropL > 0f || cropT > 0f || cropR > 0f || cropB > 0f

    val sourceKey: String
        get() = when (type) {
            SourceType.SCREEN -> "screen"
            SourceType.REMOTE_CAMERA -> "remote:$param"
            SourceType.LOCAL_CAMERA -> "cam:$param"
            SourceType.IMAGE -> "image:$param"
            SourceType.TEXT -> "text:${text.hashCode()}:$textSize:$color:$bgColor:$font:$outline:$glow"
            SourceType.COLOR -> "color:$color"
            SourceType.VIDEO -> "video:$param"
            SourceType.TIMER, SourceType.LOWER_THIRD, SourceType.CAPTIONS -> "dyn:$id"
        }

    fun contains(px: Float, py: Float) = px >= x && px <= x + w && py >= y && py <= y + h

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("type", type.name).put("name", name).put("param", param)
        .put("text", text).put("textSize", textSize.toDouble()).put("color", color).put("bgColor", bgColor)
        .put("x", x.toDouble()).put("y", y.toDouble()).put("w", w.toDouble()).put("h", h.toDouble())
        .put("rotation", rotation).put("mirror", mirror).put("fill", fill).put("visible", visible)
        .put("opacity", opacity.toDouble())
        .put("cropL", cropL.toDouble()).put("cropT", cropT.toDouble())
        .put("cropR", cropR.toDouble()).put("cropB", cropB.toDouble())
        .put("corner", corner.toDouble())
        .put("font", font).put("accent", accent).put("outline", outline).put("glow", glow).put("sub", sub)
        .put("temp", temp).put("duration", duration.toDouble()).put("anim", anim).put("group", group)
        .put("blur", blur.toDouble())
        .put("loop", loop).put("restart", restart).put("onEnd", onEnd).put("volume", volume.toDouble())
        .put("timerMode", timerMode).put("timerSecs", timerSecs)
        .put("chroma", chroma).put("keyColor", keyColor).put("keySim", keySim.toDouble())
        .put("keySmooth", keySmooth.toDouble()).put("keySpill", keySpill.toDouble())
        .put("vx", vx.toDouble()).put("vy", vy.toDouble()).put("vw", vw.toDouble()).put("vh", vh.toDouble())
        .put("vVisible", vVisible).put("link", link)

    companion object {
        fun fromJson(o: JSONObject) = Layer(
            id = o.optString("id", newId()),
            type = SourceType.valueOf(o.getString("type")),
            name = o.optString("name"),
            param = o.optString("param"),
            text = o.optString("text"),
            textSize = o.optDouble("textSize", 64.0).toFloat(),
            color = o.optInt("color", -1),
            bgColor = o.optInt("bgColor", 0),
            x = o.optDouble("x", 0.0).toFloat(),
            y = o.optDouble("y", 0.0).toFloat(),
            w = o.optDouble("w", 1.0).toFloat(),
            h = o.optDouble("h", 1.0).toFloat(),
            rotation = o.optInt("rotation", 0),
            mirror = o.optBoolean("mirror", false),
            fill = o.optBoolean("fill", true),
            visible = o.optBoolean("visible", true),
            opacity = o.optDouble("opacity", 1.0).toFloat(),
            cropL = o.optDouble("cropL", 0.0).toFloat(),
            cropT = o.optDouble("cropT", 0.0).toFloat(),
            cropR = o.optDouble("cropR", 0.0).toFloat(),
            cropB = o.optDouble("cropB", 0.0).toFloat(),
            corner = o.optDouble("corner", if (o.optString("type").contains("CAMERA")) 0.08 else 0.0).toFloat(),
            font = o.optString("font", ""),
            accent = o.optInt("accent", 0xFFFF4D4F.toInt()),
            outline = o.optBoolean("outline", false),
            glow = o.optBoolean("glow", false),
            sub = o.optString("sub", ""),
            temp = o.optBoolean("temp", false),
            duration = o.optDouble("duration", 6.0).toFloat(),
            anim = o.optString("anim", "left"),
            group = o.optString("group", ""),
            blur = o.optDouble("blur", 0.0).toFloat(),
            loop = o.optBoolean("loop", true),
            restart = o.optBoolean("restart", true),
            onEnd = o.optString("onEnd", ""),
            volume = o.optDouble("volume", 1.0).toFloat(),
            timerMode = o.optString("timerMode", "down"),
            timerSecs = o.optInt("timerSecs", 5 * 3600 + 30 * 60),
            chroma = o.optBoolean("chroma", false),
            keyColor = o.optInt("keyColor", 0xFF00FF00.toInt()),
            keySim = o.optDouble("keySim", 0.55).toFloat(),
            keySmooth = o.optDouble("keySmooth", 0.3).toFloat(),
            keySpill = o.optDouble("keySpill", 0.6).toFloat(),
            vx = o.optDouble("vx", -1.0).toFloat(),
            vy = o.optDouble("vy", -1.0).toFloat(),
            vw = o.optDouble("vw", -1.0).toFloat(),
            vh = o.optDouble("vh", -1.0).toFloat(),
            vVisible = o.optBoolean("vVisible", true),
            link = o.optString("link", ""),
        )
    }
}

// ---------- Dois formatos: horizontal (16:9) e vertical (9:16) ----------
// Os elementos são os mesmos nos dois; só a posição/tamanho e o "aparece ou não" são de cada formato.

val Layer.hasOwnV get() = vw > 0f && vh > 0f

/** Chave compartilhada entre o elemento e suas cópias nos outros formatos. */
val Layer.linkKey: String get() = link.ifEmpty { id }

/**
 * Cópia do elemento para o outro formato (novo id, ligada ao original), na posição
 * equivalente e com a mesma proporção (sem esticar).
 */
fun Layer.adaptedTo(vertical: Boolean): Layer {
    val r = if (vertical) autoV() else autoH()
    return copy(id = newId(), link = linkKey, x = r[0], y = r[1], w = r[2], h = r[3],
        vx = -1f, vy = -1f, vw = -1f, vh = -1f, vVisible = true)
}

/** Do vertical para o horizontal: mesmo tamanho em pixels, no mesmo canto. */
private fun Layer.autoH(): FloatArray {
    val full = w >= 0.97f && h >= 0.97f
    val aspectPx = (w * 9f) / (h * 16f).coerceAtLeast(0.0001f)
    if (full && (type == SourceType.COLOR || type == SourceType.IMAGE || type == SourceType.VIDEO)) {
        if (type == SourceType.COLOR) return floatArrayOf(0f, 0f, 1f, 1f)
        val nh = (16f / 9f) / aspectPx
        return if (nh >= 1f) floatArrayOf(0f, (1f - nh) / 2f, 1f, nh)
        else { val nw = aspectPx * 9f / 16f; floatArrayOf((1f - nw) / 2f, 0f, nw, 1f) }
    }
    if (full || (type == SourceType.SCREEN && w >= 0.97f)) {
        return if (aspectPx >= 16f / 9f) { val nh = (16f / 9f) / aspectPx; floatArrayOf(0f, (1f - nh) / 2f, 1f, nh) }
        else { val nw = aspectPx * 9f / 16f; floatArrayOf((1f - nw) / 2f, 0f, nw, 1f) }
    }
    var nw = w * 9f / 16f
    var nh = h * 16f / 9f
    if (nh > 0.96f) { val k = 0.96f / nh; nw *= k; nh *= k }
    if (nw > 1f) { val k = 1f / nw; nw *= k; nh *= k }
    val nx = when {
        x + w >= 0.985f -> 1f - nw
        x <= 0.015f -> 0f
        else -> ((x + w / 2f) - nw / 2f).coerceIn(0f, 1f - nw)
    }
    val ny = when {
        y + h >= 0.985f -> 1f - nh
        y <= 0.015f -> 0f
        else -> ((y + h / 2f) - nh / 2f).coerceIn(0f, 1f - nh)
    }
    return floatArrayOf(nx, ny, nw, nh)
}

/** A camada vista no formato vertical (x/y/w/h e visible do vertical). */
fun Layer.asV(): Layer {
    if (hasOwnV) return copy(x = vx, y = vy, w = vw, h = vh, visible = vVisible)
    val r = autoV()
    return copy(x = r[0], y = r[1], w = r[2], h = r[3], visible = vVisible)
}

/** Grava no formato vertical o que foi editado na visão vertical [e]; o horizontal fica como estava. */
fun Layer.withV(e: Layer): Layer =
    e.copy(x = x, y = y, w = w, h = h, visible = visible, vx = e.x, vy = e.y, vw = e.w, vh = e.h, vVisible = e.visible)

/**
 * Posição automática no vertical: mesmo tamanho em pixels (sem distorcer), no mesmo canto.
 * Fundos de tela cheia cobrem o vertical; a tela do tablet ocupa a largura, no alto.
 */
private fun Layer.autoV(): FloatArray {
    val full = w >= 0.97f && h >= 0.97f
    val aspectPx = (w * 16f) / (h * 9f).coerceAtLeast(0.0001f) // largura/altura em pixels no horizontal
    if (full && (type == SourceType.COLOR || type == SourceType.IMAGE || type == SourceType.VIDEO)) {
        // cobre a tela vertical inteira mantendo a proporção (sobra cortada nas laterais)
        val vwF = aspectPx * 16f / 9f
        return floatArrayOf((1f - vwF) / 2f, 0f, vwF, 1f)
    }
    if (full && type == SourceType.SCREEN) {
        val vhF = (9f / 16f) / aspectPx
        return floatArrayOf(0f, 0.1f, 1f, vhF)
    }
    var nw = w * 16f / 9f
    var nh = h * 9f / 16f
    if (nw > 0.96f) { val k = 0.96f / nw; nw *= k; nh *= k }
    if (nh > 1f) { val k = 1f / nh; nw *= k; nh *= k }
    val nx = when {
        x + w >= 0.985f -> 1f - nw
        x <= 0.015f -> 0f
        else -> ((x + w / 2f) - nw / 2f).coerceIn(0f, 1f - nw)
    }
    val ny = when {
        y + h >= 0.985f -> 1f - nh
        y <= 0.015f -> 0f
        else -> ((y + h / 2f) - nh / 2f).coerceIn(0f, 1f - nh)
    }
    return floatArrayOf(nx, ny, nw, nh)
}

data class Scene(val id: String = newId(), val name: String, val layers: List<Layer> = emptyList()) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name)
        .put("layers", JSONArray().also { a -> layers.forEach { a.put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject): Scene {
            val arr = o.optJSONArray("layers") ?: JSONArray()
            val list = (0 until arr.length()).mapNotNull {
                try { Layer.fromJson(arr.getJSONObject(it)) } catch (e: Exception) { null }
            }
            return Scene(o.optString("id", newId()), o.optString("name", "Cena"), list)
        }
    }
}

fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

/** Cenas de um formato. [seed] = cenas iniciais se o arquivo ainda não existir. */
class SceneStore(context: Context, fileName: String = "scenes.json", seed: (() -> Pair<List<Scene>, Int>)? = null) {
    private val file = File(context.filesDir, fileName)
    val scenes = mutableListOf<Scene>()
    var current = 0

    init {
        try {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                val arr = o.getJSONArray("scenes")
                for (i in 0 until arr.length()) scenes += Scene.fromJson(arr.getJSONObject(i))
                current = o.optInt("current", 0)
            } else if (seed != null) {
                val (list, cur) = seed()
                scenes += list
                current = cur
                if (scenes.isNotEmpty()) save()
            }
        } catch (_: Exception) {
        }
        if (scenes.isEmpty()) scenes += Scene(name = "Cena 1")
        current = current.coerceIn(0, scenes.size - 1)
    }

    fun save() {
        try {
            val o = JSONObject().put("current", current)
                .put("scenes", JSONArray().also { a -> scenes.forEach { a.put(it.toJson()) } })
            file.writeText(o.toString())
        } catch (_: Exception) {
        }
    }
}
