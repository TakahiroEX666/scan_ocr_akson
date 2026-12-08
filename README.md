# Akson OCR Scanner (offline Thai OCR + finance records)

แอป Android (Kotlin) สำหรับ OCR ภาษาไทยแบบ **ออฟไลน์ 100%** และแปลงข้อความที่อ่านได้เป็น
**รายการทางการเงิน** (สลิป / ใบเสร็จ / ภาพหน้าจอประวัติรายการ) พร้อมเหตุผลว่าทำไมถึงเชื่อ/ไม่เชื่อ

สถาปัตยกรรมตาม `agent.md`:

- **ML Kit Text Recognition v2 = ตัวหา Bounding Box เท่านั้น** — ข้อความที่ ML Kit ปล่อยออกมาถูกทิ้งทั้งหมด
- **ONNX Runtime + `rec.onnx` (AksonOCR-Lite) = ตัวอ่านตัวอักษรไทย** (bundle ไว้ใน `assets/`, Apache-2.0)
- crop บรรทัดจาก Bitmap ต้นฉบับที่ตั้งตรงแล้ว → ส่งเข้า ONNX ทีละบรรทัด
- **ZXing core = อ่านสลิป QR** (TLV + CRC-16) เพื่อยึดธนาคาร/เลขอ้างอิง/วันที่จากเครื่องอ่านได้จริง
- ไม่มี cloud API, ไม่มี network permission, ไม่มี `INTERNET` ใน manifest

## ฟีเจอร์

| โหมด | รายละเอียด |
|---|---|
| Camera OCR (realtime) | CameraX `PreviewView` + `ImageAnalysis` (bound 1600×1200, `STRATEGY_KEEP_ONLY_LATEST`), throttle ~3 fps, กรอบไกด์เอกสาร/บัตร + crop ROI กลางภาพและ upscale ก่อนส่ง ML Kit, ข้อความอ่านได้แสดงสดพร้อมจำนวนบรรทัด/confidence, ปุ่มไฟฉาย, ปุ่มสแกนภาพนิ่ง, ปุ่มแกลเลอรี (ไม่คิด QR/parse เพื่อประหยัด) |
| ภาพนิ่ง / เอกสาร / ภาพหน้าจอ | Photo Picker หรือถ่ายภาพนิ่งในแอป → EXIF orientation → pipeline เดียวกัน + QR + finance parse (สูงสุด 200 บรรทัด) |
| **รายการทางการเงิน** | อ่านยอด/วันที่/คู่สัญญา/เลขอ้างอิง/ทิศทางเงิน → ตัดสิน `AUTO_OK / DRAFT / REJECT` พร้อม reason codes (`docs/PIPELINE.md`) |
| **ใบเสร็จ** | total/subtotal/VAT/discount + line items และตรวจ `subtotal + VAT − discount = total` เป็นแหล่งยืนยันที่สอง |
| **ภาพหน้าจอหลายรายการ** | `RowSegmenter` แยกตาม geometry → 1 ภาพ = N records |
| บัตรประชาชน | parse เลข 13 หลัก + checksum Mod 11, ชื่อ, วันเกิด (พ.ศ.), ที่อยู่, หน้า Result แก้ไขได้ |
| Auto-capture | อ่านเลขบัตรถูก checksum ติดกัน 3 เฟรม → ถ่ายภาพนิ่งอัตโนมัติ |
| **OCR Lab (debug)** | corpus + metric ต่อ field + **line recall** + unsafe counter + accept-as-golden + export JSON (`docs/LAB.md`) |
| **Hybrid detector** | ML Kit (realtime) + **PP-OCRv6_tiny_det** DB detector (stills) รวม box แบบ IoU-merge (`docs/DETECTION.md`) |

## Pipeline

```
Bitmap → ① DET/REC + QR → ② PageArtifact → ③ FinancePipeline → ④ RunRecord
                                    (pure Kotlin: normalize → extract → classify → decide)
```

