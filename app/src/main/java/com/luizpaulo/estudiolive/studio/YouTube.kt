package com.luizpaulo.estudiolive.studio

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.luizpaulo.estudiolive.util.ImageLoader
import com.luizpaulo.estudiolive.util.Prefs
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread

/** Chamadas à API do YouTube (YouTube Data API v3). */
object YouTubeApi {
    const val SCOPE = "https://www.googleapis.com/auth/youtube"
    private const val BASE = "https://www.googleapis.com/youtube/v3"

    class YtError(message: String) : Exception(message)

    private fun friendly(code: Int, body: String): String {
        val reason = try {
            JSONObject(body).getJSONObject("error").getJSONArray("errors").getJSONObject(0).optString("reason")
        } catch (e: Exception) { "" }
        val msg = try { JSONObject(body).getJSONObject("error").optString("message") } catch (e: Exception) { body.take(200) }
        return when (reason) {
            "liveStreamingNotEnabled" -> "Seu canal ainda não pode fazer lives. Ative em youtube.com/features (a liberação pode levar até 24 h)."
            "insufficientPermissions", "forbidden" -> "O YouTube recusou a permissão. Desconecte e conecte a conta de novo."
            "authError", "invalidCredentials" -> "Login do YouTube expirou. Conecte a conta de novo."
            "accessNotConfigured", "SERVICE_DISABLED" -> "A YouTube Data API não está ativada no projeto do Google Cloud."
            "quotaExceeded" -> "Limite diário da API do YouTube atingido. Tente amanhã ou use a chave manual."
            else -> "YouTube ($code): $msg"
        }
    }

    private fun request(token: String, method: String, url: String, json: JSONObject? = null, bytes: ByteArray? = null, contentType: String? = null): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Authorization", "Bearer $token")
        val payload = json?.toString()?.toByteArray() ?: bytes
        if (payload != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", contentType ?: "application/json; charset=utf-8")
            c.outputStream.use { it.write(payload) }
        } else if (method == "POST") {
            c.doOutput = true
            c.setFixedLengthStreamingMode(0)
            c.outputStream.close()
        }
        val code = c.responseCode
        val body = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
        c.disconnect()
        if (code >= 400) throw YtError(friendly(code, body))
        return if (body.isBlank()) JSONObject() else JSONObject(body)
    }

    fun channelTitle(token: String): String? {
        val r = request(token, "GET", "$BASE/channels?part=snippet&mine=true")
        val items = r.optJSONArray("items") ?: return null
        if (items.length() == 0) return null
        return items.getJSONObject(0).getJSONObject("snippet").optString("title")
    }

    fun createBroadcast(token: String, title: String, description: String, privacy: String, kids: Boolean): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val body = JSONObject()
            .put("snippet", JSONObject().put("title", title.take(100)).put("description", description.take(4900))
                .put("scheduledStartTime", iso.format(Date())))
            .put("status", JSONObject().put("privacyStatus", privacy).put("selfDeclaredMadeForKids", kids))
            .put("contentDetails", JSONObject()
                .put("enableAutoStart", true).put("enableAutoStop", true)
                .put("enableDvr", true).put("latencyPreference", "low")
                .put("monitorStream", JSONObject().put("enableMonitorStream", false)))
        val r = request(token, "POST", "$BASE/liveBroadcasts?part=snippet,status,contentDetails", body)
        return r.getString("id")
    }

    /** Reaproveita o "ponto de envio" (stream) do app; cria um se não existir. Retorna id, servidor e chave. */
    fun ensureStream(ctx: Context, token: String): Triple<String, String, String> {
        fun parse(o: JSONObject): Triple<String, String, String> {
            val ing = o.getJSONObject("cdn").getJSONObject("ingestionInfo")
            return Triple(o.getString("id"), ing.getString("ingestionAddress"), ing.getString("streamName"))
        }
        val saved = Prefs.ytStreamId(ctx)
        if (saved.isNotEmpty()) {
            try {
                val r = request(token, "GET", "$BASE/liveStreams?part=cdn,snippet&id=$saved")
                val items = r.optJSONArray("items")
                if (items != null && items.length() > 0) return parse(items.getJSONObject(0))
            } catch (_: Exception) {
            }
        }
        val body = JSONObject()
            .put("snippet", JSONObject().put("title", "Estúdio Live"))
            .put("cdn", JSONObject().put("ingestionType", "rtmp").put("resolution", "variable").put("frameRate", "variable"))
            .put("contentDetails", JSONObject().put("isReusable", true))
        val t = parse(request(token, "POST", "$BASE/liveStreams?part=snippet,cdn,contentDetails", body))
        Prefs.setYtStreamId(ctx, t.first)
        return t
    }

    fun bind(token: String, broadcastId: String, streamId: String) {
        request(token, "POST", "$BASE/liveBroadcasts/bind?id=$broadcastId&part=id,contentDetails&streamId=$streamId")
    }

    fun setThumbnail(token: String, videoId: String, jpeg: ByteArray) {
        request(token, "POST", "https://www.googleapis.com/upload/youtube/v3/thumbnails/set?videoId=$videoId&uploadType=media",
            bytes = jpeg, contentType = "image/jpeg")
    }

    fun complete(token: String, broadcastId: String) {
        request(token, "POST", "$BASE/liveBroadcasts/transition?broadcastStatus=complete&id=$broadcastId&part=status")
    }
}

