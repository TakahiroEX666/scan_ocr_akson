# Finance pipeline (OCR → record → decision)

Module นี้ตอบคำถามเดียว: **ภาพหนึ่งใบ ควรกลายเป็นเงินในบัญชีกี่รายการ และเชื่อได้แค่ไหน**

```
Image (Bitmap / Uri / File)
  │
  ① OcrRepository.recognize()            Android: Bitmap, ML Kit, ONNX
  │    • preprocess → EXIF, ย่อ, crop ROI (realtime)
  │    • DET  ML Kit Latin  = bounding box เท่านั้น (ไม่ใช้ข้อความ)
  │    • REC  rec.onnx      = อ่านตัวอักษร (ไทย+อังกฤษ) ต่อบรรทัด
  │    • QR   ZXing         = อ่านสลิป QR (stills เท่านั้น)
  ▼
  ② PageArtifact                          pure data + JSON
       lines[ { text, normalized, box, confidence, geometricConfidence, engineId } ]
       qrRaw, imageWidth/Height, timingsMs, errors[], versions{}
  │
  ③ FinancePipeline.analyze()             pure Kotlin (unit-testable)
  │    • SlipQr.parse          TLV + CRC-16 → bank / transRef / date
  │    • DocClassifier         SLIP | RECEIPT | STATEMENT | ID_CARD | UNKNOWN
  │    • RecordExtractor       amount, date, payee, ref, memo, direction
  │      ReceiptExtractor      total/subtotal/VAT/discount + line items
  │      RowSegmenter          ภาพหน้าจอหลายรายการ → หลาย record
  │    • SafetyGate            AUTO_OK | DRAFT | REJECT + reason codes
  ▼
  ④ RunRecord (JSON)
       docType, qr, profileId, records[ { record, decision, reasons[] } ],
       page, versions, notes, inputHash, createdAtEpochMs
```

## 1. Stage artifact คือหัวใจ

ทุกอย่างระหว่าง stage เป็น data class ที่ `@Serializable` ได้ (ดู `pipeline/Artifacts.kt`)
ผลที่ได้คือ 3 อย่างพร้อมกัน:

1. **Debug** — dump `PageArtifact` แล้วรู้ว่าพังที่ DET (ไม่มี box) หรือ REC (ข้อความเพี้ยน)
   หรือ parser (อ่านได้แต่จับ field ผิด)
2. **Replay** — เก็บ `run.json` ไว้ แล้วรัน `FinancePipeline.analyze(page, …)` ซ้ำด้วยโค้ดใหม่
   **โดยไม่ต้องรัน ONNX ใหม่** (บนมือถือต่างกันหลายสิบเท่า)
3. **Training data** — `PageArtifact` + ค่าที่ผู้ใช้แก้ = คู่ (input, label) ที่พร้อมใช้

## 2. Provenance: ทุก field รู้ว่ามาจากไหน

```kotlin
data class Provenance(val source: FieldSource, val confidence: Float, val lineIndex: Int)
enum class FieldSource { QR, THAI_OCR, MASKED_ANCHOR, PROFILE_RULE, RECEIPT_TOTAL, USER }
```

`SafetyGate` ตัดสินใจจาก `source` + `confidence` ไม่ใช่จากความหวัง เช่น
ยอดที่มาจาก `PROFILE_RULE` (มี label `จำนวนเงิน`) และมี `บาท`/ทศนิยมกำกับ = ยืนยันได้
ยอดที่มาจากเลขเดี่ยว ๆ กลางหน้า = ต้องให้คนดู

## 3. Second source ของยอดเงิน

| หลักฐาน | ความหมาย | auto-import ได้หรือไม่ |
|---|---|---|
| **label + สกุลเงิน/ทศนิยม** หรือ **ยอดพิมพ์ซ้ำ** | มีแหล่งยืนยันที่สอง (`AMOUNT_CONFIRMED`) | ได้ (ถ้าเงื่อนไขอื่นครบ) |
| **amount slot** — บรรทัดเงินที่มี `บาท` + ทศนิยม วางอยู่ **ใต้บรรทัดบัญชีที่ปิด** หรือ **เหนือ label ค่าธรรมเนียม** + อ่านมั่นใจ ≥ 0.95 + ไม่มียอดอื่นแข่ง (`AMOUNT_STRUCTURAL`) | ไม่ใช่การอ่านซ้ำ แต่เป็น *ตำแหน่งที่ยอดต้องอยู่* | ได้ (ถ้าเงื่อนไขอื่นครบ) |
| ตัวเลขลอย ๆ ที่มีแต่ทศนิยม | ไม่มีหลักฐานพอ (`AMOUNT_UNCONFIRMED`) | ไม่ได้ |

