# Gaze Tracker (Android) v7

Upgrade v7:
- **Hapus magnet/anchor lock liar:** garis direksi tidak lagi membelok/menempel paksa ke objek kontras di meja (`NIVEA`/gelas) saat mata tidak menatap ke sana.
- **Konfirmasi pasif saja:** deteksi wajah/objek di ujung ray hanya memberi tanda visual (`OBJECT`/`FACE`), sementara ujung garis tetap mengikuti arah iris + pose.
- **Dominansi R/L lebih seimbang:** bobot `zDiff` diturunkan agar tidak terkunci terus ke satu mata.
