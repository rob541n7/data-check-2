package com.umurpaket.datacheck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.umurpaket.datacheck.AppViewModel
import com.umurpaket.datacheck.data.Importer
import com.umurpaket.datacheck.fmt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Pengaturan sinkron otomatis dari link Google Sheets / Google Drive, termasuk filter DP. */
@Composable
fun SyncCard(vm: AppViewModel) {
    val s = vm.sync
    var link by remember(s.link) { mutableStateOf(s.link) }
    val changed = link.trim() != s.link

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("Sinkron dari Google Sheets / Drive")
            Text(
                "Data diambil otomatis dari link, jadi tidak perlu kirim file Excel tiap hari. " +
                    "Di Google Sheets/Drive: Bagikan → Akses umum → \"Siapa saja yang memiliki link\" (Pelihat).",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.outline,
            )
            OutlinedTextField(
                link, { link = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Link Google Sheets / Drive") },
                placeholder = { Text("https://docs.google.com/spreadsheets/d/…") },
                trailingIcon = {
                    if (link.isNotEmpty()) IconButton(onClick = { link = "" }) { Icon(Icons.Default.Clear, "Hapus link") }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (changed) save(vm, link) }),
            )
            if (changed) {
                Button(onClick = { save(vm, link) }, Modifier.fillMaxWidth()) {
                    Text(if (link.isBlank()) "Matikan sinkron" else "Simpan & ambil data")
                }
            }

            if (s.enabled && !changed) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val status = when {
                            vm.syncing -> "Sedang mengambil data…"
                            s.lastAt == 0L -> "Belum pernah diambil"
                            else -> "Terakhir: " + SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(s.lastAt)) +
                                " • ${fmt(s.lastRows)} paket"
                        }
                        Text(status, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        s.lastError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
                    }
                    if (vm.syncing) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    else TextButton(onClick = { vm.syncNow() }) {
                        Icon(Icons.Default.Refresh, null, Modifier.padding(end = 4.dp))
                        Text("Perbarui")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Perbarui otomatis", fontSize = 14.sp)
                        Text("Saat aplikasi dibuka & tiap 30 menit selama dipakai", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = s.auto, onCheckedChange = { vm.updateSync(s.copy(auto = it)) })
                }
                DpFilter(vm)
            }
        }
    }
}

private fun save(vm: AppViewModel, link: String) {
    val l = link.trim()
    // link baru = filter DP lama tidak berlaku lagi
    vm.updateSync(vm.sync.copy(link = l, dpColumn = "", dpValue = "", lastAt = 0L, lastError = null, lastRows = 0))
    if (l.isNotEmpty()) vm.syncNow()
}

/** Filter DP: pilih kolom DP dari judul kolom file, lalu nilai DP dari isi kolom itu. */
@Composable
private fun DpFilter(vm: AppViewModel) {
    val s = vm.sync
    val rows = vm.remoteRows ?: return
    val g = remember(rows) { Importer.guess(rows) }
    val names = g.columns.names
    val col = Importer.columnIndex(g.columns, s.dpColumn)
    Text("Filter DP (opsional)", fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 4.dp))
    Text(
        "Untuk file gabungan beberapa DP: pilih kolom berisi nama DP, lalu DP untuk HP ini. Pilih \"Semua DP (All)\" untuk memakai semua baris (cukup untuk cek umur paket).",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.outline,
    )
    ColumnPicker("Kolom DP", names, col, allowNone = true, noneLabel = "(tanpa filter)") { i ->
        vm.updateSync(s.copy(dpColumn = if (i >= 0) names[i] else "", dpValue = ""))
    }
    if (col >= 0) {
        val values = remember(rows, col) { Importer.distinctValues(rows, g, col) }
        val labels = values.map { (v, n) -> "$v (${fmt(n)})" }
        val sel = values.indexOfFirst { it.first.equals(s.dpValue, ignoreCase = true) }
        ColumnPicker("DP untuk HP ini", labels, sel, allowNone = true, noneLabel = "Semua DP (All)") { i ->
            vm.updateSync(s.copy(dpValue = if (i >= 0) values[i].first else ""))
        }
        if (values.size > 40) {
            Text(
                "Kolom ini punya ${values.size} nilai berbeda — pastikan memilih kolom nama DP.",
                fontSize = 12.sp, color = Color(0xFFE65100),
            )
        }
    }
}
