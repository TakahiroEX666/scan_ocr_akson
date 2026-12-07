# Akson OCR Scanner (offline Thai OCR)

แอป Android (Kotlin) สำหรับ OCR ภาษาไทยแบบ **ออฟไลน์ 100%**
สถาปัตยกรรมตาม `agent.md`:

- **ML Kit Text Recognition v2 = ตัวหา Bounding Box เท่านั้น** — ข้อความที่ ML Kit ปล่อยออกมาถูกทิ้งทั้งหมด
- **ONNX Runtime + `rec.onnx` (AksonOCR-Lite) = ตัวอ่านตัวอักษรไทย**
- crop บรรทัดจาก Bitmap ต้นฉบับที่ตั้งตรงแล้ว → ส่งเข้า ONNX ทีละบรรทัด
- ไม่มี cloud API, ไม่มี network permission, ไม่มี `INTERNET` ใน manifest

## ฟีเจอร์

| โหมด | รายละเอียด |
|---|---|
| Camera OCR (realtime) | CameraX `PreviewView` + `ImageAnalysis` (bound 1600×1200, `STRATEGY_KEEP_ONLY_LATEST`), throttle ~3 fps, กรอบไกด์เอกสาร/บัตร + **crop ROI กลางภาพและ upscale ก่อนส่ง ML Kit**, ข้อความอ่านได้แสดงสดพร้อมจำนวนบรรทัด/confidence, ปุ่มไฟฉาย, ปุ่มสแกนภาพนิ่ง, ปุ่มแกลเลอรี |
| ภาพนิ่ง / เอกสาร | Photo Picker หรือถ่ายภาพนิ่งในแอป → EXIF orientation → pipeline เดียวกัน (พร้อมเช็คบรรทัดกลับหัว 180°) |
| บัตรประชาชน | parse เลข 13 หลัก (รองรับขีด/เว้นวรรค/OCR ที่เว้นทุกหลัก), ตรวจ checksum Mod 11, คำนำหน้า/ชื่อ-นามสกุล, วันเกิด (พ.ศ.), ที่อยู่, หน้า Result แก้ไขได้ + ปุ่มยืนยัน |
| Auto-capture | อ่านเลขบัตรถูก checksum ติดกัน 3 เฟรม → ถ่ายภาพนิ่งอัตโนมัติ → เปิดหน้า Result |

## โครงสร้างโปรเจกต์

```
app/src/main/java/com/aksonocr/scan/
├── MainActivity.kt                 # single-activity host (CameraFragment / ResultFragment)
├── ScanOcrApplication.kt
├── domain/                         # pure Kotlin (unit-testable, ไม่มี Android import)
│   ├── LineBox.kt  RecognizedLine.kt  OcrResult.kt  IdCardInfo.kt  ScanMode.kt
│   └── parser/  ThaiIdChecksum.kt  ThaiDateParser.kt  ThaiIdCardParser.kt
├── data/
│   ├── OcrRepository.kt            # pipeline + lazy ONNX session
│   ├── LineAggregator.kt           # เรียงบรรทัดบน→ล่าง, ซ้าย→ขวา
│   ├── detection/MlKitTextDetector.kt      # ML Kit: bounding boxes only
│   ├── recognition/AksonRecognitionEngine.kt  # ONNX Runtime, metadata-driven
│   ├── recognition/LinePreprocessor.kt        # H=48, ความกว้างตามสัดส่วน, NCHW, BGR
│   ├── recognition/CharsetLoader.kt           # rec_charset.json (ไม่พึ่ง JSON lib)
│   ├── recognition/decode/                    # CTC greedy + seq2seq stub
│   └── model/ModelRepository.kt               # SAF import + external files dir
├── ui/  CameraFragment.kt  ResultFragment.kt  GuideOverlayView.kt  OcrViewModel.kt  OcrUiState.kt
└── util/ BitmapUtils.kt  ImageProxyConverter.kt  BitmapLoader.kt
```

## สิ่งที่ต้องเตรียม (สำคัญ)

โปรเจกต์นี้ **ไม่ฝังไฟล์โมเดลไว้ใน repo หรือใน `assets/`** ตามข้อกำหนดของโปรเจกต์
ผู้ใช้ต้องนำเข้าเองตอนรันแอป:

1. ดาวน์โหลด `rec.onnx` (~4.5 MB) และ `rec_charset.json` (~27.8 KB) จาก
   <https://huggingface.co/Remtir/AksonOCR-Lite/tree/main> (Apache-2.0)
2. เปิดแอป → กด **“นำเข้าโมเดล”** แล้วเลือกทั้งสองไฟล์ (หรือคัดลอกเข้าโฟลเดอร์
   `Android/data/com.aksonocr.scan/files/aksonocr/` เองก็ได้)

รายละเอียดทั้งหมดอยู่ใน [`docs/MODELS.md`](docs/MODELS.md)

> แอปจะอ่าน metadata ของ ONNX เพื่อรู้ชื่อ input/output และ shape จริง (ไม่เดา)
> และรองรับทั้ง input แบบ 1 และ 3 channel

## Build (GitHub Actions เท่านั้น — Manual)

Workflow อยู่ที่ `.github/workflows/android-manual-build.yml` และตั้งใจให้:

