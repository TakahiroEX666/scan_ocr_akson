# assets/ — intentionally empty

โปรเจกต์นี้ **ไม่ฝังโมเดลไว้ใน APK** ตามข้อกำหนดของโปรเจกต์
(“assets ให้ผู้ใช้ใส่เองภายใน external storage เท่านั้น”)

ไฟล์ที่ต้องใช้:

- `rec.onnx`
- `rec_charset.json`

สถานที่ที่แอปอ่านจริง:

```
Android/data/com.aksonocr.scan/files/aksonocr/
```

หรือนำเข้าผ่านปุ่ม “นำเข้าโมเดล” ในแอป (SAF) — โค้ดจะคัดลอกเข้าโฟลเดอร์เดียวกัน

ดูรายละเอียดที่ [`../../../../docs/MODELS.md`](../../../../docs/MODELS.md)

ถ้าในอนาคตต้องการใช้ assets จริง ๆ ต้องแก้ `ModelRepository` ให้เพิ่ม fallback
(ปัจจุบันตั้งใจไม่ทำ เพื่อไม่ให้การ build ต้องพึ่งไฟล์ขนาดใหญ่)