/** Login e criação da live (usado pelo app e pelo botão flutuante). */
object YouTubeLive {
    private val main = Handler(Looper.getMainLooper())
    private const val TAG = "YouTubeLive"

    data class Options(val title: String, val description: String, val privacy: String, val kids: Boolean, val thumb: Boolean)

    fun thumbFile(ctx: Context) = File(ctx.filesDir, "capa.jpg")

    fun lastOptions(ctx: Context): Options {
        val date = SimpleDateFormat("dd/MM", Locale("pt", "BR")).format(Date())
        val t = Prefs.ytTitle(ctx).ifBlank { "Aula ao vivo — $date" }
        return Options(t, Prefs.ytDesc(ctx), Prefs.ytPrivacy(ctx), Prefs.ytKids(ctx), Prefs.ytThumb(ctx) && thumbFile(ctx).exists())
    }

    fun authorize(ctx: Context, onToken: (String) -> Unit, onNeedUi: (PendingIntent) -> Unit, onError: (String) -> Unit) {
        val req = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(YouTubeApi.SCOPE))).build()
        try {
            Identity.getAuthorizationClient(ctx).authorize(req)
                .addOnSuccessListener { r ->
                    val pi = r.pendingIntent
                    if (r.hasResolution() && pi != null) onNeedUi(pi)
                    else r.accessToken?.let(onToken) ?: onError("O Google não devolveu o acesso. Tente de novo.")
                }
                .addOnFailureListener { e -> onError(describe(e)) }
        } catch (e: Exception) {
            onError(describe(e))
        }
    }

    fun describe(e: Exception): String {
        if (e is ApiException && (e.statusCode == 10 || e.statusCode == 12500)) {
            return "O app ainda não está registrado no Google Cloud com a YouTube Data API. Siga o passo a passo de configuração."
        }
        return "Não foi possível entrar no Google: ${e.message ?: e.javaClass.simpleName}"
    }

    /** Copia a imagem escolhida para a capa (16:9, 1280x720, JPEG até 2 MB). */
    fun saveThumb(ctx: Context, uri: Uri): Boolean {
        val src = ImageLoader.load(ctx, uri, 2560) ?: return false
        val targetW = 1280
        val targetH = 720
        val scale = maxOf(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
        val sw = (src.width * scale).toInt()
        val sh = (src.height * scale).toInt()
        val scaled = Bitmap.createScaledBitmap(src, sw, sh, true)
        val out = Bitmap.createBitmap(scaled, (sw - targetW) / 2, (sh - targetH) / 2, targetW, targetH)
        var q = 90
        var bytes: ByteArray
        do {
            val bo = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, q, bo)
            bytes = bo.toByteArray()
            q -= 10
        } while (bytes.size > 1_900_000 && q > 40)
        thumbFile(ctx).writeBytes(bytes)
        return true
    }

    /**
     * Cria a transmissão no canal, liga ao ponto de envio e envia a capa.
     * Devolve (servidor, chave) para o app começar a enviar o vídeo.
     */
    fun prepare(ctx: Context, token: String, o: Options, onProgress: (String) -> Unit, onDone: (String, String) -> Unit, onError: (String) -> Unit) {
        thread(name = "youtube") {
            try {
                main.post { onProgress("Criando a transmissão…") }
                val b = YouTubeApi.createBroadcast(token, o.title, o.description, o.privacy, o.kids)
                Prefs.setYtBroadcast(ctx, b)
                val (streamId, server, key) = YouTubeApi.ensureStream(ctx, token)
                YouTubeApi.bind(token, b, streamId)
                var thumbMsg: String? = null
                if (o.thumb && thumbFile(ctx).exists()) {
                    main.post { onProgress("Enviando a capa…") }
                    try {
                        YouTubeApi.setThumbnail(token, b, thumbFile(ctx).readBytes())
                    } catch (e: Exception) {
                        thumbMsg = "A capa não foi enviada (${e.message}). Canais precisam estar verificados por telefone para usar capa."
                    }
                }
                main.post {
                    thumbMsg?.let { onProgress(it) }
                    onDone(server, key)
                }
            } catch (e: Exception) {
                Log.e(TAG, "prepare", e)
                main.post { onError(e.message ?: "Erro ao criar a live") }
            }
        }
    }

    /** Encerra a live no YouTube (a transmissão também termina sozinha quando o vídeo para). */
    fun end(ctx: Context) {
        val b = Prefs.ytBroadcast(ctx)
        if (b.isEmpty()) return
        Prefs.setYtBroadcast(ctx, "")
        authorize(ctx, onToken = { t ->
            thread { try { YouTubeApi.complete(t, b) } catch (_: Exception) {} }
        }, onNeedUi = {}, onError = {})
    }
}
