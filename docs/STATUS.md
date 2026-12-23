# STATUS — จุดทำงานล่าสุด (handoff)

> ไฟล์นี้มีไว้ให้อ่าน**ก่อนทำงานต่อ** (โดยเฉพาะหลัง context ถูก compact)
> อัปเดตล่าสุด: **สลิปจบ** (31/37 auto, unsafe 0, accuracy 1.00) · งานถัดไป = โปรเจกต์ใบเสร็จ `receipt_ocr/`

## 1. สถานะปัจจุบัน (สั้น)

- **build ผ่าน** (GitHub Actions: unit tests + assembleDebug) — CI เป็นด่านเดียว (ไม่มี SDK ในที่ทำงานนี้)
- **สลิป: ใช้ได้แล้ว** — Lab ล่าสุด (`lab-20261214-193324.json`, 37 เคส):
  `autoOk 31 · draft 6 · reject 0 · unsafe 0 · fieldAccuracy 1.00 (amount/date/kind/payee/sender/ref/decision)`
- **det ทางานแล้ว**: ต้นเหตุคือ `needsSigmoid` ตีความ `-0.0000001` เป็น logits → sigmoid ทั้งแมป
  → background 0.02 กลายเป็น 0.505 → ทุกพิกเซลผ่าน threshold → 1 ก้อนเต็มหน้า → `BoxSanity` ทิ้ง
  ⇒ แก้ด้วย `SIGMOID_MARGIN = 0.05f` (ดู §16)
- **ML Kit ถูกปิดชั่วคราว** (ค่าเริ่มต้น = `DetectMode.ONNX`; ONNX ไม่ fallback ไป ML Kit)
- **rec = Akson (`rec.onnx`)** — วัด A/B ใน `model_lab` แล้ว Akson ชนะ (ดู §16)
- **ความเร็ว**: recognize ขนาน 2 worker + ML Kit lazy (ดู §16)
- **`expect.json` ยังไม่มี `lines[]`** (มีแค่ 3 เคส) → `lineRecall` ยังเป็น null ส่วนใหญ่
- **ใบเสร็จ**: ยังไม่เริ่ม — แผนอยู่ใน **§17**

## 2. สถาปัตยกรรมย่อ (ทั้งหมดอยู่ใน `app/src/main/java/com/aksonocr/scan/`)

```
Bitmap ──► buildDetectionInput (ROI/realtime, upscale ≤1600)
        ──► HybridTextDetector  (ML_KIT | ONNX | HYBRID)
              • MLKitTextDetector      box แกนตรง, ไม่มี score
              • OnnxDbTextDetector     DB det → DbDetPostProcessor (polygon/score)
              • BoxMerge.union         IoU<0.5 เท่านั้นที่เพิ่ม (กันอ่านซ้ำ)
        ──► BoxSplitter            กล่อง ≥2.2× median = หลายบรรทัด
        ──► Akson rec (rec.onnx + rec_charset.json, BGR, H=48)
        ──► PageArtifact (lines, qrRaw, detectedBoxes/onnxBoxes/mlkitBoxes/emptyBoxes, versions)
        ──► FinancePipeline.analyze (±QR, ±entities, ±ownerNames)
              SlipQr → DocClassifier → RecordExtractor/Receipt/RowSegmenter → SafetyGate
        ──► RunRecord (records[].decision + reasons + description)
```

## 3. ค่าที่ "ล็อก" แล้ว (ห้ามแก้โดยไม่มีตัวเลขรองรับ)

