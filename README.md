# Gaze Tracker (Android) v8

Analisis arah pandang dari video. Engine lama (heuristik 2D) diganti model mata 3D.

## Cara kerja
1. **Ekstraksi (sekali per video):** dekode berurutan hingga 30 fps (MediaCodec), lalu MediaPipe FaceLandmarker
   (478 landmark, blendshape mata, matriks pose kepala) dan ObjectDetector EfficientDet-Lite2 (tiap 6 frame).
2. **Arah mata:** bola mata 3D diproyeksikan dengan pose kepala, digabung dengan blendshape
   (vertikal terutama dari blendshape, karena landmark iris hampir tidak bergerak naik-turun).
3. **Analisis offline:** deteksi kedipan, segmentasi fiksasi/saccade, kalibrasi otomatis (termasuk dari gerak VOR),
   pemilihan mata utama berdasarkan sisi wajah yang terlihat kamera.
4. **Target:** sinar pandang 3D dicocokkan dengan objek per fiksasi. Tidak ada kunci yang terbawa ke fiksasi berikutnya.
5. **Jarak:** mata ke kamera dari ukuran iris (11,7 mm); mata ke objek dari ukuran lazim kelas objek (perkiraan kasar).

## Kalibrasi (disarankan)
- **Kalibrasi tatap:** jeda di frame saat orang di video menatap lensa, lalu tekan tombolnya.
- **Kalibrasi jarak:** jeda di frame, isi jarak asli kamera ke mata (diukur dengan meteran).
- **Selfie cermin:** centang bila video tersimpan terbalik seperti cermin (label L/R ikut dibalik).

## Keterbatasan
- Satu kamera tanpa sensor kedalaman: semua angka cm adalah estimasi.
- Objek hanya dari 80 kelas COCO (cup, bottle, cell phone, laptop, dll). Benda lain tampil sebagai "tak ada objek dikenali".
- Akurasi arah belum diukur di video nyata; unit test memakai data sintetis.

## Build
Push ke `main` membuat APK (artifact `gaze-tracker-debug-apk`). Model deteksi objek diunduh otomatis oleh Gradle.
Unit test engine (tanpa HP): `./gradlew testDebugUnitTest`.
