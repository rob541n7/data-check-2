# Scan to PC (1.1.0)

Aplikasi Windows pasangan **Data Check 3**: HP men-scan paket, PC/laptop mengetik **No. Resi + Enter**
di jendela yang sedang aktif — seperti scanner barcode Bluetooth, tapi lewat Wi-Fi.

![Scan to PC](../../docs/screenshots/12-aplikasi-pc.png)

## Kebutuhan

- Windows 10 / 11 (memakai .NET Framework 4.8 bawaan Windows — **tidak perlu instal apa pun**).
- HP dan PC terhubung ke **Wi-Fi yang sama** (atau PC terhubung ke hotspot HP).

## Cara pakai

1. Jalankan `dist\ScanToPC.exe`. Bila Windows bertanya izin firewall, centang **Private networks** → **Allow access**.
2. Di HP (Data Check 3): tab **Atur → Scan to PC → Cari PC** → pilih PC → masukkan **PIN 6 angka** yang tampil di PC.
   Cukup sekali; HP diingat walau PC dinyalakan ulang.
3. Di PC, **klik kolom tujuan** (sel Excel, kolom di sistem/web, dll).
4. Scan paket di HP → resi langsung terketik di PC, diikuti **Enter** (bisa diganti **Tab** / tanpa tombol).

Tombol **Tes ketik**: tekan, lalu dalam 3 detik klik Notepad/Excel → teks `TES-12345` diketik untuk memastikan semuanya jalan.
Log di bawah menampilkan setiap resi beserta **nama jendela tujuan** ketikan.

Tampilan 1.1:
- **Riwayat scan** dengan titik warna (hijau = diketik, oranye = tidak diketik/dijeda, merah = gagal), plus tombol
  **Salin semua resi** (urut sesuai scan, siap ditempel ke Excel) dan **Bersihkan**.
- **Sembunyikan ke tray**: saat diminimalkan, Scan to PC pindah ke ikon di samping jam Windows dan tetap menerima scan.
  Klik dua kali ikonnya untuk membuka lagi; klik kanan untuk jeda/keluar.

## Bila HP tidak menemukan PC

- Pastikan jaringan Wi-Fi PC diset **Private** (Settings → Network → Wi-Fi → properti jaringan → *Private network*).
- Jalankan `izinkan-firewall.bat` dengan klik kanan → **Run as administrator** (membuka port TCP 53318 & UDP 53319).
- Beberapa Wi-Fi kantor/publik memblokir komunikasi antar-perangkat (*AP/client isolation*). Coba lewat hotspot HP,
  atau ketik **alamat IP PC** (tampil di jendela Scan to PC) di HP → **Cek**.

## Catatan

- Resi tidak bisa diketik ke aplikasi yang dijalankan **sebagai Administrator** (dibatasi Windows) — jalankan
  Scan to PC sebagai administrator juga bila perlu.
- Bila jendela Scan to PC sendiri yang aktif, resi **tidak** diketik (log menampilkan peringatan).
- **Batalkan terakhir** di HP tidak menghapus teks yang sudah terketik di PC.

## Keamanan

- Hanya HP yang sudah memasukkan **PIN** yang bisa mengirim; salah PIN 5× → dikunci 1 menit.
  **Putuskan semua HP** menghapus semua pasangan; **PIN baru** mengganti PIN.
- Yang diketik hanya karakter biasa (maks. 64), tidak pernah tombol pintasan/kontrol.
- Komunikasi memakai HTTP di jaringan lokal (tanpa enkripsi, seperti LocalSend mode HTTP) — gunakan di jaringan kantor/pribadi,
  bukan Wi-Fi publik.

## Protokol (terinspirasi [LocalSend](https://github.com/localsend/localsend))

| Langkah | Cara |
|---|---|
| Penemuan | HP kirim `{"type":"discover"}` ke UDP multicast `224.0.0.168:53319` (+ broadcast); PC membalas info dirinya. Cadangan: HP memindai subnet `/24` ke `GET /api/info`. |
| Info | `GET http://<pc>:53318/api/info` → `{app:"scantopc", id, name, port}` |
| Pasangkan | `POST /api/pair {pin, device}` → `{token}` |
| Kirim scan | `POST /api/scan {code, seq}` + header `X-Token` → PC mengetik `code` + Enter. `seq` mencegah ketik dobel saat kiriman diulang. |

## Build

`build.bat` — memakai compiler `csc.exe` bawaan Windows (.NET Framework 4.8), hasil di `dist\ScanToPC.exe` (±45 KB).
Pengaturan tersimpan di `%APPDATA%\ScanToPC\config.txt`.