| เรื่อง | ค่า | เหตุผล (เคสจริง) |
|---|---|---|
| det params | **thresh 0.2 / boxThresh 0.4 / unclip 1.4** | ตรงกับ `Slip-Thai-Reader` (`det_tiny.onnx` ตัวเดียวกัน) ที่หาชื่อบนสลิป KBank เจอ; ค่า 0.3/0.6 ทำให้ชื่อหลุด |
| det input | **ย่อให้ด้านยาว 960, round ×32, cap 2000** | เดียวกัน (996×1326 → 736×960) |
| det color | **BGR** + mean/std PP-OCR | ตรงกับ reference (ถ้าจะลอง RGB ต้องมีตัวเลข recall รองรับ) |
| anchor ยอด | `MIN_ANCHOR_LINE_CONFIDENCE = 0.90` | ยอดอ่านได้ 0.93 บนสลิปจริง (เดิม 0.95 ทำให้ DRAFT เปล่า ๆ) |
| ยอดที่ auto-import | ต้องมี label+สกุล/ทศนิยม **หรือ** amount slot (mask อยู่บน/ค่าธรรมเนียมอยู่ล่าง) | กันยอดผิดแบบเงียบ |
| payee | ตัดคำนำหน้า, ปฏิเสธชื่อธนาคาร (`Banks.isBankName`), mask, โลโก้ (`QKe`, `Prompt`/`Pay`), แคปชัน QR, บรรทัดวันที่ | จากสลิป BBL/KBank/SCB |
| ชื่อที่ถูกตัดบรรทัด | `completeWrappedName()` ต่อให้ถ้าวงเล็บเปิดค้าง (`WONGNAI MERCHANT (QR` + `BY TTB)`) | เคส 020204 |
| เอกสารที่ไม่ใช่สลิป | `NON_SLIP_DOCUMENT` (หุ้น/FX/broker) → REJECT | Dime! ยืนยันซื้อหุ้น USD |

## 4. ปัญหาที่ค้างอยู่ (ตามลำดับความสำคัญ)

1. **ชื่อ KBank 2 ใบ (020159, 020202) ยังหาย**: `boxes=11 read=11 empty=0` = ไม่มี box ที่ตำแหน่งชื่อ
   → เพิ่งปรับ det params ให้ตรง reference **ยังไม่ได้รับผลรอบใหม่** (ต้องดู `onnx=…`/`mlkit=…`)
2. **REC อ่านเพี้ยน 1–2 ตัว**: `อาหารตามสั่งแม่น้อง` → `วาหารตามสั่งแม่น้อ` (ยอดถูก)
   → ทางแก้ที่วางไว้: A/B PP-OCRv5 Thai rec (7.5 MB) เฉพาะบรรทัด score ต่ำ
3. **ใบเสร็จ/statement**: ยังไม่ทดสอบ (ต้องมีภาพ) — reading order/คอลัมน์จาก polygon ยังไม่ทำ
4. **`recall` ยังวัดไม่ได้**: รอ `expect.lines[]` (บรรทัดที่พิมพ์จริงบนภาพ)

## 5. ขั้นถัดไป

- **สลิป: จบ** (รอแค่ build ยืนยัน 2 กฎล่าสุด: `_` ใน `JUNK_CHARS` ถูกเอาออก + receiver เลือกชื่อยาวสุด)
- **ถัดไป: โปรเจกต์ใบเสร็จ `receipt_ocr/`** — ดูรายละเอียดและลำดับงานใน **§17**
- (ค้าง/ไม่เร่ง): D2 batch album, `expect.lines[]` เพิ่มเติม, statement/SMS

## 6. กติกาการทำงาน (สำคัญ)

- **build/test ผ่าน GitHub Actions เท่านั้น** (workflow `workflow_dispatch`) — ไม่มี Gradle/SDK ในเครื่องที่ผมทำงาน
- **ไฟล์ที่เปิดอยู่ใน editor**: การแก้จะอยู่ใน buffer จนกว่าจะ Save → **ต้อง Save ก่อน commit**
  - หลังแก้หลายไฟล์ agent **ต้องปิดท้ายด้วยรายการไฟล์ที่ต้อง Save**
- **เพิ่มฟิลด์ diagnostic ให้ detection ต้องแก้ครบ 3 ที่** (ล้มเหลวมาแล้ว 1 ครั้งจริง):
  1. `data/detection/MlKitTextDetector.kt` → `DetectionResult`
  2. `data/OcrRepository.kt` → `private class DetectionRun` + จุดที่ `return DetectionRun(...)` map ค่า
  3. `pipeline/Artifacts.kt` → `PageArtifact` (+ ส่งค่าที่ call site)
  ถ้าลืมข้อ 2 จะได้ `Unresolved reference 'inputWidth'` ใน CI (เกิดกับ `MlKitTextDetector` รอบ det params)
- อย่ารัน `cargo fmt` ทั้ง crate (ดู `AGENTS.md`), Rust tests: `mkdir -p build && cd src-tauri && cargo test --lib`
- หลังแก้ทุกครั้ง: ตรวจวงเล็บ/ปีกกา (ตัวนับที่ข้าม string/comment) + รัน simulation ของ logic ที่เพิ่งแก้ ถ้าทำได้

