### Pembaruan v1.1.0 (Optimasi Baterai Zero-Idle-Drain & Fitur Lengkap IDM)
- **Arsitektur Hemat Baterai *Zero-Idle-Drain* (0% CPU & 0 MB Servis Saat Menganggur):**
  - Menghapus perulangan latar tiap 1 detik saat aplikasi menganggur; `DownloadService` otomatis melepas `WakeLock`, menutup notifikasi progres, dan mematikan diri (`stopSelf()`) begitu antrean selesai atau dijeda.
  - Penjadwalan jam mulai/berhenti kini memakai `AlarmManager`, sedangkan tunggu Wi-Fi, tunggu sinyal internet pulih, dan tunggu pengisi daya memakai `JobScheduler` bawaan sistem Android.
  - Pembaruan notifikasi progres hanya dikirim jika teks kecepatan atau persentase benar-benar berubah (bebas spam IPC), serta `WebView` dibekukan (`onPause` + `pauseTimers`) saat tab Browser tidak aktif.
- **Perbaikan Mesin Inti, Integritas Berkas & Kecepatan I/O:**
  - **Perbaikan Multi-Segmen Batch:** Tautan dari menu Batch, Impor `.txt`, dan tambah cepat kini otomatis memindai ukuran server (`probeUrl`) lalu mengaktifkan akselerasi 1 sampai 16 segmen paralel.
  - **Integritas HTTP 206 & Perbarui Link Aman:** Mencegah penimpaan korup bila server mengabaikan `Range` pada segmen lanjutan, memvalidasi kesamaan ukuran berkas pada tautan baru, serta menunggu thread lama selesai sebelum menyambung.
  - **Ekspor *Single-Pass* + SHA-256:** Menggabungkan penyalinan berkas selesai ke `Download/SanepoDM/` sekaligus perhitungan `SHA-256` dalam satu aliran baca (memangkas 50% beban baca flash dan panas perangkat).
  - **Perbaikan HLS Modern (`.m3u8`) & Proteksi Cookie Redirect:** Mendukung nomor urut `#EXT-X-MEDIA-SEQUENCE` sesuai RFC 8216 untuk dekripsi `AES-128`, header inisialisasi fMP4 (`#EXT-X-MAP`), dekripsi *streaming* hemat RAM, pemeriksaan sisa memori (`StatFs`), dan pencegahan kebocoran `Cookie` lintas domain.
- **7 Fitur Baru Setara IDM PC:**
  1. **Dynamic Segment Stealing:** Otomatis membelah dua sisa segmen paling lambat di akhir unduhan ketika koneksi lain sudah selesai.
  2. **Segarkan Link dari Halaman Sumber:** Membuka ulang halaman asal di Browser internal dan langsung menyambungkan tautan unduhan baru ke progres lama secara otomatis.
  3. **Pindai Semua Link Halaman (*Grab All Links*):** Memindai seluruh tautan dokumen, video, musik, arsip, dan APK di halaman web dengan filter kategori dan centang massal.
  4. **Pelindung Baterai & Mode Dicas:** Jeda otomatis saat baterai `< 15%` (lanjut saat dicas) serta opsi khusus mengunduh hanya saat pengisi daya terpasang.
  5. **Auto-Retry Bertahap & Pemulihan Sinyal:** Mencoba ulang otomatis (`3d -> 8d -> 20d`) saat koneksi goyah dan otomatis lanjut begitu internet kembali aktif.
  6. **Pratinjau / Ekstrak `.zip` Bawaan & Pemasang `.apk` Langsung:** Melihat daftar isi dan mengekstrak `.zip` (dilengkapi proteksi *Zip-Slip*) tanpa aplikasi tambahan, serta membuka installer `.apk` lengkap dengan panduan izin.
  7. **Impor & Ekspor Daftar URL (`.txt`):** Mencadangkan atau memuat daftar antrean URL lewat berkas teks standar.
