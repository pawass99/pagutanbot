# Menjalankan PagutanBot

## Struktur lima file Java utama

- `ibot-common/src/main/java/com/ibot/common/Common.java`: konfigurasi bersama, validasi URL, model pekerjaan, autentikasi, dan protokol TCP termasuk transfer stream.
- `ibot-coordinator/src/main/java/com/ibot/coordinator/Coordinator.java`: program coordinator, server socket, antrean, dan sesi worker.
- `ibot-coordinator/src/main/java/com/ibot/coordinator/TelegramBot.java`: penerimaan pesan Telegram, parser perintah, dan pengiriman hasil.
- `ibot-worker/src/main/java/com/ibot/worker/Worker.java`: program worker, konfigurasi, thread pool, dan koneksi ke coordinator.
- `ibot-worker/src/main/java/com/ibot/worker/Downloader.java`: menjalankan yt-dlp, memeriksa hasil, dan menyiapkan caption.

Ketiga file di `src/test/java` terpisah dari lima file utama. Kedua proses harus dijalankan ulang setelah membuat JAR baru.

## Kebutuhan

- Java 21 atau lebih baru.
- Maven untuk membuat JAR.
- `yt-dlp` harus terpasang pada mesin worker dan dapat dijalankan dari `tools.ytdlp.path`.
- FFmpeg hanya diperlukan jika format yang dipilih `yt-dlp` perlu digabungkan atau di-remux.

## Konfigurasi

- Token Telegram disimpan hanya di `config/coordinator.properties`.
- `worker.auth.token` adalah secret terpisah untuk koneksi TCP. Coordinator dan setiap worker harus memakai nilai yang sama. Jangan kirim token atau secret melalui chat.
- Untuk worker di laptop lain, salin `config/worker.properties.example` menjadi `config/worker.properties`, isi secret yang sama, lalu ubah `coordinator.host` ke alamat IP laptop coordinator di jaringan lokal.
- Untuk satu laptop, gunakan alamat loopback pada kedua proses seperti pada perintah di bawah.
- Jangan buka port worker ke internet. Koneksi TCP ini belum memakai TLS dan ditujukan untuk jaringan lokal tepercaya.

## Build dan jalankan

Untuk menjalankan coordinator dan worker di satu laptop, buka satu terminal dan jalankan:

```sh
./jalankan-bot.sh
```

Skrip membuat JAR terlebih dahulu, lalu menjalankan kedua proses. Log ditampilkan di terminal yang sama. Tekan `Ctrl+C` untuk menghentikan keduanya. Jika port 9090 sudah digunakan, hentikan proses coordinator lama terlebih dahulu.

Untuk menjalankan setiap proses secara terpisah, gunakan langkah berikut.

Jalankan dari folder proyek setelah Maven dan `yt-dlp` tersedia:

```sh
mvn -pl ibot-coordinator,ibot-worker -am package
```

Mulai coordinator, lalu worker di terminal lain:

```sh
COORDINATOR_BIND_HOST=127.0.0.1 java -jar ibot-coordinator/target/ibot-coordinator-0.1.0-SNAPSHOT.jar
```

```sh
COORDINATOR_HOST=127.0.0.1 java -jar ibot-worker/target/ibot-worker-0.1.0-SNAPSHOT.jar
```

Menu perintah dikelola melalui BotFather. Coordinator menangani `/start`, `/help`, dan `/download`.

## Profil BotFather

Deskripsi yang disarankan:

> Kirim tautan video di chat pribadi. Untuk grup, gunakan `/download@PagutanBot <tautan>`.

Tentang:

> Pengunduh video untuk chat pribadi dan grup.

Atur melalui `/setdescription` dan `/setabouttext` di BotFather. Biarkan Group Privacy aktif. Bot menerima URL langsung di chat pribadi dan hanya menerima perintah `/download@PagutanBot` di grup.

## Pemakaian

- Chat pribadi: kirim satu URL `http://` atau `https://`.
- Grup: kirim `/download@PagutanBot <tautan>`.
- Hasil maksimum 48 MiB. Tautan ke alamat localhost/jaringan privat ditolak.
- Dukungan situs bergantung pada versi `yt-dlp`, ketersediaan video, dan aturan situs sumber.