## 7. ไฟล์อ้างอิงสำคัญ

| ไฟล์ | เนื้อหา |
|---|---|
| `docs/PIPELINE.md` | stage, reason codes, gate rules, dataset/description, playbook เพิ่มธนาคาร |
| `docs/DETECTION.md` | hybrid det, ค่าที่ตรงกับ reference, DB postprocess, วิธีวัด recall |
| `docs/LAB.md` | corpus, `expect.json` (รวม `lines[]`), metric, accept-golden |
| `docs/MODELS.md` | rec.onnx / det.onnx (imported > bundled) |
| `AGENTS.md`, `agent.md` | กติกาโปรเจกต์/บิลด์ |
| `/result/ocrlab/` | เคส + ผลรัน (JSON) ที่ผู้ใช้ให้มา |
| `/demo/`, `/newref/` | ภาพสลิปจริง และโปรเจกต์อ้างอิง (อ่านเท่านั้น) |

## 8. Resume protocol (ทำทุกครั้งหลัง context ถูก compact)

ถ้าเพิ่งกลับมาโดยไม่มีบริบทของการคุยก่อนหน้า ให้ทำตามลำดับนี้ **ก่อนแก้โค้ดใด ๆ**:

1. อ่าน `docs/STATUS.md` (ไฟล์นี้) → `docs/DETECTION.md` → `docs/PIPELINE.md`
2. อ่านไฟล์ที่แก้ล่าสุด 3–5 ไฟล์ (ดูหัวข้อ 3 ว่าล็อกอะไรไว้):
   `pipeline/DbDetPostProcessor.kt`, `data/detection/OnnxDbTextDetector.kt`,
   `pipeline/PartyExtractor.kt`, `pipeline/RecordExtractor.kt`, `lab/LabRunner.kt`
3. อ่าน `<latest>` ใน `/result/ocrlab/results/` → เอา `det=`, `boxes/read/empty`, `onnx=`, `mlkit=`, `decision`, `reasons`
4. **สรุปกลับให้ผู้ใช้ 5 บรรทัด**: ทำอะไรเสร็จ / ค่าที่ล็อก / ปัญหาค้าง / ขั้นถัดไป / สิ่งที่ต้องขอ
   แล้วค่อยเริ่มงาน — ห้ามเดาว่าจำอะไรได้
5. ถ้าจะเปลี่ยนค่าที่อยู่ในหัวข้อ 3 **ต้องมีตัวเลขรองรับ** (recall/boxes/decision จาก lab) และบอกผู้ใช้ว่าวัดจากอะไร

### คำสั่งที่ผู้ใช้ควรพิมพ์หลัง compact

```
อ่าน docs/STATUS.md แล้วทำงานต่อจาก D1 (ตรวจผล det params ใหม่)
```

### วิธีทดสอบว่า agent ยัง "เหมือนเดิม" (3 คำถาม)

| ถาม | คำตอบที่ถูก |
|---|---|
| det ใช้ค่าไหน และเพราะอะไร | 0.2 / 0.4 / 1.4 + resize 960 round ×32 — ตรงกับ reference `det_tiny.onnx` ตัวเดียวกัน |
| ชื่อ KBank ยังหายเพราะอะไร | ไม่มี box ที่ตำแหน่งชื่อ (boxes=read, empty=0) — ยังไม่ใช่ parser/REC; รอผล det params ใหม่ |
| ขั้นถัดไปคืออะไร | D1 ตรวจผล det → D2 two-tier batch → D3 ใบเสร็จ (polygon/columns) → D4 rec A/B |

## 9. D1 baseline — `lab-20261209-020456.json` (รันด้วย det 0.3/0.6, input 1024×1344)

ใช้ตารางนี้เทียบกับผลรันครั้งถัดไป (คอลัมน์ `onnx`/`mlkit` จะมีเฉพาะ build ใหม่)

