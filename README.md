# Layar OTG Mirror

Aplikasi Android sederhana (satu APK dengan dua peran) untuk menampilkan layar satu HP di layar HP lainnya menggunakan **H.264 hardware encoding/decoding** (`MediaProjection` + `MediaCodec` + TCP socket) melalui kabel **OTG / USB Tethering** maupun Wi-Fi/Hotspot lokal.

## Fitur Utama
- **Mode Layar Monitor (Penerima):** Tampilan layar penuh (*landscape*), otomatis menjaga rasio gambar, tetap menyala (`FLAG_KEEP_SCREEN_ON`), menampilkan daftar IP lokal (prioritas antarmuka USB Tethering), dan bar status yang bisa disembunyikan dengan mengetuk layar.
- **Mode Pengirim (HP Game):** Berjalan di *foreground service* (aman untuk Android 14+), pilihan resolusi (`540p`/`720p`/`1080p`), FPS (`30`/`60`), dan bitrate (`2`–`8 Mbps`), tombol cepat ke pengaturan tethering USB, dan tombol **Hentikan** langsung dari notifikasi.
- **Adaptif Orientasi:** Jika HP pengirim diputar dari *portrait* ke *landscape* saat masuk game, encoder otomatis membangun ulang ukuran frame dan mengirim konfigurasi baru ke HP monitor.

## Cara Build APK di GitHub (Gratis, Tanpa Android Studio)
1. **Ekstrak** file `LayarOTGMirror.zip` di komputer atau HP.
2. Buat repository baru di **GitHub** (misalnya `layar-otg-mirror`).
3. Upload **seluruh isi folder** `LayarOTGMirror` ke repository tersebut.
   > **Penting:** Pastikan folder tersembunyi **`.github/workflows/build-apk.yml`** ikut ter-upload! Jika upload lewat web UI GitHub melewati folder `.github`, buat file tersebut secara manual lewat tombol **Add file → Create new file** dengan path persis `.github/workflows/build-apk.yml`, lalu salin isinya dari hasil ekstrak.
4. Buka tab **Actions** di repository GitHub kamu.
   - Workflow **Build Android Debug APK** akan berjalan otomatis setiap kali ada *push* ke branch `main`/`master` (atau bisa dijalankan manual lewat tombol **Run workflow**).
5. Tunggu sampai proses selesai (tanda centang hijau, biasanya 2–5 menit).
6. Klik workflow yang berhasil, gulir ke bagian **Artifacts**, lalu unduh **`LayarOTGMirror-debug-apk`**.
7. Ekstrak file zip hasil unduhan untuk mendapatkan **`app-debug.apk`**, lalu install di kedua HP Android (aktifkan izin install dari sumber tidak dikenal jika diminta).

## Cara Pakai Lewat Kabel OTG
1. Hubungkan kedua HP memakai kabel data **USB-C ke USB-C**, atau pasang **adapter OTG** di HP Layar Monitor lalu sambungkan kabel data ke HP Pengirim.
2. Aktifkan **Penambatan USB (USB Tethering)** pada salah satu HP agar kedua HP mendapatkan alamat IP lokal di jaringan USB. (Bisa juga memakai Hotspot/Wi-Fi lokal satu jaringan tanpa kabel.)
3. Buka **Layar OTG Mirror** di HP kedua → pilih **Mode Layar Monitor**. Catat alamat IP yang terlabel **(USB Tethering)**.
4. Buka **Layar OTG Mirror** di HP utama (tempat bermain game) → pilih **Mode Pengirim (HP Game)**.
5. Masukkan alamat IP tersebut (Port default `5000`), pilih kualitas (mulai dari **720p, 30 fps, 4 Mbps**), lalu tekan **Mulai Bagikan Layar**.
6. Izinkan perekaman layar. Tampilan layar HP utama akan langsung muncul di HP kedua!

## Catatan Teknis & Troubleshooting
- **Alamat IP tidak muncul:** Pastikan USB Tethering sudah aktif dan kabel benar-benar mendukung transfer data (bukan kabel cas saja), lalu tekan tombol **Segarkan IP**.
- **Layar game tampil hitam:** Sebagian game atau aplikasi perbankan memasang `FLAG_SECURE` sehingga sistem Android memblokir tangkapan `MediaProjection`.
- **HP cepat panas / baterai cepat habis:** Saat mode OTG aktif, HP Host biasanya ikut mengalirkan daya ke HP satunya. Turunkan resolusi ke **540p** atau **720p** dan pantau suhu perangkat.
- **Kebutuhan Android:** Minimal Android 7.0 (API 24), target Android 14 (API 34). Proyek memakai AGP `8.5.2`, Gradle `8.7`, Kotlin `1.9.24`, dan JDK `17`.
