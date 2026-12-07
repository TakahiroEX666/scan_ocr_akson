# การเตรียมไฟล์โมเดล (rec.onnx / rec_charset.json)

โปรเจกต์นี้ **ไม่มีไฟล์โมเดลอยู่ใน repo และไม่มีใน `assets/`** (ตามข้อกำหนดของโปรเจกต์)
ผู้ใช้เป็นผู้นำเข้าไฟล์เองในเครื่อง โดยแอปทำงานออฟไลน์ทั้งหมดและไม่ดาวน์โหลดอะไรทั้งสิ้น

## 1. แหล่งไฟล์

| ไฟล์ | ขนาด | ลิงก์ |
|---|---|---|
| `rec.onnx` | ~4.5 MB | <https://huggingface.co/Remtir/AksonOCR-Lite/resolve/main/rec.onnx> |
| `rec_charset.json` | ~27.8 KB | <https://huggingface.co/Remtir/AksonOCR-Lite/resolve/main/rec_charset.json> |

สัญญาอนุญาต: **Apache-2.0** — ดู <https://github.com/Remtir/AksonOCR-Lite>

> ต้องใช้ `rec.onnx` (Thai recognizer) เท่านั้น ไม่ต้องใช้ `det.onnx`, `layout.onnx` ฯลฯ
> เพราะโปรเจกต์นี้ใช้ ML Kit เป็นตัวหา bounding box

## 2. วิธีที่ 1 — นำเข้าผ่านแอป (แนะนำ)

1. เปิดแอป → จะเห็นแบนเนอร์ “ยังไม่มีไฟล์โมเดล (rec.onnx / rec_charset.json)”
2. กด **“นำเข้าโมเดล”**
3. เลือกไฟล์ให้ครบทั้งสองไฟล์ (กดเลือกหลายไฟล์พร้อมกันได้ รองรับ MIME `*/*`)
4. แอปจะคัดลอกเข้าโฟลเดอร์ภายในของแอป แล้วโหลด session ใหม่ทันที

แอปจัดเก็บไว้ที่:

```
Android/data/com.aksonocr.scan/files/aksonocr/rec.onnx
Android/data/com.aksonocr.scan/files/aksonocr/rec_charset.json
```

(ถ้าอุปกรณ์ไม่มี external files dir จะ fallback ไปที่ `filesDir/aksonocr/`)

## 3. วิธีที่ 2 — วางไฟล์เองผ่าน file manager / adb

```bash
adb push rec.onnx        /sdcard/Android/data/com.aksonocr.scan/files/aksonocr/
adb push rec_charset.json /sdcard/Android/data/com.aksonocr.scan/files/aksonocr/
```

หรือคัดลอกผ่าน file manager ไปที่ path เดียวกัน (สร้างโฟลเดอร์ `aksonocr` ถ้ายังไม่มี)
แล้วเปิดแอปใหม่ — สถานะจะเปลี่ยนเป็น “โมเดลพร้อมใช้งาน”

หมายเหตุ: path นี้เป็น app-specific external storage จึงไม่ต้องขอ permission
และไม่ต้องใช้ MANAGE_EXTERNAL_STORAGE

## 4. การตรวจสอบว่าโหลดถูก

- ใน logcat ดูแท็ก `AksonRecognition` จะมีบรรทัดสรุป เช่น

  ```
  rec.onnx input=input [1, 3, 48, -1] type=FLOAT output=output charset=2455 blank=0 LinePreprocessor(h=48, c=3, ...)
  ```

- ตัวเลขเหล่านี้ยืนยันว่าแอปอ่าน **metadata จริง** ของโมเดล ไม่ได้เดาชื่อ input/output
- ถ้า charset ไม่ถูกต้องจะขึ้น `IllegalArgumentException` ที่มีข้อความภาษาไทยอธิบาย
- ถ้าไฟล์ ONNX เสียหาย/ตัดไม่ครบ จะขึ้น “โหลด rec.onnx ไม่สำเร็จ”

## 5. รูปแบบของ `rec_charset.json`

```json
{
  "chars": ["", "ก", "ข", "...", "ผู้", "..."]
}
```

- index 0 = CTC blank
- แต่ละ entry อาจเป็น grapheme cluster ไทย (เช่น `ผู้`, `ใช้`) ตามที่โมเดล AksonOCR ใช้
- แอปรองรับคีย์ `chars`, `vocab`, `vocabulary`, `alphabet`, `tokens` และไฟล์ที่เป็น array เปล่า ๆ
- ตัวอย่างโครงสร้าง (ไม่ใช่ไฟล์จริง) อยู่ที่ [`../sample/rec_charset.sample.json`](../sample/rec_charset.sample.json)

## 6. ทำไมไม่ใช้ assets

ตามข้อกำหนดของโปรเจกต์: “assets ให้ผู้ใช้ใส่เองภายใน external storage เท่านั้น”
ดังนั้น `app/src/main/assets/` จึงว่าง (มีแค่ README) และโค้ดทุกเส้นทางอ่านไฟล์จาก
`ModelRepository` (external files dir / SAF import) เท่านั้น
