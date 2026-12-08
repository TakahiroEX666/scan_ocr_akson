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
| การตัดสิน | `NEEDS_REVIEW`, `DIRECTION_CONFIRMED`, `DIRECTION_INFERRED`, `DIRECTION_GUESSED`, `MULTIPLE_RECORDS` |

## 6. กติกาการตัดสิน (SafetyGate)

`AUTO_OK` ต้องผ่าน **ทุกข้อ**:

1. มียอด **และ** (`amountConfirmed` หรือ `amountStructurallyAnchored`)
2. `amount.provenance.confidence >= 0.80`
3. `page.meanConfidence >= 0.70`
4. มี payee และ `payee.provenance.confidence >= 0.55`
5. มีวันที่ **ที่ไม่ใช่** วันที่จากไฟล์ (`FILE_DATE`) และไม่เป็นวันในอนาคต
6. `kind != UNKNOWN` (ถ้าทายจาก "ผู้รับเป็นบริษัท" จะได้ `DIRECTION_INFERRED` — ไม่บล็อก
   แต่ถ้าไม่มีหลักฐานเลยจะได้ `DIRECTION_GUESSED` — บล็อก)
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

## 9. ownerNames (จำเป็น ไม่ใช่ของแถม)

`FinancePipeline.analyze(ownerNames = …)` ใช้ตัดสินว่าเงินเข้าบัญชีของเจ้าของเองหรือไม่
([RecordKind.SELF_TRANSFER]) — ถ้าไม่มีชื่อนี้ สลิปที่โอนเข้าบัญชีตัวเองจะถูกบันทึกเป็น
**รายจ่าย** และทำให้ยอดใช้จ่ายของเดือนนั้น เบิ้ลเป็นสองเท่าโดยไม่มีใครรู้

ตอนนี้เก็บใน `OwnerStore` (SharedPreferences) เพราะยังไม่มีหน้า Settings:

- `OcrRepository.recognize(ownerNames = …)` ส่งต่อให้ pipeline
- `OcrViewModel` อ่านจาก `OwnerStore` ทุกครั้งที่สแกน
- **OCR Lab** มีช่องกรอก + ปุ่ม “Save owner names” สำหรับตั้งค่าระหว่างทดสอบ

หลักการจับคู่: fold ชื่อ (ไม่สนช่องว่าง/เครื่องหมาย/วรรณยุกต์) แล้วเทียบแบบ substring
ทั้งสองทาง และต้องยาว ≥ 4 ตัวอักษร เพื่อไม่ให้ชื่อสั้น ๆ จับคู่กันเอง

การทำความสะอาดชื่อ (มาจากเคสจริงของ KTB):

- **ชื่อธนาคารถูกปฏิเสธ** เสมอ — KTB พิมพ์ `กรุงไทย` ในที่ที่แอปอื่นพิมพ์ชื่อผู้โอน
  → `Banks.isBankName()` (ชื่อไทย = equality หรือ + `จำกัด/มหาชน`, ชื่ออังกฤษ = contains)
- **คำนำหน้าถูกตัด** — `นางสาว พรทิพย์ งามอารมย์` → `พรทิพย์ งามอารมย์`
  (บรรทัดที่เป็นคำนำหน้าล้วน เช่น `นางสาว` → ไม่ใช่ชื่อ)
- โลโก้ (`QKe`) และบรรทัด mask/จำนวน ไม่ใช่ชื่อ