- trigger ด้วย **`workflow_dispatch` เท่านั้น** (ไม่มี `push`/`pull_request` trigger)
- รัน `gradle testDebugUnitTest` + `assembleDebug` ด้วย Gradle 8.9 / JDK 17 ที่ workflow เตรียมให้
- อัปโหลด APK และ test report เป็น artifact

วิธีรัน: **Actions → Android Manual Build → Run workflow**

ในเครื่อง local ถ้าจะ build เอง: ติดตั้ง Gradle 8.9+ / JDK 17 / Android SDK 35 แล้วรัน
`gradle testDebugUnitTest assembleDebug` (repo นี้ไม่มี `gradlew`/`gradle-wrapper.jar`
โดยตั้งใจ เพราะ CI เป็นผู้จัดหา Gradle ให้)

## Unit tests

```bash
gradle testDebugUnitTest
```

- `ThaiIdChecksumTest` — Mod 11 checksum, การ normalize และ format
- `CtcGreedyDecoderTest` — CTC greedy decode, collapse, blank, padding timesteps, logits vs softmax, cluster tokens
- `ThaiIdCardParserTest` — regex parse เลขบัตร/ชื่อ/วันเกิด/ที่อยู่, checksum ผิด, ข้อความไม่ครบ
- `ThaiDateParserTest` — วันที่ไทยแบบย่อ/เต็ม/ตัวเลข + พ.ศ. → ค.ศ.
- `LineAggregatorTest` — การเรียงบรรทัด, padding box, join/average
- `CharsetLoaderTest` — parser ของ `rec_charset.json`

## การ tune ที่ทำไปแล้ว (อ้างอิงแอป OpenJot ที่อ่านไทยได้แม่น)

- padding ก่อน rec: บน 25 % / ล่าง 20 % / ข้าง 15 % ของความสูง box, box สูงขั้นต่ำ 12 px
  (สระบน/วรรณยุกต์ไทยไม่ถูกตัด) — เดิมใช้ 12 % สมมาตรทำให้วรรณยุกต์ขาด
- ความกว้างสูงสุดที่ป้อนโมเดล 1600 px (เดิม 3200) เร็วขึ้นและตรงกับ reference
- realtime: crop เฉพาะโซนกรอบ + upscale ให้ ML Kit เห็นตัวอักษรใหญ่ขึ้น ~1.4×,
  ถ้ายังไม่พบ box จะลองรอบ 2 ด้วยเฟรมเต็ม + upscale 2×
- resolution ของ `ImageAnalysis` เป็น bound 1600×1200 (CameraX เลือกขนาดที่รองรับให้เอง)
  เพราะ 720p ทำให้บรรทัดไทยเหลือ ~14 px และ ML Kit มองไม่เห็น
- parser บัตร: เลือกวันเกิดจากบรรทัด `เกิด…` (ไม่ใช่วันออกบัตร/หมดอายุที่อยู่แถวเดียวกัน)
  และเลือกชื่อจากบรรทัด `ชื่อตัวและชื่อสกุล` ก่อนบรรทัด `ชื่อสกุลเดิม`
- log ดีบัก (debug build): ขนาดเฟรม/rotation/จำนวน box/ข้อความ+confidence ต่อบรรทัด
  ที่แท็ก `OcrRepository`, `CameraFragment`, `AksonRecognition`

## ทำไมใช้ ViewBinding (ไม่ใช้ Compose)

- โจทย์กำหนด `PreviewView` + overlay กรอบไกด์ ซึ่งเป็น View อยู่แล้ว — ไม่ต้องมี
  `AndroidView` interop
- ลด dependency/plugin (ไม่มี Compose Compiler plugin) → CI build เสถียรและเร็วขึ้น
- ViewBinding ให้ type-safe binding โดยไม่ต้องมี findViewById และยังแยก layout/code ชัดเจน
  ตามที่ต้องการ ("แยก responsibility ชัดเจน")
- ถ้าจะย้ายไป Compose ภายหลัง: ViewModel/StateFlow/repository ไม่ต้องแก้เลย

## ข้อจำกัด (ตามโมเดล)

- โมเดลอ่านไทย+อังกฤษเท่านั้น ตัวเขียนมือ/ภาพมืด/เอียงมากจะแม่นน้อย
- ถ้าผลลัพธ์ความมั่นใจเฉลี่ย < 0.75 หรือ parse ฟิลด์ไม่ครบ → หน้า Result ขึ้นสถานะ `needsReview`
- ฟิลด์ที่ parse ได้เป็น heuristic (regex) ต้องให้ผู้ใช้ตรวจแก้ก่อนยืนยันเสมอ

## เอกสารเพิ่มเติม

- [`docs/MODELS.md`](docs/MODELS.md) — วิธีวางไฟล์โมเดล, การตรวจสอบ metadata, การนำเข้า
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — pipeline, เธรด, coordinate mapping, CTC, การปรับเป็น seq2seq

## License

โค้ดในโปรเจกต์นี้ใช้ตามบริบทของ repo ส่วนโมเดล `AksonOCR-Lite` เป็น Apache-2.0
ของ <https://github.com/Remtir/AksonOCR-Lite>
