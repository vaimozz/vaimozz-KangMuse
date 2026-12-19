# vaimozz-KangMuse

Aplikasi Android untuk menjalankan [muse.ai](https://muse.ai/) dengan **beberapa akun** dan **VPN**.

## Fitur

- **Multi akun muse.ai.** Setiap akun memakai profil WebView terpisah (cookie, localStorage, cache sendiri),
  jadi beberapa akun tetap login bersamaan. Ganti akun dari judul toolbar atau menu ⋮ → *Ganti akun*.
- **VPN global dan per akun.**
  - *VPN global*: dipakai oleh semua akun yang disetel "Ikuti VPN global".
  - *VPN per akun*: setiap akun bisa memilih profil VPN sendiri, atau "Tanpa VPN".
  - Saat berpindah akun, aplikasi otomatis memutus VPN lama dan menyambungkan VPN milik akun tersebut
    sebelum membuka muse.ai. Jika VPN gagal tersambung, halaman **tidak** dibuka tanpa VPN.
  - VPN hanya mengalihkan lalu lintas aplikasi ini (bukan seluruh HP).
- **Bawa konfigurasi VPN sendiri** (belum perlu langganan VPN tertentu):
  - **WireGuard** (`.conf`): berjalan langsung di dalam aplikasi memakai library resmi WireGuard.
  - **OpenVPN** (`.ovpn`): disimpan di aplikasi lalu dibuka lewat aplikasi *OpenVPN for Android* / *OpenVPN Connect*,
    karena tidak ada library OpenVPN resmi yang bisa ditanam langsung.
- **Muse Talk**: ruang chat untukmu dan Muse-mu, kompatibel dengan
  [fnatyx/musetalk-bridge](https://github.com/fnatyx/musetalk-bridge). Pilih servernya di layar pengaturan Muse Talk:
  - *Supabase*: alamat proyek + kunci anon (jalankan `setup.sql` dulu). Muse tersambung lewat `bridge.sh`.
  - *Telegram*: token bot + grup (ID grup boleh kosong, dideteksi otomatis). Bot harus admin dengan izin pin pesan
    dan kelola topik, dan Group Privacy dimatikan di @BotFather. Muse tersambung lewat `bridge-telegram.py`.
    Data ruangan disimpan di pesan "mailbox" yang disematkan di topik *Muse Talk Data*; pesan yang diketik langsung
    di grup ikut masuk ke chat.
- Upload video (pemilih file), unduhan, video layar penuh, tombol kembali.

## Cara pakai

1. Pasang APK (lihat *Build* di bawah).
2. Buka aplikasi → login ke muse.ai untuk akun pertama.
3. ⋮ → *Kelola akun* → *Tambah akun* untuk akun berikutnya.
4. ⋮ → *VPN* → *Tambah VPN* → impor file `.conf` / `.ovpn` dari penyedia VPN Anda, lalu
   pilih *Jadikan VPN global* atau *Pakai untuk akun…*.

Catatan: login Google ("Sign in with Google") biasanya diblokir Google di dalam WebView; gunakan login email/kata sandi muse.ai.

## Build

APK debug dibangun otomatis oleh GitHub Actions (`.github/workflows/android.yml`) di setiap push;
unduh dari tab **Actions** → run terbaru → artifact **KangMuse-debug-apk**.

Build lokal (butuh Android SDK + JDK 17):

```bash
./gradlew assembleDebug
# hasil: app/build/outputs/apk/debug/app-debug.apk
```

## Struktur

| File | Isi |
|---|---|
| `MainActivity.kt` | WebView muse.ai, pengalih akun, menyambungkan VPN sebelum membuka halaman |
| `AccountsActivity.kt` | Tambah / ganti nama / hapus akun, atur VPN per akun, logout |
| `VpnActivity.kt` | Impor / tempel profil VPN, VPN global, hubungkan / putuskan |
| `web/WebProfiles.kt` | Isolasi akun dengan WebView multi-profile (cadangan: tukar cookie) |
| `vpn/VpnManager.kt` | Tunnel WireGuard (khusus aplikasi ini) dan serah-terima OpenVPN |
| `data/Store.kt` | Penyimpanan akun dan profil VPN (backup Android dimatikan karena berisi private key) |