## 10. รูปแบบสลิปที่ทดสอบไว้แล้ว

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
| `จำนวน` หายไปทั้งบรรทัด (ML Kit ตก) | `AUTO_OK` + `AMOUNT_STRUCTURAL` |
| ไม่มีทั้ง label และไม่มี amount slot | `DRAFT` + `AMOUNT_UNCONFIRMED` |
| วันที่ถูกอ่านเป็น `98 ธ.ค. 2569` | `DRAFT` + `DATE_FROM_FILE` (ถ้ามี fallback) หรือ `DATE_MISSING` |
| วันที่ในสลิปเป็นอนาคต | `DRAFT` + `DATE_IN_FUTURE` |
| ผู้รับคือชื่อของเจ้าของเอง | `SELF_TRANSFER` + `SELF_TRANSFER_SUSPECTED` |
| **KTB NEXT**: ไม่มีบรรทัดบัญชีที่ปิด เลย | ยอดยัง anchor ได้ด้วย label ค่าธรรมเนียมที่อยู่บรรทัดถัดไป (`AMOUNT_STRUCTURAL`) |
| **KTB NEXT**: พิมพ์ `กรุงไทย` เป็นบรรทัดของแอป | ชื่อธนาคารต้องไม่กลายเป็นชื่อผู้โอน (`sender = null`) |
| payee มีคำนำหน้า `นางสาว` | ถูกตัดเหลือ `พรทิพย์ งามอารมย์` |
| ปี พ.ศ. `2569` ในบรรทัดวันที่ | ไม่ถูกเสนอเป็นยอดเงิน (score 0 หายไปจาก diagnostics) |
| **BBL**: ยอดพิมพ์ติดสกุลเงิน `15,640.00THB` | อ่านได้ 1564000 satang (เดิมโดน "ตัวอักษรถัดไป" ตัดทิ้ง) |
| **KBank**: หัวสลิปเป็นโลโก้ ไม่มีคำบอกทิศทาง | ผู้รับเป็นบริษัท (`MPAY`, `COUNTER SERVICE`) → `SPENDING` + `DIRECTION_INFERRED`; ผู้รับเป็นบุคคล → ยัง `UNKNOWN` |
| **SCB**: แคปชันใต้ QR (`ผู้รับเงินสามารถสแกน…`) | ไม่กลายเป็น payee และไม่ถูกอ่านเป็น "เงินเข้า" |
| KBank พิมพ์ `ธ.กสิกรไทย` เหนือบัญชี | ชื่อธนาคารไม่กลายเป็นชื่อผู้โอน (ตัด prefix `ธ.` ก่อนเทียบ) |
| บรรทัดวันที่/เวลา (`1 ธ.ค. 69 19:48 น.`) | ไม่ถูกใช้เป็นชื่อคน |

## 11. AI Agent API (Module ถัดไป) — contract ที่เตรียมไว้แล้ว

`pipeline/Advice.kt` วางรอยต่อไว้โดยไม่เพิ่ม dependency ใด ๆ:

```kotlin
interface ConfidenceAdvisor {
    suspend fun advise(request: AdviceRequest): Advice?
}
```

- `AdviceRequest` ส่งเฉพาะ **ข้อความ** (docType, lines, records, reasons) — ไม่ส่งภาพ, ไม่ส่ง QR, ไม่ส่ง path
  ⇒ ประกาศใน privacy policy ง่าย และลดข้อมูลส่วนตัวที่ออกนอกเครื่อง
- `Advice` ตอบได้แค่ `CONFIRM` หรือ `REVIEW` เท่านั้น — **ห้ามเลื่อน DRAFT ขึ้นเป็น AUTO_OK**
  และห้ามใสค่าใหม่ลง field ใด ๆ: advisor คือ “ตัวกรอง” ไม่ใช่ “แหล่งข้อมูลที่สอง”
  ⇒ ถ้า API ภายนอกเพี้ยนหรือโกหก ความเสียหายสูงสุดคือ “ให้คนกดยืนยัน” ไม่ใช่เงินผิด
- ต่อสายที่ `OcrRepository.recognize(advisor = …)`; ค่าเริ่มต้นคือ `NoopAdvisor` (พฤติกรรมเดิมเป๊ะ)

จุดที่ advisor จะมีค่าที่สุด (ตามที่ทดสอบแล้ว): ใบเสร็จร้านสะดวกซื้อ ซึ่งลำดับแถวและฟิลด์ต้องตีความมาก

## 12. เพิ่มธนาคารใหม่ (playbook)

ทุก `RunRecord` พก `record.diagnostics` ติดไปด้วย (และถูกคัดลง `notes`) — 1 บรรทัดต่อ 1 การตัดสิน:

```
amount=140.00 conf=0.85 score=3 label=false currency=true decimals=true line=8
amountEvidence=structural
cand=140.00 score=3 line=8
cand=10.00 score=0 line=6
date=2026-12-08 from=THAI_OCR
senderLine=-1 receiverLine=5 maskLine=7
```

