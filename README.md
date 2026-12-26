# Gaze Tracker (Android) v4

Upgrade v4:
- **1 mata utama + assist mata kedua** (tanpa titik tengah gabungan dua mata)
- **Kompensasi kelopak menyipit / melihat ke bawah** + **side profile / yaw**
- **Target snap ganda**: wajah/mulut lawan bicara (`FACE`) + heuristik kontras/saliency objek di luar wajah (`OBJECT`)
- **LRU bitmap cache** untuk replay & scrubbing `SeekBar` yang lebih enteng
