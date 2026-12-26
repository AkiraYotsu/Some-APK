# Gaze Tracker (Android) v2

Android Kotlin + MediaPipe Face Landmarker dengan mode **pre-process & smooth replay**:
- Memproses seluruh video dulu (dengan progress bar) dan menyimpan frame + crop mata ke cache lokal
- Playback ulang mulus dengan **Play/Pause**, **Replay**, dan **SeekBar**
- Akurasi lebih stabil: rata-rata **kedua mata (kanan & kiri)** + **EMA smoothing**
- Grafik **Eye movement** menampilkan seluruh timeline + garis indikator posisi playback