| เคส | boxes | empty | lines | decision | หมายเหตุ |
|---|---|---|---|---|---|
| 020159 | 11 | 0 | 11 | DRAFT | **ชื่อ KBank หาย** (ไม่มี box ที่ตำแหน่งชื่อ) |
| 020202 | 11 | 0 | 11 | DRAFT | **ชื่อ KBank หาย** |
| 020204 | 14 | 0 | 14 | DRAFT | payee `WONGNAI MERCHANT (QR` ขาดครึ่ง |
| 020206 | 16 | 1 | 15 | AUTO_OK | payee เพี้ยน 1–2 ตัว (`แม่น้อ`) |
| 020210 | 11 | 0 | 11 | DRAFT | |
| 020214 | 15 | 0 | 15 | AUTO_OK | เคยได้ `payee=Prompt` (โลโก้) |
| 020215 | 16 | 0 | 16 | AUTO_OK | |
| 020217 | 16 | 0 | 16 | DRAFT | ยอด conf 0.93 → anchor เดิม 0.95 (แก้เป็น 0.90 แล้ว) |
| 020220 | 16 | 1 | 15 | AUTO_OK | |
| 020222 | 13 | 3 | 10 | AUTO_OK | |
| 020224 | 14 | 1 | 13 | AUTO_OK | |
| 020226 | 17 | 0 | 17 | AUTO_OK | |

สรุป baseline: `autoOk 7 · draft 5 · reject 0 · unsafe 0` · fieldAccuracy 1.00 ทุกฟิลด์ · `lineRecall = null`
ทุกเคส (ยังไม่มี `expect.lines[]`)

### D1 checklist (เทียบผลรันใหม่)
1. `page.detInputWidth × detInputHeight` = **736×960** บนสลิป KBank/SCB (996 px กว้าง) — ถ้าเป็น 1024×1344 = build เก่า
2. `page.onnxBoxes > 0` และ `page.mlkitBoxes > 0` ⇒ hybrid ทำงานทั้งคู่
3. `detectedBoxes` เพิ่มจาก baseline (คาด +2…+5) และมีบรรทัดชื่อใน `page.lines` ของ 020159/020202
4. `emptyBoxes` อาจเพิ่ม — ถ้าเพิ่ม ต้องดูว่าเป็นกล่องที่ REC อ่านไม่ออก ไม่ใช่กล่องขยะ
5. `unsafeCount` ต้อง **0** และ `autoOkCount` ไม่ลดลง (คุณภาพต้องไม่แลกมากับ recall)

### D1 ผลรันจริง (lab-20261209-034132) — **ล้มเหล่ว 11/12**

หลักฐานจาก JSON: `onnx=1 mlkit=11` ทุกเคส, box เดียวครอบ **เต็มภาพ** `(0,0,992,1326)`,
`lines=1` (ข้อความ `"น"` conf 0.11), `recognizeMs=32` — อีก 11 กล่องถูกข้ามเงียบ ๆ ⇒ `NO_TEXT` ⇒ REJECT

**ข้อสรุป**: ONNX det **ไม่เคยให้กล่องที่ใช้ได้เลย** — ที่ 0.3/0.6 ได้ **0 กล่อง** (เลยดูเหมือน ML Kit ทำงาน)
พอ 0.2/0.4 ได้ **1 กล่องเต็มหน้า** ซึ่งไปกิน ML Kit ทั้งหมด (regression)

**แก้แล้ว (กันถาวร)**:
- `pipeline/BoxSanity.kt` — ทิ้ง box ที่กินพื้นที่ ≥ 80% ของหน้า (ทั้งใน OnnxDbTextDetector และใน merge ของ hybrid)
- `errors` มีบรรทัด `det-map: map WxH min=.. max=.. mean=.. above=..% components=.. dropped=..`
  ⇒ รอบหน้าจะรู้ทันทีว่า map **คงที่** (ผิดที่ input/โมเดล) หรือ **ช่วงปกติ** (ผิดที่ threshold)
- `errors` มีบรรทัด `recognize: ข้าม N/M กล่อง` — กันอาการ "12 boxes, 0 lines, 0 empty" กลับมาอีก

**ค้าง**: หาสาเหตุที่ prob map ผิด (ถ้า min≈max ⇒ input tensor ไม่ตรงกับที่โมเดลต้องการ)

## 10. รอบ "ปิด DRAFT 3 สาเหตุ" (ทำแล้ว — รอวัดผล)

สลิปคือตัวหลัก ⇒ ยังไม่ประกาศผ่านจนกว่าจะผ่านครบ

