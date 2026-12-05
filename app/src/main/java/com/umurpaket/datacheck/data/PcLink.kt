package com.umurpaket.datacheck.data

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** PC penerima Scan to PC yang ditemukan di jaringan. */
data class PcInfo(val id: String, val name: String, val host: String, val port: Int)

/** HP yang sudah dipasangkan ke satu PC. [seq] = nomor urut kiriman (PC mengabaikan kiriman ulang yang sama). */
data class PcConfig(
    val host: String = "",
    val port: Int = PcLink.HTTP_PORT,
    val id: String = "",
    val name: String = "",
    val token: String = "",
    val enabled: Boolean = true,
    val seq: Long = 0,
) {
    val paired get() = token.isNotEmpty() && host.isNotEmpty()
}

class PcException(message: String, val unauthorized: Boolean = false) : IOException(message)

/**
 * Klien "Scan to PC". Cara koneksinya mengikuti LocalSend:
 * 1. HP mengirim pesan "discover" lewat UDP multicast/broadcast; aplikasi PC membalas info dirinya.
 * 2. Bila jaringan memblokir multicast, HP memindai alamat di subnet yang sama (GET /api/info).
 * 3. Pemasangan sekali dengan PIN 6 angka yang tampil di PC -> token.
 * 4. Tiap hasil scan dikirim lewat HTTP POST /api/scan; PC mengetik resi + Enter.
 */
object PcLink {
    const val HTTP_PORT = 53318
    const val DISCOVERY_PORT = 53319
    const val MULTICAST_GROUP = "224.0.0.168"

