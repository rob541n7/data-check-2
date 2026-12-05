package com.umurpaket.datacheck.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress

class PcLinkTest {
    @Test
    fun miniJson() {
        val m = MiniJson.parse("""{"app":"scantopc","v":1,"ok":true,"x":null,"name":"LAPTOP \"A\"\\B","n":1.5,"u":"\u00e9"}""")
        assertEquals("scantopc", m["app"])
        assertEquals(1L, m["v"])
        assertEquals(true, m["ok"])
        assertEquals(null, m["x"])
        assertEquals("LAPTOP \"A\"\\B", m["name"])
        assertEquals(1.5, m["n"])
        assertEquals("é", m["u"])
        val s = MiniJson.obj("code" to "JX1\"2", "seq" to 3L, "ok" to false)
        assertEquals("""{"code":"JX1\"2","seq":3,"ok":false}""", s)
        assertEquals("JX1\"2", MiniJson.parse(s)["code"])
    }

    /**
     * Tes integrasi dengan aplikasi PC sungguhan dalam mode uji (tidak mengetik):
     * SCANTOPC_EXE=<path ScanToPC.exe>. Menguji penemuan UDP, info, PIN, kirim, dan anti-dobel.
     */
    @Test
    fun withRealPcApp() {
        val exe = System.getenv("SCANTOPC_EXE") ?: return
        val cfgDir = File.createTempFile("scantopc", "").apply { delete(); mkdirs() }
        val pb = ProcessBuilder(exe)
        pb.environment().putAll(mapOf("SCANTOPC_DRYRUN" to "1", "SCANTOPC_TEST_PIN" to "246810", "SCANTOPC_CONFIG_DIR" to cfgDir.path))
        val proc = pb.start()
        try {
            var info: PcInfo? = null
            repeat(50) { if (info == null) { info = PcLink.info("127.0.0.1"); if (info == null) Thread.sleep(200) } }
            val pc = info ?: return fail("PC tidak menjawab /api/info")
            println("PC: $pc")

            val found = PcLink.discover(1500, extraTargets = listOf(InetAddress.getByName("127.0.0.1")))
            println("ditemukan lewat UDP: $found")
            assertTrue("PC harus ditemukan lewat UDP", found.any { it.id == pc.id })

            try {
                PcLink.pair(pc, "111111", "Tes JVM"); fail("PIN salah harus ditolak")
            } catch (e: PcException) {
                assertEquals("PIN salah", e.message)
            }
            val cfg = PcLink.pair(pc, "246810", "Tes JVM")
            assertTrue(cfg.paired)
            assertEquals(48, cfg.token.length)

            PcLink.send(cfg, "JX1000000001", 1)
            PcLink.send(cfg, "JX1000000001", 1) // kiriman ulang: diterima tapi tidak diketik dua kali
            PcLink.send(cfg, "JX1000000002", 2)
            try {
                PcLink.send(cfg.copy(token = "salah"), "JX1000000003", 3); fail("token salah harus ditolak")
            } catch (e: PcException) {
                assertTrue(e.unauthorized)
            }
        } finally {
            proc.destroy()
        }
    }
}
