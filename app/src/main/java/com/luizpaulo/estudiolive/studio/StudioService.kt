package com.luizpaulo.estudiolive.studio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.luizpaulo.estudiolive.R
import com.luizpaulo.estudiolive.engine.Engine

/** Mantém o estúdio rodando mesmo com o app em segundo plano. */
class StudioService : Service() {
    lateinit var engine: Engine
        private set
    lateinit var floating: FloatingCamera
        private set
    lateinit var controls: FloatingControls
        private set
    lateinit var captions: LiveCaptions
        private set

    /** Liga/desliga as legendas automáticas. */
    fun setCaptions(on: Boolean) {
        com.luizpaulo.estudiolive.util.Prefs.setCaptions(this, on)
        if (on) {
            engine.audio.micTap = { buf, n -> captions.feed(buf, n) }
            captions.start()
        } else {
            engine.audio.micTap = null
            captions.stop()
        }
    }
    private var wake: android.os.PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    /** Saiu do app: mostra a webcam e o botão de controle por cima dos outros apps. */
    fun showOverlays() {
        controls.show()
    }

    fun hideOverlays() {
        floating.hide()
        controls.hide()
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Estúdio", NotificationManager.IMPORTANCE_LOW))
        }
        startFg(false)
        try {
            wake = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "EstudioLive:studio").apply { acquire() }
        } catch (_: Exception) {}
        try {
            val mode = if (Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                .createWifiLock(mode, "EstudioLive:studio").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
        Studio.init(this)
        engine = Engine(this)
        floating = FloatingCamera(this)
        captions = LiveCaptions(this)
        engine.onRecState = { started, name -> if (started) captions.recordingStarted() else captions.recordingStopped(name) }
        if (com.luizpaulo.estudiolive.util.Prefs.captions(this)) setCaptions(true)
        controls = FloatingControls(this)
        instance = this
        Studio.engine = engine
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun startFg(withProjection: Boolean) {
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            if (has(Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (has(Manifest.permission.CAMERA)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (withProjection && Build.VERSION.SDK_INT >= 29) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        ServiceCompat.startForeground(this, 1, notification(), type)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, StudioActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StudioService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Estúdio Live")
            .setContentText("Estúdio aberto")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Encerrar", stop)
            .build()
    }

    fun onProjectionResult(code: Int, data: Intent) {
        startFg(true)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: return
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                engine.onProjectionStopped()
                try { startFg(false) } catch (_: Exception) {}
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                engine.screenVisible = isVisible
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                engine.onCapturedResize(width, height)
            }
        }, Handler(Looper.getMainLooper()))
        engine.setProjection(mp)
    }

    /** Desliga a captura de tela (o ícone de compartilhamento some). */
    fun stopProjection() {
        val mp = engine.projection ?: return
        try { mp.stop() } catch (_: Exception) {}
        engine.onProjectionStopped()
        try { startFg(false) } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            sendBroadcast(Intent(ACTION_CLOSED).setPackage(packageName))
        }
        return START_NOT_STICKY
    }

    /** Fechou o app pela lista de recentes: encerra tudo (salva a gravação) e some a janelinha. */
    /**
     * Fechou o app pelos recentes: encerra gravação/live/rede, câmera, microfone, captura
     * de tela e legendas na hora, e depois o processo — nada fica rodando em segundo plano.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        shutdown()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
        super.onTaskRemoved(rootIntent)
        android.os.Handler(mainLooper).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 1500)
    }

    private var closed = false

    private fun shutdown() {
        if (closed) return
        closed = true
        try { hideOverlays() } catch (_: Exception) {}
        try { captions.stop() } catch (_: Exception) {}
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        instance = null
        Studio.engine = null
        try { engine.release() } catch (_: Exception) {}
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        engine.onDisplayChanged()
        floating.onDisplayChanged()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL = "estudio"
        const val ACTION_STOP = "com.luizpaulo.estudiolive.STOP"
        const val ACTION_CLOSED = "com.luizpaulo.estudiolive.CLOSED"
        @Volatile var instance: StudioService? = null
            private set
    }
}
