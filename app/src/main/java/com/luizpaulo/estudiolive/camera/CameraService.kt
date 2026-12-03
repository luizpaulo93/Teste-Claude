package com.luizpaulo.estudiolive.camera

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.net.PhoneAnnouncer
import com.luizpaulo.estudiolive.util.Prefs
import kotlin.concurrent.thread

/**
 * Mantém câmera e microfone do celular funcionando mesmo com o app em segundo plano
 * ou a tela apagada (serviço em primeiro plano), com o processador e o Wi‑Fi em alto
 * desempenho e recuperação automática se a câmera travar.
 */
class CameraService : Service() {
    lateinit var sender: CameraSender
        private set
    private lateinit var announcer: PhoneAnnouncer
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    @Volatile private var running = true
    @Volatile var connected = false
        private set
    var onStatus: ((Boolean) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Câmera", NotificationManager.IMPORTANCE_LOW))
        }
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            if (has(Manifest.permission.CAMERA)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (has(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        ServiceCompat.startForeground(this, 2, notification(), type)

        // Processador e Wi‑Fi sem economia de energia enquanto a câmera está aberta
        try {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EstudioLive:camera").apply { acquire() }
        } catch (_: Exception) {
        }
        try {
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(mode, "EstudioLive:camera").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }

        sender = CameraSender(this) { ok, _ -> connected = ok; onStatus?.invoke(ok) }
        sender.startServer()
        sender.startMic(Prefs.camMic(this), Prefs.camDenoise(this))
        announcer = PhoneAnnouncer(this, "Celular " + Build.MODEL)
        announcer.start()
        instance = this

        // Vigia: se a câmera parar de mandar imagem, reabre sozinha.
        thread(name = "cam-watchdog") {
            var tick = 0
            while (running) {
                try { Thread.sleep(500) } catch (_: InterruptedException) {}
                if (!running) break
                sender.adaptBitrate()
                if (++tick % 2 == 0) sender.watchdog()
            }
        }
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, CameraSenderActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, CameraService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Câmera do Estúdio Live")
            .setContentText("Câmera e microfone ativos")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Encerrar", stop)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) stopSelf()
        return START_NOT_STICKY
    }

    /**
     * Fechou o app pelos recentes (arrastou a aba): para TUDO na hora — câmera, microfone,
     * rede, wake lock — e encerra o processo, para não gastar bateria em segundo plano.
     * Minimizar (botão início / voltar) continua funcionando normalmente.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdown()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
        super.onTaskRemoved(rootIntent)
        android.os.Handler(mainLooper).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 800)
    }

    private var closed = false

    private fun shutdown() {
        if (closed) return
        closed = true
        running = false
        instance = null
        try { announcer.stop() } catch (_: Exception) {}
        try { sender.release() } catch (_: Exception) {}
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL = "camera"
        const val ACTION_STOP = "com.luizpaulo.estudiolive.CAMERA_STOP"
        @Volatile var instance: CameraService? = null
            private set
    }
}
