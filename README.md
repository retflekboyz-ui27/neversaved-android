# Neversaved Android

Aplikasi Android untuk **Neversaved** — cloud drive pribadi yang menyimpan file di channel Telegram privat milikmu, dengan enkripsi AES-256 untuk metadata dan isi file.

APK dibangun **otomatis di GitHub Actions** setiap kali ada push ke `main` (atau jalankan manual lewat tab **Actions → Build Android Release APK → Run workflow**). Hasil build bisa diunduh dari:

1. **Releases** repo ini (file `Neversaved-1.0.<nomor build>.apk`), atau
2. **Actions → Build Android Release APK → artifact `neversaved-android-release-apk`**.

> APK yang dihasilkan adalah **release build bertanda tangan** (bukan debug), ditandatangani dengan kunci rilis tetap dan `versionCode` yang selalu naik (`github.run_number`). 
> - **Update tanpa uninstall:** pasang APK versi baru langsung di atas versi lama; data, login, dan kunci drive tetap tersimpan.
> - **Pertama kali pindah dari APK debug lama (build 1–2):** uninstall APK debug sekali karena kunci tanda tangannya berbeda, lalu pasang APK release. Setelah itu update berikutnya tidak perlu uninstall lagi.
> - Saat pertama memasang APK dari luar Play Store, izinkan "Install unknown apps" / sumber tidak dikenal; Play Protect mungkin menampilkan pemindaian standar.

## Tanda tangan rilis

Workflow menandatangani APK memakai keystore rilis yang disimpan di **GitHub Actions Secrets** repo ini:

- `ANDROID_KEYSTORE_BASE64` — file keystore PKCS12 (RSA 4096, alias `neversaved`, berlaku ~27 tahun), base64.
- `ANDROID_KEYSTORE_PASSWORD` dan `ANDROID_KEY_PASSWORD` — kata sandi keystore/kunci.
- `ANDROID_KEY_ALIAS` — `neversaved`.

Salinan cadangan keystore + kata sandinya disimpan **di luar repo** (folder privat di perangkat pemilik). Jangan pernah meng-commit keystore/kata sandi ke repo publik. Jika keystore hilang, update berikutnya tidak akan bisa dipasang di atas APK yang sudah terpasang (harus uninstall). Workflow memverifikasi tanda tangan dengan `apksigner` dan memastikan APK tidak `debuggable` sebelum diunggah. Build lokal `./gradlew assembleRelease` tanpa environment variable `ANDROID_KEYSTORE_*` akan menghasilkan APK unsigned.

## Fitur aplikasi

- **Cloud drive di Telegram** — buat drive sebagai channel privat, unggah/unduh file, folder, file besar (>200 MB) dipecah otomatis dan digabung lagi saat diunduh.
- **Enkripsi (Tahap 4)**
  - Kunci utama acak 256-bit per drive.
  - Metadata (nama drive, folder, nama file, MIME, status) dienkripsi **AES-256-GCM**.
  - Isi file dienkripsi **AES-256-CTR** per potongan (counter acak 16 byte per part) sehingga streaming video/audio dan Range request tetap jalan tanpa mengunduh seluruh file.
  - Kunci utama dibungkus dengan kata sandi enkripsi dan **kode pemulihan** (`NS-XXXX-...`) memakai PBKDF2-SHA256. Kode pemulihan bisa dibuat ulang dari Pengaturan → Keamanan.
  - Drive lama (dibuat sebelum Tahap 4) tetap bisa dibaca tanpa enkripsi.
- **Tempat sampah, arsip, dan riwayat versi (Tahap 5)**
  - Pindah file ke sampah → pulihkan → hapus permanen.
  - Arsipkan/keluarkan dari arsip lewat filter di halaman File.
  - Unggah versi baru file; semua versi lama bisa diunduh dari detail file.