ขั้นตอนเมื่อเจอสลิปค่ายใหม่ที่ผลผิด:

1. วางภาพเป็นเคสใน Lab → **Run all**
2. อ่าน `note:` ใน log (หรือ `record.diagnostics` ใน `lab-*.json`) แล้้วดูว่าขั้นใดผิด:
   - `amount=… none` → ตัวเลขไม่ได้ถูกมองเห็นเลย (ปัญหา REC/preprocess)
   - `amountEvidence=none` + `cand=` มีค่าถูก → ขาดหลักฐาน (ต้องเพิ่ม label ใน profile หรือปรับ anchor)
   - `amountEvidence=structural` แต่ค่าผิด → ตำแหน่งถูกแต่ OCR อ่านหลักผิด → เคสนี้ต้องใช้ advisor/SMS/statement
   - `date=none` + `date-like:` → รูปแบบวันที่ไม่รู้จัก
   - `receiverLine=-1` → layout คู่สัญญาไม่ตรงกับ anchor
3. ถ้า label เฉพาะค่ายนั้น (เช่น `ยอดใช้จ่าย`) → เพิ่มใน `SlipProfile.amountLabels` (ไม่ต้องแก้ parser)
4. เพิ่มเคสใน `SlipPipelineTest` เป็น regression

## 13. แหล่งอ้างอิงที่นำมาใช้ (credits)

ข้อมูล (ไม่ใช่โค้ด) บางส่วนมาจากโปรเจกต์โอเพนซอร์ส — เก็บไว้เพื่อความโปร่งใส:

| สิ่งที่ใช้ | ที่มา | สัญญาอนุญาต |
|---|---|---|
| ตารางรหัสธนาคาร BOT (`Banks.kt`) | `nuttakulsv/promptpay-slip-parser` (`docs/banks.md`, `src/banks.ts`) | MIT |
| รูปแบบ TLV/CRC + การเติมศูนย์ CRC สั้น + การจับ PromptPay (tag 29/30) | โปรเจกต์เดียวกัน | MIT |
| ตารางแก้คำเดือนที่ OCR อ่านเพี้ยน (`เน.ย.` / `เม.ข.`) และ `und/ung` (บาท) | `OCR-Bank-Slip` (`config/ocr_corrections.json`) | MIT |
| แนวคิด template ROI และ label ต่อ scheme (`ค่าสินค้า`, `จำนวนเงินที่ชำระ`) | `Slip-Thai-Reader` (MIT ตามที่เจ้าของระบุ) + `OCR-Bank-Slip` YAML | MIT |

หมายเหตุการตัดสินใจ: `จำนวนเงินที่ชำระ` อยู่ใน label กลาง เพราะมันคือยอดที่จ่ายจริง
แต่ `ค่าสินค้า` **ไม่** อยู่ — มันคือยอดก่อนหักส่วนลด (เป๋าตังมีทั้ง 105 / −63 / 42)
ถ้าใส่เป็น label กลางด้วย จะเสมอกันที่ score แล้ว pickMain จะหยิบตัวที่มาก่อน = ผิด

สิ่งที่ **ไม่ได้** หยิบมา: ภาพสลิปใด ๆ, โค้ด parser ของเขา, การเรียก cloud VLM, การ verify ออนไลน์

## 14. ใบเสร็จ (ยังไม่พร้อม — ตั้งใจ)

`ReceiptExtractor` + `RowSegmenter` มีอยู่แล้วแต่ **ยังไม่ถูกทดสอบกับใบเสร็จจริง** และลำดับแถว/
การรวมยอดต้องการการตีความมากกว่าสลิป (ซึ่งเป็นงานของ Text Classified + AI Agent ตามแผน)

สิ่งที่ทำให้มันปลอดภัยในตอนนี้:

- ยอดใบเสร็จต้องมาจาก `total`/`subtotal` และต้องกระทบ `subtotal + VAT − discount = total`
  ถึงจะได้ `AMOUNT_CONFIRMED`
