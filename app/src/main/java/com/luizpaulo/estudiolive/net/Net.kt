package com.luizpaulo.estudiolive.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object Proto {
    const val PORT = 8765
    const val INFO = 0
    const val CSD = 1
    const val VIDEO = 2
    const val AUDIO = 3
    const val VIDEO_KEY = 4
    const val DELAY = 5 // atraso da imagem (ms) por causa do recorte
    const val SERVICE_TYPE = "_estudiolive._tcp."
}

/** Conexão do celular com o estúdio: envia vídeo e áudio por uma fila. */
class ClientConn(private val socket: Socket, private val onNeedKey: () -> Unit) {
    private class Msg(val type: Int, val pts: Long, val data: ByteArray)

    private val queue = LinkedBlockingQueue<Msg>()
    @Volatile var alive = true; private set
    /** Quantos pacotes estão esperando para sair (rede apertada = fila cresce). */
    val queued get() = queue.size
    private var waitKey = false
    val address: String = socket.inetAddress?.hostAddress ?: ""

    init {
        // O estúdio pode pedir um quadro completo (byte 'K') quando perde imagem.
        thread(name = "client-in") {
            try {
                val inp = socket.getInputStream()
                while (alive) {
                    val b = inp.read()
                    if (b < 0) break
                    if (b == 'K'.code) onNeedKey()
                }
            } catch (_: Exception) {
            }
        }
        thread(name = "client-out") {
            try {
                val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 1 shl 16))
                while (alive) {
                    val m = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    out.writeByte(m.type)
                    out.writeInt(m.data.size)
                    out.writeLong(m.pts)
                    out.write(m.data)
                    if (queue.isEmpty()) out.flush()
                }
            } catch (_: Exception) {
            }
            close()
        }
    }

    fun send(type: Int, pts: Long, data: ByteArray) {
        if (!alive) return
        synchronized(this) {
            if (type == Proto.VIDEO || type == Proto.VIDEO_KEY) {
                if (queue.size > 45) {
                    queue.removeIf { it.type == Proto.VIDEO || it.type == Proto.VIDEO_KEY }
                    waitKey = true
                    onNeedKey()
                }
                if (waitKey) {
                    if (type != Proto.VIDEO_KEY) return
                    waitKey = false
                }
            }
            queue.offer(Msg(type, pts, data))
        }
    }

    fun close() {
        alive = false
        try { socket.close() } catch (_: Exception) {}
    }
}

/** Anuncia o celular na rede para o estúdio encontrá-lo. */
class PhoneAnnouncer(context: Context, private val name: String) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var listener: NsdManager.RegistrationListener? = null

    fun start() {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Proto.SERVICE_TYPE
            port = Proto.PORT
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        listener = l
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) } catch (_: Exception) {}
    }

    fun stop() {
        listener?.let { try { nsd.unregisterService(it) } catch (_: Exception) {} }
        listener = null
    }
}

/** Procura celulares com o app aberto no modo Câmera. */
class PhoneFinder(context: Context, private val onFound: (name: String, host: String) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var lock: WifiManager.MulticastLock? = null
    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        try {
            lock = wifi.createMulticastLock("estudio").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onServiceLost(i: NsdServiceInfo) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                main.post { pending.addLast(i); next() }
            }
        }
        listener = l
        try { nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) } catch (_: Exception) {}
    }

    private fun next() {
        if (resolving || pending.isEmpty()) return
        resolving = true
        val info = pending.removeFirst()
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) {
                    main.post { resolving = false; next() }
                }

                override fun onServiceResolved(i: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = i.host?.hostAddress
                    main.post {
                        if (host != null) onFound(i.serviceName, host)
                        resolving = false; next()
                    }
                }
            })
        } catch (_: Exception) {
            resolving = false
        }
    }

    fun stop() {
        listener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        listener = null
        try { lock?.release() } catch (_: Exception) {}
    }
}
