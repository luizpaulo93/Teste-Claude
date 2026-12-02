package com.luizpaulo.estudiolive.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class SourceType { SCREEN, REMOTE_CAMERA, LOCAL_CAMERA, IMAGE, TEXT, COLOR }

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
) {
    val hasCrop get() = cropL > 0f || cropT > 0f || cropR > 0f || cropB > 0f

    val sourceKey: String
        get() = when (type) {
            SourceType.SCREEN -> "screen"
            SourceType.REMOTE_CAMERA -> "remote:$param"
            SourceType.LOCAL_CAMERA -> "cam:$param"
            SourceType.IMAGE -> "image:$param"
            SourceType.TEXT -> "text:${text.hashCode()}:$textSize:$color:$bgColor"
            SourceType.COLOR -> "color:$color"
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
