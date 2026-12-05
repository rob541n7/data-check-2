package com.umurpaket.datacheck

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.umurpaket.datacheck.data.Aging
import com.umurpaket.datacheck.data.Code
import com.umurpaket.datacheck.data.ColumnGuess
import com.umurpaket.datacheck.data.Columns
import com.umurpaket.datacheck.data.CsvReader
import com.umurpaket.datacheck.data.Db
import com.umurpaket.datacheck.data.Importer
import com.umurpaket.datacheck.data.Level
import com.umurpaket.datacheck.data.Meta
import com.umurpaket.datacheck.data.Pkg
import com.umurpaket.datacheck.data.Prefs
import com.umurpaket.datacheck.data.ScanRecord
import com.umurpaket.datacheck.data.ScanResult
import com.umurpaket.datacheck.data.Settings
import com.umurpaket.datacheck.data.RemoteSource
import com.umurpaket.datacheck.data.Source
import com.umurpaket.datacheck.data.SyncConfig
import java.io.File
import com.umurpaket.datacheck.data.XlsxReader
import com.umurpaket.datacheck.data.XlsxWriter
import android.os.Build
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshotFlow
import com.umurpaket.datacheck.data.PcConfig
import com.umurpaket.datacheck.data.PcException
import com.umurpaket.datacheck.data.PcInfo
import com.umurpaket.datacheck.data.PcLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

/** Data sinkron dianggap usang setelah 30 menit: diperbarui otomatis saat aplikasi dibuka / sedang dipakai. */
const val SYNC_INTERVAL_MS = 30 * 60 * 1000L

const val XLSX_MIME ="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

/** File yang sudah dibaca, menunggu konfirmasi pemetaan kolom dari pengguna. */
class PendingImport(val name: String, val rows: List<List<String>>, val guess: ColumnGuess) {
    val dataRows get() = rows.size - if (guess.hasHeader) 1 else 0
    val sample: List<String> get() = rows.getOrNull(if (guess.hasHeader) 1 else 0).orEmpty()
}

/** Status kiriman satu scan ke PC. */
enum class PcSend { SENDING, SENT, FAILED }

data class ScanStats(val total: Int, val scanned: Int, val critScanned: Int, val notFound: Int)

class AppViewModel(private val app: Application) : AndroidViewModel(app) {
    private val db = Db(app)
    /** Semua penulisan DB berurutan agar batal-scan tidak mendahului simpan-scan. */
    private val dbWriter = Dispatchers.IO.limitedParallelism(1)
    private val prefs = Prefs(app)
    private val feedback = Feedback(app)

    var settings by mutableStateOf(prefs.loadSettings()); private set
    var meta by mutableStateOf(prefs.loadMeta()); private set
    private var pkgMap = HashMap<String, Pkg>()

    /** Naik setiap kali data paket berubah, dipakai layar untuk menghitung ulang daftar. */
    var version by mutableIntStateOf(0); private set
    val scans = mutableStateListOf<ScanRecord>()
    var lastResult by mutableStateOf<ScanResult?>(null); private set
    var busy by mutableStateOf<String?>(null); private set
    var message by mutableStateOf<String?>(null); private set
    var pendingImport by mutableStateOf<PendingImport?>(null); private set
    var loaded by mutableStateOf(false); private set

    // ---------- Sinkron Google Sheets / Drive ----------
    var sync by mutableStateOf(prefs.loadSync()); private set
    var syncing by mutableStateOf(false); private set
    /** Isi file terakhir yang diunduh (sebelum filter DP), untuk pilihan kolom & DP tanpa unduh ulang. */
    var remoteRows by mutableStateOf<List<List<String>>?>(null); private set
    private val syncCache get() = File(app.filesDir, "sync_cache.dat")

    private var lastCode = ""
    private var lastCodeAt = 0L
    private var lastAnyAt = 0L
    /** Mode "QR saja": abaikan barcode garis (dipakai bila barcode terlipat/rusak). */
    var qrOnly by mutableStateOf(false)
    private val resiLike = Regex("""^[A-Z]{1,5}\d{8,18}$""")

    val packages: Collection<Pkg> get() = pkgMap.values
    val packageCount get() = pkgMap.size

