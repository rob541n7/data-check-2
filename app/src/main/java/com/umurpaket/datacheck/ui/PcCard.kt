package com.umurpaket.datacheck.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.umurpaket.datacheck.AppViewModel
import com.umurpaket.datacheck.R
import com.umurpaket.datacheck.data.PcInfo

/** Scan to PC: hubungkan HP ke aplikasi PC lalu setiap hasil scan diketik di PC (resi + Enter). */
@Composable
fun PcCard(vm: AppViewModel) {
    val pc = vm.pc
    var pairTarget by remember { mutableStateOf<PcInfo?>(null) }
    var manualIp by remember { mutableStateOf("") }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_pc), null, Modifier.padding(end = 8.dp))
                SectionTitle("Scan to PC")
            }
            Text(
                "HP jadi scanner untuk laptop/PC: setiap resi yang discan diketik di PC, diikuti Enter. " +
                    "Jalankan aplikasi Scan to PC di PC; HP & PC harus di Wi-Fi yang sama.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.outline,
            )

            if (pc.paired) {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("Terhubung ke ${pc.name}", fontWeight = FontWeight.Bold, color = Color(0xFF1B5E20))
                        Text("${pc.host}:${pc.port}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF2E7D32))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Kirim hasil scan ke PC", fontSize = 14.sp)
                        Text("Bisa juga lewat tombol PC di layar Scan", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                    }
                    Switch(checked = pc.enabled, onCheckedChange = vm::setPcEnabled)
                }
                Row(horizontalArrangement = gapSmall) {
                    OutlinedButton(onClick = vm::testPc, Modifier.weight(1f)) { Text("Tes kirim") }
                    TextButton(onClick = vm::forgetPc, Modifier.weight(1f)) { Text("Putuskan", color = MaterialTheme.colorScheme.error) }
                }
            } else {
                Button(onClick = vm::searchPc, Modifier.fillMaxWidth(), enabled = !vm.pcSearching) {
                    if (vm.pcSearching) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(8.dp))
                        Text("Mencari PC…")
                    } else Text("Cari PC")
                }
                vm.pcFound.forEach { info ->
                    Row(
                        Modifier.fillMaxWidth().clickable { pairTarget = info }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(painterResource(R.drawable.ic_pc), null, Modifier.padding(end = 10.dp), tint = Color(0xFF1F3A93))
                        Column(Modifier.weight(1f)) {
                            Text(info.name, fontWeight = FontWeight.Bold)
                            Text(info.host, fontSize = 12.sp, color = MaterialTheme.colorScheme.outline)
                        }
                        Text("Hubungkan", color = Color(0xFF1F3A93), fontWeight = FontWeight.SemiBold)
                    }
                    HorizontalDivider()
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        manualIp, { manualIp = it }, Modifier.weight(1f), singleLine = true,
                        label = { Text("Atau alamat IP PC") }, placeholder = { Text("192.168.1.10") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { vm.findPcByIp(manualIp) }),
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = { vm.findPcByIp(manualIp) }, enabled = manualIp.isNotBlank() && !vm.pcSearching) { Text("Cek") }
                }
            }
            vm.pcError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
        }
    }

    pairTarget?.let { target -> PinDialog(vm, target) { pairTarget = null } }
}

@Composable
private fun PinDialog(vm: AppViewModel, target: PcInfo, onClose: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text("Hubungkan ke ${target.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Masukkan PIN 6 angka yang tampil di aplikasi Scan to PC.", fontSize = 14.sp)
                OutlinedTextField(
                    pin, { pin = it.filter(Char::isDigit).take(6) }, singleLine = true,
                    label = { Text("PIN") },
                    textStyle = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                )
                vm.pcError?.let { Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                busy = true
                vm.pairPc(target, pin) { ok -> busy = false; if (ok) onClose() }
            }, enabled = pin.length == 6 && !busy) { Text(if (busy) "Menghubungkan…" else "Hubungkan") }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text("Batal") } },
    )
}
