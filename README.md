# AndroidKu — Kotlin + Jetpack Compose + GitHub Actions

Project Android minimal: Kotlin, Gradle (Kotlin DSL + version catalog),
Jetpack Compose Material 3. Build APK dilakukan di GitHub Actions,
jadi tidak perlu Android Studio / Android SDK di komputer lokal.

## Stack

| Komponen | Versi |
|---|---|
| Gradle | 8.9 (wrapper) |
| Android Gradle Plugin | 8.7.3 |
| Kotlin | 2.0.21 |
| Compose BOM | 2024.12.01 |
| JDK | 17 (Temurin) |
| compileSdk / targetSdk | 35 |
| minSdk | 26 |

Versi di atas adalah pairing stabil yang terverifikasi saling cocok.
Upgrade ke rilis terbaru (mis. Compose BOM 2026.12.00) bisa dilakukan
setelah pipeline hijau, satu versi dalam satu waktu.

## Cara build di GitHub

1. Buat repository baru di GitHub (mis. `androidku`).
2. Push isi folder ini ke branch `main`.
3. Buka tab **Actions** di repo — workflow **Build Android APK**
   berjalan otomatis setiap push ke `main`, atau jalankan manual
   lewat tombol **Run workflow**.
4. Setelah hijau, unduh artifact **starterapp-debug-apk** di bagian
   bawah halaman run. Isinya `app-debug.apk` siap install di HP
   Android (aktifkan "Install dari sumber tidak dikenal" bila diminta).

## Build lokal (opsional)

Butuh JDK 17 + Android SDK (platform 35, build-tools 35):

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Release / Play Store (tahap berikutnya)

APK debug di atas belum ditandatangani untuk rilis. Untuk Play Store:
buat keystore, simpan sebagai GitHub Actions secrets
(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`),
lalu tambahkan job `bundleRelease` yang menandatangani AAB.
Jangan pernah commit file `.jks`/`.keystore` ke repo.
