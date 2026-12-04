package com.luizpaulo.estudiolive.studio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.media.projection.MediaProjectionManager
import com.luizpaulo.estudiolive.model.Layer
import com.luizpaulo.estudiolive.model.SourceType
import com.luizpaulo.estudiolive.util.Prefs

/** Gravar/transmitir de qualquer lugar (app ou janelinha flutuante). */
object StudioControl {
    const val REC = "rec"
    const val LIVE = "live"
    const val LAN = "lan"

    private fun engine() = StudioService.instance?.engine

    fun targetsOf(t: String): List<Boolean> = when (t) {
        "h" -> listOf(false)
        "v" -> listOf(true)
        else -> listOf(false, true)
    }

    /** Formatos de saída para os botões do popup: segue os formatos ligados e a última escolha. */
    fun targets(ctx: Context): List<Boolean> = when (Prefs.formats(ctx)) {
        "v" -> listOf(true)
        // Formato duplo: segue o "Controlar" do popup (horizontal, vertical ou os dois)
        "hv" -> if (Studio.both) listOf(false, true) else listOf(Studio.editV)
        else -> listOf(false)
    }

    fun hasScreen() = Studio.allLayers().any { it.type == SourceType.SCREEN }

    /** Android 14+: deixa escolher "Um app" ou "Tela inteira". */
    fun captureIntent(ctx: Context): Intent {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            try { return mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForUserChoice()) } catch (_: Exception) {}
        }
        return mpm.createScreenCaptureIntent()
    }

    fun needsProjection(): Boolean {
        val e = engine() ?: return false
        return Studio.allLayers().any { it.type == SourceType.SCREEN } || (e.audio.wantSystem && Build.VERSION.SDK_INT >= 29)
    }

    /** A webcam da cena: a camada de câmera selecionada ou a de cima. */
    fun cameraLayer(): Layer? {
        val layers = Studio.current().layers
        val isCam = { l: Layer -> l.type == SourceType.REMOTE_CAMERA || l.type == SourceType.LOCAL_CAMERA }
        layers.firstOrNull { it.id == Studio.selectedId }?.let { if (isCam(it)) return it } // camada original (sem conversão de formato)
        return layers.lastOrNull { it.visible && isCam(it) } ?: layers.lastOrNull(isCam)
    }

    fun toggle(ctx: Context, action: String) {
        val e = engine() ?: return
        val running = if (action == REC) e.recorder != null else e.rtmp != null
        if (running) {
            if (action == REC) {
                e.stopRecording()
                Toast.makeText(ctx, "Vídeo salvo em Filmes/EstudioLive", Toast.LENGTH_SHORT).show()
            } else {
                e.stopStream()
                YouTubeLive.end(ctx)
            }
            // Se a cena tem a tela do tablet, o espelhamento continua (para ajustar/cortar).
            if (e.rtmp == null && e.recorder == null && !hasScreen()) StudioService.instance?.stopProjection()
            return
        }
        if (action == REC) { launch(ctx, REC, "", ""); return }
        // Só vertical: vai direto para o Instagram (chave salva), sem criar live no YouTube.
        if (!targets(ctx).contains(false)) { launch(ctx, LIVE, "", ""); return }

        // Live pela conta conectada (com o título/visibilidade/capa da última live)
        if (!Prefs.useManualKey(ctx) && Prefs.ytConnected(ctx)) {
            Toast.makeText(ctx, "Criando a live no YouTube…", Toast.LENGTH_SHORT).show()
            YouTubeLive.authorize(ctx,
                onToken = { t ->
                    YouTubeLive.prepare(ctx, t, YouTubeLive.lastOptions(ctx),
                        onProgress = {},
                        onDone = { server, key -> launch(ctx, LIVE, server, key) },
                        onError = { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() })
                },
                onNeedUi = {
                    Toast.makeText(ctx, "Abra o app para confirmar a conta do YouTube.", Toast.LENGTH_LONG).show()
                },
                onError = { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() })
            return
        }
        if (Prefs.key(ctx).isEmpty()) {
            Toast.makeText(ctx, "Conecte a conta do YouTube nos ajustes do app.", Toast.LENGTH_LONG).show()
            return
        }
        launch(ctx, LIVE, Prefs.server(ctx), Prefs.key(ctx))
    }

    /** Pede a captura de tela se a cena usar, e então começa. */
    fun launch(ctx: Context, action: String, server: String, key: String) {
        val e = engine() ?: return
        // Na rede não vai som: só precisa da captura se a cena tiver a tela do tablet.
        val need = if (action == LAN) hasScreen() else needsProjection()
        if (need && e.projection == null) {
            ctx.startActivity(Intent(ctx, ProjectionActivity::class.java)
                .putExtra("action", action).putExtra("server", server).putExtra("key", key)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            start(ctx, action, server, key)
        }
    }

    fun start(ctx: Context, action: String, server: String = "", key: String = "") {
        val e = engine() ?: return
        val ts = targets(ctx)
        if (action == LAN) {
            var ok = true
            for (v in ts) ok = e.startLan(v) && ok
            if (!ok) Toast.makeText(ctx, "Não foi possível transmitir na rede.", Toast.LENGTH_SHORT).show()
        } else if (action == REC) {
            val both = ts.size > 1
            var ok = true
            for (v in ts) ok = e.startRecording(v, if (both) (if (v) "_vertical" else "_horizontal") else "") && ok
            if (!ok) Toast.makeText(ctx, "Não foi possível gravar.", Toast.LENGTH_SHORT).show()
        } else {
            if (false in ts && key.isNotEmpty()) e.startStream(server, key, v = false)
            if (true in ts) {
                val k = Prefs.igKey(ctx)
                if (k.isEmpty()) Toast.makeText(ctx, "Abra o app para colar a chave da live vertical (Instagram).", Toast.LENGTH_LONG).show()
                else e.startStream(Prefs.igServer(ctx), k, v = true)
            }
        }
    }
}

/** Tela invisível que só pede ao Android a permissão de capturar a tela. */
class ProjectionActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        val action = intent.getStringExtra("action") ?: StudioControl.REC
        val server = intent.getStringExtra("server") ?: ""
        val key = intent.getStringExtra("key") ?: ""
        if (r.resultCode == RESULT_OK && data != null) StudioService.instance?.onProjectionResult(r.resultCode, data)
        val app = applicationContext
        Handler(Looper.getMainLooper()).postDelayed({ StudioControl.start(app, action, server, key) }, 300)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcher.launch(StudioControl.captureIntent(this))
    }
}
