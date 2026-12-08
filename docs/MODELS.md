# การเตรียมไฟล์โมเดล (rec.onnx / rec_charset.json)

## 1. สถานะปัจจุบัน: โมเดลถูก bundle ไว้ใน APK

ตั้งแต่เวอร์ชัน 1.1.0 โปรเจกต์นี้ **ฝังโมเดลไว้ใน `assets/akson_ocr/`** เพื่อให้ติดตั้งแล้วใช้งานได้ทันที

| ไฟล์ | ขนาด | ที่อยู่ |
|---|---|---|
| `rec.onnx` | ~4.5 MB | `app/src/main/assets/akson_ocr/rec.onnx` |
| `rec_charset.json` | ~27.8 KB | `app/src/main/assets/akson_ocr/rec_charset.json` |

สัญญาอนุญาต: **Apache-2.0** — <https://github.com/Remtir/AksonOCR-Lite>
(การแจกจ่ายในแอปทำได้ แต่ต้องคง NOTICE/attribution ของโมเดลไว้ในหน้า About หรือเอกสาร)

`.gitignore` ตั้งใจยกเว้นกฎ `*.onnx` เฉพาะไฟล์นี้ (`!app/src/main/assets/akson_ocr/rec.onnx`)
เพื่อให้ CI build ได้จาก repo ตรง ๆ โดยไม่ต้องดาวน์โหลดอะไรตอน build

## 2. ลำดับความสำคัญของแหล่งโมเดล

มี **สองไฟล์ที่ต่างกัน**:

| ไฟล์ | หน้าที่ | จำเป็น? |
|---|---|---|
| `rec.onnx` + `rec_charset.json` | ตัวอ่านตัวอักษรไทย (AksonOCR-Lite 4.5 MB) | **จำเป็น** |
| `det.onnx` | ตัวหา box (PP-OCRv6_tiny_det, Apache-2.0, 0.43M) | ไม่บังคับ — ไม่มีก็ใช้ ML Kit |

ทั้งสองไฟล์ **bundle ใน `assets/akson_ocr/`** เป็นค่าเริ่มต้น และเปิดทางให้ไฟล์ที่ผู้ใช้ import ทับได้
(`imported > bundled`)

`ModelRepository.status().source` บอกว่าโมเดลที่ใช้อยู่มาจากไหน:

```
imported  >  bundled  >  missing
```

1. **imported** — ไฟล์ที่ผู้ใช้วางไว้ (หรือนำเข้าผ่านปุ่มในแอป) ที่

   ```
   Android/data/com.aksonocr.scan/files/aksonocr/rec.onnx
   Android/data/com.aksonocr.scan/files/aksonocr/rec_charset.json
   ```

2. **bundled** — `assets/akson_ocr/` ใน APK
3. **missing** — ไม่มีทั้งสองทาง (แอปจะแจ้งเตือนและไม่ยอมสแกน)

การมี `imported` มาก่อนทำให้ **ลองโมเดลใหม่ได้โดยไม่ต้อง build APK ใหม่** ซึ่งเป็นสิ่งที่ต้องมี
ตอน tune OCR: วางไฟล์ → เปิดแอป → กด "โหลดโมเดลใหม่" → รัน lab

## 3. การนำเข้าไฟล์ผ่านแอป (ทางเลือก)

1. เปิดแอป → กด **"นำเข้าโมเดล"**
2. เลือกไฟล์ `.onnx` และ `.json` (เลือกหลายไฟล์พร้อมกันได้)
3. แอปคัดลอกเข้าโฟลเดอร์ด้านบน แล้วทิ้ง ONNX session เดิม เพื่อให้รอบถัดไปใช้โมเดลใหม่

หรือใช้ adb:

```bash
adb push rec.onnx        /sdcard/Android/data/com.aksonocr.scan/files/aksonocr/
adb push rec_charset.json /sdcard/Android/data/com.aksonocr.scan/files/aksonocr/
```

## 4. การตรวจสอบว่าโหลดถูก

logcat แท็ก `AksonRecognition` จะพิมพ์ข้อมูลที่อ่านจาก **metadata จริง** ของโมเดล:

```
rec.onnx input=input [1, 3, 48, -1] type=FLOAT output=output charset=2455 blank=0 LinePreprocessor(h=48, c=3, ...)
```

ผลลัพธ์ของ pipeline จะเก็บค่านี้ไว้ใน `RunRecord.versions` ด้วย (`bundled/4500000B`)
ทำให้เทียบผล lab สองรอบได้ว่าต่างกันเพราะโมเดลหรือเพราะโค้ด

## 5. รูปแบบของ `rec_charset.json`

```json
{ "blank": 0, "chars": ["", "ก", "ข", "...", "ฮ๋ำ", " "] }
```

- index 0 = CTC blank
- entry เป็น **grapheme cluster ไทย** (หลาย code point) เช่น `"กั"`, `"กำ"`, `"ฮ๊ำ"`
- ต้องมีจำนวน entry เท่ากับ class dimension ของ output โมเดล (24xx) — ถ้าไม่ตรง
  การ decode จะได้ข้อความเพี้ยนทั้งหน้าโดยไม่มี error
- ตัวเลขมีทั้ง ASCII และเลขไทย (`๐`–`๙`) → pipeline จึง fold เลขไทยเป็น ASCII ก่อน parse เสมอ

## 6. ถ้าจะเปลี่ยนไปใช้ detection model ของ AksonOCR

โปรเจกต์นี้ใช้ ML Kit เป็นตัวหา bounding box (ไม่ใช้ `det.onnx`) เพราะ:
- ML Kit ทำงานเร็วบน CPU และไม่ต้องดาวน์โหลดโมเดลเพิ่ม
- เราไม่ต้องการข้อความจาก ML Kit เลย ต้องการแค่พิกัด (ดู `docs/ARCHITECTURE.md`)

ถ้าจะเปลี่ยนเป็น `det.onnx` + `layout.onnx` ในอนาคต ให้ทำเป็น implementation ใหม่ของ
`MlKitTextDetector` ที่คืน `DetectionResult` เหมือนกัน — pipeline ที่เหลือไม่ต้องแก้
