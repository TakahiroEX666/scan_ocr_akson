# สถาปัตยกรรม (Architecture)

## 1. ภาพรวม pipeline

```
CameraX ImageAnalysis (RGBA_8888, bound 1600x1200, KEEP_ONLY_LATEST)
        │  ImageProxyConverter.toRgbaBitmap + rotate(rotationDegrees)
        ▼
   upright Bitmap ──────────────────────────────────────────────┐
        │                                                       │
        │  (realtime) ROI 86 % ของพื้นที่ที่เห็นจริง + upscale      │  (ภาพนิ่ง: BitmapLoader
        │  ML Kit Text Recognition v2 (DEFAULT_OPTIONS)          │   + EXIF orientation)
        │  InputImage.fromBitmap(detectionInput, 0)              │
        ▼                                                       │
   Text.TextBlock → Text.Line → line.boundingBox                │
   (ทิ้ง line.text / block.text ทั้งหมด)                        │
        ▼                                                       │
   map box กลับไปพิกัด bitmap ต้นฉบับ (÷scale + offset)         │
   ถ้าไม่ได้ box เลย → ลองรอบ 2: เต็มเฟรม + upscale ถึง 2000 px  │
        ▼                                                       │
   LineAggregator.sortReadingOrder()  (บน→ล่าง, ในแถว ซ้าย→ขวา) │
        ▼                                                       │
   box.paddedForRecognition()  (บน 25 % / ล่าง 20 % /             │
   ข้าง 15 % ของความสูง box, box สูงขั้นต่ำ 12 px) → crop ต้นฉบับ │
        ▼                                                       │
   LinePreprocessor: H=48, W=ceil(48*w/h) ปัดขึ้นเป็น múltiple ของ 16,
   NCHW float, (v/255-0.5)/0.5, BGR, ความกว้างสูงสุด 1600 px    │
        ▼                                                       │
   OrtSession.run()  (session เดียว, สร้างครั้งแรกครั้งเดียว)    │
        ▼                                                       │
   CtcGreedyDecoder: argmax → collapse → ตัด blank → charset    │
        ▼                                                       │
   RecognizedLine(text, confidence, box)                        │
        ▼                                                       │
   LineAggregator.join() → OcrResult ────────────────────────────┘
        ▼
   (โหมดบัตร) ThaiIdCardParser + ThaiIdChecksum → IdCardInfo → ResultUiState
```

UI: `CameraFragment`/`ResultFragment` (ViewBinding) ← `OcrViewModel` (`StateFlow`)
→ `OcrRepository` → (`MlKitTextDetector`, `AksonRecognitionEngine`, `ThaiIdCardParser`)

## 2. เธรดและประสิทธิภาพ

| งาน | เธรด |
|---|---|
| CameraX analyzer | `Executors.newSingleThreadExecutor()` |
| ML Kit detection + ONNX inference | `Dispatchers.Default` (ใน `OcrRepository.recognize`) |
| UI state | `viewModelScope` (main) |
| อ่านไฟล์โมเดล / gallery image | `Dispatchers.IO` |

มาตรการกันงานซ้อน:

- `ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST` (เฟรมเก่าถูกทิ้งที่ต้นทาง)
- `AtomicBoolean processing` ใน `OcrViewModel` = single-flight (เฟรม + ภาพนิ่งใช้ร่วมกัน)
- throttle `FRAME_INTERVAL_MS = 320 ms` (~3 fps)
- `canAcceptFrame()` เช็คก่อนแปลง ImageProxy → Bitmap (ถ้าไม่ผ่าน ไม่ต้อง allocate)
- session เดียว + `@Synchronized recognize()`
- `Bitmap` ทุกก้อนถูก recycle ใน `finally` (ตรวจ identity ก่อนเสมอ เพราะ `rotate`/`scaleDown` คืน instance เดิมได้)
- ภาพนิ่งที่ถ่ายระหว่างที่เฟรม realtime กำลังประมวลผลจะถูก **คิวไว้ 1 ภาพ** (ภาพใหม่ทับภาพเก่า)
  แล้วเริ่มอัตโนมัติเมื่อรอบปัจจุบันจบ — ไม่ถูกทิ้งเงียบ ๆ
- `ImageProxy.close()` ใน `finally` ของ analyzer ทุกกรณี
  (ปลอดภัยกว่า `addOnCompleteListener` เพราะเราไม่ส่ง `MediaImage` ให้ ML Kit เลย — ส่ง Bitmap)

## 3. Coordinate mapping

เลือกทางที่ผิดพลาดน้อยที่สุด: **แปลงทุกอย่างเป็น upright Bitmap ก่อน**

1. `ImageProxyConverter.toRgbaBitmap(image)` → bitmap ขนาด sensor (ยังไม่หมุน)
2. `BitmapUtils.rotate(bitmap, image.imageInfo.rotationDegrees)` → upright bitmap
3. ส่ง upright bitmap เข้า `InputImage.fromBitmap(upright, 0)`
   → พิกัด `boundingBox` ที่ ML Kit คืนมาอยู่ในระบบพิกัดของ bitmap นี้แล้ว
