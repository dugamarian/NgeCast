# NgeCast (AirNgePlay)

Putar audio dari HP Android ke speaker **AirPlay 1** lewat Wi-Fi: YouTube, YouTube
Music, dan app lain yang mengizinkan audionya ditangkap. Dibuat untuk **Bose SoundTouch 20 Series II** yang tidak
punya Bluetooth tapi menerima AirPlay, dan seharusnya jalan juga di receiver AirPlay 1
(RAOP) lain yang menerima PCM tanpa enkripsi.

```
App apa pun ─► AudioPlaybackCapture (MediaProjection, Android 10+)
   ─► AudioRecord 44.1 kHz stereo PCM16 ─► Equalizer 5 band
   ─► RaopSender: RTSP (TCP) + RTP audio / control / timing (UDP) ─► speaker AirPlay
```

## Fitur

- **Cari speaker otomatis** lewat mDNS (`_raop._tcp`), tinggal tap untuk mulai.
- **Audio sistem** dari semua app yang mengizinkan playback capture, tanpa root.
- **Speaker HP diam** selama streaming: suara hanya keluar dari speaker AirPlay.
- **Tombol volume HP mengatur volume speaker**, juga saat YouTube Music terbuka di layar,
  dengan panel volume Material 3 yang turun dari atas.
- **Kartu media player** di notifikasi (Material You, Android 13+): artwork, volume
  −/+, dan tombol berhenti.
- **Equalizer 5 band** (Bass, Bass atas, Tengah, Tengah atas, Treble) dengan preset
  Normal, Pop, Rock, India, K-Pop, Bass, dan Vokal; pengaturan tersimpan.
- **Kirim ulang paket** yang hilang di Wi-Fi sesuai permintaan speaker.
- Tampilan **Material 3 / Material You** (warna mengikuti wallpaper), icon dari
  [Lucide](https://lucide.dev).

## Syarat

- Android 10 (API 29) atau lebih baru.
- HP dan speaker di jaringan Wi-Fi yang sama.
- Speaker AirPlay 1 yang mengiklankan `et=0` (tanpa enkripsi) dan `cn=0` (PCM). Cek dari
  Mac: `dns-sd -L "<nama>" _raop._tcp local.`

## Cara pakai

1. Install APK, buka app, tap speaker di daftar.
2. Izinkan mikrofon, notifikasi, dan perekaman layar (pilih seluruh layar). Izin
   "perekaman layar" adalah cara Android memberi akses ke audio sistem; gambar layar
   tidak direkam.
3. Putar musik dari app mana pun. Suara keluar dari speaker setelah ±2 detik.
4. Opsional, supaya tombol volume selalu mengatur speaker: tap **Pakai tombol volume HP**
   lalu nyalakan **AirNgePlay tombol volume** di Setelan → Aksesibilitas. Untuk APK hasil
   sideload, buka dulu info aplikasi → ⋮ → **Izinkan setelan terbatas**.

## Build

```bash
./gradlew :app:testDebugUnitTest     # unit test protokol RAOP dan equalizer
./gradlew :app:assembleDebug         # APK debug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Struktur

| File | Isi |
| --- | --- |
| `RaopSender.kt` | protokol RAOP: handshake RTSP, paket RTP audio, sync, timing, kirim ulang, volume. JVM murni tanpa API Android |
| `RtspClient.kt` | client RTSP/1.0 minimal di atas TCP |
| `RaopDiscovery.kt` | mencari receiver AirPlay lewat mDNS, resolve satu per satu |
| `BridgeService.kt` | foreground service: capture audio, equalizer, media session, notifikasi, volume |
| `Equalizer.kt` | equalizer 5 band (biquad peaking, RBJ Audio EQ Cookbook) di atas sampel PCM |
| `VolumeKeyService.kt` | service aksesibilitas untuk tombol volume dan panel volume overlay |
| `MainActivity.kt` | daftar speaker, kartu streaming, equalizer, alur izin |

## Catatan teknis

### Protokol RAOP (AirPlay 1)

- URI RTSP adalah `rtsp://<ip kita>/<id acak>`, **bukan** alamat speaker; baris `c=IN IP4`
  di SDP berisi alamat **speaker**, sedangkan `o=` berisi alamat kita. Kalau terbalik,
  speaker menjawab `400 Bad Request` pada `SETUP`.
- `SETUP` mengumumkan port UDP control dan timing milik kita; balasannya berisi
  `server_port` (tujuan audio RTP), `control_port` (tujuan paket sync dan kirim ulang),
  dan `timing_port`.
- Speaker mengirim permintaan timing `0xD2`. Balasan `0xD3` harus menggemakan **waktu
  kirim dari permintaan (byte 24–31)** sebagai reference time. Kalau salah, jam tidak
  pernah sinkron dan speaker diam.
- Bose baru menjawab `RECORD` setelah sinkron jam pertama, yang bisa makan ±5 detik,
  jadi batas tunggu `RECORD` 10 detik.
- Latensi masuk ke timestamp RTP: paket sync membawa posisi tanpa dan dengan latensi
  (88 200 frame, 2 detik). Byte pertama `0x90` untuk paket sync pertama, `0x80` sesudahnya.
- Paket yang hilang diminta speaker dengan `0xD5` di port control; dijawab dengan
  `0x80 0xD6` + paket RTP aslinya dari riwayat ±8 detik.

### Audio dan volume

- Playback capture mengambil audio **sebelum** volume HP diterapkan, jadi stream musik
  HP bisa diparkir di indeks 1 dalam keadaan mute tanpa mengecilkan audio ke speaker.
- Tombol volume: service aksesibilitas menangkap tombol lebih dulu. Di beberapa ROM
  (MIUI) tombol langsung dikirim ke app di layar, jadi ada cadangan: perubahan volume HP
  dari indeks parkir dibaca lewat broadcast `VOLUME_CHANGED_ACTION` (pakai nilai dari
  broadcast, karena `getStreamVolume()` melaporkan 0 untuk stream yang di-mute), diubah
  jadi satu langkah volume speaker, lalu HP diparkir lagi.
- `android.media.audiofx.Equalizer` hanya menempel ke audio session app lain, jadi
  equalizer dijalankan sendiri pada sampel yang ditangkap. Preamp otomatis mengurangi
  boost terbesar supaya tidak clipping.

### Tes dari desktop

`RaopSender` tidak bergantung pada Android, jadi bisa langsung mengirim nada sinus ke
speaker dari JVM:

```bash
./gradlew :app:runRaopCli --args="Bose-SoundTouch-XXXX.local 1024 10 440"
```

macOS memblokir akses jaringan lokal untuk binary yang tidak ditandatangani Apple.
`tools/raop-relay.rb` meneruskan lalu lintas RTSP dan UDP sebagai jalan pintas:

```bash
/usr/bin/ruby tools/raop-relay.rb <ip speaker> <ip lan kita> 11024
./gradlew :app:runRaopCli --args="<ip lan kita> 11024 10 440"
```

## Keterbatasan

- AirPlay 1 punya jeda ±2 detik: cocok untuk musik, tapi suara video tidak sinkron.
- App yang menolak playback capture (`allowAudioPlaybackCapture=false`, sebagian app
  dengan DRM) tidak bisa ditangkap.
- Hanya AirPlay 1 tanpa enkripsi; AirPlay 2 dan receiver yang mewajibkan enkripsi belum
  didukung.