- `pipeline/Artifacts.kt` — `PageArtifact` (text + geometry + confidence + versions, `@Serializable`)
- `pipeline/ThaiText.kt` — normalize/fold ภาษาไทย (เลขไทย→ASCII, zero-width, NFC, ช่องว่าง)
- `pipeline/SlipQr.kt` — TLV + CRC-16/CCITT-FALSE (BOT mini-QR, TrueMoney, ปฏิเสธ PromptPay)
- `pipeline/AmountParser.kt` / `DateExtractor.kt` / `PartyExtractor.kt` — field extraction
- `pipeline/DocClassifier.kt` / `SlipProfiles.kt` — doc type + profile แบบ data-driven
- `pipeline/RecordExtractor.kt` / `ReceiptExtractor.kt` / `RowSegmenter.kt` — records
- `pipeline/SafetyGate.kt` — `AUTO_OK / DRAFT / REJECT` + `ReasonCode`
- `pipeline/FinancePipeline.kt` — orchestrator (pure, ไม่มี Android)

## โครงสร้างโปรเจกต์

```
app/src/main/java/com/aksonocr/scan/
├── MainActivity.kt                 # single-activity host (CameraFragment / ResultFragment)
├── ScanOcrApplication.kt
├── domain/                         # pure Kotlin (unit-testable)
│   ├── LineBox.kt  RecognizedLine.kt  OcrResult.kt  IdCardInfo.kt  ScanMode.kt
│   └── parser/  ThaiIdChecksum.kt  ThaiDateParser.kt  ThaiIdCardParser.kt
├── pipeline/                       # finance pipeline (pure Kotlin)
├── data/
│   ├── OcrRepository.kt            # DET + REC + QR + finance, lazy ONNX session
│   ├── LineAggregator.kt           # เรียงบรรทัดบน→ล่าง, ซ้าย→ขวา
│   ├── detection/MlKitTextDetector.kt          # ML Kit: bounding boxes only
│   ├── recognition/AksonRecognitionEngine.kt   # ONNX Runtime, metadata-driven
│   ├── recognition/LinePreprocessor.kt         # H=48, NCHW, BGR (+ pure pixel math)
│   ├── recognition/CharsetLoader.kt            # rec_charset.json (ไม่พึ่ง JSON lib)
│   ├── recognition/decode/                     # CTC greedy + seq2seq stub
│   ├── qr/ZxingQrReader.kt                     # ZXing core: Bitmap → QR string
│   └── model/ModelRepository.kt                # imported file > bundled asset
├── lab/                            # OCR Lab (cases, runner, metrics, corrections)
├── ui/  CameraFragment.kt  ResultFragment.kt  LabActivity.kt  GuideOverlayView.kt
│       OcrViewModel.kt  OcrUiState.kt
└── util/ BitmapUtils.kt  ImageProxyConverter.kt  BitmapLoader.kt
```

## โมเดล (สำคัญ)

- `assets/akson_ocr/rec.onnx` (~4.5 MB) + `rec_charset.json` (~27.8 KB) **bundle ไว้แล้ว**
- เปลี่ยนโมเดลได้โดยไม่ต้อง build: วางไฟล์ที่
  `Android/data/com.aksonocr.scan/files/aksonocr/` (imported ชนะ bundled)
- รายละเอียด + ลำดับความสำคัญ: [`docs/MODELS.md`](docs/MODELS.md) — โมเดล Apache-2.0
  จาก <https://github.com/Remtir/AksonOCR-Lite>

## Build (GitHub Actions เท่านั้น — Manual)

Workflow อยู่ที่ `.github/workflows/android-manual-build.yml` และตั้งใจให้:

- trigger ด้วย **`workflow_dispatch` เท่านั้น** (ไม่มี `push`/`pull_request` trigger)
- ตรวจว่ามีโมเดลใน `assets/akson_ocr/` ก่อน build
- รัน `gradle testDebugUnitTest` + `assembleDebug` ด้วย Gradle 8.9 / JDK 17 ที่ workflow เตรียมให้
- อัปโหลด APK และ test report เป็น artifact

วิธีรัน: **Actions → Android Manual Build → Run workflow**

local: ติดตั้ง Gradle 8.9+ / JDK 17 / Android SDK 35 แล้วรัน
`gradle testDebugUnitTest assembleDebug` (repo นี้ไม่มี `gradlew` โดยตั้งใจ เพราะ CI เป็นผู้จัดหา Gradle)

## Unit tests

```bash
gradle testDebugUnitTest
```

เดิม:

- `ThaiIdChecksumTest`, `ThaiIdCardParserTest`, `ThaiDateParserTest`
- `CtcGreedyDecoderTest` — CTC greedy, collapse, blank, padding timesteps, cluster tokens
- `CharsetLoaderTest`, `LineAggregatorTest`

เพิ่มใน v1.1 (ทั้งหมดรันบน JVM ไม่ต้องมีเครื่อง):

