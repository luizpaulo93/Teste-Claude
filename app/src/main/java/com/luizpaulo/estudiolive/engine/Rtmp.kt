package com.luizpaulo.estudiolive.engine

import android.media.MediaFormat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.Random
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/** Codificação AMF0 (comandos RTMP). */
class Amf0Writer {
    val out = ByteArrayOutputStream()
    private fun u16(v: Int) { out.write(v ushr 8 and 0xff); out.write(v and 0xff) }
    private fun u32(v: Int) { out.write(v ushr 24 and 0xff); out.write(v ushr 16 and 0xff); out.write(v ushr 8 and 0xff); out.write(v and 0xff) }
    private fun key(k: String) { val b = k.toByteArray(); u16(b.size); out.write(b) }

    fun value(v: Any?): Amf0Writer {
        when (v) {
            null -> out.write(5)
            is Boolean -> { out.write(1); out.write(if (v) 1 else 0) }
            is Number -> {
                out.write(0)
                val bits = java.lang.Double.doubleToRawLongBits(v.toDouble())
                for (i in 7 downTo 0) out.write((bits ushr (i * 8)).toInt() and 0xff)
            }
            is String -> { out.write(2); key(v) }
            is Map<*, *> -> {
                out.write(3)
                for ((k, x) in v) { key(k.toString()); value(x) }
                out.write(0); out.write(0); out.write(9)
            }
            else -> out.write(5)
        }
        return this
    }

    fun ecma(map: Map<String, Any?>): Amf0Writer {
        out.write(8); u32(map.size)
        for ((k, x) in map) { key(k); value(x) }
        out.write(0); out.write(0); out.write(9)
        return this
    }

    fun bytes(): ByteArray = out.toByteArray()
}

object Amf0Reader {
    fun readAll(d: ByteArray): List<Any?> {
        val list = mutableListOf<Any?>()
        val p = intArrayOf(0)
        try {
            while (p[0] < d.size) list += value(d, p)
        } catch (_: Exception) {
        }
        return list
    }

    private fun u8(d: ByteArray, p: IntArray) = d[p[0]++].toInt() and 0xff
    private fun u16(d: ByteArray, p: IntArray) = (u8(d, p) shl 8) or u8(d, p)
    private fun u32(d: ByteArray, p: IntArray) = (u16(d, p) shl 16) or u16(d, p)
    private fun str(d: ByteArray, p: IntArray, len: Int): String { val s = String(d, p[0], len); p[0] += len; return s }

    private fun obj(d: ByteArray, p: IntArray): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        while (true) {
            val k = str(d, p, u16(d, p))
            if (k.isEmpty() && d[p[0]].toInt() == 9) { p[0]++; break }
            m[k] = value(d, p)
        }
        return m
    }

    private fun value(d: ByteArray, p: IntArray): Any? = when (u8(d, p)) {
        0 -> { var bits = 0L; repeat(8) { bits = (bits shl 8) or u8(d, p).toLong() }; java.lang.Double.longBitsToDouble(bits) }
        1 -> u8(d, p) != 0
        2 -> str(d, p, u16(d, p))
        3 -> obj(d, p)
        5, 6 -> null
        8 -> { p[0] += 4; obj(d, p) }
        10 -> { val n = u32(d, p); (0 until n).map { value(d, p) } }
        11 -> { p[0] += 10; null }
        12 -> str(d, p, u32(d, p))
        else -> throw IOException("AMF")
    }
}