| สาเหตุที่ค้าง | แก้อย่างไร | หลักฐาน |
|---|---|---|
| `DIRECTION_GUESSED` | `DirectionClassifier` เพิ่ม fuzzy match คำของธนาคาร (**0.75**) + BUSINESS_MARKERS `merchant`, `qr by` | วัดจริงบนคอร์ปัส: บรรทัดที่เป็น `โอนเงินสำเร็จ` เพี้ยน ได้ **0.818** (`โดนเงินสำเร็จ`, `โอมเงินสำเร็อ`) ส่วนตัวถัดไปสูงสุดแค่ **0.643** ⇒ 0.75 อยู่กลางช่องว่าง | 
| `PAYEE_FROM_RECOVERY` | **อ่าน 2 แถบแล้วตรงกัน** (similarity ≥ 0.90) → `ENGINE_STRIP_CONFIRMED` → `PAYEE_CONFIRMED` (ไม่ blocker) | เทียบสอง reading ใน `recoverNameLines` |
| ขยะจาก strip | `JUNK_CHARS` + `looksLikeStatusLine` (fuzzy ≥ 0.82) ใน `cleanedName` | `เอคจลากร9+.an`, `โอมเงิมสำเร็จ. าO<e` ถูกตัด |

⚠️ **บทเรียน**: บรรทัดสถานะที่พิมพ์เพี้ยน (`โดนเงินสำเร็จ`) ต้อง **ถูกเพิ่มเข้าหน้า** เพราะเป็นหลักฐาน
ทิศทางเดียวของสลิป — `looksLikeStatusLine` จึงเป็น public และ `recoverNameLines` ยอมรับบรรทัดสถานะ
เวอร์บาติม (แต่ `cleanedName` กันไม่ให้มันเป็น payee และไม่นับเป็น `cleaned`)

**ค้าง**: ถ้า 2 แถบอ่านไม่ตรงกัน (< 0.90) → ยัง DRAFT โดยดีไซน์ (ไม่ใช่บั๊ก)

## 11. ข้อกำหนดใหม่: sender บังคับ + payee ต้องเป็นปลายทางจริง (user สั่ง)

**Sender เว้นไม่ได้**: ใช้เทียบกับชื่อเจ้าของเครื่อง เพื่อกัน "สลิปของคนอื่น"
- `ReasonCode.SENDER_MISSING` → **blocker** (สลิปที่ไม่พิมพ์ชื่อผู้โอน → DRAFT)
- `ReasonCode.SENDER_NOT_OWNER` → **blocker** เมื่อ `ownerNames` ไม่ว่างและไม่ตรงกับ sender
- `SafetyGate.decide(..., ownerNames = …)` — `FinancePipeline` ส่งให้ทั้ง 5 call site (slip/receipt/statement)
- Lab: `ExpectedRecord.sender` + `LabRunner.compareText("sender", …)` ⇒ วัดผลได้แล้ว
- ⚠️ ใน Lab: ถ้าใส่ owner name ไว้ **ต้องเป็นชื่อเจ้าของสลิป (ชาโลม อินช้อย)** ไม่งั้นทุกใบจะ SENDER_NOT_OWNER

**จอกับของจริง (063917)**: `ไปยัง LINE Pay` คือ payment rail — ปลายทางคือ `บริษัท วงใน มีเดีย จำกัด`
- `PartyExtractor.PAYMENT_CHANNELS` + `merchantBehindChannel()` → payee = บริษัท, `channel = LINE Pay`
- `RecordDraft.channel` (ใหม่) เพื่อไม่ให้ข้อมูลหาย

**บักที่เจอจากข้อมูล**: `JUNK_CHARS` เคยมี `*` → ชื่อ `นายชาโลม อ*` (สลิป KTB ปิดบังด้วยดอกจัน) ถูกตัดทิ้งทั้งค่า ⇒ เอา `*` ออก
และ `stripHonorific` ตัดดอกจันท้ายชื่อออกดัวย

**Trigger ของ strip-sweep (แก้แล้ว)**: เดิมต้องมี label `จาก` — แต่ในแล็บ label อ่านไม่เจอ
หรือชื่อไม่ถูก box เลย (063921 อ่านได้ `D`/`C5`, 063924 อ่าน `จาก` ได้แต่ชื่อไม่มา)
⇒ **sender ว่าง = trigger เสมอ** (ไม่ต้องรอ label)

## 12. ขีดจำกัดที่ “ยอมรับ” (ไม่ใช่บักค้าง) — DET/REC

บันทึกไว้เพื่อไม่ให้กลับมาแก้ซ้ำ หรือเข้าใจว่าเป็นบักของ rule:

