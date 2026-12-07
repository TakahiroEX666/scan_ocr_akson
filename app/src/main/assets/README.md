# assets/

โมเดลถูก **bundle ไว้ใน APK** แล้วที่ `assets/akson_ocr/`:

```
akson_ocr/rec.onnx           (~4.5 MB, Apache-2.0, Remtir/AksonOCR-Lite)
akson_ocr/rec_charset.json   (~27.8 KB, 2455 tokens, index 0 = CTC blank)
```

เหตุผล: แอปต้องเปิดแล้วอ่านสลิปได้ทันที ไม่ควรบังคับให้ผู้ใช้ไปโหลดไฟล์เองทีหลัง
(สัญญาอนุญาต Apache-2.0 อนุญาตให้แจกจ่ายในแอปได้ — ดู `docs/MODELS.md`)

ยัง**เปลี่ยนโมเดลได้โดยไม่ต้อง build ใหม่**: ถ้ามีไฟล์ที่ผู้ใช้นำเข้าเองใน

```
Android/data/com.aksonocr.scan/files/aksonocr/rec.onnx
Android/data/com.aksonocr.scan/files/aksonocr/rec_charset.json
```

`ModelRepository` จะใช้ไฟล์นั้นก่อน assets เสมอ (ดู `status().source`: `imported` / `bundled`)

> ลำดับความสำคัญ: imported > bundled > ไม่มีโมเดล (แจ้งเตือนบนหน้าจอ)