    /** Alamat IPv4 lokal HP beserta panjang prefix jaringan (mis. 192.168.1.23/24). */
    fun localIpv4(): List<Pair<Inet4Address, Int>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni -> ni.interfaceAddresses.mapNotNull { a -> (a.address as? Inet4Address)?.let { it to a.networkPrefixLength.toInt() } } }
            .filter { !it.first.isLinkLocalAddress }
    }.getOrDefault(emptyList())

    // ---------- penemuan ----------

    /** Kirim "discover" (multicast + broadcast + unicast opsional) dan kumpulkan balasan PC. */
    fun discover(timeoutMs: Int = 2000, extraTargets: List<InetAddress> = emptyList()): List<PcInfo> {
        val found = LinkedHashMap<String, PcInfo>()
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 250
            val msg = """{"type":"discover","app":"datacheck","v":1}""".toByteArray()
            val targets = buildList {
                add(InetAddress.getByName(MULTICAST_GROUP))
                add(InetAddress.getByName("255.255.255.255"))
                runCatching {
                    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                        .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.forEach { add(it) }
                }
                addAll(extraTargets)
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            var nextSend = 0L
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                if (System.currentTimeMillis() >= nextSend) { // kirim ulang tiap 700 ms (UDP bisa hilang)
                    for (t in targets) runCatching { s.send(DatagramPacket(msg, msg.size, t, DISCOVERY_PORT)) }
                    nextSend = System.currentTimeMillis() + 700
                }
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    s.receive(pkt)
                    val m = MiniJson.parse(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                    if (m["app"] == "scantopc" && m["type"] == "pc") {
                        val id = m["id"] as? String ?: continue
                        found[id] = PcInfo(id, m["name"] as? String ?: "PC", pkt.address.hostAddress ?: continue,
                            (m["port"] as? Number)?.toInt() ?: HTTP_PORT)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        }
        return found.values.toList()
    }

    /** Cadangan bila multicast diblokir router: cek port Scan to PC di semua alamat /24 HP ini. */
    fun scanSubnet(connectTimeoutMs: Int = 300): List<PcInfo> {
        val hosts = localIpv4().filter { it.second in 16..30 }.flatMap { (ip, _) ->
            val b = ip.address
            (1..254).map { i -> "${b[0].toInt() and 255}.${b[1].toInt() and 255}.${b[2].toInt() and 255}.$i" }
                .filter { it != ip.hostAddress }
        }.distinct()
        if (hosts.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(48)
        try {
            val tasks = hosts.map { h ->
                Callable {
                    try {
                        Socket().use { it.connect(InetSocketAddress(h, HTTP_PORT), connectTimeoutMs) }
                        info(h, HTTP_PORT)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            return pool.invokeAll(tasks, 20, TimeUnit.SECONDS).mapNotNull { f -> runCatching { f.get() }.getOrNull() }
                .distinctBy { it.id }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Cari PC: UDP dulu, bila tidak ada baru pindai subnet. */
    fun find(): List<PcInfo> = discover().ifEmpty { scanSubnet() }

    // ---------- HTTP ----------

    private fun request(host: String, port: Int, method: String, path: String, body: String?, token: String?, timeoutMs: Int): Pair<Int, Map<String, Any?>> {
        val conn = URL("http://${hostForUrl(host)}:$port$path").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            token?.let { conn.setRequestProperty("X-Token", it) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return code to runCatching { MiniJson.parse(text) }.getOrDefault(emptyMap())
        } finally {
            conn.disconnect()
        }
    }

    private fun hostForUrl(h: String) = if (h.contains(':')) "[$h]" else h

    /** Info PC di alamat tertentu, atau null bila bukan aplikasi Scan to PC. */
    fun info(host: String, port: Int = HTTP_PORT, timeoutMs: Int = 1500): PcInfo? = runCatching {
        val (code, m) = request(host, port, "GET", "/api/info", null, null, timeoutMs)
        if (code != 200 || m["app"] != "scantopc") null
        else PcInfo(m["id"] as String, m["name"] as? String ?: host, host, (m["port"] as? Number)?.toInt() ?: port)
    }.getOrNull()

    /** Pasangkan HP dengan PIN yang tampil di PC. Mengembalikan konfigurasi lengkap (dengan token). */
    fun pair(pc: PcInfo, pin: String, device: String): PcConfig {
        val body = MiniJson.obj("pin" to pin.filter(Char::isDigit), "device" to device)
        val (code, m) = try {
            request(pc.host, pc.port, "POST", "/api/pair", body, null, 4000)
        } catch (e: IOException) {
            throw PcException("Tidak bisa terhubung ke ${pc.name} (${pc.host}). Pastikan HP & PC di Wi-Fi yang sama.")
        }
        val token = m["token"] as? String
        if (code != 200 || token.isNullOrEmpty()) throw PcException(m["error"] as? String ?: "Gagal memasangkan (kode $code)")
        return PcConfig(pc.host, pc.port, pc.id, m["name"] as? String ?: pc.name, token, true, 0)
    }

    /** Kirim satu resi. Melempar PcException bila ditolak PC, IOException bila PC tidak terjangkau. */
    fun send(cfg: PcConfig, code: String, seq: Long) {
        val (status, m) = request(cfg.host, cfg.port, "POST", "/api/scan", MiniJson.obj("code" to code, "seq" to seq), cfg.token, 3000)
        if (status == 200 && m["ok"] == true) return
        throw PcException(m["error"] as? String ?: "PC menolak (kode $status)", unauthorized = status == 401)
    }
}

/** JSON datar sederhana (objek berisi teks/angka/boolean/null) — cukup untuk protokol Scan to PC. */
object MiniJson {
    fun obj(vararg pairs: Pair<String, Any?>): String = pairs.joinToString(",", "{", "}") { (k, v) ->
        "\"${esc(k)}\":" + when (v) {
            null -> "null"
            is Number, is Boolean -> v.toString()
            else -> "\"${esc(v.toString())}\""
        }
    }

    private fun esc(s: String) = buildString {
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
    }

    fun parse(text: String): Map<String, Any?> {
        val s = text.trim()
        require(s.startsWith("{") && s.endsWith("}")) { "bukan objek JSON" }
        val out = LinkedHashMap<String, Any?>()
        var i = 1
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun str(): String {
            require(s[i] == '"'); i++
            val sb = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') {
                    i++
                    when (s[i]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            sb.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(s[i])
                    }
                } else sb.append(s[i])
                i++
            }
            i++
            return sb.toString()
        }
        while (true) {
            skipWs()
            if (s[i] == '}') break
            val key = str()
            skipWs(); require(s[i] == ':'); i++; skipWs()
            val value: Any? = when {
                s[i] == '"' -> str()
                s.startsWith("true", i) -> { i += 4; true }
                s.startsWith("false", i) -> { i += 5; false }
                s.startsWith("null", i) -> { i += 4; null }
                else -> {
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                    val n = s.substring(start, i)
                    n.toLongOrNull() ?: n.toDouble()
                }
            }
            out[key] = value
            skipWs()
            if (s[i] == ',') i++
        }
        return out
    }
}