> **ทำไมต้องมี `AMOUNT_STRUCTURAL`**: ML Kit ตกบรรทัด `จำนวน` (ตัวเล็ก สีเทา) เป็นประจำ —
> lab รันจริง 3 ใบไม่พบ label เลยสักใบ ถ้า gate ยอมรับเฉพาะ label ยอดจะค้างเป็น DRAFT ตลอดไป
> แต่ถ้ายอมรับตัวเลขลอย ๆ ก็เสี่ยงหยิบค่าธรรมเนียม/ยอดคงเหลือ → จึงใช้ “ตำแหน่ง” เป็นหลักฐานที่สอง
> และยังคงปฏิเสธเมื่อบรรทัดนั้นอ่านไม่มั่นใจ หรือมียอดอื่นแข่งด้วย

วันที่: ถ้าอ่านวันที่ไม่ได้เลย จะใช้ **วันที่ของไฟล์** เป็น fallback (`FieldSource.FILE_DATE`,
confidence 0.35) เพื่อให้ผู้ใช้มีอะไรให้แก้ — และมัน **บล็อก auto-import เสมอ** (`DATE_FROM_FILE`)
เพราะวันที่ไฟล์คือวันที่บันทึกภาพ ไม่ใช่วันที่เงินเคลื่อน

ยอดที่ไม่มีหลักฐานใด ๆ **ห้าม auto-import** (`ReasonCode.AMOUNT_UNCONFIRMED`) — เป็น invariant
ของโปรเจกต์ ไม่ใช่ setting ที่ปิดได้

## 4. Doc types

| DocType | ตรวจจับด้วย | ผลลัพธ์ |
|---|---|---|
| `SLIP` | มี slip QR, หรือ marker `โอนเงินสำเร็จ` + ยอด | 1 record |
| `RECEIPT` | marker ใบเสร็จ/ใบกำกับภาษี/VAT ≥ 2 ตัว + มียอด | 1 record + line items |
| `STATEMENT` | marker ประวัติรายการ/เงินเข้า-ออก + ยอด ≥ 3 | N records (ตาม `RowSegmenter`) |
| `ID_CARD` | `เลขประจำตัวประชาชน`, `วันเกิด`, `ที่อยู่` | ไม่มี record (ไปทาง parser บัตร) |
| `UNKNOWN` | ไม่เข้าเงื่อนไขใด | พยายาม 1 record แล้วบังคับ `DRAFT` |

## 5. Reason codes (ทำไมถึงไม่ auto-import)

`RunRecord.records[].reasons` เป็นตัวอธิบายทุกอย่างให้ผู้ใช้และให้คุณตอน tune

| กลุ่ม | ตัวอย่าง |
|---|---|
| ยอดเงิน | `AMOUNT_MISSING`, `AMOUNT_UNCONFIRMED`, `AMOUNT_LOW_CONFIDENCE`, `AMOUNT_STRUCTURAL`, `AMOUNT_CONFIRMED`, `RECEIPT_TOTALS_MISMATCH` |
| วันที่ | `DATE_MISSING`, `DATE_IN_FUTURE`, `DATE_FROM_QR`, `DATE_FROM_TEXT`, `DATE_FROM_FILE` |
| คู่สัญญา | `PAYEE_MISSING`, `PAYEE_LOW_CONFIDENCE`, `SELF_TRANSFER_SUSPECTED` |
| QR | `QR_PRESENT`, `QR_MISSING`, `QR_CRC_INVALID`, `QR_PROMPTPAY_REJECTED`, `QR_UNRECOGNISED` |
| ภาพ | `NO_TEXT`, `DETECTION_FAILED`, `LOW_PAGE_CONFIDENCE` |
| การตัดสิน | `NEEDS_REVIEW`, `DIRECTION_CONFIRMED`, `DIRECTION_GUESSED`, `MULTIPLE_RECORDS` |