/** Montagem de pacotes FLV (H.264 + AAC). */
object Flv {
    fun nals(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts += i + 3; i += 3 } else i++
        }
        if (starts.isEmpty()) return listOf(b)
        val out = ArrayList<ByteArray>()
        for (k in starts.indices) {
            val s = starts[k]
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else b.size
            while (e > s && b[e - 1].toInt() == 0) e--
            if (e > s) out += b.copyOfRange(s, e)
        }
        return out
    }

    fun bytesOf(bb: ByteBuffer): ByteArray {
        val d = bb.duplicate()
        d.position(0)
        val a = ByteArray(d.remaining())
        d.get(a)
        return a
    }

    fun csd(vf: MediaFormat): ByteArray {
        val o = ByteArrayOutputStream()
        vf.getByteBuffer("csd-0")?.let { o.write(bytesOf(it)) }
        vf.getByteBuffer("csd-1")?.let { o.write(bytesOf(it)) }
        return o.toByteArray()
    }

    fun avcSequenceHeader(vf: MediaFormat): ByteArray {
        val all = nals(csd(vf))
        val sps = all.first { (it[0].toInt() and 0x1f) == 7 }
        val pps = all.first { (it[0].toInt() and 0x1f) == 8 }
        val o = ByteArrayOutputStream()
        o.write(byteArrayOf(0x17, 0, 0, 0, 0))
        o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
        o.write(0xff); o.write(0xe1)
        o.write(sps.size ushr 8); o.write(sps.size and 0xff); o.write(sps)
        o.write(1)
        o.write(pps.size ushr 8); o.write(pps.size and 0xff); o.write(pps)
        return o.toByteArray()
    }

    fun avcFrame(annexB: ByteArray, key: Boolean): ByteArray {
        val o = ByteArrayOutputStream(annexB.size + 32)
        o.write(if (key) 0x17 else 0x27); o.write(1); o.write(0); o.write(0); o.write(0)
        for (n in nals(annexB)) {
            val t = n[0].toInt() and 0x1f
            if (t == 7 || t == 8 || t == 9) continue
            o.write(n.size ushr 24 and 0xff); o.write(n.size ushr 16 and 0xff); o.write(n.size ushr 8 and 0xff); o.write(n.size and 0xff)
            o.write(n)
        }
        return o.toByteArray()
    }

    fun aacSequenceHeader(af: MediaFormat): ByteArray =
        byteArrayOf(0xAF.toByte(), 0) + bytesOf(af.getByteBuffer("csd-0")!!)

    fun aacFrame(d: ByteArray): ByteArray = byteArrayOf(0xAF.toByte(), 1) + d

    fun metadata(w: Int, h: Int, kbps: Int): ByteArray = Amf0Writer()
        .value("@setDataFrame").value("onMetaData")
        .ecma(
            linkedMapOf(
                "duration" to 0.0, "width" to w, "height" to h, "videodatarate" to kbps,
                "framerate" to 30, "videocodecid" to 7, "audiodatarate" to 128,
                "audiosamplerate" to SAMPLE_RATE, "audiosamplesize" to 16, "stereo" to true,
                "audiocodecid" to 10, "encoder" to "EstudioLive"
            )
        ).bytes()
}

private class RtmpMsg(val type: Int, val sid: Int, val ts: Long, val data: ByteArray)

/** Cliente RTMP/RTMPS mínimo para publicação (YouTube, Twitch, Facebook…). */
class RtmpClient(serverUrl: String, private val streamKey: String) {
    private val tls: Boolean
    private val host: String
    private val port: Int
    private val app: String
    private val tcUrl: String = serverUrl.trim().trimEnd('/')

    private lateinit var socket: Socket
    private lateinit var out: OutputStream
    private lateinit var inp: DataInputStream
    private val writeLock = Any()
    private var outChunk = 128
    private var inChunk = 128
    private var windowAck = 2_500_000L
    private var bytesRead = 0L
    private var lastAck = 0L
    private val states = HashMap<Int, CsState>()
    var streamId = 1; private set
    @Volatile var bytesSent = 0L; private set
    @Volatile private var readerError: String? = null
    @Volatile private var closed = false

    private class CsState {
        var ts = 0L; var delta = 0L; var len = 0; var type = 0; var sid = 0; var ext = false
        var buf: ByteArray? = null; var pos = 0
    }

    init {
        val uri = URI(tcUrl)
        tls = uri.scheme.equals("rtmps", true)
        host = uri.host ?: throw IOException("Endereço do servidor inválido")
        port = if (uri.port > 0) uri.port else if (tls) 443 else 1935
        app = (uri.rawPath ?: "").trimStart('/')
    }

