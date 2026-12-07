# สถาปัตยกรรม (Architecture)

## 1. ภาพรวม pipeline

```
CameraX ImageAnalysis (RGBA_8888, 1280x720, KEEP_ONLY_LATEST)
        │  ImageProxyConverter.toRgbaBitmap + rotate(rotationDegrees)
        ▼
   upright Bitmap ──────────────────────────────────────────────┐
        │                                                       │
        │  ML Kit Text Recognition v2 (DEFAULT_OPTIONS)         │  (ภาพนิ่ง: BitmapLoader
        │  InputImage.fromBitmap(upright, 0)                    │   + EXIF orientation)
        ▼                                                       │
   Text.TextBlock → Text.Line → line.boundingBox                │
   (ทิ้ง line.text / block.text ทั้งหมด)                        │
        ▼                                                       │
   LineAggregator.sortReadingOrder()  (บน→ล่าง, ในแถว ซ้าย→ขวา) │
        ▼                                                       │
   box.padded(12 %) → BitmapUtils.crop(upright)                 │
        ▼                                                       │
   LinePreprocessor: H=48, W=ceil(48*w/h) ปัดขึ้นเป็น múltiple ของ 16,
   NCHW float, (v/255-0.5)/0.5, BGR                            │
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
inputShape = session.inputInfo[inputName]?.tensorInfo?.shape   // เช่น [1,3,48,-1]
```

- `channels` = `shape[1]` (1 หรือ 3) → preprocessor ปรับเป็น grayscale/NCHW ตามจริง
- `height` = `shape[2]` (ถ้าเป็นค่าคงที่) ไม่เช่นนั้นใช้ 48
- ถ้า `shape[3]` เป็นค่าคงที่ (static width export เช่น 320/1600) จะป้อนความกว้างนั้นเป๊ะ ๆ
  (pad ขวาด้วย 0) ถ้าเป็น `-1` (dynamic) จะใช้สูตรของ reference + ปัดขึ้นเป็น múltiple ของ 16
  และจำกัดไม่เกิน 4096 เพื่อกัน OOM จาก metadata ที่ผิด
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

## 8. ข้อตกลงเรื่อง ML Kit

- ใช้ `TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)` (Latin, bundled)
- ใช้เฉพาะ `line.boundingBox`; `boundingBox == null` → ข้าม (ไม่ crash)
- ไม่มีโค้ดส่วนใดอ่าน `line.text`, `block.text`, `Text.text`
- ไม่มี Thai Text Recognizer ของ ML Kit ในโปรเจกต์