| เรื่อง | ตัวอย่างจริง | ทำไมยอมรับ |
|---|---|---|
| REC ทิ้งวรรณยุกต์/สระ | `วโรจน เฟองสนธ์` ← `วิโรจน์ เฟื่องสินธ์` | ชั้นโมเดล — ลดได้ด้วย `enrichWithMarks` เมื่อหน้ามีอีก reading แต่ไม่รับประกัน |
| REC เพี้ยน 1–2 ตัวในชื่อ | `จิติรัตน์` ← `ฐิติรัตน์`, `อิบช้อย` ← `อินช้อย` | ชั้นโมเดล — ทางแก้ที่แท้จริงคือ A/B rec (PP-OCRv5) |
| ML Kit ไม่ box บางบรรทัด | payer block (063921 → `D`/`C5`), ร้านใต้ `ไปยัง` | ลดด้วย strip-sweep; ถ้า sweep ยังอ่านไม่ได้ = DET limit |
| ONNX det | 0 กล่อง 12/12 | ปิดเป็นค่าเริ่มต้น (ดู §9) |
| Statement / ใบเสร็จ | 063937 (เดิม STATEMENT) | 063937 แก้เป็น SLIP แล้ว; statement จริงยังไม่รองรับ |
| Dedupe สลิปซ้ำ | ไม่มี | รอชั้น ledger (openjot) |

## 13. ตัวชี้วัดการลู่เข้า (ใช้ตัดสินว่า “นิ่ง” หรือยัง)

```
unsafe = 0                        ต้องเป็น 0 เสมอ (ตอนนี้ ✓)
field accuracy บน golden          ตอนนี้ 1.00 (36 เคส)
DRAFT rate                        ยอมแลกกับ unsafe
บั๊กเชิงระบบใหม่ / 10 สลิปใหม่      ← ตัวชี้หลัก
```

เกณฑ์: บักเชิงระบบใหม่ **= 0 ติดกัน 2 ชุด** (สลิปใหม่ 20–30 ใบ จากแหล่งใหม่) ⇒ ประกาศ “นิ่ง” ได้
ประวัติ: ชุด 12 ใบ → 5 บัก · ชุด 36 ใบ → 8 บัก (คลาสเดิมซ้ำมากขึ้น) ⇒ กำลังลู่เข้า

## 14. Regression fixture จากคอร์ปัส (ทำแล้ว)

- `app/src/test/resources/slip-corpus.json` = สำเนา `lab-*.json` (สลิปจริง 36 ใบ)
- `SlipCorpusTest` replay ทุกเคสผ่าน `FinancePipeline` บน JVM แล้วเทียบกับ golden ของเคสนั้น
  ⇒ แก้กฎอะไรก็ตาม CI จะฟ้องทันทีถ้าทำสลิปเก่าพัง
- อัปเดต: copy lab export ใหม่ทับไฟล์ resource (ไม่ต้องแก้โค้ดเทสต์)
- **ยกเว้น 2 อย่างที่เป็นสถานะเครื่อง ไม่ใช่การอ่าน**: ฟิลด์ `decision` (ขึ้นกับ owner names บนเครื่อง)
  และเคสที่ `DATE_FROM_FILE` (ต้องมี mtime ของไฟล์)

## 15. `expect.lines[]` (line recall)

เพิ่ม lines[] ที่ตรวจจากภาพแล้ว 3 เคสแรก: `063917`, `063921`, `063924`
⇒ `averageLineRecall` จะเริ่มมีค่าจริงในรอบถัดไป (ที่เหลือเติมได้ด้วย `result/ocrlab/LINES_TODO.md`)

**บันทึกจากการตรวจซ้ำ**: ตั้ง 0.82 ครั้งแรก — พลาด เพราะข้อความจริง (`โดนเงินสำเร็จ` ที่ `สำเร็จ` เพี้ยนเป็น `สำเร็จ`) ได้แค่ **0.818** ⇒ ลดเป็น **0.75** หลังวัดการกระจายของทั้งคอร์ปัส (154 บรรทัด)
**นิยามผ่านของสลิป**: ทุกใบได้ amount/date/payee/ref/kind ถูก + decision ตรง golden + unsafe = 0 +
lineRecall ≥ 0.9 (ต้องมี `expect.lines[]`) + คอร์ปัส ≥ 30 ใบ ครอบทุกธนาคารที่มี profile