    fun connect() {
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 10_000)
        socket = if (tls) {
            val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
            s.startHandshake(); s
        } else plain
        socket.soTimeout = 15_000
        socket.tcpNoDelay = true
        socket.sendBufferSize = 512 * 1024
        out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val counting = object : InputStream() {
            val src = socket.getInputStream()
            override fun read(): Int { val r = src.read(); if (r >= 0) bytesRead++; return r }
            override fun read(b: ByteArray, off: Int, len: Int): Int { val r = src.read(b, off, len); if (r > 0) bytesRead += r; return r }
        }
        inp = DataInputStream(BufferedInputStream(counting, 16 * 1024))

        handshake()
        // Set Chunk Size
        outChunk = 4096
        writeMessage(2, 1, 0, 0, int32(4096))

        command(3, 0, "connect", 1.0, mapOf(
            "app" to app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; FMSc/1.0)",
            "swfUrl" to tcUrl, "tcUrl" to tcUrl
        ))
        waitResult(1.0)
        command(3, 0, "releaseStream", 2.0, null, streamKey)
        command(3, 0, "FCPublish", 3.0, null, streamKey)
        command(3, 0, "createStream", 4.0, null)
        val res = waitResult(4.0)
        streamId = (res.getOrNull(3) as? Double)?.toInt() ?: 1
        command(4, streamId, "publish", 5.0, null, streamKey, "live")
        waitStatus("NetStream.Publish.Start")
        socket.soTimeout = 0
        thread(name = "rtmp-read") {
            try {
                while (!closed) handleControl(readMessage())
            } catch (e: Exception) {
                if (!closed) readerError = e.message ?: "conexão perdida"
            }
        }
    }

    private fun handshake() {
        val c1 = ByteArray(1536)
        Random().nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        out.write(3); out.write(c1); out.flush()
        inp.readUnsignedByte()
        val s1 = ByteArray(1536); inp.readFully(s1)
        out.write(s1); out.flush()
        val s2 = ByteArray(1536); inp.readFully(s2)
    }

    private fun int32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun command(csid: Int, sid: Int, name: String, txn: Double, vararg args: Any?) {
        val w = Amf0Writer().value(name).value(txn)
        for (a in args) w.value(a)
        writeMessage(csid, 20, sid, 0, w.bytes())
    }

    private fun waitResult(txn: Double): List<Any?> {
        while (true) {
            val m = readMessage()
            if (handleControl(m)) continue
            if (m.type != 20 && m.type != 17) continue
            val vals = Amf0Reader.readAll(if (m.type == 17) m.data.copyOfRange(1, m.data.size) else m.data)
            val name = vals.getOrNull(0) as? String ?: continue
            val t = vals.getOrNull(1) as? Double
            if (name == "_result" && t == txn) return vals
            if (name == "_error" && t == txn) throw IOException(describe(vals) ?: "Servidor recusou a conexão")
            if (name == "onStatus") checkStatusError(vals)
        }
    }

    private fun waitStatus(code: String) {
        while (true) {
            val m = readMessage()
            if (handleControl(m)) continue
            if (m.type != 20 && m.type != 17) continue
            val vals = Amf0Reader.readAll(if (m.type == 17) m.data.copyOfRange(1, m.data.size) else m.data)
            if (vals.getOrNull(0) == "onStatus") {
                val info = vals.getOrNull(3) as? Map<*, *>
                if (info?.get("code") == code) return
                checkStatusError(vals)
            }
        }
    }

    private fun checkStatusError(vals: List<Any?>) {
        val info = vals.getOrNull(3) as? Map<*, *> ?: return
        val code = info["code"]?.toString() ?: ""
        if (info["level"] == "error" || code.contains("Failed") || code.contains("BadName") || code.contains("Rejected")) {
            throw IOException(describe(vals) ?: code)
        }
    }

    private fun describe(vals: List<Any?>): String? {
        val info = vals.getOrNull(3) as? Map<*, *> ?: return null
        return (info["description"] ?: info["code"])?.toString()
    }

    /** Trata mensagens de controle. Retorna true se a mensagem foi consumida. */
    private fun handleControl(m: RtmpMsg): Boolean {
        val d = m.data
        when (m.type) {
            1 -> { inChunk = be32(d) and 0x7fffffff; return true }
            3 -> return true
            4 -> {
                if (d.size >= 6 && be16(d) == 6) {
                    writeMessage(2, 4, 0, 0, byteArrayOf(0, 7, d[2], d[3], d[4], d[5]))
                }
                return true
            }
            5 -> { windowAck = be32(d).toLong(); return true }
            6 -> { writeMessage(2, 5, 0, 0, int32(be32(d))); return true }
        }
        return false
    }

    private fun be16(d: ByteArray) = ((d[0].toInt() and 0xff) shl 8) or (d[1].toInt() and 0xff)
    private fun be32(d: ByteArray) = ((d[0].toInt() and 0xff) shl 24) or ((d[1].toInt() and 0xff) shl 16) or
        ((d[2].toInt() and 0xff) shl 8) or (d[3].toInt() and 0xff)

    private fun u8() = inp.readUnsignedByte()
    private fun u24() = (u8() shl 16) or (u8() shl 8) or u8()
    private fun u32() = (u8().toLong() shl 24) or (u8().toLong() shl 16) or (u8().toLong() shl 8) or u8().toLong()
    private fun le32() = u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)

    private fun readMessage(): RtmpMsg {
        while (true) {
            val b0 = u8()
            val fmt = b0 ushr 6
            var csid = b0 and 0x3f
            if (csid == 0) csid = 64 + u8() else if (csid == 1) { val a = u8(); val b = u8(); csid = 64 + a + b * 256 }
            val st = states.getOrPut(csid) { CsState() }
            if (fmt <= 2) {
                var t = u24().toLong()
                if (fmt <= 1) { st.len = u24(); st.type = u8() }
                if (fmt == 0) st.sid = le32()
                st.ext = t == 0xFFFFFFL
                if (st.ext) t = u32()
                if (fmt == 0) st.ts = t else { st.delta = t; st.ts += t }
            } else {
                if (st.ext) u32()
                if (st.buf == null) st.ts += st.delta
            }
            if (st.buf == null) { st.buf = ByteArray(st.len); st.pos = 0 }
            val n = minOf(inChunk, st.len - st.pos)
            inp.readFully(st.buf!!, st.pos, n)
            st.pos += n
            if (windowAck > 0 && bytesRead - lastAck >= windowAck) {
                lastAck = bytesRead
                writeMessage(2, 3, 0, 0, int32(bytesRead.toInt()))
            }
            if (st.pos >= st.len) {
                val m = RtmpMsg(st.type, st.sid, st.ts, st.buf!!)
                st.buf = null
                return m
            }
        }
    }

    private fun writeMessage(csid: Int, type: Int, sid: Int, ts: Long, payload: ByteArray) {
        synchronized(writeLock) {
            val ext = ts >= 0xFFFFFF
            val t = if (ext) 0xFFFFFF else ts.toInt()
            out.write(csid and 0x3f)
            out.write(t ushr 16 and 0xff); out.write(t ushr 8 and 0xff); out.write(t and 0xff)
            out.write(payload.size ushr 16 and 0xff); out.write(payload.size ushr 8 and 0xff); out.write(payload.size and 0xff)
            out.write(type)
            out.write(sid and 0xff); out.write(sid ushr 8 and 0xff); out.write(sid ushr 16 and 0xff); out.write(sid ushr 24 and 0xff)
            if (ext) out.write(int32(ts.toInt()))
            var off = 0
            var first = true
            while (off < payload.size) {
                if (!first) {
                    out.write(0xC0 or (csid and 0x3f))
                    if (ext) out.write(int32(ts.toInt()))
                }
                val n = minOf(outChunk, payload.size - off)
                out.write(payload, off, n)
                off += n
                first = false
            }
            out.flush()
            bytesSent += payload.size + 12
        }
    }

    fun sendMedia(type: Int, ts: Long, data: ByteArray) {
        val csid = when (type) { 8 -> 5; 9 -> 6; else -> 4 }
        writeMessage(csid, type, streamId, ts, data)
    }

    fun checkError() {
        readerError?.let { throw IOException(it) }
    }

    fun close() {
        closed = true
        try { if (::socket.isInitialized) socket.close() } catch (_: Exception) {}
    }
}
