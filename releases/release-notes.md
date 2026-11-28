### Pembaruan Rilis Perdana v1.0.0 (Sanepo Download Manager)
- **Mesin Unduhan Multi-Segmen Ala IDM PC (1 sampai 16 Koneksi Paralel):**
  - Memecah unduhan besar menggunakan `HTTP Range` ke file segmen paralel di `RandomAccessFile` dan menampilkan setiap segmen aktif di meteran visual per kartu unduhan.
  - Menyimpan titik jeda per segmen di disk sehingga **Jeda & Lanjutkan** tetap utuh meski aplikasi ditutup atau HP restart.
  - Fitur **Perbarui Alamat Unduhan**: tempel link CDN baru saat unduhan gagal kedaluwarsa (`401/403/410`) dan lanjutkan sisa byte tanpa mengulang dari 0%.
- **Browser Internal Tangkap Media & Ekstensi Link (`ACTION_SEND` / `ACTION_VIEW`):**
  - Menangkap file video/audio/arsip (`MP4`, `MKV`, `WEBM`, `M3U8` HLS lengkap dekripsi `AES-128`, `MP3`, `APK`, `ZIP`, `PDF`) otomatis beserta `Cookie` & `Referer` halamannya.
  - Tangkap URL otomatis dari menu Bagikan Android maupun dari Clipboard (opsional).
- **Antrean Batch, Penjadwalan & Pembatas Kecepatan (`KB/s`):**
  - Dukungan daftar multi-URL & pola wildcard `[01..10]`, penjadwalan jam mulai atau jam berhenti otomatis, mode **Hanya Wi-Fi**, pengelompokan otomatis ke `Download/SanepoDM/`, verifikasi keaslian **SHA-256**, tema Siang/Malam, serta pembaruan OTA GitHub otomatis.
