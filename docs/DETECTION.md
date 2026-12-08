# Detection (Det) — Hybrid: ML Kit + PP-OCRv6 DB detector

Module นี้ต้องรับทั้ง **สลิป** และ **ใบเสร็จ/ภาพถ่าย** ซึ่งต้องการคนละอย่างจากตัวหา box:

| โดเมน | สิ่งที่ต้องการ | เหตุผล |
|---|---|---|
| สลิป | box ของ **ทุกบรรทัด** รวมชื่อคน (บางที ML Kit ตก) | ชื่อผู้รับ/ผู้ส่งคือ field ที่ต้องใช้ |
| ใบเสร็จ | box ที่ **มี score** และ **polygon** (คอลัมน์/ราคาชิดขวา/บรรทัดเอียง) | ต้องจับคู่ชื่อสินค้ากับราคา |

ML Kit ให้ box แกนตรง **ไม่มี score** และบนสลิปจริงใน lab มัน **ไม่ box ชื่อไทย** 2 ครั้ง (231145, 231147)
แต่ข้อดีคือเร็วมาก ⇒ จึงใช้ **สองตัวตาม scenario**

## 1. โหมด

| `DetectMode` | ใช้เมื่อ | ต้นทุน |
|---|---|---|
| `ML_KIT` | **กล้อง realtime** (ทุกเฟรม) | ~40–100 ms / เฟรม |
| `ONNX` | ภาพนิ่ง (สลิป/ใบเสร็จ) | ~150–300 ms / ภาพ |
| `HYBRID` | ภาพนิ่งที่สำคัญ (**ไม่ใช่ค่าเริ่มต้นแล้ว** — ดูข้อ 0) | ~300–500 ms / ภาพ |

## 0. สถานะจริงของ ONNX det (อัพเดต: วัดแล้ว)

**ONNX det ให้ 0 กล่อง ทุกเคส 12/12 ใน lab** ⇒ ค่าเริ่มต้นของภาพนิ่งเปลี่ยนเป็น `DetectMode.ML_KIT`
(`OcrRepository.recognize(detectMode = DetectMode.ML_KIT)`) — โค้ด det ยังอยู่ แต่ไม่ถูกเรียกในเส้นทางปกติ

หลักฐาน: `onnx=0`, `boxes = mlkit` เป๊ะทุกเคส,
`map min=0.00 max=1.00 mean=0.06 above=6% components=1 dropped=1`

ปันหาชื่อที่ det เคยถูกคาดหวังให้แก้ → ใช้ **strip-sweep recovery** แทน (`OcrRepository.recoverNameLines`)
อ่าน 10 แถบในครึ่งบนของหน้า แล้วเก็บเฉพาะบรรทัดที่ `cleanedName` ผ่าน → gate ใส่ `PAYEE_FROM_RECOVERY` (blocker)

ถ้าจะกลับมาทดลอง det: ส่ง `DetectMode.HYBRID` เอง แล้วอ่าน `det-map … | t0.2/0.4=…` ใน `errors`
| (batch) | first-run 100–1000 ใบ | ชั้น 1 = `ML_KIT` เพื่อ import เร็ว → ชั้น 2 = `HYBRID` เฉพาะที่ยัง DRAFT |

`OcrRepository.recognize(detectMode = …)` เลือกให้; **realtime บังคับ ML Kit เสมอ** (กัน preview กระตุก)
ถ้ายังไม่ติดตั้ง `det.onnx` ทุกโหมดจะ fallback ไป ML Kit และ `EngineVersions.detector` จะบอกว่า `ml_kit/none`

## 2. โมเดล

**PP-OCRv6_tiny_det** — Apache-2.0, **0.43M parameters** (detection Hmean 80.6 / Table 94.7 / Rotation 91.0 / General 73.8)

- ไฟล์: `det.onnx` (ONNX Runtime)
- **bundle ใน APK เป็นค่าเริ่มต้น**: `app/src/main/assets/akson_ocr/det.onnx`
  (`.gitignore` ยกเว้นไว้แล้ว; CI เตือนถ้าไม่มี)
- ทางเลือกอื่น (ทับ asset ได้โดยไม่ต้อง build ใหม่):
  - วางที่ `Android/data/com.aksonocr.scan/files/aksonocr/det.onnx` หรือ
  - กด **“นำเข้าโมเดล”** แล้วเลือกไฟล์ `.onnx` ที่ชื่อมีคำว่า `det`
  - ลำดับ: **imported > bundled** (เหมือน rec.onnx)
- `ModelRepository.detVersionText()` → `imported/…B`, `bundled/…B`, `none` (เก็บใน `versions.detector`)

### Preprocessing (PP-OCR convention — ตรงกับ reference ที่ใช้ได้จริง)

```
resize: ย่อ (ไม่ขยาย) ให้ด้านยาว = 960 px, round ทั้งสองด้านเป็น múltiple ของ 32, cap 2000
normalize: (v/255 - mean) / std   mean=[0.485,0.456,0.406] std=[0.229,0.224,0.225]
channel order: BGR (reference อ่านภาพด้วย OpenCV)
```

