# Gaze Tracker (Android) v5

Upgrade v5:
- **VOR (Vestibulo-Ocular Reflex) Fixation Lock:** saat kepala digerakkan tetapi mata mengunci objek di meja, arah gaze dikompensasi berlawanan rotasi kepala sehingga target tidak gampang loncat/terdistract (`LOCKED`, hijau).
- **Deteksi objek terarah (directional saliency):** memindai area sekitar koridor ray (termasuk objek di atas meja) memakai kontras gradien lokal yang dikali skor kesearahan (`dot^2`).
- **Switch mata utama (`R`/`L`) otomatis & dinamis:** berganti tergantung sudut wajah (`yaw`) dan skor visibilitas retina (`eyeOpen + lebar mata`), dengan hysteresis + cooldown agar tidak berkedip. Panel **Eye detail** dan badge **`PRIMARY / ASSIST`** ikut berubah sesuai mata yang dominan.
