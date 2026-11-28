### Pembaruan v1.3.0 (Audit Bug Mendalam & Fitur Produktivitas IDM)
- **Perbaikan 10 Bug Kritis & Tersembunyi:**
  1. **Perbaikan ProGuard/R8 APK Rilis (`proguard-rules.pro`):** Menyesuaikan aturan `-keep` dari paket lama ke `com.sanepo.download.*` sekaligus melindungi `@JavascriptInterface` (`SanepoSniffer`) agar penyadap video WebView tetap bekerja utuh pada build R8 minifikasi.
  2. **Ketepatan Resume & Auto-Retry HLS (`.m3u8`):** Menyimpan `hlsCompletedChunks` terpisah tanpa menimpa sel visual progres, memotong bersih potongan gagal dengan `channel.truncate`, serta menambah 3x coba ulang otomatis per segmen HLS saat jaringan seluler tersendat.
  3. **Prioritas Aliran Video+Audio & Dekode Entitas URL Sosial:** Mengurutkan stream YouTube bermuxing (video + suara) sebagai pilihan bawaan sebelum trek video terpisah, serta mendekode `\x2F`, `\u0025`, dan `&#x2F;` untuk URL Facebook/Instagram/TikTok.
  4. **Pembaruan Judul SPA Real-Time & Referer Asli di Browser:** Mengambil `og:title` / `document.title` terkini setiap kali video berganti saat menggulir YouTube Shorts, Reels, atau TikTok tanpa *reload* penuh, sambil meneruskan `Referer` aktif.
  5. **Perbaikan Papan Klip Android 10+:** Memindahkan deteksi URL Clipboard ke `onWindowFocusChanged(true)` agar izin akses papan klip sistem Android 10+ terpenuhi konsisten.
  6. **Hapus Berkas MediaStore `content://` & Cek Keberadaan Berkas:** Mendukung penghapusan fisik berkas hasil unduhan Android 10+ lewat `contentResolver.delete`, serta memverifikasi berkas masih ada sebelum memicu aplikasi pembuka eksternal.
  7. **Fallback Probe HTTP Diperluas & Penyatuan `stopWhenQueueDone`:** Menambah fallback `HEAD` untuk respons server `400/405/501`, menyinkronkan waktu henti latar servis idle dengan preferensi pengguna, dan mengembalikan nilai `Desktop/HP` saat inisialisasi Browser.
- **4 Fitur Baru Bermanfaat (Tanpa Membebani Baterai):**
  1. **Cari & Urutkan Daftar Unduhan:** Kotak pencarian cepat berdasarkan nama/ekstensi/URL dan pengurutan (`Terbaru`, `Nama A-Z`, `Terbesar`, `Progres`).
  2. **Mode Browser Desktop (`PC` / `HP`) & Blokir Pop-up Iklan:** Beralih ke User-Agent Desktop untuk membuka opsi kualitas/tautan situs web penuh serta menahan pengalihan pop-up iklan.
  3. **Verifikasi Checksum Ganda (`MD5` + `SHA-256`) & Kontrol Cepat Detail:** Menghitung MD5 dan SHA-256 sekaligus dalam 1 aliran baca, verifikasi otomatis 32/64 hex, tombol **Salin URL** / **Salin SHA-256**, **Prioritaskan Antrean**, dan **Bersihkan Tugas Gagal**.
  4. **Hapus Tugas Beserta Berkas Fisik & Pantau Sisa Penyimpanan:** Pilihan aman hapus riwayat saja atau hapus bersama file asli di `Download/SanepoDM/`, disertai indikator kapasitas ruang kosong di Tab Kategori & Aturan.