- **Fitur**
  - **Tidak minta sandi tiap buka APK** — sesi login dan kunci drive disimpan terenkripsi di Android Keystore; baru minta sandi lagi jika kamu menekan **Kunci** atau **Keluar akun** (atau setelah uninstall).
  - **Galeri & streaming** — swipe foto/video, streaming video/audio langsung tanpa mengunduh seluruh file, thumbnail gambar/video (video memakai `MediaMetadataRetriever` native), dan tap area tengah untuk menyembunyikan/menampilkan bilah atas & bawah.
  - **Pemutar media native Android** — video dan audio diputar oleh `MediaPlayer` + `TextureView` + `BridgeMediaDataSource` (membaca potongan byte terenkripsi dari stream Telegram), **bukan** elemen `<video>` WebView. Kontrol native: putar/jeda, seek bar, posisi/waktu, tombol kembali, tap untuk sembunyikan kontrol, auto-hide, lanjut posisi terakhir, dan autoplay ke item berikutnya. Tetap berada di atas WebView sehingga halaman web tetap hidup.
  - **Privasi native (Pengaturan → Keamanan → Privasi)** — tiga opsi yang benar-benar berfungsi di APK: **Kunci aplikasi** (verifikasi PIN/pola/sidik jari/kunci layar perangkat lewat `KeyguardManager` saat membuka aplikasi dan saat kembali dari latar belakang; batal = aplikasi ditutup), **Blokir tangkapan layar** (`WindowManager.LayoutParams.FLAG_SECURE`, tersimpan permanen), dan **Enkripsi thumbnail** (cache thumbnail permanen di `files/ns_thumbs`, dienkripsi AES-256-GCM dengan kunci Android Keystore; mematikan opsi langsung menghapus cache).
  - **Seleksi file** — tombol **Pilih** di halaman File mengaktifkan mode seleksi: tap kartu/baris untuk memilih satu per satu, **Pilih semua** untuk memilih seluruh file di folder/filter aktif, lalu aksi massal (Unduh, Arsipkan, Pindah ke sampah, Pulihkan, atau Hapus permanen). Back Android membatalkan mode seleksi lebih dulu.
  - **Navigasi kembali** — gesture/tombol Back Android kembali ke tab/halaman sebelumnya (menutup galeri, detail, dialog, atau subhalaman Pengaturan lebih dulu) dan hanya keluar aplikasi dari halaman awal.
  - **Lainnya** — berbagi, jeda/lanjutkan transfer, pengaturan (tema, grid, batas ukuran file, retry, transfer paralel), ikon launcher & splash dari logo kaca Neversaved.

## Cara kerja APK

Repo ini adalah *shell* Android (Capacitor 6). Workflow GitHub Actions:

