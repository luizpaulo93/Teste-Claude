package com.luizpaulo.estudiolive

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.luizpaulo.estudiolive.camera.CameraSenderActivity
import com.luizpaulo.estudiolive.studio.StudioActivity

class MainActivity : AppCompatActivity() {
    private var pending: Class<*>? = null

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val target = pending ?: return@registerForActivityResult
        if (!has(Manifest.permission.RECORD_AUDIO) && target == StudioActivity::class.java) {
            Toast.makeText(this, "O estúdio precisa do microfone liberado.", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        if (!has(Manifest.permission.CAMERA) && target == CameraSenderActivity::class.java) {
            Toast.makeText(this, "Libere a câmera para usar este modo.", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        startActivity(Intent(this, target))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.cardStudio).setOnClickListener { go(StudioActivity::class.java) }
        findViewById<View>(R.id.cardCamera).setOnClickListener { go(CameraSenderActivity::class.java) }
        showLastCrash()
    }

    /** Se o app fechou sozinho na última vez, mostra o erro para poder enviar. */
    private fun showLastCrash() {
        val f = java.io.File(filesDir, App.CRASH_FILE)
        if (!f.exists()) return
        val text = try { f.readText() } catch (e: Exception) { "" }
        f.delete()
        if (text.isBlank()) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("O app fechou sozinho da última vez")
            .setMessage("Toque em Copiar e cole na conversa para corrigirmos.\n\n" + text.take(1500))
            .setPositiveButton("Copiar") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("erro", text))
                Toast.makeText(this, "Erro copiado", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun go(target: Class<*>) {
        pending = target
        val list = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        val missing = list.filterNot { has(it) }
        if (missing.isEmpty()) startActivity(Intent(this, target)) else perms.launch(missing.toTypedArray())
    }
}