    private val loadJob = viewModelScope.launch {
        val (p, s) = withContext(Dispatchers.IO) { db.loadPackages() to db.loadScans() }
        pkgMap = p
        scans.addAll(s)
        if (p.isEmpty() && meta.fileName.isNotEmpty()) {
            meta = Meta()
            prefs.saveMeta(meta)
        }
        loaded = true
        version++
        // file sinkron terakhir dibaca ulang dari HP supaya pilihan kolom/DP tersedia tanpa internet
        if (sync.enabled && syncCache.exists()) {
            remoteRows = withContext(Dispatchers.IO) { runCatching { RemoteSource.readCached(syncCache) }.getOrNull() }
        }
    }

    fun aging() = Aging(settings, LocalDate.now().toEpochDay())

    /** Hanya untuk screenshot dokumentasi: isi data contoh langsung ke memori (tidak ditulis ke DB). */
    @VisibleForTesting
    internal fun seedDemo(m: Meta, items: List<Pkg>, history: List<ScanRecord>, result: ScanResult?, pending: PendingImport? = null) {
        meta = m
        pkgMap = HashMap(items.associateBy { it.resi })
        scans.clear()
        scans.addAll(history)
        lastResult = result
        pendingImport = pending
        version++
    }

    /** Hanya untuk screenshot dokumentasi: isi pengaturan sinkron contoh tanpa internet. */
    @VisibleForTesting
    internal fun seedSyncDemo(c: SyncConfig, rows: List<List<String>>?) {
        sync = c
        remoteRows = rows
    }

    /** Hanya untuk screenshot dokumentasi: isi koneksi PC contoh tanpa jaringan. */
    @VisibleForTesting
    internal fun seedPcDemo(c: PcConfig, status: Map<Long, PcSend>, found: List<PcInfo> = emptyList()) {
        pc = c
        pcStatus.clear()
        pcStatus.putAll(status)
        pcFound = found
    }

    /** Menunggu data awal dari DB selesai dimuat (dipakai tes). */
    @VisibleForTesting
    internal suspend fun awaitLoaded() = loadJob.join()

    fun consumeMessage() { message = null }

    // ---------- Scan ----------

    fun onCodes(codes: List<Code>) {
        if (!loaded) return
        val now = System.currentTimeMillis()
        val cands = codes.filter { !qrOnly || it.isQr }
            .flatMap { c -> Importer.resiCandidates(c.raw).map { it to c.isQr } }
        // Label bisa berisi beberapa barcode/QR: utamakan yang ada di data, lalu yang berpola resi.
        val chosen = cands.firstOrNull { pkgMap.containsKey(it.first) } ?: cands.firstOrNull { resiLike.matches(it.first) } ?: return
        val pick = chosen.first
        if (pick == lastCode && now - lastCodeAt < settings.cooldownSec * 1000L) {
            lastCodeAt = now // masih di depan kamera, jangan dihitung ulang
            return
        }
        if (now - lastAnyAt < 600) return
        lastCode = pick
        lastCodeAt = now
        lastAnyAt = now
        process(pick, now, if (chosen.second) Source.QR else Source.BARCODE)
    }

    // ---------- Scan to PC ----------

    var pc by mutableStateOf(prefs.loadPc()); private set
    var pcFound by mutableStateOf<List<PcInfo>>(emptyList()); private set
    var pcSearching by mutableStateOf(false); private set
    var pcError by mutableStateOf<String?>(null); private set
    /** Status kiriman ke PC per scan (kunci = waktu scan). */
    val pcStatus = mutableStateMapOf<Long, PcSend>()
    private val pcQueue = Channel<Pair<Long, String>>(Channel.UNLIMITED)

    // satu pengirim berurutan, supaya urutan resi di PC sama dengan urutan scan
    private val pcSender = viewModelScope.launch(Dispatchers.IO) {
        for ((ts, code) in pcQueue) sendToPc(ts, code)
    }