4. crop จาก bitmap เดียวกัน → ไม่มี scale/offset แปลงพิกัดให้ผิดพลาด

ภาพนิ่ง: `BitmapLoader` decode + EXIF orientation + `scaleDown(2400)` ก่อนเข้า pipeline
จึงเป็น upright bitmap เช่นกัน

## 4. ONNX: metadata ก่อนสมมติฐาน

`AksonRecognitionEngine` อ่านค่าจาก session จริง:

```kotlin
inputName = session.inputNames.first()
outputName = session.outputNames.first()
inputShape = (session.inputInfo[inputName]?.info as? TensorInfo)?.shape  // เช่น [1,3,48,-1]
```

- `channels` = `shape[1]` (1 หรือ 3) → preprocessor ปรับเป็น grayscale/NCHW ตามจริง
- `height` = `shape[2]` (ถ้าเป็นค่าคงที่) ไม่เช่นนั้นใช้ 48
- ถ้า `shape[3]` เป็นค่าคงที่ (static width export เช่น 320/1600) จะป้อนความกว้างนั้นเป๊ะ ๆ
  (pad ขวาด้วย 0) ถ้าเป็น `-1` (dynamic) จะใช้สูตรของ reference + ปัดขึ้นเป็น múltiple ของ 16
  และ cap ที่ 1600 px (เท่ากับ `MAX_WIDTH` ของแอปอ้างอิง OpenJot)
- output รองรับทั้ง `[N,T,C]` และ `[T,C]` โดยดูจาก `OnnxTensor.info.shape`
- ถ้า output ไม่ใช่ tensor ที่รองรับ → throw พร้อมข้อความอธิบาย (ไม่ crash เงียบ)

การ normalize ตรงกับ reference implementation ของ AksonOCR-Lite:
`(v/255 - 0.5)/0.5`, ช่องสีแบบ **BGR** (เพราะ reference ใช้ OpenCV BGR)

## 5. CTC และความมั่นใจ

```
argmax ต่อ timestep → ถ้า index ซ้ำกับ timestep ก่อนหน้าให้ยุบ → ถ้าเป็น blank (0) ให้ทิ้ง
→ charset[index] ต่อกันเป็นข้อความ
```

- ถ้า input เป็น logits (ผลรวม ≠ 1) จะ softmax ให้ก่อนอัตโนมัติ
- ความยาวจริงของภาพ (`validWidth`) ใช้ตัด timestep ที่เห็นแต่ zero padding:
  `T_valid = ceil(validWidth / tensorWidth * T)`
- `confidence` = ค่าเฉลี่ยของ probability ของตัวอักษรที่ถูกเลือก (แสดงใน UI)
- `geometricConfidence` = `exp(mean(log p))` ใช้เปรียบเทียบผลอ่าน 0° กับ 180°
  (ภาพนิ่งเท่านั้น, `upsideDownCheck = true`)

## 6. การปรับไปใช้โมเดล seq2seq

`TokenDecoder` เป็น interface จึงสลับ decoder ได้โดยไม่แตะ pipeline:

```kotlin
val engine = AksonRecognitionEngine(
    modelBytes = bytes,
    charset = charset,
    decoderFactory = { vocab, _ -> Seq2SeqDecoder(vocab) },
)
```

`Seq2SeqDecoder` ในโปรเจกต์นี้เป็น greedy decoder สำหรับโมเดลที่ “ใส่ greedy search
ไว้ใน graph แล้ว” (คืน token sequence ครบในครั้งเดียว) ถ้าโมเดลเป็น autoregressive จริง
ต้องวน `session.run` หลายรอบ (encoder memory + token ที่ generate แล้ว) ตามคอมเมนต์ในไฟล์
`data/recognition/decode/Seq2SeqDecoder.kt`

## 7. Auto-capture

- เฉพาะโหมด `ID_CARD`
- parse เลขบัตรจาก transcript ของเฟรม → checksum Mod 11
- ถูกต้องติดกัน `AUTO_CAPTURE_FRAMES = 3` เฟรม → ยิง `UiEvent.AutoCapture`
- `autoCaptureArmed` กันการยิงซ้ำ จนกว่าจะกลับเข้าหน้ากล้องหรือสแกนจบ
- fragment ถ่ายภาพนิ่งความละเอียดเต็ม → pipeline เดียวกัน (`upsideDownCheck = true`) → Result

## 8. Detection tuning (เทียบกับแอปอ้างอิง OpenJot)

แอปอ้างอิงที่อ่านไทยได้แม่น (`Oj/AksonLocalOcr.kt`, `Oj/MooJotScanner.kt`) ใช้ ML Kit Latin
หา box + Akson `rec.onnx` อ่านไทยเหมือนกัน แต่มีค่าที่ต่างจากเวอร์ชันแรกของโปรเจกต์นี้:

| จุด | แอปอ้างอิง | โปรเจกต์นี้ (หลังปรับ) |
|---|---|---|
| ขนาดภาพเข้า ML Kit | ภาพที่ย่อให้ ≤1400 px และตัวอักษรกินเกือบเต็มภาพ | ROI 86 % ของพื้นที่ที่เห็นใน preview (ชดเชย `fillCenter`) + upscale ให้กว้าง ~1600 px |
| Padding ก่อน rec | บน 25 % / ล่าง 20 % / ข้าง 15 % ของ **ความสูง** box, box สูงขั้นต่ำ 12 px | `paddedForRecognition()` ใช้ค่าเดียวกัน |
| กรอบเอกสาร | – | A4 **portrait** (`height = 1.414 × width`) ทั้งใน overlay และ ROI |
| ความกว้างสูงสุดของ tensor | 1600 | 1600 |
| กรณีไม่พบข้อความ | – | ลอง detection รอบ 2: เต็มเฟรม + upscale ถึง 2000 px |
| วันที่บนบัตร | – | `ThaiIdCardParser` เลือกวันที่จากบรรทัด `เกิด…` และตัดก่อน `ออกบัตร/หมดอายุ` |

**ทำไมต้องเปลี่ยน resolution ของ ImageAnalysis**: ทดสอบจริงแล้วเฟรม 720p ทำให้บรรทัด
ข้อความบนเอกสารเหลือสูง ~14 px และ ML Kit คืน 0 box ทั้งที่ภาพนิ่ง crop เดียวกันอ่านได้
จึงขยับเป็น bound `1600x1200` (CameraX เลือกขนาดที่ใกล้ที่สุดที่ไม่เกินให้เอง) และยังคง
throttle ~3 fps + `KEEP_ONLY_LATEST` ตามเดิม

ROI คำนวณจาก *พื้นที่ที่ผู้ใช้เห็นจริง*: `PreviewView` เป็น `fillCenter` (centre-crop) จึงส่ง
`viewAspect = view.width / view.height` จาก fragment เข้า repository แล้ว intersect กับ frame
ก่อนคำนวณกรอบ 86 % — ทำให้กรอบที่เห็นกับพื้นที่ที่ตรวจจับตรงกันและตัวอักษรใหญ่ที่สุดเท่าที่ทำได้

## 9. ข้อตกลงเรื่อง ML Kit

- ใช้ `TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)` (Latin, bundled)
- ใช้เฉพาะ `line.boundingBox`; `boundingBox == null` → ข้าม (ไม่ crash)
- ไม่มีโค้ดส่วนใดอ่าน `line.text`, `block.text`, `Text.text`
- ไม่มี Thai Text Recognizer ของ ML Kit ในโปรเจกต์
- `MlKitTextDetector.detectLineBoxes()` คืน `DetectionResult(boxes, failure)`:
  "ไม่พบข้อความ" กับ "detector พัง" เป็นคนละเรื่อง และ pipeline บันทึกแยก

## 10. Finance pipeline (v1.1)

หลัง `PageArtifact` ถูกสร้าง (text + geometry + confidence + versions) งานทั้งหมดที่เหลือ
เป็น Kotlin บริสุทธิ์และทดสอบบน JVM ได้:

```
PageArtifact + qrRaw
   -> SlipQr.parse       TLV + CRC-16/CCITT-FALSE  (pipeline/SlipQr.kt)
   -> DocClassifier      SLIP | RECEIPT | STATEMENT | ID_CARD | UNKNOWN
   -> RecordExtractor    amount/date/payee/ref/memo  (ReceiptExtractor สำหรับใบเสร็จ,
                         RowSegmenter สำหรับภาพหน้าจอหลายรายการ)
   -> SafetyGate         AUTO_OK | DRAFT | REJECT + reason codes
   -> RunRecord          (serializable, เก็บได้ทั้งก้อน)
```

รายละเอียด + กติกาการตัดสิน: `docs/PIPELINE.md`
เครื่องมือวัดผล (corpus + metric + accept golden): `docs/LAB.md`

สิ่งที่เปลี่ยนจากเวอร์ชันก่อน:

| เดิม | ใหม่ |
|---|---|
| คืนแต่ `OcrResult.text` | คืน `PageArtifact` (geometry + confidence + versions) และ `RunRecord` |
| confidence เป็นค่าเฉลี่ยระดับหน้า | เก็บ `confidence` + `geometricConfidence` ต่อบรรทัด |
| `maxLines = 32` ทุกกรณี | realtime 32 / ภาพนิ่ง 200 (ภาพหน้าจอมีได้ 40+ แถว) |
| อ่าน QR เฉพาะตอนสแกนสลิป | อ่าน QR ทุกภาพนิ่ง (realtime ข้าม เพื่อไม่ให้เปล่าประโยชน์) |
| ไม่มีที่เก็บผล | `ocrlab/results/lab-*.json` (RunRecord เต็ม) + `corrections.jsonl` |
| ไม่มี test ที่วัดคุณภาพ OCR | JVM unit test ของทุก stage ที่ไม่ต้องใช้ ML + lab บนเครื่อง
