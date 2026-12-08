# Muse Akun

Aplikasi Android untuk mengelola beberapa akun Muse (muse.ai) dalam satu
aplikasi. Setiap akun punya sesi login terpisah (profil WebView sendiri),
jadi berpindah akun tidak perlu logout-login ulang.

- Package: `id.personal.museakun`
- Versi: **1.0.0** (versionCode 12)
- Min SDK 26, target SDK 35
- Kotlin + AndroidX WebKit (multi-profile WebView)

Aplikasi independen. Tidak berafiliasi dengan Muse atau Meta.
Developer: Asep Rianto (@asep283)

## Fitur

- Tab akun di bagian atas; ketuk untuk pindah, tahan untuk opsi
  (ganti nama, hapus, cari akun, tentang, keluar).
- Tambah akun tanpa batas praktis; nama 1–80 karakter.
- Pencarian akun, tema terang/gelap/ikuti sistem, ikon launcher mengikuti tema.
- Setiap akun mengingat halaman terakhirnya dan dibuka kembali di sana.
- Unduhan dari halaman web tersimpan ke folder Downloads.
- Tautan eksternal dan tautan `intent://` dibuka di aplikasi tujuan;
  tautan `http://` diblokir, dan kesalahan sertifikat SSL tidak pernah
  diteruskan.
- Data akun tersimpan lokal (`accounts.dat` + cadangan `accounts.bak`)
  dan pulih otomatis dari cadangan bila file utama rusak.

## Perbaikan di v1.0.0

- Unduhan sekarang berfungsi di dalam aplikasi (sebelumnya tidak ada
  download listener): tautan http/https lewat DownloadManager dengan
  cookie profil akun, unduhan `blob:` dan `data:` disimpan ke folder
  Downloads (maks. 30 MB untuk blob), dan hasil akhir unduhan
  diberitahukan lewat toast.
- Tautan `intent://` kini membuka aplikasi tujuan atau fallback-nya
  (sebelumnya diam-diam diblokir).
- Popup login (window.open) kini tampil sebagai jendela interaktif di
  profil akun yang sama (cookie, user agent, dan pengaturan disamakan
  dengan tampilan utama), menangani `window.close()`, dan menyerahkan
  kembali ke tampilan utama saat alur kembali ke muse.ai — alur OAuth
  multi-redirect tidak lagi putus di tengah.
- Host autentikasi persis `accounts.google.com` dan
  `appleid.apple.com` diperlakukan internal, sehingga redirect masuk
  Google/Apple (bila situs menawarkannya) selesai di dalam akun.
- Penghapusan profil akun menghormati hasil `deleteProfile()`; profil
  yang masih dipakai tetap antre dan dicoba lagi pada peluncuran berikutnya.
- Konten campuran (mixed content) dimatikan total; semua host internal
  hanya HTTPS.
- Skala halaman diperbaiki (wide viewport + overview mode) dan
  Safe Browsing diaktifkan eksplisit.
- Alamat terakhir akun disimpan tanpa query/fragment dan halaman logout
  tidak pernah diingat; navigasi SPA (pushState) ikut diingat lewat
  `doUpdateVisitedHistory`.
- Penyimpanan data akun berjalan di thread latar dengan penggabungan
  tulisan beruntun, sehingga fsync tidak lagi memblokir antarmuka;
  format atomik `accounts.dat`/`accounts.bak` tidak berubah.
- Kesalahan server 5xx pada frame utama menampilkan overlay coba lagi;
  pinch zoom diaktifkan (tombol zoom tetap disembunyikan); state WebView
  (riwayat + posisi gulir) disimpan per akun saat tampilan di-trim dan
  dipulihkan saat akun dibuka lagi.
- Pemilih file menangani kegagalan lebih luas agar tidak macet.

Format data dan nama profil (`muse_<uuid>`) tidak berubah, jadi data
akun lama tetap terbaca setelah upgrade dengan kunci tanda tangan yang sama.

## Build

Build berjalan di GitHub Actions (`.github/workflows/build.yml`):
unit test + `assembleDebug`, hasil APK tersedia sebagai artifact
`androidku-debug-apk` pada halaman run.

Untuk build rilis bertanda tangan sendiri, sediakan environment variable
berikut (misalnya GitHub Actions secrets) lalu jalankan `assembleRelease`:

- `KEYSTORE_FILE` — path file keystore (.jks)
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

Jangan pernah commit file keystore ke repository.