    private val deviceName get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private suspend fun ui(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

    private suspend fun sendToPc(ts: Long, code: String) {
        var cfg = withContext(Dispatchers.Main) { pc }
        if (!cfg.paired) {
            ui { pcStatus[ts] = PcSend.FAILED }
            return
        }
        val seq = withContext(Dispatchers.Main) {
            pc = pc.copy(seq = pc.seq + 1)
            prefs.savePc(pc)
            pc.seq
        }
        var error: String? = null
        for (attempt in 0 until 3) {
            try {
                PcLink.send(cfg, code, seq)
                ui {
                    pcStatus[ts] = PcSend.SENT
                    pcError = null
                }
                return
            } catch (e: PcException) {
                error = e.message // ditolak PC (dijeda / perlu PIN lagi): tidak dicoba ulang
                break
            } catch (e: Exception) {
                error = "PC ${cfg.name} tidak terjangkau. Pastikan Scan to PC terbuka & satu Wi-Fi."
                if (attempt == 0) {
                    // alamat IP PC bisa berubah (DHCP): cari ulang PC yang sama lewat id-nya
                    val again = runCatching { PcLink.discover(1500).firstOrNull { it.id == cfg.id } }.getOrNull()
                    if (again != null && (again.host != cfg.host || again.port != cfg.port)) {
                        cfg = cfg.copy(host = again.host, port = again.port)
                        val newCfg = cfg
                        ui {
                            pc = pc.copy(host = newCfg.host, port = newCfg.port)
                            prefs.savePc(pc)
                        }
                    }
                } else {
                    delay(700)
                }
            }
        }
        ui {
            pcStatus[ts] = PcSend.FAILED
            pcError = error
        }
    }

    /** Cari aplikasi Scan to PC di jaringan Wi-Fi yang sama. */
    fun searchPc() {
        if (pcSearching) return
        pcSearching = true
        pcError = null
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { PcLink.find() }.getOrDefault(emptyList()) }
            pcFound = found
            if (found.isEmpty()) {
                pcError = "PC tidak ditemukan. Pastikan aplikasi Scan to PC terbuka dan HP & PC di Wi-Fi yang sama, atau masukkan alamat IP PC."
            }
            pcSearching = false
        }
    }

    /** Cek PC lewat alamat IP yang diketik (bila penemuan otomatis diblokir jaringan). */
    fun findPcByIp(ip: String) {
        val host = ip.trim().substringBefore(':')
        if (host.isEmpty() || pcSearching) return
        pcSearching = true
        pcError = null
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) { PcLink.info(host) }
            if (info != null) pcFound = listOf(info)
            else pcError = "Tidak ada Scan to PC di $host:${PcLink.HTTP_PORT}"
            pcSearching = false
        }
    }

    fun pairPc(info: PcInfo, pin: String, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            try {
                val cfg = withContext(Dispatchers.IO) { PcLink.pair(info, pin, deviceName) }
                pc = cfg
                prefs.savePc(cfg)
                pcError = null
                pcFound = emptyList()
                message = "Terhubung ke ${cfg.name}"
                onDone(true)
            } catch (e: Exception) {
                pcError = e.message ?: "Gagal memasangkan"
                onDone(false)
            }
        }
    }

    fun setPcEnabled(on: Boolean) {
        pc = pc.copy(enabled = on)
        prefs.savePc(pc)
    }

    fun forgetPc() {
        pc = PcConfig()
        prefs.savePc(pc)
        pcStatus.clear()
        pcError = null
    }

    /** Kirim teks uji ke PC (tidak dicatat sebagai scan). */
    fun testPc() {
        val ts = -System.currentTimeMillis()
        pcStatus[ts] = PcSend.SENDING
        pcQueue.trySend(ts to "TES-12345")
        viewModelScope.launch {
            snapshotFlow { pcStatus[ts] }.first { it != PcSend.SENDING }
            message = if (pcStatus[ts] == PcSend.SENT) "Tes terkirim: \"TES-12345\" diketik di PC" else "Tes gagal: ${pcError ?: "-"}"
            pcStatus.remove(ts)
        }
    }

    fun checkManual(text: String) {
        val resi = Importer.normalizeResi(text)
        if (resi.isEmpty() || !loaded) return
        process(resi, System.currentTimeMillis(), Source.MANUAL)
    }

    private fun process(resi: String, now: Long, source: Source) {
        val a = aging()
        val p = pkgMap[resi]
        val age = p?.let(a::age)
        // tanpa data sama sekali (mis. hanya dipakai sebagai scanner ke PC): netral, bukan "tidak ada di data"
        val level = if (p == null) (if (pkgMap.isEmpty()) Level.UNKNOWN else Level.NOT_FOUND) else a.level(age)
        val dup = if (p != null) p.scanCount > 0 else scans.any { it.resi == resi }
        val prevAt = p?.scannedAt ?: scans.firstOrNull { it.resi == resi }?.ts
        val rec = ScanRecord(0, resi, now, p != null, age, level, dup, source)
        val updated = p?.copy(scannedAt = p.scannedAt ?: now, scanCount = p.scanCount + 1)
        if (updated != null) pkgMap[resi] = updated
        scans.add(0, rec)
        lastResult = ScanResult(rec, p, prevAt)
        version++
        feedback.play(level, dup, settings)
        if (pc.paired && pc.enabled) {
            pcStatus[now] = PcSend.SENDING
            pcQueue.trySend(now to resi)
        }
        viewModelScope.launch(dbWriter) {
            db.insertScan(rec)
            if (updated != null) db.markScanned(resi, updated.scannedAt, updated.scanCount)
        }
    }

    /** Batalkan scan terakhir (mis. salah scan). */
    fun undoLast() {
        val rec = scans.firstOrNull() ?: return
        scans.removeAt(0)
        val p = pkgMap[rec.resi]
        val updated = p?.let {
            val n = (it.scanCount - 1).coerceAtLeast(0)
            it.copy(scanCount = n, scannedAt = if (n == 0) null else it.scannedAt)
        }
        if (updated != null) pkgMap[rec.resi] = updated
        if (lastResult?.rec === rec) lastResult = null
        lastCode = ""
        version++
        viewModelScope.launch(dbWriter) {
            db.deleteScan(rec.resi, rec.ts)
            if (updated != null) db.markScanned(rec.resi, updated.scannedAt, updated.scanCount)
        }
        message = "Scan ${rec.resi} dibatalkan"
    }

    fun scanStats(): ScanStats {
        val a = aging()
        var scanned = 0
        var crit = 0
        for (p in pkgMap.values) if (p.scanCount > 0) {
            scanned++
            if (a.level(p) == Level.CRIT) crit++
        }
        val notFound = scans.asSequence().filter { !it.found }.map { it.resi }.distinct().count()
        return ScanStats(pkgMap.size, scanned, crit, notFound)
    }

    fun resetSession() {
        viewModelScope.launch {
            withContext(dbWriter) { db.clearScans() }
            for ((k, v) in pkgMap) if (v.scanCount > 0) pkgMap[k] = v.copy(scannedAt = null, scanCount = 0)
            scans.clear()
            lastResult = null
            lastCode = ""
            version++
            message = "Sesi scan baru dimulai"
        }
    }

    fun clearAll() {
        viewModelScope.launch {
            withContext(dbWriter) { db.clearAll() }
            pkgMap = HashMap()
            scans.clear()
            lastResult = null
            meta = Meta()
            prefs.saveMeta(meta)
            version++
            message = "Semua data dihapus"
        }
    }

    // ---------- Pengaturan ----------

    fun updateSettings(s: Settings) {
        settings = s
        prefs.saveSettings(s)
    }

    fun testSound(level: Level, dup: Boolean = false) = feedback.play(level, dup, settings.copy(sound = true, vibrate = true))

    // ---------- Import / Export ----------

    /** Langkah 1: baca file, tebak kolom, lalu tampilkan dialog pemetaan kolom. */
    fun requestImport(uri: Uri) {
        viewModelScope.launch {
            loadJob.join() // jangan timpa data lama sebelum selesai dimuat
            busy = "Membaca file…"
            try {
                val name = fileName(uri)
                val rows = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)!!.use {
                        if (name.endsWith(".csv", true) || name.endsWith(".txt", true)) CsvReader.read(it) else XlsxReader.read(it)
                    }
                }
                require(rows.isNotEmpty()) { "File kosong" }
                pendingImport = PendingImport(name, rows, Importer.guess(rows))
            } catch (e: Throwable) {
                message = if (e is OutOfMemoryError) "File terlalu besar untuk memori HP ini" else "Gagal membaca file: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = null
            }
        }
    }

    fun cancelImport() { pendingImport = null }

    /** Langkah 2: import dengan pemetaan kolom yang dipilih pengguna. */
    fun confirmImport(pi: PendingImport, cols: Columns, merge: Boolean) {
        pendingImport = null
        viewModelScope.launch {
            busy = "Mengimport ${fmt(pi.dataRows)} baris…"
            try {
                val doMerge = merge && pkgMap.isNotEmpty()
                val existing = if (doMerge) HashMap(pkgMap) else HashMap()
                val oldCols = meta.columns
                val (res, merged, finalCols) = withContext(dbWriter) {
                    val res = Importer.parse(pi.rows, cols, pi.guess.hasHeader, LocalDate.now())
                    require(res.items.isNotEmpty()) { "Tidak ada No. Resi yang terbaca di kolom \"${cols.name(cols.resi)}\"" }
                    var finalCols = cols
                    if (doMerge) {
                        val (union, mapOld, mapNew) = Importer.mergeColumns(oldCols, cols)
                        finalCols = union
                        for ((k, v) in existing) existing[k] = v.copy(values = mapOld(v.values))
                        for (p in res.items) {
                            val old = existing[p.resi]
                            val np = p.copy(values = mapNew(p.values))
                            existing[p.resi] = if (old != null) np.copy(scannedAt = old.scannedAt, scanCount = old.scanCount) else np
                        }
                    } else {
                        for (p in res.items) existing[p.resi] = p
                    }
                    db.writePackages(existing.values, clearScans = !doMerge)
                    Triple(res, existing, finalCols)
                }
                pkgMap = merged
                if (!doMerge) {
                    scans.clear()
                    lastResult = null
                }
                meta = Meta(pi.name, System.currentTimeMillis(), finalCols)
                prefs.saveMeta(meta)
                version++
                message = buildString {
                    append("Import selesai: ${fmt(res.items.size)} paket")
                    if (doMerge) append(" digabung (total ${fmt(merged.size)})")
                    if (res.dupInFile > 0) append(", ${fmt(res.dupInFile)} resi dobel")
                    if (res.badDates > 0) append(", ${fmt(res.badDates)} umur tak terbaca")
                }
            } catch (e: Throwable) {
                message = "Gagal import: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = null
            }
        }
    }

    /** Simpan link / filter DP / auto. Bila filter DP berubah, data diterapkan ulang dari file terakhir (tanpa internet). */
    fun updateSync(c: SyncConfig) {
        val old = sync
        sync = c
        prefs.saveSync(c)
        val rows = remoteRows
        if (rows != null && c.link == old.link && (c.dpColumn != old.dpColumn || c.dpValue != old.dpValue)) {
            viewModelScope.launch { applyRemote(rows, manual = true) }
        }
    }

    /** Dipanggil saat aplikasi dibuka / berkala: perbarui bila data sudah lebih dari 30 menit. */
    fun autoSyncIfStale() {
        if (!loaded || !sync.enabled || !sync.auto || syncing) return
        if (System.currentTimeMillis() - sync.lastAt > SYNC_INTERVAL_MS) syncNow(manual = false)
    }

    fun syncNow(manual: Boolean = true) {
        if (syncing || !sync.enabled) return
        viewModelScope.launch {
            loadJob.join()
            syncing = true
            if (manual) busy = "Mengambil data terbaru…"
            try {
                val url = RemoteSource.downloadUrl(sync.link)
                    ?: throw IllegalArgumentException("Link tidak dikenali. Tempel link Google Sheets atau Google Drive.")
                val tmp = File(app.cacheDir, "sync_download.tmp")
                val (rows, name) = withContext(Dispatchers.IO) {
                    val d = RemoteSource.download(url, tmp)
                    val rows = RemoteSource.readRows(d)
                    require(rows.isNotEmpty()) { "File kosong" }
                    tmp.copyTo(syncCache, overwrite = true)
                    rows to d.name
                }
                remoteRows = rows
                // kolom DP terdeteksi otomatis; nilai DP tetap kosong = "Semua DP (All)"
                if (sync.dpColumn.isBlank()) {
                    Importer.guessDpColumn(Importer.guess(rows).columns)?.let {
                        sync = sync.copy(dpColumn = it, dpValue = "")
                        prefs.saveSync(sync)
                    }
                }
                val source =name?.substringBeforeLast('.')?.ifBlank { null }
                    ?: if (RemoteSource.isGoogleSheet(sync.link)) "Google Sheets" else "Google Drive"
                applyRemote(rows, manual, source)
            } catch (e: Throwable) {
                val msg = if (e is OutOfMemoryError) "File terlalu besar untuk memori HP ini"
                else if (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException) "Tidak ada koneksi internet"
                else e.message ?: e.javaClass.simpleName
                sync = sync.copy(lastError = msg)
                prefs.saveSync(sync)
                if (manual) message = "Gagal memperbarui: $msg"
            } finally {
                syncing = false
                if (manual) busy = null
            }
        }
    }

    /**
     * Terapkan isi file sinkron: saring DP, ganti data paket, pertahankan status "sudah discan"
     * untuk resi yang sama yang discan HARI INI (scan hari sebelumnya dianggap sesi lama).
     */
    private suspend fun applyRemote(rows: List<List<String>>, manual: Boolean, source: String = sync.sourceName) {
        try {
            val cfg = sync
            val today = LocalDate.now()
            val startOfDay = today.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val old = HashMap(pkgMap)
            val (res, map, cols) = withContext(dbWriter) {
                val g = Importer.guess(rows)
                val filtered = Importer.filterRows(rows, g, cfg.dpColumn, cfg.dpValue)
                val res = Importer.parse(filtered, g.columns, g.hasHeader, today)
                require(res.items.isNotEmpty()) {
                    if (cfg.dpValue.isNotBlank()) "Tidak ada paket untuk DP \"${cfg.dpValue}\"" else "Tidak ada No. Resi yang terbaca"
                }
                val map = HashMap<String, Pkg>(res.items.size * 2)
                for (p in res.items) {
                    val o = old[p.resi]
                    map[p.resi] = if (o?.scannedAt != null && o.scannedAt >= startOfDay) p.copy(scannedAt = o.scannedAt, scanCount = o.scanCount) else p
                }
                db.writePackages(map.values, clearScans = false)
                Triple(res, map, g.columns)
            }
            pkgMap = map
            val label = source + if (cfg.dpValue.isNotBlank()) " • DP ${cfg.dpValue}" else ""
            meta = Meta(label, System.currentTimeMillis(), cols)
            prefs.saveMeta(meta)
            sync = sync.copy(lastAt = System.currentTimeMillis(), lastError = null, lastRows = res.items.size, sourceName = source)
            prefs.saveSync(sync)
            version++
            if (manual) message = "Data diperbarui: ${fmt(res.items.size)} paket"
        } catch (e: Throwable) {
            val msg = e.message ?: e.javaClass.simpleName
            sync = sync.copy(lastError = msg)
            prefs.saveSync(sync)
            if (manual) message = "Gagal memperbarui: $msg"
        }
    }

    fun suggestedExportName(): String =
        "Hasil Scan Umur " + SimpleDateFormat("dd-MM-yyyy HHmm", Locale.US).format(Date()) + ".xlsx"

    fun export(uri: Uri) {
        viewModelScope.launch {
            busy = "Membuat file Excel…"
            try {
                val pk = pkgMap.values.toList()
                val sc = scans.toList()
                val a = aging()
                val s = settings
                val m = meta
                withContext(Dispatchers.IO) {
                    val sheets = buildReport(pk, sc, a, s, m)
                    app.contentResolver.openOutputStream(uri)!!.use { XlsxWriter.write(it, sheets) }
                }
                message = "File Excel tersimpan"
            } catch (e: Throwable) {
                message = "Gagal export: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = null
            }
        }
    }

    private fun buildReport(pk: List<Pkg>, sc: List<ScanRecord>, a: Aging, s: Settings, m: Meta): List<XlsxWriter.Sheet> {
        val dt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US)
        val cols = m.columns
        val others = cols.others
        val otherNames = others.map { cols.name(it) }
        val byResi = pk.associateBy { it.resi }
        val sorted = pk.sortedWith(compareByDescending<Pkg> { a.age(it) ?: -1 }.thenBy { it.resi })
        val levels = pk.groupingBy { a.level(it) }.eachCount()
        val scanned = pk.count { it.scanCount > 0 }
        val notFound = sc.filter { !it.found }.map { it.resi }.distinct().size
        fun otherValues(p: Pkg?): List<Any?> = others.map { i -> p?.values?.getOrNull(i)?.ifBlank { null } }
        val wOthers = others.map { 16 }

        val summary = listOf(
            listOf("Keterangan", "Nilai"),
            listOf("File data", m.fileName.ifBlank { "-" }),
            listOf("Tanggal laporan", dt.format(Date())),
            listOf("Total paket di data", pk.size),
            listOf("Sudah discan", scanned),
            listOf("Belum discan", pk.size - scanned),
            listOf("Scan tidak ada di data", notFound),
            listOf("Total aktivitas scan", sc.size),
            listOf("Aman (< H+${s.warnDays})", levels[Level.OK] ?: 0),
            listOf("Perhatian (H+${s.warnDays} s/d H+${s.critDays - 1})", levels[Level.WARN] ?: 0),
            listOf("Kritis (≥ H+${s.critDays})", levels[Level.CRIT] ?: 0),
            listOf("Umur tidak diketahui", levels[Level.UNKNOWN] ?: 0),
            listOf("Kolom No. Resi", cols.name(cols.resi)),
            listOf("Kolom dasar umur", cols.age.joinToString(", ") { cols.name(it) }.ifBlank { "-" }),
        )
        val scanRows = ArrayList<List<Any?>>()
        scanRows.add(listOf("No", "Waktu Scan", cols.name(cols.resi), "Status Umur", "Umur (hari)") + otherNames + listOf("Sumber", "Keterangan"))
        sc.asReversed().forEachIndexed { i, r ->
            val p = byResi[r.resi]
            scanRows.add(
                listOf<Any?>(i + 1, dt.format(Date(r.ts)), r.resi, r.level.label, r.age) + otherValues(p) +
                    listOf(r.source.label, if (r.dup) "Scan ulang" else null),
            )
        }
        val missing = ArrayList<List<Any?>>()
        missing.add(listOf("No", cols.name(cols.resi), "Umur (hari)", "Status Umur") + otherNames)
        sorted.filter { it.scanCount == 0 }.forEachIndexed { i, p ->
            val age = a.age(p)
            missing.add(listOf<Any?>(i + 1, p.resi, age, a.level(age).label) + otherValues(p))
        }
        val all = ArrayList<List<Any?>>()
        all.add(cols.names + listOf("Umur (hari)", "Status Umur", "Sudah Discan", "Waktu Scan Pertama"))
        for (p in sorted) {
            val age = a.age(p)
            all.add(
                cols.names.indices.map { i -> if (i == cols.resi) p.resi else p.values.getOrNull(i)?.ifBlank { null } } +
                    listOf(age, a.level(age).label, if (p.scanCount > 0) "Ya" else "Tidak", p.scannedAt?.let { dt.format(Date(it)) }),
            )
        }
        return listOf(
            XlsxWriter.Sheet("Ringkasan", summary, listOf(36, 28)),
            XlsxWriter.Sheet("Hasil Scan", scanRows, listOf(6, 20, 18, 18, 11) + wOthers + listOf(10, 12)),
            XlsxWriter.Sheet("Belum Discan", missing, listOf(6, 18, 11, 18) + wOthers),
            XlsxWriter.Sheet("Semua Data", all, cols.names.map { 16 } + listOf(11, 18, 13, 20)),
        )
    }

    private fun fileName(uri: Uri): String {
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "data.xlsx"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "data.xlsx"
    }

    override fun onCleared() {
        feedback.release()
        db.close()
    }
}

private val idLocale: Locale = Locale.forLanguageTag("id-ID")
fun fmt(n: Int): String = String.format(idLocale, "%,d", n)
