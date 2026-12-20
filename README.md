# Neversaved Android

Aplikasi Android untuk **Neversaved** — cloud drive pribadi yang menyimpan file di channel Telegram privat milikmu, dengan enkripsi AES-256 untuk metadata dan isi file.

APK dibangun **otomatis di GitHub Actions** setiap kali ada push ke `main` (atau jalankan manual lewat tab **Actions → Build Android APK → Run workflow**). Hasil build bisa diunduh dari:

1. **Releases** repo ini (file `Neversaved-<nomor build>.apk`), atau
2. **Actions → Build Android APK → artifact `neversaved-android-apk`**.

> APK yang dihasilkan adalah **debug build** (siap dipasang / sideload, tidak perlu signing manual). Izinkan "Install unknown apps" saat memasang.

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
  - **Galeri & streaming** — swipe foto/video, streaming video/audio via Service Worker + Range request, thumbnail gambar/video.
  - **Lainnya** — berbagi, jeda/lanjutkan transfer, pengaturan (tema, grid, batas ukuran file, retry, transfer paralel), ikon launcher & splash dari logo kaca Neversaved.

## Cara kerja APK

Repo ini adalah *shell* Android (Capacitor 6). Workflow GitHub Actions:

1. Mengambil source web dari repo publik [`retflekboyz-ui27/neversaved`](https://github.com/retflekboyz-ui27/neversaved).
2. Menjalankan `npm run build:android` (Next.js static export ke `.next-export`).
3. Menyalin hasil export ke `www/`.
4. `npx cap sync android` lalu `./gradlew assembleDebug`.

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

### Bridge unduhan native

`android/app/src/main/java/com/nevercry/neversaved/MainActivity.java` menambahkan
`JavascriptInterface` bernama `NeversavedNative`. Saat web memanggil `saveBlob()`, file dikirim
per 512 KB (base64) dan ditulis ke:

- `Download/Neversaved/<nama file>` (Android 10+ lewat MediaStore), atau
- folder Downloads publik / folder aplikasi di Android lama.

Toast konfirmasi lokasi penyimpanan akan muncul setelah unduhan selesai.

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

# 2. Sinkronkan & build
npm ci
npx cap sync android
cd android && ./gradlew assembleDebug
```

## Struktur repo

```
.github/workflows/android.yml   CI: build web + APK, upload artifact & release
android/                        Proyek Android (Capacitor 6, Gradle 8.2.1, AGP 8.2.1)
capacitor.config.ts             appId com.nevercry.neversaved, webDir www
www/                            Aset web (diisi saat build CI)
tools/gen_assets.mjs            Generator ikon launcher & splash (dari tools/icon-source.jpg)
```

## Keamanan & catatan

- Sesi login dan kunci drive disimpan terenkripsi AES-256-GCM di SharedPreferences dengan kunci Android Keystore (tidak bisa diekspor), sehingga APK tidak meminta sandi setiap dibuka. Data terhapus saat **Kunci** / **Keluar akun** ditekan atau aplikasi di-uninstall.
- Brankas kredensial Telegram (API ID, API Hash, sesi) tetap dienkripsi AES-256-GCM di `localStorage` WebView dengan kata sandi perangkat; kata sandi perangkat hanya diminta jika secure store tidak tersedia (misal setelah restore ke perangkat lain).
- Tidak ada unduhan/salinan file otomatis ke penyimpanan perangkat; file tetap di Telegram sampai kamu menekan Unduh/Simpan.
