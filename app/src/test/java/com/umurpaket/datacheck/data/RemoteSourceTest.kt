package com.umurpaket.datacheck.data

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.time.LocalDate

class RemoteSourceTest {
    private val id = "1AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"

    @Test
    fun linkConversion() {
        assertEquals(
            "https://docs.google.com/spreadsheets/d/$id/export?format=csv&gid=155957005",
            RemoteSource.downloadUrl("https://docs.google.com/spreadsheets/d/$id/edit?pli=1&gid=155957005#gid=155957005"),
        )
        assertEquals(
            "https://docs.google.com/spreadsheets/d/$id/export?format=xlsx",
            RemoteSource.downloadUrl("https://docs.google.com/spreadsheets/d/$id/edit?usp=sharing"),
        )
        assertEquals(
            "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t",
            RemoteSource.downloadUrl("https://drive.google.com/file/d/$id/view?usp=drive_link"),
        )
        assertEquals(
            "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t",
            RemoteSource.downloadUrl("https://drive.google.com/open?id=$id"),
        )
        assertEquals(
            "https://docs.google.com/spreadsheets/d/e/2PACX-abc/pub?output=xlsx",
            RemoteSource.downloadUrl("https://docs.google.com/spreadsheets/d/e/2PACX-abc/pubhtml".replace("pubhtml", "pub")),
        )
        assertEquals("https://contoh.id/data.xlsx", RemoteSource.downloadUrl(" https://contoh.id/data.xlsx "))
        assertNull(RemoteSource.downloadUrl("bukan link"))
        assertNull(RemoteSource.downloadUrl(""))
    }

    private fun xlsxBytes(): ByteArray = ByteArrayOutputStream().also {
        XlsxWriter.write(
            it,
            listOf(
                XlsxWriter.Sheet(
                    "Data",
                    listOf(
                        listOf("No. Waybill", "Umur paket (hari)", "Delivery attempt", "Jenis Scan", "DP"),
                        listOf("JX1000000001", "12", "0", "Scan Paket Bermasalah", "RAYA"),
                        listOf("JX1000000002", "6", "3", "Pack", "PEMATANG"),
                        listOf("JX1000000003", "8", "1", "Pack", "raya "),
                    ),
                ),
            ),
        )
    }.toByteArray()

    private fun withServer(block: (base: String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun route(path: String, code: Int, type: String, body: ByteArray, location: String? = null) =
            server.createContext(path) { ex ->
                location?.let { ex.responseHeaders.add("Location", it) }
                ex.responseHeaders.add("Content-Type", type)
                if (path == "/file") ex.responseHeaders.add("Content-Disposition", "attachment; filename*=UTF-8''File%20Check%20Scan%2011%20DP.xlsx")
                ex.sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
                if (body.isNotEmpty()) ex.responseBody.use { o -> o.write(body) }
                ex.close()
            }
        route("/file", 200, "application/octet-stream", xlsxBytes())
        route("/redirect", 307, "text/plain", ByteArray(0), "/file")
        route("/csv", 200, "text/csv", "No. Waybill,Umur paket (hari)\nJX1000000009,4\n".toByteArray())
        route("/login", 200, "text/html; charset=utf-8", "<!DOCTYPE html><html><body>Sign in</body></html>".toByteArray())
        route("/denied", 401, "text/html", "<html>no</html>".toByteArray())
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun downloadFollowsRedirectAndReadsXlsx() = withServer { base ->
        val tmp = File.createTempFile("unduh", ".dat")
        val d = RemoteSource.download("$base/redirect", tmp)
        assertTrue(d.isXlsx)
        assertEquals("File Check Scan 11 DP.xlsx", d.name)
        val rows = RemoteSource.readRows(d)
        assertEquals(4, rows.size)
        assertEquals(rows, RemoteSource.readCached(tmp))
        tmp.delete()
    }

    @Test
    fun downloadCsv() = withServer { base ->
        val tmp = File.createTempFile("unduh", ".dat")
        val rows = RemoteSource.readRows(RemoteSource.download("$base/csv", tmp))
        assertEquals(listOf("JX1000000009", "4"), rows[1])
        tmp.delete()
    }

    @Test
    fun notSharedGivesClearMessage() = withServer { base ->
        for (p in listOf("/login", "/denied")) {
            try {
                RemoteSource.download("$base$p", File.createTempFile("unduh", ".dat"))
                fail("harus gagal: $p")
            } catch (e: IOException) {
                assertEquals(RemoteSource.NOT_SHARED, e.message)
            }
        }
    }

    @Test
    fun dpFilter() = withServer { base ->
        val tmp = File.createTempFile("unduh", ".dat")
        val rows = RemoteSource.readRows(RemoteSource.download("$base/file", tmp))
        val g = Importer.guess(rows)
        assertEquals(listOf(1), g.columns.age)
        assertEquals(2, g.columns.attempt)
        assertEquals("DP", Importer.guessDpColumn(g.columns))
        val dp = Importer.columnIndex(g.columns, "dp")
        assertEquals(4, dp)
        assertEquals(listOf("RAYA" to 1, "PEMATANG" to 1, "raya" to 1).toSet(), Importer.distinctValues(rows, g, dp).toSet())
        // nilai DP dicocokkan tanpa beda huruf besar/kecil & spasi
        val raya = Importer.filterRows(rows, g, "DP", "Raya")
        assertEquals(3, raya.size) // judul + 2 baris
        val res = Importer.parse(raya, g.columns, g.hasHeader, LocalDate.now())
        assertEquals(setOf("JX1000000001", "JX1000000003"), res.items.map { it.resi }.toSet())
        assertEquals(rows, Importer.filterRows(rows, g, "", ""))
        try {
            Importer.filterRows(rows, g, "Tidak Ada", "X"); fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Tidak Ada"))
        }
        tmp.delete()
    }

    /** Cek link sungguhan (tidak dijalankan di CI): SYNC_LINK=<link Google Sheets/Drive> */
    @Test
    fun liveLink() {
        val link = System.getenv("SYNC_LINK") ?: return
        val url = RemoteSource.downloadUrl(link)!!
        val tmp = File.createTempFile("live", ".dat")
        val t0 = System.currentTimeMillis()
        val d = RemoteSource.download(url, tmp)
        val rows = RemoteSource.readRows(d)
        val g = Importer.guess(rows)
        val c = g.columns
        val res = Importer.parse(rows, c, g.hasHeader, LocalDate.now())
        println(
            "LIVE nama=${d.name} xlsx=${d.isXlsx} ukuran=${tmp.length() / 1024}KB waktu=${System.currentTimeMillis() - t0}ms " +
                "kolom=${c.names} resi=${c.name(c.resi)} umur=${c.age.map(c::name)} attempt=${c.name(c.attempt)} " +
                "paket=${res.items.size} dobel=${res.dupInFile} umurGagal=${res.badDates} kolomDP=${Importer.guessDpColumn(c)}",
        )
        for (i in c.names.indices) {
            val v = Importer.distinctValues(rows, g, i)
            if (v.size in 2..15) println("LIVE kolom '${c.names[i]}': ${v.size} nilai -> ${v.map { it.first }}")
        }
        tmp.delete()
    }
}
