package com.umurpaket.datacheck.data

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * Mengunduh data dari link Google Sheets / Google Drive (atau link langsung .xlsx/.csv).
 * File harus dibagikan "Siapa saja yang memiliki link dapat melihat" — tanpa login.
 */
object RemoteSource {
    private val publishedSheet = Regex("""docs\.google\.com/spreadsheets/d/e/[A-Za-z0-9_-]+/pub""")
    private val sheet = Regex("""docs\.google\.com/spreadsheets/d/([A-Za-z0-9_-]{20,})""")
    private val gid = Regex("""[#&?]gid=(\d+)""")
    private val driveFile = Regex("""drive\.google\.com/(?:file/d/|open\?id=|uc\?(?:[^#]*&)?id=)([A-Za-z0-9_-]{20,})""")
    private val driveUserContent = Regex("""drive\.usercontent\.google\.com/.*[?&]id=([A-Za-z0-9_-]{20,})""")

    /** Ubah link yang ditempel pengguna menjadi link unduhan langsung, atau null bila tidak dikenali. */
    fun downloadUrl(link: String): String? {
        val s = link.trim()
        if (s.isEmpty()) return null
        if (publishedSheet.containsMatchIn(s)) {
            // "Publikasikan ke web": paksa format xlsx bila belum ditentukan
            return if (s.contains("output=")) s else s + (if (s.contains('?')) "&" else "?") + "output=xlsx"
        }
        sheet.find(s)?.let { m ->
            val id = m.groupValues[1]
            val g = gid.find(s)?.groupValues?.get(1)
            // tab tertentu -> CSV tab itu saja; tanpa gid -> xlsx (sheet pertama dibaca)
            return if (g != null) "https://docs.google.com/spreadsheets/d/$id/export?format=csv&gid=$g"
            else "https://docs.google.com/spreadsheets/d/$id/export?format=xlsx"
        }
        (driveFile.find(s) ?: driveUserContent.find(s))?.let { m ->
            return "https://drive.usercontent.google.com/download?id=${m.groupValues[1]}&export=download&confirm=t"
        }
        if (s.startsWith("https://", true) || s.startsWith("http://", true)) return s
        return null
    }

    fun isGoogleSheet(link: String) = sheet.containsMatchIn(link) || publishedSheet.containsMatchIn(link)

    class Download(val file: File, val name: String?, val isXlsx: Boolean)

    /** Unduh ke [dest]. Melempar IOException dengan pesan yang bisa ditampilkan ke pengguna. */
    fun download(url: String, dest: File, maxBytes: Long = XlsxReader.MAX_FILE_BYTES): Download {
        var current = url
        var redirects = 0
        while (true) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "DataCheck2-Android")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("Server mengalihkan tanpa alamat tujuan")
                    require(++redirects <= 8) { "Terlalu banyak pengalihan (redirect)" }
                    current = URL(URL(current), loc).toString()
                    continue
                }
                when (code) {
                    401, 403 -> throw IOException(NOT_SHARED)
                    404 -> throw IOException("File tidak ditemukan (404). Periksa kembali link-nya.")
                }
                if (code !in 200..299) throw IOException("Server membalas kode $code")
                val type = conn.contentType.orEmpty()
                val name = fileName(conn.getHeaderField("Content-Disposition"))
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) throw IOException("File terlalu besar (lebih dari ${maxBytes / 1_000_000} MB)")
                            out.write(buf, 0, n)
                        }
                    }
                }
                val head = dest.inputStream().use { s -> ByteArray(64).let { b -> b.copyOf(s.read(b).coerceAtLeast(0)) } }
                val isZip = head.size >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
                val text = String(head, Charsets.UTF_8).trimStart().lowercase()
                // halaman login / "minta akses" Google dikirim sebagai HTML
                if (!isZip && (type.contains("html") || text.startsWith("<!doctype html") || text.startsWith("<html"))) {
                    throw IOException(NOT_SHARED)
                }
                return Download(dest, name, isZip)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Baca file hasil unduhan menjadi baris-baris (xlsx atau csv). */
    fun readRows(d: Download): List<List<String>> =
        d.file.inputStream().use { if (d.isXlsx) XlsxReader.read(it) else CsvReader.read(it) }

    /** Baca ulang file sinkron yang tersimpan di HP (jenisnya dikenali dari isi: zip = xlsx, selain itu csv). */
    fun readCached(file: File): List<List<String>> {
        val head = file.inputStream().use { s -> ByteArray(2).let { b -> b.copyOf(s.read(b).coerceAtLeast(0)) } }
        val isZip = head.size == 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        return readRows(Download(file, null, isZip))
    }

    private fun fileName(disposition: String?): String? {
        if (disposition == null) return null
        Regex("""filename\*=UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(disposition)?.let {
            return runCatching { URLDecoder.decode(it.groupValues[1], "UTF-8") }.getOrNull()
        }
        return Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE).find(disposition)?.groupValues?.get(1)
    }

    const val NOT_SHARED =
        "File belum bisa diakses. Di Google Sheets/Drive tekan Bagikan → Akses umum → \"Siapa saja yang memiliki link\" (Pelihat)."
}