- ถ้ายอดไม่กระทบ → `RECEIPT_TOTALS_MISMATCH` → `DRAFT`
- ใบเสร็จจะไม่ถูกจัดเป็น `STATEMENT` หรือ `SLIP` เพื่อไม่ให้ปนกับเส้นทางที่ทดสอบแล้ว

## 15. สวิตช์ที่ยังไม่มี (โดยตั้งใจ)

`AMOUNT_STRUCTURAL` เป็นนโยบาย ไม่ใช่หลักประกันทางคณิตศาสตร์ ถ้าต้องการโหมดเข้ม
(ทุกใบเป็น `DRAFT`) ให้ใส่ธงใน `SafetyGate` เช่น `allowStructuralAmount: Boolean` — ยังไม่ทำ
เพราะต้องรอผลจากเคสจริงหลายค่ายก่อนตัดสินใจ (A/B)

เช่นเดียวกัน: `Banks` รู้จัก 37 รหัส แต่ถ้าเจอรหัสใหม่ จะได้ warning `unknown-bank:xxx`
ไม่ใช่ error — เพิ่มในตารางเมื่อเจอ

## 16. Dataset → คำอธิบายอัตโนมัติ

Scenario ที่ต้องการ: ผู้ใช้โอน/จ่ายผ่านแอปธนาคาร → ได้สลิป → OCR → **เทียบกับ dataset ของผู้ใช้**
→ auto record พร้อมคำอธิบาย เช่น `โอนเงินระหว่างบัญชีของตัวเอง` / `จ่ายที่ 7-Eleven` / `โอนให้พ่อ`

```
KnownEntity(id, label, kind, names[], keywords[], accountLast4[])
        │
EntityResolver.resolve(record, entities) → Resolution(entityId, label, kind, matchedBy, confidence)
        │
Descriptions.describe(record, resolution) → RecordDescription(titleTh, titleEn, detail)
```

ลำดับหลักฐาน (สำคัญ):

| ลำดับ | จับจาก | ตัวอย่าง |
|---|---|---|
| 1 | **ชื่อผู้รับ** ที่พิมพ์บนสลิป | `สมชาย ใจดี` → `พ่อ` |
| 2 | **keyword** ในชื่อผู้รับ/บันทึก | `COUNTER SERVICE CO., LTD/` → `7-Eleven` |
| 3 | **ชื่อผู้ส่ง** (เฉพาะ `INCOME`) | เงินเดือนจากบริษัทที่เคยบันทึก |
| 4 | **เลขบัญชี 4 หลักท้าย** — *ใช้เฉพาะเมื่อไม่มีชื่อผู้รับเลย* | `x-1663` → `ตัวเอง` |

> กฎข้อ 4 สำคัญ: `accountLast4` ใน record คือบัญชีของ **ผู้ส่ง** (mask ตัวแรก) ไม่ใช่ผู้รับ
> ถ้าใช้มันจับคู่ทั้งที่สลิปมีชื่อผู้รับอยู่ จะทำให้ **จ่ายร้านค้า** กลายเป็น `โอนออกจากบัญชีตัวเอง`
> (เจอตอน review ก่อนปล่อย)

**Resolution เป็นเพียง annotation — ไม่เปลี่ยน decision**: สลิปที่ไม่มี payee ยังเป็น `DRAFT`
(`PAYEE_MISSING`) แต่ยังได้คำอธิบายที่จริง เช่น `โอนออกจากบัญชีตัวเอง` + `•••1663`

บนเครื่อง: `ocrlab/entities.json` (กดปุ่ม **Entities** ใน Lab เพื่อสร้างไฟล์ตัวอย่าง)

```json
[{ "id": "self", "label": "ตัวเอง", "kind": "SELF", "names": ["ฐิติรัตน์"],
   "accountLast4": ["2914","1663"] },
 { "id": "seven", "label": "7-Eleven", "kind": "MERCHANT",
   "keywords": ["7-11","เซเว่น","counter service"] }]
```

Production: entity list มาจากฐานข้อมูล (คน/ร้าน/บัญชีที่ผู้ใช้เคยอธิบายไว้) — โค้ด pipeline ไม่ต้องแก้