- `LinePreprocessorTest` — BGR order, normalisation, bucket 16, zero padding, fixed width
- `ThaiTextTest` — เลขไทย→ASCII, zero-width, NFC, fold สำหรับเทียบ label ที่ OCR ใส่ช่องว่าง
- `AmountParserTest` — satang, comma/period confusion, label scoring, label 2 บรรทัดบน, เลขไทย, กัน reference/time
- `AmountParserTest` (goods) — `ค่าสินค้า` ไม่ใช่ label ของยอดจ่าย (เป๋าตัง 105/−63/42)
- `DateExtractorTest` — ปี 2 หลัก (พ.ศ. ≥ 50), ISO มาก่อน numeric, วันในอนาคต, expiry, เดือนที่ OCR เพี้ยน
- `SlipQrTest` — CRC-16 standard vector, BOT/TrueMoney, CRC 3 หลัก, ปฏิเสธ PromptPay
- `SlipQrVariantsTest` — bank code ไม่รู้จัก, country ≠ TH, CRC สั้น, QR ถูกแก้, TrueMoney event type
- `SlipProfilesTest` — code 004 ที่มี 2 แอป, scheme ที่ไม่มี bank code (เป๋าตัง/GSB)
- `BanksTest` — ตารางรหัสธนาคาร BOT
- `RowSegmenterTest` — จัดแถวตาม geometry, ข้ามแถวยอดคงเหลือ
- `SafetyGateTest` — ทุกเงื่อนไขที่บล็อก auto-import, `AMOUNT_STRUCTURAL`, `DATE_FROM_FILE`, `unsafeAutoOk`
- `AdviceTest` — advisor ต้องลดระดับได้อย่างเดียว (ห้ามเลื่อน DRAFT ขึ้น AUTO_OK)
- `DbDetPostProcessorTest` — DB prob map → box (threshold/score/unclip/logits/scale/IoU)
- `BoxMergeTest` — รวม box สอง detector แบบไม่ให้อ่านบรรทัดเดิมซ้ํา
- `DirectionClassifierTest` — คำบอกทิศทาง, ผู้รับเป็นบริษัท (inferred), โอนตัวเอง, เงินเดือน, แคปชัน QR
- `EntityResolverTest` — dataset match ด้วยชื่อ/keyword/บัญชี 4 หลัก + กฎ "บัญชีใช้เมื่อไม่มีชื่อ"
- `DescriptionsTest` — คำอธิบายอัตโนมัติ (`โอนให้พ่อ`, `จ่ายที่7-Eleven`, ไม่มีชื่อ → บอกบัญชี)
- `SlipPipelineTest` — สลิป make by KBank จริง: label หาย, วันที่เพี้ยน, self-transfer, diagnostics

## OCR Lab (วัดผลจริงบนเครื่อง)

`docs/LAB.md` — โฟลเดอร์ `ocrlab/cases/<id>/image.jpg + expect.json`, ปุ่ม Run all,
metric ต่อ field (`amount/date/kind/payee/ref/decision`), `unsafe` (ต้องเป็น 0), export JSON

## การ tune ที่ทำไปแล้ว (อ้างอิงแอปอ้างอิงที่อ่านไทยได้แม่น)

- padding ก่อน rec: บน 25 % / ล่าง 20 % / ข้าง 15 % ของความสูง box, box สูงขั้นต่ำ 12 px
- ความกว้างสูงสุดที่ป้อนโมเดล 1600 px และปัดขึ้นเป็น multiple ของ 16
- realtime: crop เฉพาะโซนกรอบ + upscale ให้ ML Kit เห็นตัวอักษรใหญ่ขึ้น ~1.4×
- resolution ของ `ImageAnalysis` เป็น bound 1600×1200 เพราะ 720p ทำให้บรรทัดไทยเหลือ ~14 px
- ภาพนิ่ง: `inSampleSize` เลือกให้พอดี 2400 px (ไม่ decode ใหญ่เกินแล้วค่อยย่อ)
- parser บัตร: เลือกวันเกิดจากบรรทัด `เกิด…`, เลือกชื่อจาก `ชื่อตัวและชื่อสกุล`

## License

โค้ดในโปรเจกต์นี้ใช้ตามบริบทของ repo ส่วนโมเดล `AksonOCR-Lite` เป็น Apache-2.0
ของ <https://github.com/Remtir/AksonOCR-Lite>
