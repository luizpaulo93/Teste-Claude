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

    private fun engine() = StudioService.instance?.engine

    fun needsProjection(): Boolean {
        val e = engine() ?: return false
        return Studio.allLayers().any { it.type == SourceType.SCREEN } || (e.audio.wantSystem && Build.VERSION.SDK_INT >= 29)
    }

    /** A webcam da cena: a camada de câmera selecionada ou a de cima. */
    fun cameraLayer(): Layer? {
        val layers = Studio.current().layers
        val isCam = { l: Layer -> l.type == SourceType.REMOTE_CAMERA || l.type == SourceType.LOCAL_CAMERA }
        Studio.selected()?.let { if (isCam(it)) return it }
        return layers.lastOrNull { it.visible && isCam(it) }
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
            }
            if (e.rtmp == null && e.recorder == null) StudioService.instance?.stopProjection()
            return
        }
        if (action == LIVE && Prefs.key(ctx).isEmpty()) {
            Toast.makeText(ctx, "Configure a chave do YouTube no app primeiro.", Toast.LENGTH_LONG).show()
            return
        }
        if (needsProjection() && e.projection == null) {
            ctx.startActivity(Intent(ctx, ProjectionActivity::class.java)
                .putExtra("action", action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            start(ctx, action)
        }
    }

    fun start(ctx: Context, action: String) {
        val e = engine() ?: return
        if (action == REC) {
            if (!e.startRecording()) Toast.makeText(ctx, "Não foi possível gravar.", Toast.LENGTH_SHORT).show()
        } else {
            e.startStream(Prefs.server(ctx), Prefs.key(ctx))
        }
    }
}

/** Tela invisível que só pede ao Android a permissão de capturar a tela. */
class ProjectionActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        val action = intent.getStringExtra("action") ?: StudioControl.REC
        if (r.resultCode == RESULT_OK && data != null) StudioService.instance?.onProjectionResult(r.resultCode, data)
        val app = applicationContext
        Handler(Looper.getMainLooper()).postDelayed({ StudioControl.start(app, action) }, 300)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        launcher.launch(mpm.createScreenCaptureIntent())
    }
}