1. Mengambil source web dari repo publik [`retflekboyz-ui27/neversaved`](https://github.com/retflekboyz-ui27/neversaved).
2. Menjalankan `npm run build:android` (Next.js static export ke `.next-export`).
3. Menyalin hasil export ke `www/`.
4. `npx cap sync android` lalu `./gradlew assembleRelease` (ditandatangani keystore rilis dari Secrets).

Aplikasi memuat web app dari aset lokal (`https://localhost` lewat Capacitor), jadi tidak bergantung pada server Vercel saat dibuka.

## Sesi tetap masuk (tidak minta sandi tiap buka APK)

- Sesi login Telegram dan kunci enkripsi drive disimpan di penyimpanan aman perangkat:
  `SharedPreferences` (`neversaved_secure`) yang dienkripsi **AES-256-GCM** dengan kunci
  **Android Keystore** (kunci tidak bisa diekspor, tersimpan di perangkat).
- Saat APK dibuka ulang, web app membaca sesi + kunci drive lewat bridge `NeversavedNative`
  (`secureGet`) sehingga langsung masuk ke drive tanpa diminta kata sandi perangkat maupun
  kata sandi enkripsi drive.
- Sesi/kunci baru dihapus jika pengguna menekan **Kunci** di Pengaturan → Keamanan (drive harus
  dibuka lagi dengan kata sandi enkripsi/kode pemulihan), memilih **Keluar akun** /
  **Keluar dan hapus data perangkat**, atau saat aplikasi di-uninstall.
- Jika kunci Keystore tidak bisa dipakai (misal data dipulihkan ke perangkat lain), aplikasi
  otomatis kembali meminta kata sandi seperti biasa.

### Bridge unduhan & streaming native

`android/app/src/main/java/com/nevercry/neversaved/MainActivity.java` menambahkan
`JavascriptInterface` bernama `NeversavedNative`. Saat web memanggil `saveBlob()`, file dikirim
per 512 KB (base64) dan ditulis ke:

- `Download/Neversaved/<nama file>` (Android 10+ lewat MediaStore), atau
- folder Downloads publik / folder aplikasi di Android lama.

Toast konfirmasi lokasi penyimpanan akan muncul setelah unduhan selesai.

Untuk streaming video/audio, ada dua jalur native di `MainActivity`:

1. **Pemutar native (utama)** — `playMedia(token, size, mime, name, startAtSec)` membuat
   `BridgeMediaDataSource` (turunan `MediaDataSource` API 23+) yang membuka `JsStreamSession`
   untuk setiap posisi/seek. `JsStreamSession` meminta potongan byte dari halaman web lewat
   `__nsNativeStreamStart / __nsNativeStreamPull / __nsNativeStreamCancel` dan menerima data lewat
   `NeversavedNative.streamWrite / streamEnd / streamFail`. `NativePlayerOverlay` memutar file dengan
   `MediaPlayer` + `TextureView` di atas WebView, dengan kontrol dan event kembali ke JS
   (`window.__nsNativePlayerEvent`). Tidak memakai `<video>` WebView.
2. **Fallback WebView** — `MainActivity` tetap bisa mencegat request `https://localhost/__ns_stream/...`
   lewat `WebViewClient` (termasuk `Range` request) dan menyajikan `JsStreamSession` sebagai
   `WebResourceResponse` untuk browser/fallback web.

`MediaPlayer` dijalankan di `HandlerThread` khusus (`ns-native-player`) agar pembacaan awal data source (yang bisa sinkron saat `setDataSource`) tidak memblokir UI thread WebView yang menjalankan jembatan JS. `BridgeMediaDataSource.readAt` mengembalikan data begitu potongan pertama tersedia (tidak menunggu seluruh permintaan), dan `NativePlayerOverlay` hanya menampilkan satu tombol putar/jeda setelah media siap.

Thumbnail video di APK dibuat oleh `requestVideoThumb(token, size, name)` di thread terpisah memakai
`MediaMetadataRetriever.setDataSource(MediaDataSource)` + `getFrameAtTime`, lalu hasil JPEG base64
dikirim balik ke JS lewat `window.__nsThumbEvent`. Bila opsi Enkripsi thumbnail aktif, JS menyimpan
thumbnail ke cache native (`thumbCacheSet/Get/Remove/Clear`); file cache di `files/ns_thumbs`
dienkripsi AES-256-GCM dengan kunci Android Keystore alias `neversaved_thumb_key_v1`.

Gesture Back Android ditangani `onBackPressed`: bila pemutar native terbuka, pemutar ditutup lebih
dulu; selain itu diteruskan ke handler riwayat navigasi web (`__nsHandleBack`) sebelum keluar aplikasi.

### Catatan cakupan

APK ini adalah **shell Capacitor (WebView)** dengan modul native untuk unduhan, streaming/pemutar
media, thumbnail, privasi (kunci aplikasi, FLAG_SECURE, cache thumbnail terenkripsi), secure store,
dan navigasi Back. Seluruh UI dan klien Telegram (GramJS) masih berjalan sebagai web app di dalam
WebView; ini belum merupakan aplikasi Android native penuh yang menulis ulang UI dan klien Telegram
ke Java/Kotlin. Fitur enkripsi drive (Tahap 4) hanya berlaku untuk drive baru yang dibuat terenkripsi;
drive lama format NSV1 tetap tidak terenkripsi sampai dibuat drive baru.

## Ikon & splash

Ikon launcher adaptif, PNG legacy per densitas, dan splash screen hitam dengan logo kaca
Neversaved dibuat dari gambar asli `tools/icon-source.jpg` oleh:

```sh
npm install
node tools/gen_assets.mjs
```

Skrip memotong kotak kaca dari latar hitam, memberi topeng rounded-rect transparan, lalu
menulis ulang seluruh `android/app/src/main/res/mipmap-*`, `drawable*/splash.png`, dan
resource adaptive icon (`mipmap-anydpi-v26/` + `values/ic_launcher_background.xml`).
Ikon web (`icon-192.png`, `icon-512.png`, `apple-icon.png`) dibuat dengan
`node tools/gen_assets.mjs ../neversaved/public`.

## Development lokal (opsional)

Butuh Node 20+, JDK 17, dan Android SDK (platform 34). Di Termux murni (tanpa Android SDK) build APK tidak bisa dilakukan lokal — gunakan GitHub Actions.

```sh
# 1. Siapkan aset web
git clone https://github.com/retflekboyz-ui27/neversaved.git web-src
cd web-src && npm install && npm run build:android && cd ..
rm -rf www && mkdir www && cp -R web-src/.next-export/. www/

# 2. Sinkronkan & build (debug lokal; CI memakai assembleRelease + signing)
npm ci
npx cap sync android
cd android && ./gradlew assembleDebug
```

## Struktur repo

```
.github/workflows/android.yml   CI: build web + APK release bertanda tangan, upload artifact & release
android/                        Proyek Android (Capacitor 6, Gradle 8.2.1, AGP 8.2.1)
capacitor.config.ts             appId com.nevercry.neversaved, webDir www
www/                            Aset web (diisi saat build CI)
tools/gen_assets.mjs            Generator ikon launcher & splash (dari tools/icon-source.jpg)
```

## Keamanan & catatan

- Sesi login dan kunci drive disimpan terenkripsi AES-256-GCM di SharedPreferences dengan kunci Android Keystore (tidak bisa diekspor), sehingga APK tidak meminta sandi setiap dibuka. Data terhapus saat **Kunci** / **Keluar akun** ditekan atau aplikasi di-uninstall.
- Brankas kredensial Telegram (API ID, API Hash, sesi) tetap dienkripsi AES-256-GCM di `localStorage` WebView dengan kata sandi perangkat; kata sandi perangkat hanya diminta jika secure store tidak tersedia (misal setelah restore ke perangkat lain).
- Cache thumbnail terenkripsi (bila opsi Enkripsi thumbnail diaktifkan) disimpan di penyimpanan internal aplikasi dengan AES-256-GCM kunci Android Keystore dan dihapus saat opsi dimatikan, cache dibersihkan, logout, atau uninstall. Kunci aplikasi memakai verifikasi perangkat bawaan Android; aplikasi tidak menyimpan PIN/pola/sidik jari sendiri.
- Tidak ada unduhan/salinan file otomatis ke penyimpanan perangkat; file tetap di Telegram sampai kamu menekan Unduh/Simpan.
