package com.luizpaulo.estudiolive.net

import android.content.Context
import android.media.MediaFormat
import android.util.Log
import com.luizpaulo.estudiolive.engine.Sample
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Transmissão da cena para outros aparelhos da mesma rede, direto no navegador
 * (sem instalar nada): http://IP:PORTA
 *
 *  - "/"            página com o player
 *  - "/jmuxer.min.js" muxer H.264 → MSE (MIT)
 *  - "/s"           fluxo contínuo: [tamanho 4B][flags 1B][pts µs 8B][H.264 Annex-B]
 *
 * Cada aparelho tem a própria fila: se um ficar lento, ele pula até o próximo
 * quadro-chave sem atrasar os outros.
 */
class LanShare(private val ctx: Context, private val onNeedKey: () -> Unit) {
    @Volatile var port = 0
        private set
    @Volatile private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var csd: ByteArray? = null

    val viewers get() = clients.size

    fun start(): Boolean {
        for (p in PORTS) {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(p))
                server = s
                port = p
                Thread({ acceptLoop(s) }, "lan-accept").apply { isDaemon = true; start() }
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        for (c in clients) c.close()
        clients.clear()
    }

    fun onFormat(f: MediaFormat) {
        try {
            val a = f.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } } ?: return
            val b = f.getByteBuffer("csd-1")?.let { x -> ByteArray(x.remaining()).also { x.duplicate().get(it) } } ?: ByteArray(0)
            csd = a + b
        } catch (_: Exception) {
        }
    }

    fun onVideo(s: Sample) {
        if (clients.isEmpty()) return
        val c = csd
        val payload = if (s.key && c != null) c + s.data else s.data
        val pkt = ByteArray(13 + payload.size)
        val n = payload.size
        pkt[0] = (n ushr 24).toByte(); pkt[1] = (n ushr 16).toByte(); pkt[2] = (n ushr 8).toByte(); pkt[3] = n.toByte()
        pkt[4] = if (s.key) 1 else 0
        val t = s.ptsUs
        for (i in 0 until 8) pkt[5 + i] = (t ushr (56 - 8 * i)).toByte()
        System.arraycopy(payload, 0, pkt, 13, n)
        for (cl in clients) cl.offer(pkt, s.key)
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val sock = try { s.accept() } catch (_: Exception) { break }
            Thread({ handle(sock) }, "lan-http").apply { isDaemon = true; start() }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 8000
            sock.tcpNoDelay = true
            val rd = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val line = rd.readLine() ?: run { sock.close(); return }
            while (true) {
                val h = rd.readLine() ?: break
                if (h.isEmpty()) break
            }
            val path = line.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
            val out = sock.getOutputStream()
            when (path) {
                "/", "/index.html" -> asset(out, "web/index.html", "text/html; charset=utf-8")
                "/jmuxer.min.js" -> asset(out, "web/jmuxer.min.js", "application/javascript")
                "/s" -> {
                    if (clients.size >= MAX_CLIENTS) { text(out, 503, "Muitos aparelhos conectados"); sock.close(); return }
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                        "Cache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
                    out.flush()
                    sock.soTimeout = 0
                    try { sock.sendBufferSize = 512 * 1024 } catch (_: Exception) {}
                    val c = Client(sock, out)
                    clients.add(c)
                    onNeedKey()
                    c.run() // fica aqui até o aparelho sair
                    return
                }
                else -> text(out, 404, "Não encontrado")
            }
            sock.close()
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun asset(out: OutputStream, name: String, type: String) {
        val data = ctx.assets.open(name).use { it.readBytes() }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\n" +
            "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(data)
        out.flush()
    }

    private fun text(out: OutputStream, code: Int, msg: String) {
        val b = msg.toByteArray()
        out.write("HTTP/1.1 $code X\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b)
        out.flush()
    }

    private inner class Client(private val sock: Socket, private val out: OutputStream) {
        private val q = ArrayBlockingQueue<ByteArray>(90)
        @Volatile private var needKey = true
        @Volatile private var open = true

        fun offer(pkt: ByteArray, key: Boolean) {
            if (needKey) {
                if (!key) return
                needKey = false
            }
            if (!q.offer(pkt)) {
                // Aparelho lento: descarta o atraso e recomeça no próximo quadro-chave
                q.clear()
                needKey = true
                onNeedKey()
            }
        }

        fun run() {
            try {
                while (open) {
                    val p = q.poll(2, TimeUnit.SECONDS) ?: continue
                    out.write(p)
                    out.flush()
                }
            } catch (e: Exception) {
                Log.d(TAG, "aparelho saiu: ${e.message}")
            } finally {
                close()
            }
        }

        fun close() {
            open = false
            clients.remove(this)
            try { sock.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val TAG = "LanShare"
        private val PORTS = 8080..8090
        private const val MAX_CLIENTS = 12

        /** QR code (preto no branco) para o endereço. */
        fun qr(text: String, size: Int): android.graphics.Bitmap {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size,
                mapOf(com.google.zxing.EncodeHintType.MARGIN to 1))
            val px = IntArray(size * size)
            for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m.get(x, y)) -0x1000000 else -0x1
            return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888)
        }

        /** IP do tablet na rede Wi-Fi (ou no roteador do próprio tablet). */
        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .sortedBy {
                    val n = it.name.lowercase()
                    when {
                        n.startsWith("wlan") -> 0
                        n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> 1
                        n.startsWith("eth") -> 2
                        else -> 3
                    }
                }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) {
            null
        }
    }
}