> **ทำไมต้องตรงกับ reference**: `Slip-Thai-Reader` ใช้โมเดล **ตัวเดียวกัน** (`det_tiny.onnx` ~1.8 MB)
> และหาชื่อบนสลิป KBank เจอ ส่วนของเราต้องใช้ค่าเดียวกันนี้:
> `limitSideLen=960, thresh=0.2, boxThresh=0.4, unclipRatio=1.4`
> (ก่อนหน้านี้เราใช้ 0.3/0.6 และป้อนภาพใหญ่กว่า ⇒ ชื่อไทยที่ mean prob ~0.45 ถูกตัดทิ้ง)

คณิตศาสตร์ของการ resize อยู่ใน `pipeline/DetResize.kt` (ฟังก์ชันบริสุทธิ์ ไม่ผูก Android/ONNX)
และถูกล็อกด้วย `DetResizeTest` — สลิป 996×1326 **ต้องเป็น 736×960** (ถ้าเปลี่ยนกลับเป็น 1024×1344
เทสต์จะฟ้องก่อนขึ้นเครื่อง)

### ตรวจว่า det รันจริงจากผลแล็บ (D1)

ทุก `PageArtifact` พกค่าที่ det ใช้จริง แล้วถูก export ลง JSON:

```json
"detectedBoxes": 11, "onnxBoxes": 11, "mlkitBoxes": 11, "emptyBoxes": [...],
"detInputWidth": 736, "detInputHeight": 960
```

| อาการ | ความหมาย |
|---|---|
| `detInputWidth/Height = 736×960` | รัน preprocessing ชุดใหม่แล้ว (ถ้าเป็น 1024×1344 = build เก่า) |
| `onnxBoxes = 0` | DB det ไม่ให้กล่องเลย ⇒ ปัญหา preprocessing/โมเดล ไม่ใช่ parser |
| `onnxBoxes > 0` + `mlkitBoxes > 0` | hybrid ทำงานทั้งสอง engine |
| `emptyBoxes` มีค่า | det จับกล่องได้แต่ REC อ่านไม่ออก (ต่างจาก det มองไม่เห็น) |

ถ้า export ใหม่เป็น RGB ให้เปลี่ยน `OnnxDbTextDetector.ChannelOrder` (มีให้เลือกอยู่แล้ว)

## 3. Postprocess (`pipeline/DbDetPostProcessor.kt`)

DB (Differentiable Binarization) ให้ **probability map** ไม่ใช่ box:

```
prob > 0.2 → 8-connected components → mean score ≥ 0.4 → min size 3 px
   → unclip: offset = (w*h*1.4) / (2*(w+h))  → scale กลับเป็นพิกัดภาพจริง
```

ค่าทั้งหมดอยู่ใน `DbDetPostProcessor.Config` (default = 0.2 / 0.4 / 1.4 ตาม reference)
และถูกส่งจาก `OnnxDbTextDetector` — test ครอบทั้ง blob ปกติ, blob ที่ score ต่ำ,
blob เล็กเกิน, logits (ต้อง sigmoid ก่อน), การ scale และ **ค่าดีฟอลต์ต้องตรงกับ reference**

## 4. การรวมสอง detector (`pipeline/BoxMerge.kt`)

`HYBRID` = box ของ DB detector **ทั้งหมด** + box ของ ML Kit ที่ **IoU < 0.5** กับตัวที่มีอยู่
เหตุผล: ถ้าอ่านบรรทัดเดียวกันสองครั้ง ข้อความจะซ้ำ และ `AmountParser` จะเข้าใจผิดว่า
"ยอดถูกพิมพ์สองที่" → `AMOUNT_CONFIRMED` ทั้งที่ไม่ได้ยืนยันอะไร

## 5. วิธีวัดผล (ห้ามเดา)

| ตัวเลข | มาจากไหน | ความหมาย |
|---|---|---|
| `boxes / read / empty` | การ์ดใน Lab | detector ให้มากี่กล่อง / อ่านได้กี่บรรทัด / กี่กล่องที่อ่านไม่ออก (`emptyBoxes` วาดสีแดงในหน้า Boxes) |
| **`recall`** | `expect.json → lines[]` vs บรรทัดที่อ่านได้ | สัดส่วน **บรรทัดที่พิมพ์จริง** ที่ pipeline อ่านได้ (≥0.8 folded similarity) |
| `det` | `versions.detector` | detector ไหนทำงาน + โมเดลไหน (`hybrid/imported-4620000B`) |

ขั้นตอนวัด:
1. ใส่ `lines[]` ใน `expect.json` = บรรทัดที่เห็นบนภาพ (พิมพ์ตามภาพ)
2. Run all → ดู `recall` ต่อเคส และ `boxes/read/empty`
3. เปลี่ยน detector/preprocess → recall ต้องขึ้น (หรือเท่าเดิมแต่เร็วขึ้น) — ไม่ใช่ "รู้สึกว่าดีขึ้น"
