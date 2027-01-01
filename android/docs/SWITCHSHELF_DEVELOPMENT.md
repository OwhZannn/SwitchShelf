# SWITCHSHELF — DEVELOPMENT SPECIFICATION

> **Dokumen rancangan pengembangan Android (hasil brainstorming)**  
> Repository: [OwhZannn/SwitchShelf](https://github.com/OwhZannn/SwitchShelf)  
> Platform sasaran: Android native (Kotlin + Android Views/WebView)  
> Status: **Draft spesifikasi, menunggu audit dan persetujuan sebelum implementasi**  
> Versi dokumen: 1.0 · 1 Januari 2027  
> Bahasa dokumen: Bahasa Indonesia

Dokumen ini menjadi acuan untuk merancang, mengembangkan, menguji, dan mengevaluasi SwitchShelf Android. Dokumen ini bukan changelog rilis, bukan klaim bahwa semua fitur telah diimplementasikan, dan tidak memberikan izin untuk mengubah repository secara langsung. Seluruh perubahan kode, migrasi data, dependency, build, dan publikasi harus melalui persetujuan tersendiri.

---

## 1. Ringkasan eksekutif

SwitchShelf adalah browser multi-akun yang memungkinkan pengguna menggunakan beberapa layanan AI dan layanan web dengan sesi login terpisah. Arah pengembangan yang disepakati adalah mempertahankan fungsi inti tersebut sambil meningkatkan desain, pengalaman perpindahan akun, keamanan jaringan, pengelolaan skill, performa, dan keandalan data.

### Tujuan utama

1. Mengelola banyak akun dengan sesi yang benar-benar terisolasi.
2. Mempercepat perpindahan akun tanpa kembali ke dashboard.
3. Menyajikan informasi kuota dengan ringkas dan akurat.
4. Menyediakan VPN terintegrasi menggunakan konfigurasi Proton VPN dan WireGuard.
5. Memusatkan pengelolaan skill lokal, dengan kontrol aktif/nonaktif dan cakupan yang jelas.
6. Menjaga aplikasi terasa ringan, responsif, stabil, dan hemat baterai.
7. Mempertahankan kompatibilitas data pengguna dan fitur yang sudah ada.

### Prinsip pengembangan

- **Functionality first:** fungsi inti harus benar sebelum penambahan fitur kosmetik.
- **Security by design:** jangan mengorbankan isolasi sesi, izin, dan perlindungan jaringan.
- **Local-first:** konfigurasi sensitif berada di perangkat; tidak mengirim data pengguna ke layanan tambahan tanpa alasan dan izin yang jelas.
- **Progressive disclosure:** pengaturan lanjutan berada di Setelan; dashboard tetap ringkas.
- **UI/UX consistency:** setiap penambahan fitur fundamental harus memiliki alur UI/UX yang konsisten.
- **Performance first:** tidak membuka semua sesi WebView secara bersamaan hanya karena akun disimpan.
- **Backward compatibility:** migrasi harus dapat diuji dan tidak menghilangkan akun atau cadangan pengguna.
- **No silent fallback:** jika perlindungan jaringan diwajibkan tetapi gagal, blokir operasi yang terdampak dan tampilkan alasan.

## 2. Baseline repository dan batas dokumen

Pemeriksaan awal dilakukan secara read-only pada repository SwitchShelf. Android menggunakan Kotlin, Android Views, Android System WebView, profil sesi terisolasi, dan mekanisme proxy. Dokumentasi Android menyebut Android 8.0+ (minSdk 26), JDK 17, dan SDK 35 pada konfigurasi yang diperiksa; verifikasi ulang konfigurasi aktual sebelum mulai build.

### Berkas rujukan awal

| Berkas | Relevansi |
|---|---|
| [README.md](https://github.com/OwhZannn/SwitchShelf/blob/main/README.md) | Fitur lintas platform, layanan, backup, dan identitas proyek. |
| [android/README.md](https://github.com/OwhZannn/SwitchShelf/blob/main/android/README.md) | Arsitektur, instalasi, persyaratan, serta batasan Android. |
| [MainActivity.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/MainActivity.kt) | Dashboard, Monitor, navigasi, pengaturan, dan skill grup. |
| [Ui.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/Ui.kt) | Komponen UI dan tema Android. |
| [WebViews.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/WebViews.kt) | Pengelolaan WebView dan sesi. |
| [Models.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/Models.kt) | Model data dan konfigurasi akun. |
| [ProxyRelay.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/ProxyRelay.kt) | Relay proxy Android. |
| [EncryptedBackup.kt](https://github.com/OwhZannn/SwitchShelf/blob/main/android/app/src/main/java/com/fallahibagaskara/museswitcher/EncryptedBackup.kt) | Kompatibilitas cadangan terenkripsi. |
| [src/shared/types.ts](https://github.com/OwhZannn/SwitchShelf/blob/main/src/shared/types.ts) | SkillRecord, SkillScope, dan PluginRecord pada kode bersama/desktop. |
| [src/shared/skills-plugins.ts](https://github.com/OwhZannn/SwitchShelf/blob/main/src/shared/skills-plugins.ts) | Preset skill dan plugin; rujukan untuk porting konsep skill. |

**Temuan awal yang penting:** Android sudah memiliki skill berupa instruksi manual pada pengaturan grup, tetapi kode yang diperiksa menyatakan belum memiliki library skill terpusat pada ponsel. Desktop sudah memiliki struktur data skill dengan status enabled dan scope. Android juga telah memiliki proxy global/per-account, sehingga VPN harus diintegrasikan dengan mempertimbangkan mekanisme yang ada, bukan menggantinya sembarangan.

**Batas verifikasi:** audit menyeluruh, pengujian build APK, pengukuran RAM/baterai, dan uji pada perangkat Android belum dilakukan. Tautan merujuk ke branch main yang dapat berubah. Sebelum implementasi, catat commit SHA baseline dan verifikasi kembali kondisi aktual.

## 3. Status keputusan brainstorming

| Area | Status | Keputusan |
|---|---|---|
| Desain UI | Disepakati sebagai arah visual | Material 3 × premium wallet, Emerald Green, Soft Dark Mode; tersedia Light Mode. |
| Dashboard | Disepakati dalam preview | Kartu utama bertumpuk dan kartu semua akun kecil 3 kolom × 3 baris. |
| Kuota | Disepakati dalam preview | Satu progress bar total pada kartu kecil Muse; rincian tetap terpisah pada Monitor. |
| VPN | Disepakati sebagai fitur yang direncanakan | Proton VPN + WireGuard, satu klik setelah profil siap dan izin diberikan. |
| Quick Account Switcher | Disepakati dalam preview | Berpindah sesi dari tombol Ganti akun, tanpa kembali ke dashboard. |
| Skill Manager | Disepakati dalam preview | Library, toggle, pencarian, impor/ekspor, edit, scope, dan shortcut / untuk Muse. |
| App Lock | Usulan lanjutan | PIN atau biometrik. Belum disepakati detail implementasinya. |
| Plugin Manager | Usulan lanjutan | Terpisah dari Skill Manager, dengan model izin yang lebih ketat. |
| Analitik, notifikasi, widget, tema kustom | Usulan lanjutan | Diprioritaskan setelah fondasi stabil. |

Keputusan pada preview adalah persetujuan arah desain, bukan bukti fitur produksi sudah tersedia. Detail teknis masih harus dibuktikan melalui audit dan pengujian.

---

## 4. Spesifikasi UI/UX

### 4.1 Design language

Gunakan pendekatan Material 3 yang disesuaikan dengan identitas SwitchShelf: kartu bertumpuk sebagai ciri khas, komponen sederhana, kontras jelas, dan warna yang tidak terlalu mencolok. Pertahankan tata letak Android yang nyaman untuk layar kecil dan penggunaan satu tangan.

Palet berikut merupakan acuan preview, dapat disesuaikan ketika pengujian aksesibilitas dan rendering Android nyata:

| Token desain | Light Mode | Soft Dark Mode |
|---|---|---|
| Latar utama | #F5F7F5 | #293530 |
| Permukaan kartu | #FFFFFF | #3B4842 |
| Permukaan sekunder | #E8EEE9 | #485950 |
| Garis/pemisah | #DCE5DF | #52635A |
| Teks utama | #142B24 | #F2F7F3 |
| Teks sekunder | #64766D | #CDDAD2 |
| Aksen utama | #17654D | #B2F1CB |
| Highlight lembut | #D9EFE4 | #4A6557 |
| Kartu utama (gradien) | #174D3D → #236B53 | #2E624F → #38755B |
| Teks kartu utama | #F7FFFA | #FFFFFF |

Panduan komponen:

- Judul dan nama akun memiliki hierarki jelas; label kuota dan status lebih kecil tetapi tetap terbaca.
- Gunakan satu aksen utama untuk tindakan utama, bukan warna pada setiap elemen.
- Permukaan kartu sedikit lebih terang daripada background pada dark mode; hindari hitam pekat sebagai latar default.
- Ikon layanan memiliki alternatif teks; status tidak hanya dibedakan melalui warna.
- Target sentuh utama minimal sekitar 48 dp; kartu kecil tetap dapat ditekan dengan nyaman. Ukur kontras WCAG 2.2 AA pada warna, teks, dan keadaan aktual.
- Hormati font scale, TalkBack, reduced motion bila tersedia, keyboard, dan ukuran layar.
- Gunakan animasi perpindahan kartu yang singkat dan ringan; jangan membuat animasi menghambat tindakan penting.
- Bahasa antarmuka: Indonesia dan Inggris, meneruskan dukungan aplikasi saat ini.
- Jangan menggunakan logo pihak ketiga tanpa memeriksa aturan penggunaan merek; ikon pada preview adalah ilustrasi.
- Jangan memaksakan migrasi ke Compose hanya untuk mengubah tampilan; gunakan komponen native yang sudah ada bila lebih berisiko rendah.

### 4.2 Information architecture

Navigasi bawah tetap memiliki lima bagian:

1. **Akun:** dashboard, pencarian, filter, kartu bertumpuk, grid akun, indikator/tombol VPN.
2. **Monitor:** informasi kuota detail dan status akun.
3. **Tambah:** pemilih layanan dan proses penambahan akun.
4. **Sesi:** pengelolaan sesi grup Muse.
5. **Setelan:** bahasa, tema, VPN, Skill Manager, kelola akun, proxy, backup, pembaruan, dan pemeriksaan kesehatan.

Skill Manager dan VPN bukan tab navigasi baru. Tindakan tambahan ditampilkan secara kontekstual pada layar yang sesuai.

### 4.3 Dashboard — requirement UI-01

- Header SwitchShelf menampilkan status akun aktif.
- Quick VPN tersedia dengan tindakan Connect/Disconnect dan pintasan detail.
- Pencarian berdasarkan nama akun atau layanan; filter Semua, Aktif, dan Muse.
- Kartu utama bertumpuk mempertahankan identitas produk. Navigasi kartu mendukung gesture dan kontrol alternatif.
- Kartu utama dapat menampilkan detail kuota secara terpisah serta tindakan Buka akun dan Detail.
- Bagian Semua Akun menggunakan grid 3 kolom; tiga baris pertama menampilkan maksimum sembilan kartu. Akun lebih banyak dapat diakses dengan Lihat semua/paginasi atau scroll yang efisien. Jangan menghapus akun untuk memaksakan batas sembilan.
- Setiap kartu kecil menampilkan ikon/identitas, nama, status, dan satu progress bar total kuota khusus Muse jika tersedia. Layanan lain tidak memperoleh kuota Muse palsu.
- Tap kartu membuka detail; dari detail tersedia tindakan membuka akun.
- Empty state, no results, loading, offline, dan error memiliki status serta tindakan yang relevan.

**Kriteria penerimaan:** pada lebar layar yang lazim digunakan, tiga kartu per baris terbaca dan tidak saling tumpang tindih. Untuk ukuran layar atau font sangat besar, layout boleh turun menjadi dua/satu kolom demi aksesibilitas, bukan mengorbankan keterbacaan. Status aktif dan hasil filter konsisten setelah berpindah tab.

### 4.4 Monitor — requirement UI-02

- Pertahankan paket gratis dan token tambahan sebagai dua metrik terpisah.
- Tampilkan nilai absolut, persentase, waktu pembaruan, dan status data bila memang tersedia dari sumber.
- Jangan menganggap nilai yang belum diketahui sebagai 0%.
- Kuota terakhir yang tersedia saat offline diberi label stale/terakhir diperbarui.
- Urutkan akun Muse berdasarkan sisa kuota sesuai fitur yang ada.
- Hindari auto-refresh semua akun tanpa mempertimbangkan baterai dan batas jaringan.
- Kuota total pada kartu kecil adalah ringkasan; Monitor tetap tempat memahami detail.

### 4.5 Tambah akun — requirement UI-03

- Pemilih layanan dengan grid ikon yang mudah dikenali, tetap mendukung semua preset dan custom HTTPS yang sudah ada.
- Nama akun, email label opsional, serta konfigurasi proxy tetap tersedia sesuai kemampuan.
- Alur login atau impor cookies tidak boleh menghapus fungsi existing. Letakkan peringatan yang jelas bahwa cookies merupakan data login sensitif.
- Perubahan pengaturan modal tidak boleh menghapus draf form pengguna kecuali pengguna membatalkan secara eksplisit.
- Akun yang belum login memperlihatkan status tersebut, bukan status aktif.

### 4.6 Sesi — requirement UI-04

Pertahankan group chat Muse dan fungsi yang sudah ada, termasuk anggota, roles, shared context, metode workflow, dan instruksi skill grup. Skill Manager harus terhubung dengan pengaturan grup tanpa menimpa/menghapus skill manual. Perubahan kumpulan skill diperlihatkan sebelum digunakan.

### 4.7 Setelan — requirement UI-05

Kelompokkan berdasarkan fungsi:

- **Preferensi:** tema, bahasa.
- **Akun & keamanan:** kelola akun, Proton VPN, proxy global, App Lock jika telah diimplementasikan, serta pengaturan keamanan relevan.
- **AI & Skills:** Skill Manager; Plugin Manager nantinya terpisah.
- **Backup & pemulihan:** ekspor/impor terenkripsi; ekspor/impor cookies jika fitur sudah ada, dengan peringatan.
- **Aplikasi:** pembaruan, health check, status koneksi/fungsi.

Hindari menampilkan tombol fitur produksi yang belum dapat bekerja; fitur yang masih dalam pengembangan diberi label yang jelas atau berada di balik feature flag.

---

## 5. Fundamental: arsitektur aplikasi

### 5.1 Model arsitektur target

Diagram berikut bersifat konseptual; nama modul final menyesuaikan struktur kode existing.

```mermaid
flowchart TD
  UI[Android UI: Akun, Monitor, Tambah, Sesi, Setelan] --> UC[Use Cases / State Controller]
  UC --> AM[Account Manager]
  UC --> QM[Quota Engine]
  UC --> SM[Skill Manager]
  UC --> GM[Group Session Manager]
  AM --> SS[Session Isolation & Lifecycle]
  SS --> WV[Native WebView Manager]
  WV --> NET[Network Policy Manager]
  NET --> PX[Proxy Relay]
  NET --> VPN[WireGuard / VpnService]
  AM --> STORE[Repository & Storage]
  SM --> STORE
  GM --> STORE
  STORE --> SEC[Security, Keystore & Backup]
  QM --> STORE
  NET --> OBS[Health & Diagnostics]
  SS --> OBS
```

Tanggung jawab:

| Komponen | Tanggung jawab |
|---|---|
| Account Manager | CRUD akun, identitas stabil, label, favorit kelak, serta akun aktif. |
| Session Manager | Isolasi profil, login state, pemulihan, dan perpindahan sesi. |
| WebView Manager | Lifecycle WebView, alokasi memori, pengelolaan profile, cleanup, dan rendering. |
| Network Policy Manager | Menentukan rute VPN/proxy, preflight, koneksi, dan aturan fail-closed. |
| Quota Engine | Normalisasi data kuota, freshness, total berbobot, dan status tidak tersedia. |
| Skill Manager | Validasi/import, registry lokal, cakupan, toggle, dan penyisipan instruksi eksplisit. |
| Group Session Manager | Mengelola anggota, konteks dan penggunaan skill pada sesi grup. |
| Security Manager | Penyimpanan rahasia, izin, pemilahan data, dan kebijakan log. |
| Storage & Backup | Persistensi, schema version, migrasi, dan pemulihan. |
| Health & Diagnostics | Status lokal, error terstruktur, metrik kinerja, tanpa mengekspos rahasia. |

Pisahkan UI dari logika domain agar perubahan palet/navigasi tidak mengubah perilaku jaringan dan sesi. Mulai dari ekstensi kode existing dengan batas tanggung jawab yang jelas; refactor bertahap, bukan rewrite total.

### 5.2 Session Isolation — requirement CORE-01 (kritis)

- Satu account ID stabil untuk setiap profil; jangan menggunakan posisi grid sebagai identitas.
- Pastikan cookies, storage web, dan konteks browser akun A tidak terbaca oleh akun B, termasuk akun pada layanan yang sama.
- Gunakan kemampuan multi-profile WebView yang tersedia pada perangkat. Jika fitur isolasi yang diperlukan tidak didukung, tampilkan layar pemblokiran/solusi pembaruan, jangan fallback ke profil bersama.
- Login, logout, penghapusan akun, dan impor harus menargetkan profil yang tepat.
- Penghapusan data akun memerlukan konfirmasi, dan tidak boleh memengaruhi profil lain.
- Jangan melewati mekanisme login/keamanan platform eksternal.
- Uji perpindahan akun selama halaman memuat, ketika aplikasi masuk background, ketika WebView process crash, dan setelah restart perangkat.

**Kriteria penerimaan:** dua akun pada domain yang sama tetap memiliki sesi berbeda setelah switching, suspend/resume, pembaruan konfigurasi proxy, dan restart aplikasi.

### 5.3 Smart WebView Management — requirement CORE-02 (kritis)

| State | Makna | Perilaku target |
|---|---|---|
| Active | Sesi yang sedang ditampilkan | Prioritas rendering dan interaksi. |
| Standby | Sesi yang baru digunakan dan boleh dipertahankan | Pertahankan WebView hanya jika anggaran memori dan kebijakan proses mengizinkan. |
| Sleeping | Akun tersimpan tetapi WebView tidak aktif | Lepaskan resource rendering bila aman; pertahankan profil/login yang persisten. |
| Recovering | Sesi perlu dipulihkan | Pulihkan profil yang benar dan state UI yang memang bisa dipulihkan. |
| Error | Sesi gagal dibuka | Tampilkan retry serta alasan, tanpa membuka akun lain. |

- Jangan inisialisasi WebView semua akun saat start.
- Gunakan cache/standby terbatas dan adaptif berdasarkan perangkat; angka maksimum ditentukan melalui pengukuran, bukan batas yang diklaim saat brainstorming.
- Tangani low-memory, render-process crash, konfigurasi perangkat, background/foreground, dan teardown yang aman.
- Hindari menjanjikan pemulihan DOM, draf, atau state situs eksternal jika situs/WebView tidak mendukungnya. Pertahankan data lokal yang menjadi tanggung jawab SwitchShelf; jelaskan bila halaman harus dimuat kembali.
- Pengelolaan group session harus mempertimbangkan konkurensi dan keterbatasan proxy process-wide.

**Kriteria penerimaan:** menambah jumlah akun tersimpan tidak otomatis menaikkan jumlah WebView hidup; sesi yang tidur dapat dibuka kembali tanpa tercampur dan tanpa login ulang yang tidak perlu.

### 5.4 Quick Account Switcher — requirement CORE-03

**UI:** saat akun dibuka, tampilkan akun aktif dan status VPN pada toolbar. Tombol Ganti akun tersedia di bawah. Ketika ditekan, tampilkan bottom sheet dengan pencarian, akun yang sedang dipilih, status login, dan kartu ringkas 3 kolom.

Alur:

1. Pengguna membuka akun A.
2. Pengguna memilih Ganti akun.
3. Pengguna memilih akun B pada sheet.
4. Session Manager mengaktifkan profil B sesuai kebijakan izolasi dan lifecycle.
5. Network Policy Manager memastikan rute yang benar sebelum request akun B.
6. UI beralih ke sesi B dan memperbarui indikator; kegagalan menampilkan error yang jelas.

- Pertahankan koneksi VPN jika profil VPN tetap sama.
- Cegah UI menyatakan B aktif sebelum rute dan profil yang tepat siap.
- Menampilkan akun belum login harus mengarahkan ke alur login normal, bukan menyatakan sesi siap.
- Lindungi perpindahan cepat berulang dari race condition dan stale callback.
- Draf yang dimiliki SwitchShelf disimpan per account ID. Draf pada halaman layanan eksternal bergantung dukungan situs dan WebView.
- Jika switching perlu menunggu proxy yang berbeda, tampilkan loading; jangan mengirim request memakai rute akun lama.

**Kriteria penerimaan:** perpindahan A → B → A mempertahankan identitas sesi; pembatalan, timeout, dan VPN gagal tidak menghasilkan sesi atau rute yang salah.

---

## 6. Network Manager, Proton VPN dan WireGuard

### 6.1 Tujuan — requirement NET-01

Tambahkan VPN opsional dengan koneksi satu klik untuk SwitchShelf Android. Pengguna tidak perlu menyewa atau mengelola server sendiri apabila menggunakan konfigurasi sah dari penyedia VPN yang mendukung standar WireGuard.

**Pilihan penyedia:** Proton VPN sebagai rekomendasi awal, bukan integrasi yang telah tersertifikasi. Proton VPN menyediakan panduan konfigurasi WireGuard untuk klien pihak ketiga; pengguna harus membuat/mengunduh profil melalui akun penyedia. Paket gratis memiliki batas fitur dan pilihan server. Ketersediaan lokasi tiap akun juga mengikuti kebijakan terkini penyedia. Jangan menanam daftar endpoint permanen atau menjanjikan akses ke semua negara.

Rujukan teknis (verifikasi ulang sebelum implementasi):

- [Proton VPN — WireGuard configurations](https://protonvpn.com/support/wireguard-configurations)
- [Proton VPN — WireGuard manual Android](https://protonvpn.com/support/wireguard-manual-android)
- [Proton VPN — batas pergantian server Free](https://protonvpn.com/support/change-server-free-plan)
- [Android VPN developer guide](https://developer.android.com/develop/connectivity/vpn)
- [Android VpnService](https://developer.android.com/reference/android/net/VpnService)

SwitchShelf tidak menyediakan infrastruktur server VPN sendiri dalam scope ini. Jangan menggunakan VPN Gate/server sukarelawan sebagai default bagi akun yang menyimpan sesi login. Jangan mengklaim audit keamanan Proton berlaku otomatis pada klien SwitchShelf.

### 6.2 Setup awal dan koneksi sekali klik

**Pertama kali:**

1. Buka Setelan → Proton VPN.
2. Pengguna mendapatkan file WireGuard .conf resmi dari akun penyedia.
3. Impor file dari penyimpanan lokal dan validasi struktur serta endpoint.
4. Simpan profil dan pilih profil default.
5. Minta izin VPN melalui dialog Android resmi saat pengguna menyambungkan.
6. Mulai tunnel dengan WireGuard backend yang teruji.
7. Verifikasi status tunnel dan rute sesuai kebijakan sebelum menyatakan terhubung.

**Selanjutnya:** tombol Power menggunakan profil default/terakhir dan izin yang masih berlaku. Apabila diperlukan izin ulang, profil tidak valid, kredensial dicabut, atau koneksi gagal, tampilkan tindakan perbaikan.

Jangan membuat akun penyedia secara otomatis, menanam token, menggunakan API privat tanpa izin, atau membagikan satu private key ke semua pengguna. Pemilihan negara berdasarkan profil yang benar-benar telah tersedia, bukan daftar negara semu.

### 6.3 UI/UX VPN

- Dashboard: bar ringkas penyedia, lokasi profil, status, serta tombol Power.
- Setelan → Proton VPN: tombol Connect/Disconnect besar, profil yang diimpor, protokol, cakupan, Kill Switch, dan Auto Connect.
- Pilih/ganti profil saat disconnected atau melalui transisi yang aman; informasikan bahwa tunnel perlu dibentuk ulang.
- Saat membuka sesi akun, status VPN terlihat pada toolbar; jangan menampilkan label Connected bila sekadar toggle aktif.
- Profil: nama lokal, label negara, asal konfigurasi, status validitas; tampilkan kunci yang diperlukan hanya dalam bentuk tersamarkan.
- Tidak ada angka latency, IP publik, atau lokasi yang diklaim nyata apabila belum diverifikasi.

### 6.4 State machine VPN

```mermaid
stateDiagram-v2
  [*] --> Unconfigured
  Unconfigured --> Disconnected: profil valid
  Disconnected --> PermissionRequired: izin belum tersedia
  PermissionRequired --> Connecting: pengguna mengizinkan
  PermissionRequired --> Disconnected: ditolak
  Disconnected --> Connecting: profil dan izin valid
  Connecting --> Connected: tunnel dan rute terverifikasi
  Connecting --> Error: gagal atau timeout
  Connected --> Reconnecting: perubahan jaringan
  Reconnecting --> Connected: koneksi pulih
  Reconnecting --> Error: gagal
  Connected --> Disconnecting: putuskan
  Disconnecting --> Disconnected
  Error --> Connecting: retry
  Error --> Disconnected: batalkan
  Disconnected --> Unconfigured: profil dihapus
```

Saat VPN diwajibkan menurut kebijakan jaringan dan state tidak Connected, SwitchShelf harus membatasi operasi jaringan sesuai kemampuan yang dapat dibuktikan. Bedakan pemutusan sengaja, koneksi gagal, dan persetujuan membuka jaringan normal.

### 6.5 Routing dan interaksi proxy — requirement NET-02 (kritis)

- Mode utama yang direkomendasikan adalah **App-Only VPN**: target package SwitchShelf melalui mekanisme resmi per-app VPN Android.
- Android pada umumnya membatasi satu koneksi VPN sistem aktif per pengguna/profil perangkat. Beri tahu pengguna bahwa VPN lain dapat terpengaruh; jangan mematikan aplikasi VPN lain secara diam-diam.
- Per-app VPN bekerja pada package, bukan identitas akun di dalam WebView; tidak otomatis menyediakan satu negara VPN berbeda untuk setiap akun.
- Proxy existing tetap didukung. Proxy per-account memiliki prioritas atas proxy global sesuai perilaku existing yang terverifikasi.
- Android proxy WebView dapat berlaku process-wide. Jangan mengasumsikan akun dengan proxy berbeda bisa berjalan paralel dengan aman. Audit ProxyRelay, penggunaan proxy, concurrency, dan cache rute sebelum mengizinkan paralelisme.
- Jika isolasi rute bersamaan tidak dapat dijamin, serialisasi operasi, tahan request, atau blokir kombinasi yang tidak didukung.

| Kebijakan | Rute yang diharapkan | Ketika gagal |
|---|---|---|
| Tidak ada VPN/proxy wajib | Jaringan normal | Tampilkan kegagalan jaringan. |
| VPN wajib aktif | SwitchShelf → VPN → tujuan | Blokir request sampai tunnel/rute valid. |
| VPN tidak aktif, proxy akun valid | SwitchShelf → proxy akun → tujuan | Fail-closed untuk proxy yang diwajibkan. |
| Proxy global, tanpa proxy akun | SwitchShelf → proxy global → tujuan | Fail-closed bila proxy tersebut wajib. |
| VPN + proxy | SwitchShelf → VPN → proxy efektif → tujuan, jika dibuktikan | Blokir kombinasi yang gagal atau belum didukung. |

Rute merupakan target desain, bukan perilaku yang sudah terbukti. Hindari routing loop: socket tunnel harus menggunakan jaringan sesuai kebutuhan backend dan mekanisme VpnService yang benar. Uji DNS, IPv4/IPv6, login redirects, download, WebView background, dan relay proxy; evaluasi kebutuhan foreground notification sesuai versi Android.

### 6.6 Keamanan VPN — requirement NET-03

- Gunakan library WireGuard yang dipelihara; evaluasi lisensi, ABI, versi, ukuran binary, keamanan dan kompatibilitas Android sebelum memilih dependency.
- Simpan private key dan konfigurasi terenkripsi dengan proteksi Android Keystore; jangan menampilkan di log, crash reports, clipboard otomatis, atau backup biasa.
- Jangan mengirim kredensial ke server SwitchShelf atau analytics.
- Pertimbangkan Android always-on/lockdown bila sesuai; jelaskan batas App-Only VPN.
- Kill Switch tidak boleh diklaim 100% melindungi seluruh perangkat jika aplikasi hanya mengendalikan sebagian lalu lintas. Validasi kemungkinan bypass, DNS/IPv6, app background, crash, dan network handoff.
- Auto Connect bersifat opt-in, mengikuti persetujuan Android dan pilihan pengguna; menangani permission revoked dan VPN lain dengan pesan yang tepat.
- Auto Reconnect harus terbatas dengan backoff, tidak melakukan retry tanpa henti, dan mengikuti kebijakan kegagalan yang aman.

---

## 7. Quota Engine dan total persentase

### 7.1 Requirement QUOTA-01

Free plan dan Additional tokens dapat mempunyai denominasi, kapasitas, atau aturan reset yang berbeda. Data yang tidak sebanding tidak boleh dicampur. Total persentase dalam grid hanya dihitung ketika keduanya terukur dalam satuan kompatibel dan kapasitas gabungannya tersedia.

```text
remainingTotal = remainingFree + remainingAdditional
capacityTotal  = capacityFree  + capacityAdditional

totalPercent = remainingTotal / capacityTotal * 100
```

Prasyarat:

- Remaining dan capacity adalah nilai valid, non-negatif, satuan sama, serta berasal dari semantik kuota yang kompatibel.
- Denominator lebih besar dari nol.
- Jangan menjumlahkan dua persentase atau mengambil rata-rata tanpa bobot kapasitas yang benar.
- Jika salah satu metrik tidak tersedia, tidak kompatibel, atau kapasitasnya tidak diketahui, tampilkan "—" / "Data total belum tersedia". Monitor tetap menunjukkan informasi yang valid secara terpisah.
- Jika data berada di luar rentang normal, jangan diam-diam mengubah angka mentah; markir sebagai perlu validasi. Progress visual dapat dibatasi 0–100 setelah validasi.
- Kuota layanan non-Muse tidak dinormalisasi ke kuota Muse tanpa sumber resmi yang mendukung.

**Contoh demo, bukan data produksi:** 850/1.000 token gratis dan 620/1.000 token tambahan menghasilkan 1.470/2.000 = 73,5% (dibulatkan 74% pada kartu). Kapasitas 1.000 tersebut hanyalah asumsi preview. Audit data aktual untuk mengetahui apakah perhitungan agregat dapat dilakukan.

### 7.2 Freshness dan health

Setiap snapshot menyertakan accountId, sumber, waktu pengambilan, status refresh, nilai yang tersedia, dan alasan error. Optimalkan refresh dengan cache/TTL dan deduplikasi request, dengan nilai TTL ditentukan hasil audit. Hindari memperbarui WebView seluruh akun tanpa batas.

### 7.3 Kriteria penerimaan

- Formula benar untuk kapasitas yang berbeda.
- Nilai 0 valid dibedakan dari unknown.
- Data stale terlihat jelas.
- Kartu kecil dan Monitor memakai snapshot yang konsisten.
- Dua jenis kuota selalu ditampilkan terpisah di Monitor.
- Tidak ada total palsu saat hanya persentase parsial tersedia.

---

## 8. Skill Manager

### 8.1 Requirement SKILL-01 — library lokal terpusat

Tambahkan menu Skill Manager pada Setelan. Port konsep model desktop yang kompatibel setelah audit, bukan menyalin logic TypeScript secara buta. Android yang diperiksa sudah memiliki GroupSharedSkill/manual snippet per grup; library baru perlu dapat merujuk/mengimpor skill tersebut dan mempertahankan perilaku existing.

Fitur utama:

1. Daftar skill dengan nama, deskripsi, kategori/sumber bila tersedia, scope, status.
2. Toggle enable/disable lokal tanpa penghapusan.
3. Pencarian nama, deskripsi, dan scope serta filter Semua/Aktif/Nonaktif.
4. Create dan Edit skill.
5. Impor file SKILL.md (validasi, tinjau isi, konfirmasi, lalu simpan dalam keadaan nonaktif secara default).
6. Ekspor SKILL.md; jika menyertakan konfigurasi lokal, gunakan format backup berversi terpisah agar Markdown standar tidak ambigu.
7. Scope Global, Per Account, Group Chat, dan Manual.
8. Quick Skill melalui tombol / Skills atau shortcut / dalam composer yang didukung (Muse sebagai target awal).

### 8.2 Model konseptual

```text
SkillRecord
  id                   stable UUID
  name                 display name
  slug                 unique or collision-resolved shortcut
  description          human-readable description
  content              plain Markdown/instructions
  category             optional
  enabled              boolean
  scope                global | account | group_chat | manual
  targetAccountId      nullable; required for account scope
  targetGroupId        nullable; rule for all groups must be explicit
  source               builtin | imported | created
  version              local revision
  createdAt / updatedAt
```

Nama scope desktop aktual mencakup global, muse_chat, group_chat. Model baru di atas merupakan usulan Android dan membutuhkan pemetaan kompatibilitas yang disengaja. Jangan mengubah schema existing tanpa migrasi dan pengujian round-trip. Gunakan referensi ID stabil, bukan label/nama akun atau posisi kartu.

### 8.3 Scope dan eksekusi

| Scope | Akses yang direncanakan |
|---|---|
| Global | Tersedia pada semua akun Muse yang kompatibel. |
| Per Account | Hanya pada akun Muse yang dipilih. |
| Group Chat | Hanya pada grup yang dipilih atau seluruh grup jika pengguna memilih opsi itu secara eksplisit. |
| Manual | Tidak diterapkan otomatis; hanya dipilih melalui tindakan pengguna. |

- Toggle enabled mengendalikan ketersediaan/penerapan **skill lokal** SwitchShelf.
- Jangan menganggap fitur ini dapat melihat atau menonaktifkan skill yang dipasang pada server layanan AI eksternal. Untuk itu diperlukan API/integrasi resmi masing-masing layanan.
- Scope tidak otomatis menjalankan prompt. Tahap awal: pengguna memilih skill → lihat instruksi → sisipkan ke draf; tidak langsung mengirim.
- Untuk group chat, daftar skill yang aktif/terpilih ditampilkan sebagai bagian konfigurasi pesan/grup. Jangan menimpa role/context yang sudah ada. Scope dan aturan konflik/injeksi ditetapkan sebelum mengintegrasikan pengiriman grup.
- Nonaktifkan shortcut pada composer layanan yang tidak didukung. Situs eksternal dapat berubah; fallback ke preview/copy/manual yang jelas.

### 8.4 Impor dan ekspor SKILL.md

Format minimum yang ditargetkan:

```markdown
---
name: fact-check
description: Memeriksa klaim dan ketidakpastian.
---

Periksa setiap klaim, pisahkan fakta dari asumsi, dan jelaskan sumber
serta keterbatasan jawaban.
```

- Validasi encoding dan ukuran, nama/slug, frontmatter, jenis field, isi, duplikasi, dan versi format.
- Tangani Markdown biasa tanpa frontmatter secara eksplisit; pengguna dapat memberikan nama dan metadata.
- Untuk file tidak valid/terlalu besar, beri pesan tanpa menghapus existing skill.
- Parse dengan aman; jangan menjalankan kode, HTML, script, macro, atau perintah dari file skill.
- Render sebagai teks/Markdown yang disanitasi; jangan meneruskan data rahasia tanpa persetujuan.
- Impor tidak otomatis memungkinkan akses tools, file, jaringan, auto-approve, atau webhook.
- Konflik nama/slug: minta konfirmasi overwrite, buat salinan, atau ganti nama.
- Ekspor individual tidak menyertakan private tokens, cookies, konfigurasi VPN/proxy, atau instruksi lain di luar skill yang dipilih. Backup lengkap skill mengikuti schema yang terdokumentasi.

### 8.5 UI/UX Skill Manager

- Header: jumlah terpasang dan aktif.
- Search + filter chips.
- Tombol Buat Skill dan Impor .md.
- Kartu skill ringkas: ikon, nama, deskripsi, scope, dan toggle.
- Tap kartu membuka editor dengan nama, deskripsi, instruksi, scope, target scope, status enabled, dan tindakan ekspor.
- Di sesi Muse tersedia / Skills; tampilkan skill eligible saja. Pengguna dapat meninjau instruksi sebelum menambahkan ke draf.
- State kosong, hasil pencarian kosong, impor gagal, dan skill nonaktif terlihat jelas.
- Aksi edit/import tidak boleh menghilangkan draf tanpa konfirmasi.

### 8.6 Kriteria penerimaan

- Toggle bertahan setelah restart pada aplikasi produksi.
- Skill nonaktif tidak muncul dalam quick picker dan tidak masuk workflow yang baru.
- Per Account mencegah skill muncul pada akun lain.
- Group scope mencegah skill digunakan dalam grup lain tanpa pilihan eksplisit.
- Scope Manual tidak auto-inject.
- Impor/ekspor round-trip menjaga isi instruksi dan metadata yang dijanjikan.
- Impor instruksi tidak pernah menghasilkan eksekusi otomatis, izin baru, atau pengiriman data.
- Migrasi skill grup lama tidak kehilangan isi/status enabled.
- Quick picker bekerja dengan session switching tanpa merusak draf akun lain.

### 8.7 Plugin Manager (usulan setelah Skill Manager stabil)

Skill adalah instruksi; plugin dapat memuat tindakan otomatis, koneksi eksternal, atau konfigurasi perilaku. Plugin Manager harus menjadi modul terpisah dengan permission model, konfirmasi aksi penting, sumber yang jelas, log peristiwa yang aman, serta disable/revoke.

Jangan menganggap enable untuk skill memberi izin plugin. Jangan memperluas auto-approve dari email/pembayaran/penghapusan/aksi sensitif tanpa evaluasi dan persetujuan eksplisit. Fitur auto-approve existing harus dipertahankan sesuai batasannya.

---

## 9. Keamanan, privasi, storage dan backup

### 9.1 Threat model awal — requirement SEC-01

| Risiko | Kontrol/mitigasi yang direncanakan |
|---|---|
| Cookies tercampur | Isolasi profile, ID stabil, uji domain sama dan restart. |
| Kebocoran private key VPN/proxy | Storage terenkripsi, Keystore, redaction log, tidak ikut ekspor biasa. |
| VPN/proxy gagal lalu fallback | Network policy eksplisit, fail-closed untuk koneksi wajib, pesan UI. |
| Skill berbahaya dari luar | Impor nonaktif, review, sanitasi, tidak menjalankan instruksi sebagai kode. |
| Akses perangkat tanpa izin | App Lock opsional, perlindungan background preview sesuai kebutuhan pengguna. |
| Backup dicuri | Pertahankan opsi backup terenkripsi, edukasi bahwa backup login sensitif, hindari backup plaintext default. |
| Race condition saat switching | Serialisasi atau token generasi, reset/cancel callback stale, verifikasi rute. |
| Dependency kompromi | Review library, lisensi, versi pinning, update dan vulnerability review. |
| Kebocoran via diagnostik | Log minimal, redaction, ekspor diagnostik atas tindakan pengguna. |

### 9.2 App Lock — usulan prioritas tinggi

- PIN atau biometrik dengan API Android resmi, berikut fallback yang aman.
- Aktifkan hanya atas persetujuan pengguna; konfigurasi auto-lock sesuai batas waktu dan background.
- Jangan membuat mekanisme autentikasi sendiri yang tidak teruji.
- Tidak menyimpan PIN plaintext.
- UI di Setelan → Keamanan; status, pengaturan waktu kunci, dan metode pemulihan yang jelas.
- Evaluasi perilaku saat perangkat tidak mendukung biometrik atau ketika pengguna kehilangan akses. Detail recovery belum disepakati.

### 9.3 Backup dan migrasi — requirement SEC-02

- Pertahankan kompatibilitas format .musebackup dan JSON sesuai baseline.
- Verifikasi format lama dengan fixture yang tidak berisi rahasia pengguna nyata.
- Gunakan schemaVersion dan migrasi bertahap serta dapat dipulihkan.
- Jangan mengimpor proxy/VPN secret secara diam-diam jika format existing sengaja tidak membawa pengaturan tersebut.
- Pengaturan sensitif jaringan tetap lokal secara default. Ekspor skill terpisah dari cookie backup.
- Sebelum migrasi destruktif, siapkan salinan cadangan, verifikasi data, dan sediakan rollback yang didukung.
- Simpan backup terenkripsi sesuai kontrak existing; jika format perlu diperluas, lakukan versioning, periksa kompatibilitas platform, dan dokumentasikan.
- Pengguna harus diberi peringatan sebelum ekspor cookies karena file dapat memberikan akses sesi login.

### 9.4 Diagnostik dan observability

- Health check lokal untuk kompatibilitas WebView, status profil/rute, error koneksi, dan freshness kuota.
- Gunakan kode error terstruktur dan log minimal.
- Jangan log cookies, header auth, private key, prompt/draf sensitif, file skill pribadi, atau URL sensitif.
- Telemetri eksternal tidak default; jika kelak diusulkan, perlu persetujuan privacy review dan opt-in yang jelas.
- Sediakan informasi yang dapat digunakan pengguna untuk memperbaiki masalah tanpa harus membuka kredensial.

---

## 10. Performa dan reliabilitas

### Requirement PERF-01

Baseline pengukuran harus direkam sebelum dan sesudah perubahan dengan perangkat nyata dan skenario yang sama.

| Metrik | Cara evaluasi |
|---|---|
| Cold/warm startup | Waktu sampai dashboard dapat dipakai. |
| Switching akun | Waktu sampai profil dan rute siap, termasuk akun sleeping. |
| RAM | PSS/heap, jumlah WebView hidup, kondisi 1/9/lebih banyak akun tersimpan. |
| CPU/baterai | Idle, foreground, background, refresh quota, VPN hidup/mati. |
| Stabilitas | Crash, ANR, OOM, proses WebView berhenti, network retry. |
| Respons UI | Scroll grid, gesture kartu, filter, search, bottom sheet. |
| Network | VPN connect/reconnect, proxy, waktu tunggu, penyelesaian request. |

Belum ditetapkan angka target final karena belum ada hasil benchmark. Setelah baseline tersedia, dokumentasikan target terukur dan regression budget untuk perangkat RAM rendah dan versi Android yang didukung. MVP wajib menghindari regresi kritis pada sesi, keamanan, dan penggunaan sumber daya.

### Strategi

- Lazy load dan caching dibatasi.
- Tidak melakukan polling berat ketika background tanpa alasan.
- Deduplicate refresh dan koneksi; gunakan backoff.
- Batalkan operasi yang tidak lagi relevan ketika user berpindah akun.
- Jangan menjalankan browser untuk semua akun.
- Pertimbangkan pembatas group concurrency yang aman.
- Gunakan daftar virtualisasi/RecyclerView bila jumlah akun atau skill meningkat, bila sesuai stack existing.

---

## 11. Roadmap dan gates

Urutan di bawah adalah rekomendasi. Feature branch/PR hanya boleh dibuat setelah persetujuan pengguna. Estimasi durasi belum diberikan karena ukuran pekerjaan harus ditentukan melalui audit.

| Tahap | Pekerjaan | Gate sebelum lanjut |
|---|---|---|
| 0 — Audit read-only | Review arsitektur, build workflow, model data, WebView, proxy, backup, skill desktop/grup, dependensi. Catat baseline commit dan risiko. | Temuan dan prioritas diterima pengguna. |
| 1 — Fondasi keamanan & sesi | Perbaiki isolasi, lifecycle, storage, rute proxy, kompatibilitas dan error handling. | Uji isolasi, recovery, backup, routing sukses. |
| 2 — Redesign dasar + Quick Switcher | Implementasi design tokens, komponen, dashboard, grid, Monitor, sesi akun dan switching. | Visual QA light/dark, aksesibilitas dan switching. |
| 3 — Network Manager + VPN | State machine, impor profil, WireGuard, App-Only VPN, validasi rute, kill switch dan reconnect. | Uji pada perangkat nyata termasuk failure/leak; jangan aktifkan klaim perlindungan sebelum lulus. |
| 4 — Quota Engine | Normalisasi snapshot, hitung total hanya ketika valid, freshness dan Monitor. | Uji formula, unknown, kapasitas berbeda, stale. |
| 5 — Skill Manager | Library lokal, CRUD/toggle/import/export, scope, quick picker, migrasi skill grup. | Validasi data, scope, pesan eksplisit, round-trip/migrasi. |
| 6 — Stabilitas dan rilis | Benchmark, crash recovery, pengujian integrasi, regresi, APK internal. | Rilis hanya setelah persetujuan hasil QA. |
| 7 — Pengembangan lanjutan | App Lock, favorit/grouping, notifikasi, riwayat kuota, plugin manager, widget. | Spec dan UI/UX baru disetujui sebelum perubahan. |

Catatan: Quota Engine dapat dikerjakan sebelum UI-02 bila audit menunjukkan data agregat belum tersedia; App Lock dapat dipercepat bila audit menemukan kebutuhan keamanan prioritas. Urutan tidak kaku, tetapi setiap perubahan tetap mempunyai gate.

### Definisi tanggung jawab implementasi

Untuk setiap fitur, buat spesifikasi perubahan yang menjelaskan tujuan, UI/UX, risiko, perubahan domain/storage, pengujian, migrasi, dan rollback. Gunakan perubahan minimum yang dapat dipertanggungjawabkan. Gabungkan fungsi baru setelah review; jangan menambah dependency atau mengubah perilaku global tanpa alasan.

---

## 12. Checklist pengujian

### A. Build dan regresi dasar

- [ ] Build APK debug dengan toolchain repository yang diverifikasi.
- [ ] Jalankan test/statik existing, kemudian test baru.
- [ ] Build APK internal/release sesuai workflow dan signing yang telah disetujui.
- [ ] Uji instalasi baru dan upgrade dari versi lama yang kompatibel tanda tangan.
- [ ] Verifikasi tidak ada APK yang dipublikasikan otomatis selama tahap brainstorming.
- [ ] Layanan existing, login, logout, backup, grup dan proxy tetap berfungsi.

### B. UI/UX

- [ ] Dashboard dengan 0, 1, 9, dan lebih dari 9 akun.
- [ ] Light, Soft Dark, dan system theme bila dipertahankan.
- [ ] Portrait, font scale, layar kecil, TalkBack, keyboard, dan target sentuh.
- [ ] Nama akun/skill panjang, bahasa Indonesia dan Inggris.
- [ ] Empty/loading/offline/error/unknown states.
- [ ] Tidak ada teks terpotong, overlap, atau navigasi tanpa aksi.

### C. Session & Quick Switcher

- [ ] Dua profil akun di domain yang sama tidak bocor satu sama lain.
- [ ] A → B → A cepat, dengan dan tanpa VPN/proxy.
- [ ] Draf lokal berbeda per akun; draf asing tidak tersalin.
- [ ] Akun yang belum login ditandai dengan benar.
- [ ] Background > foreground, low-memory, restart, dan crash WebView.
- [ ] Switching ketika network state berubah tidak memakai rute yang salah.
- [ ] Penghapusan akun tidak menghapus sesi akun lain.

### D. VPN dan proxy

- [ ] Impor .conf valid, invalid, duplicate, key hilang, profile expired/revoked.
- [ ] Izin VPN pertama kali, ditolak, dicabut, dan VPN lain aktif.
- [ ] Connect/Disconnect satu klik dengan profil yang sudah siap.
- [ ] App-only routing: lalu lintas aplikasi yang tidak dipilih tidak ikut tunnel.
- [ ] VPN gagal saat sesi aktif: fail-closed jika diwajibkan.
- [ ] Wi-Fi ↔ mobile network, airplane mode, reconnect/backoff.
- [ ] Uji endpoint/IP publik menggunakan perangkat dan server yang diizinkan.
- [ ] Uji DNS, IPv6, koneksi background dan crash.
- [ ] Proxy akun/global/default dan VPN+proxy; cek route aktual.
- [ ] Paralel group session dengan proxy berbeda tidak mencampur rute.
- [ ] Private key tidak muncul dalam log, ekspor biasa, error atau UI debug.
- [ ] Foreground service notification dan penghentian service konsisten.

### E. Quota

- [ ] Kapasitas sama dan berbeda menghasilkan persentase berbobot yang benar.
- [ ] Unknown, stale, 0 valid, kapasitas nol, unit berbeda, data invalid.
- [ ] Monitor mempertahankan kedua metrik.
- [ ] Kartu kecil menunjukkan total atau unavailable yang jujur.
- [ ] Akun non-Muse tidak punya progress kuota palsu.

### F. Skill Manager

- [ ] Create/Edit, pencarian, filter, toggle, dan persistence.
- [ ] Impor SKILL.md valid, tanpa metadata, malformed, terlalu besar, slug duplikat.
- [ ] Review sebelum enable; tidak ada eksekusi, pengiriman, atau izin otomatis.
- [ ] Ekspor/round-trip Markdown dan backup bila didukung.
- [ ] Scope global, per akun, per grup, manual, dan disabled.
- [ ] Shortcut / hanya muncul pada layanan/composer yang didukung.
- [ ] Penyisipan instruksi hanya pada draf dan sesi yang benar.
- [ ] Migrasi skill grup lama dan kontrak desktop bila relevan.

### G. Security, recovery dan performance

- [ ] Backup legacy dan restore, tanpa log atau kebocoran data sensitif.
- [ ] Verifikasi keamanan penyimpanan dan schema migrasi.
- [ ] RAM, CPU, baterai, waktu startup, switching, ANR/crash.
- [ ] Device Android versi minimum dan target yang relevan, termasuk RAM rendah.
- [ ] Uji stabilitas setelah app kill, reboot, perubahan jaringan.
- [ ] Tidak ada regresi keamanan tinggi sebelum rilis internal/produksi.

## 13. Fitur lanjutan (belum disepakati detail)

| Fitur | Manfaat | Prioritas usulan | Ketergantungan |
|---|---|---|---|
| App Lock | Melindungi akses aplikasi | Tinggi | Threat model dan recovery yang benar. |
| Favorit/pinning | Akses akun yang sering digunakan | Menengah | ID stabil dan sorting. |
| Pengelompokan/tag akun | Mempermudah skala banyak akun | Menengah | Model data dan UX grid. |
| Notifikasi kuota rendah | Menghindari kehabisan kuota | Menengah | Quota Engine yang valid, izin notifikasi. |
| Riwayat penggunaan kuota | Tren harian/mingguan | Menengah | Snapshot historis yang nyata, retensi dan cap storage. |
| Plugin Manager | Mengatur integrasi/otomatisasi | Menengah | Permission model dan Skill Manager stabil. |
| Widget Android | Ringkasan info akun/kuota | Rendah | Privacy lock screen, data valid, energi. |
| Tema/warna kartu kustom | Personalisasi | Rendah | Design tokens dan uji kontras. |

Fitur tambahan tidak boleh menambah kepadatan dashboard. Setiap feature spec mencakup UI/UX, state, accessibility, keamanan, performa, kompatibilitas, dan acceptance criteria.

---

## 14. Keputusan yang masih perlu divalidasi

- [ ] Apakah sumber data Muse menyediakan remaining dan capacity absolut dalam satuan sama untuk kedua jenis kuota?
- [ ] Bagaimana mekanisme proxy process-wide saat ini berinteraksi dengan WebView multi-profile dan group concurrency?
- [ ] Dependency/backend WireGuard mana yang kompatibel dengan minSdk, ABI, lisensi, dan build existing?
- [ ] Apakah App-Only VPN bersama kill switch dapat dibuktikan fail-closed untuk jalur trafik yang relevan, termasuk kondisi crash?
- [ ] Bagaimana format backup/migrasi skill antara Android dan desktop, dan bagaimana scope baru dipetakan?
- [ ] Fitur apa yang dapat dipulihkan setelah WebView dieviction, dan apa yang bergantung pada situs pihak ketiga?
- [ ] Apakah App Lock akan masuk ke MVP, dan bagaimana recovery dilakukan?
- [ ] Apakah integrasi shortcut / dapat dipasang dengan stabil pada Muse composer tanpa bergantung pada selector yang rapuh dan tanpa mengubah halaman yang tidak didukung?
- [ ] Apakah data existing boleh disimpan lintas perangkat pada fitur baru atau tetap lokal?
- [ ] Apa acceptance target kinerja yang realistis berdasarkan baseline perangkat?

## 15. Definition of Done

Sebuah fitur dinyatakan siap rilis hanya ketika:

1. Kebutuhan pengguna dan batasan fitur terdokumentasi serta disetujui.
2. UI/UX selaras dengan desain yang disepakati dan memiliki state sukses/gagal/empty/disabled yang benar.
3. Logika domain, security, privacy, performa, dan kompatibilitas direview.
4. Test relevan lulus, termasuk device test untuk WebView dan VPN.
5. Data lama aman dan migrasi/rollback terdokumentasi.
6. Tidak ada klaim keamanan atau kemampuan yang belum terbukti.
7. Perubahan berada pada branch yang sesuai, ditinjau, dan publikasi hanya setelah persetujuan.

## 16. Langkah selanjutnya

**Mulai dengan audit fundamental read-only terhadap repository Android dan kode desktop yang menjadi referensi.** Hasil audit memuat inventaris fitur nyata, diagram dependensi, potensi masalah, risiko security/performa, prioritas pembenahan, serta rencana test. Setelah hasil audit disetujui, buat roadmap implementasi yang lebih rinci dan proposal perubahan per modul.

Tidak ada kode GitHub yang diubah untuk menghasilkan dokumen ini. Preview UI/UX menggunakan akun, profil VPN, token, dan skill contoh. Interaksi preview menunjukkan alur desain, bukan bukti koneksi VPN, WebView, persistensi, atau eksekusi skill produksi.

---

*End of specification.*