## 16. รอบสุดท้ายของสลิป (ทำแล้ว — ยืนยันแล้ว)

### 16.1 ต้นเหตุ det ที่แท้จริง (0.5 ปีของ mystery จบ)

KanjiNode lab `model_lab` (Node + wasm) รัน det เดียวกัน → ได้ **17 กล่อง** (4-conn = 8-conn = 17 ทุก threshold)
แต่ Android ได้ `components=1` ⇒ ไม่ใช่ connectivity/threshold/โมเดล

**ต้นเหตุ**: `DbDetPostProcessor.needsSigmoid` ใช้ `value < 0f` เข้ม → float noise `-0.0000001`
ทำทั้งแมปถูก sigmoid ⇒ background 0.02 → **0.505** ⇒ ทุกพิกเซลเกิน threshold 0.2 ⇒ 1 ก้อนเต็มหน้า
⇒ `BoxSanity` ทิ้ง 
**แก้**: `SIGMOID_MARGIN = 0.05f` (`value < -0.05f || value > 1.05f`) + เทสต์ `float noise near zero...`

### 16.2 rec A/B (Akson vs PP-OCRv5 Thai) — **Akson ชนะ**

ทำใน `model_lab` (det เดียวกัน ต่อกล่อง) — สลิป 063919:

| บรรทัด | Akson (rec.onnx) | Paddle (th_rec.onnx) |
|---|---|---|
| วันที่ | `08 เม.ย. 2569 - 12:49` ✓ | `…12:49)4` ✗ |
| รหัสอ้างอิง | ✓ 0.973 | `DC … O` ✗ |
| ชื่อร้าน | `1 เกี๋ยงโภชนา` (สระถูก) | ` เกียงโภชนา` (ตก ี) |
| รหัสร้านค้า/ธุรกรรม | ✓ | `2…` / `O…` นำหน้า |
| footer | ✓ | `…คิอาร์โค้นี้เพึ่` |
| ชื่อผู้โอน | `△ นาย ชาโลม อินช้อย` | ✓ สะอาด |
| เลขบัญชีปิดบัง | `xXX-XXx019-2` | `xxx-xxx019-2` ✓ |

confidence: Akson 0.93–0.9997 · Paddle 0.71–0.99 · เวลาเท่ากัน
⇒ **คง `rec.onnx` (Akson)** · `th_rec.onnx` เก็บไว้เป็น alternative ไม่สลับ

### 16.3 ความเร็ว (ไม่เสียคุณภาพ)

- recognize บรรทัดแบบ **ขนาน 2 worker** (`chunked(RECOGNITION_PARALLELISM)` + `async`) — order เดิม
- `HybridTextDetector` สร้าง ML Kit แบบ **lazy** (เดิมสร้าง+โหลด recognizer ทุกครั้งแม้ไม่ใช้)

### 16.4 2 กฎสุดท้าย (รอ build ยืนยัน)

- `JUNK_CHARS` **ไม่มี `_`** แล้ว (ชื่อร้าน `LAWSON108_ P3576 -MRT KLON` → payee 170743)
- receiver: ถ้าไม่มี business → เลือกชื่อที่ **ตัวอักษรมากสุด** (`ไบที่` vs `ฐิติรัตน์ ไชยทิศ` → 170831)

### 16.5 `model_lab/` (เครื่องมือที่ต้องเก็บ)

`model_lab/` (Node + onnxruntime-web wasm) — รัน `npm start` → http://localhost:5178
มี models/ (5 ไฟล์) · samples/ · ปุ่ม Export JSON · ใช้ตอบคำถาม det/rec ได้ทันที

## 17. งานถัดไป: โปรเจกต์ใบเสร็จ `receipt_ocr/` (ตัดสินแล้ว — ยังไม่เริ่มโค้ด)

### 17.1 การตัดสินใจที่ล็อกแล้ว

