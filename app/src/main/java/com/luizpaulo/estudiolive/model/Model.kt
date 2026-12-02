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
        )
    }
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

class SceneStore(context: Context) {
    private val file = File(context.filesDir, "scenes.json")
    val scenes = mutableListOf<Scene>()
    var current = 0

    init {
        try {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                val arr = o.getJSONArray("scenes")
                for (i in 0 until arr.length()) scenes += Scene.fromJson(arr.getJSONObject(i))
                current = o.optInt("current", 0)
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