## 6. กติกาการตัดสิน (SafetyGate)

`AUTO_OK` ต้องผ่าน **ทุกข้อ**:

1. มียอด **และ** (`amountConfirmed` หรือ `amountStructurallyAnchored`)
2. `amount.provenance.confidence >= 0.80`
3. `page.meanConfidence >= 0.70`
4. มี payee และ `payee.provenance.confidence >= 0.55`
5. มีวันที่ **ที่ไม่ใช่** วันที่จากไฟล์ (`FILE_DATE`) และไม่เป็นวันในอนาคต
6. `kind != UNKNOWN`
7. ถ้ามี QR ต้อง `crcValid`
8. ถ้าเป็นใบเสร็จ ยอดต้องกระทบกันได้

ไม่ผ่านข้อใด → `DRAFT` + `NEEDS_REVIEW` (ผู้ใช้เห็นและกดยืนยัน)
ไม่มีข้อความให้อ่านเลย → `REJECT` (ไม่สร้าง record)

## 7. การเพิ่มธนาคาร/ร้านใหม่

เพิ่ม entry ใน `SlipProfiles.ALL` (anchors, BOT code, ชื่อที่แสดง) — **ไม่ต้องแก้โค้ด parser**
แล้วเพิ่มเคสใน lab 1 เคส (`docs/LAB.md`) เพื่อล็อกพฤติกรรม

## 8. สิ่งที่ pipeline นี้ *ไม่* ทำ

- ไม่เขียนลงฐานข้อมูล (แอปเป็นคนตัดสินใจว่าจะเก็บ `RunRecord` ที่ไหน)
- ไม่เดาหมวดหมู่/บัญชี (นั่นเป็น module ถัดไป)
- ไม่เรียก cloud ใด ๆ (offline 100%, ไม่มี `INTERNET` ใน manifest)
- ไม่แตะ `ownerNames` จากที่ไหน: ผู้เรียกส่งเข้ามา (`OcrRepository` ส่ง `emptyList()` ในตอนนี้)

## 9. รูปแบบสลิปที่ทดสอบไว้แล้ว

`SlipPipelineTest` ล็อกเลย์เอาต์จริงของ **make by KBank** ไว้ (ข้อมูลสังเคราะห์):

```text
ชำระเงินสำเร็จ          ← marker ทิศทางเงินออก
08 ธ.ค. 2569 00:49     ← วันที่ไทย + พ.ศ. + เวลา
วีโรจน์ เ               ← ผู้โอน (บรรทัดเหนือ masked account)
XXX-X-X2914-X           ← anchor
2C2P (THAILAND) CO.LTD. ← ผู้รับ
XXX-X-XXXXXX3561-X
จำนวน                   ← label อยู่บรรทัดบน
587.27 บาท
ค่าธรรมเนียม
0.00 บาท
เลขที่รายการ: …
```

ผลที่ต้องได้: `SLIP` · `SPENDING` · `58727` satang · `2026-12-08` · `AUTO_OK` · `unsafe=false`

และทดสอบกรณีที่เกิดขึ้นจริงบนเครื่องแล้ว:

| สถานการณ์ | ผลที่ต้องได้ |
|---|---|
| `จำนวน` หายไปทั้งบรรทัด (ML Kit ตก) | ยัง `AUTO_OK` แต่ reason เป็น `AMOUNT_STRUCTURAL` (ไม่ใช่ `AMOUNT_CONFIRMED`) |
| ไม่มีทั้ง label และไม่มี amount slot | `DRAFT` + `AMOUNT_UNCONFIRMED` (อ่านยอดได้ แต่ไม่เชื่อ) |
| วันที่ถูกอ่านเป็น `98 ธ.ค. 2569` | `DRAFT` + `DATE_FROM_FILE` (ถ้ามี fallback) หรือ `DATE_MISSING` |
| วันที่ในสลิปเป็นอนาคต | `DRAFT` + `DATE_IN_FUTURE` |