| เรื่อง | ข้อสรุป |
|---|---|
| โครงการ | **แยกโปรเจกต์ใหม่** `receipt_ocr/` (workspace root) — ห้ามแตะ `scan_ocr_akson-main` |
| ส่งอะไรให้ AI | **เฉพาะ crop กระดาษ** (ตัดขอบ → ย่อด้านยาว ≤1600) |
| AI ตัวหลัก | **Google Gemini** + รองรับ OpenAI-compatible (OpenRouter/Ollama) |
| ⚠ DeepSeek | API `deepseek-chat` **ไม่รับรูป** — ต้องผ่าน OpenRouter ไปโมเดล vision |
| key | ผู้ใช้กรอกในแอป → **EncryptedSharedPreferences** (ห้าม hardcode/CI secret) |
| offline | มี **local fallback** (det+rec เดิม) + toggle "ออฟไลน์เท่านั้น" |
| consent | dialog ครั้งแรก "ส่งภาพไปยัง <provider>" |

### 17.2 หลักการ: AI ไม่มีสิทธิ์ข้าม gate

`ReceiptValidator` (pure, testable):
```
sum(items) == subtotal (±100 สตางค์)
subtotal + vat − discount == total (±100)
qty × unit == amount (±1)
⇒ ไม่ลงตัว = RECEIPT_TOTALS_MISMATCH → DRAFT
```
+ cache by hash(crop) · timeout 20s · retry 1 ครั้ง · ห้าม log key

### 17.3 เฟส

| เฟส | เนื้อหา | เกณฑ์ผ่าน |
|---|---|---|
| **P0** | โปรเจกต์ Android แยก `com.aksonocr.receipt` · CI workflow_dispatch เหมือนสลิป | build ผ่าน |
| **P1** | `PaperGate` (pure Kotlin): ขอบกระดาษครบ · เอียง <10° · เบลอ (Laplacian variance) · แสงจ้า (clip ratio) | unit tests + overlay |
| **P2** | ถ่าย + 4-point warp + ย่อ ≤1600 JPEG q85 | ภาพตรง |
| **P3** | AI client (Gemini + OpenAI-compatible) + schema + validator | ใบเสร็จ 2 ใบ: items/totals ถูก |
| **P4** | Local fallback: ก็อป core จากสลิป + column pairing | offline ใช้ได้ |
| **P5** | `Receipt` JSON schema ยืนพื้นเดียวกับ openjot import | ตรงสัญญา |

### 17.4 ไฟล์ที่ก็อปจากแอปสลิป (พร้อม marker `// copied from scan_ocr_akson@<commit>`)

`BitmapLoader`, `BitmapUtils`, `LinePreprocessor`, `AksonRecognitionEngine`, `CtcGreedyDecoder`,
`CharsetLoader`, `DbDetPostProcessor`, `DetResize`, `BoxSanity` + โมเดล `det.onnx`, `rec.onnx`, `rec_charset.json`
**ไม่ก็อป**: `PartyExtractor`, `SlipQr`, `SlipProfiles`, `DirectionClassifier`, `HybridTextDetector`

### 17.5 สถานะ (อัปเดตแล้ว)

**P0–P5 เขียนครบแล้ว** ใน `receipt_ocr/` (ยังไม่ผ่าน CI build) — ดูมือถือ/รายละเอียดต่อที่
**`receipt_ocr/docs/STATUS.md`** (ค่าที่ล็อก, กติกาความปลอดภัย, ขั้นถัดไป, resume protocol)
ขั้นถัดไป: Save → push → Actions → **Android Manual Build (receipt)** → แก้ error จาก build แรก

## 18. Resume protocol หลัง compact — อ่านตามลำดับนี้

1. อ่าน **ไฟล์นี้ `docs/STATUS.md`** (ถึง §17) → รู้สถานะ+แผน
2. อ่าน `docs/DETECTION.md` เฉพาะถ้าจะแตะ det; `docs/PIPELINE.md` ถ้าจะแตะ field
3. ถ้าทำสลิปต่อ: ดู `result/ocrlab/results/lab-*.json` ล่าสุด → `page.errors` (det-map), `decision`
4. ถ้าทำใบเสร็จต่อ: เริ่มที่ **§17.5** (P0+P1) — อย่ารื้อ `scan_ocr_akson-main`
5. ก่อนแก้: บอกผู้ใช้ว่าจะท้าอะไร (1-2 บรรทัด) — ถ้าไม่ชัดให้ใช้ `ask_user_question` ไม่ใช่เดา
6. หลังแก้: balance check (string-aware, ระวัง backtick + regex ใน scanner), ชื่อเทสต์ห้ามซ้ำ,
   ชื่อ local val ห้ามซ้ำ scope, และปิดท้ายด้วย **รายการไฟล์ที่ต้อง Save**

