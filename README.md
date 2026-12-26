# Gaze Tracker (Android) v6

Upgrade v6:
- **Fix halu / over-locking:** gating 3 frame stabil (`stableHits >= 3`) sebelum masuk `LOCKED`, radius pelepasan diperketat, dan langsung putus lock saat terdeteksi `SCAN` / saccade (melirik cepat kanan/kiri).
- **Perbaikan pemilihan Primary/Assist (`L`/`R`) di POV samping:** menggunakan **kedalaman Z (`landmark.z()`) + lebar mata piksel + bukaan mata**, sehingga saat kamera di kiri wajah, mata kiri tidak lagi kalah dari mata kanan.
- **Estimasi jarak mata ke objek dalam satuan `cm`:** menampilkan interval tick di garis direksi serta label `XX cm` di tengah garis & badge atas, dihitung dari rasio lebar wajah terhadap kamera (~14.5 cm) + proyeksi panjang ray & sudut pandang.
