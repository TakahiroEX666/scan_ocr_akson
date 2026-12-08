# OCR Lab (debug harness)

เครื่องมือวัดผลของโปรเจกต์นี้ อยู่ในแอปเดียวกัน ไม่ใช่แยก desktop tool เพราะ pipeline จริง
(ML Kit + ONNX + preprocessing) มีอยู่บน Android เท่านั้น

## 1. เปิดใช้งาน

1. build debug (`assembleDebug`)
2. สแกนภาพนิ่ง 1 ใบ → หน้า Result
3. **กดค้างที่บรรทัด debug** ล่างสุดของหน้า Result → เปิด `OCR Lab`
   (`LabActivity` ถูก guard ด้วย `BuildConfig.DEBUG` และไม่ exported)

## 2. โครงสร้างโฟลเดอร์

```
Android/data/com.aksonocr.scan/files/ocrlab/
  cases/
    <caseId>/
      image.jpg          ← ภาพที่ใช้ทดสอบ (jpg/png/webp)
      expect.json        ← ค่าที่ถูกต้อง (ไม่บังคับ แต่ถ้าไม่มีจะวัดผลไม่ได้)
  results/
    lab-20260120-193355.json   ← ผลทั้งรอบ (มี RunRecord เต็มของทุกเคส)
  corrections.jsonl            ← ทุกครั้งที่ผู้ใช้แก้ข้อความในหน้า Result
```

ดึงออกมาดูบนเครื่องคอมพิวเตอร์ได้เลย:

```bash
adb pull /sdcard/Android/data/com.aksonocr.scan/files/ocrlab
```

## 3. รูปแบบ `expect.json`

```json
{
  "docType": "SLIP",
  "records": [
    {
      "amountSatang": 125000,
      "dateIso": "2026-01-14",
      "kind": "SPENDING",
      "payee": "ปุ๊ เรือสำเภา",
      "ref": "0141234567890",
      "decision": "AUTO_OK"
    }
  ],
  "ocrText": "โอนเงินสำเร็จ …",
  "lines": [
    "ชำระเงินสำเร็จ",
    "08 ธ.ค. 2569 22:15",
    "วีโรจน์ เ",
    "XXX-X-x2914-x",
    "อาหารตามสั่งแม่น้อง",
    "115.00 บาท"
  ],
  "note": "KBank K PLUS, จอถ่าย"
}
```

หลักการ: **field มาก่อน text** — `amountSatang/dateIso/kind/payee` คือสิ่งที่ต้องถูก
ส่วน `ocrText` ใช้คำนวณ CER เท่านั้น (ถ้าไม่ใส่มา ก็ไม่เป็นไร)

**ฟิลด์ไหนไม่ใส่ (หรือเป็น `null`) = ฟิลด์นั้น “ไม่ได้วัด”** ไม่ใช่ “ผิด” —
เช่น `expect.json` ที่ไม่มี `dateIso` จะไม่ถูกนับใน accuracy ของ `date`
(ก่อนหน้านี้มันถูกนับเป็น 0.00 ซึ่งทำให้ตัวเลข accuracy ตกโดยไม่มีสาเหตุ)

- `amountSatang` เป็นสตางค์ (1 บาท = 100) — `125000` = 1,250.00 บาท
- `payee` ใช้เทียบแบบ fold (ไม่สนช่องว่าง/เครื่องหมาย) และถือว่า match ที่ ≥ 80 % similarity
- `decision` ใช้เมื่อต้องการล็อกพฤติกรรมของ safety gate ด้วย
- **`lines[]`** = บรรทัดที่ **พิมพ์จริงบนภาพ** (พิมพ์ตามที่เห็น) → ใช้คำนวณ **line recall**
  (`อ่านได้ / ที่พิมพ์`) ซึ่งเป็นตัวเลขที่บอกว่า detector/preprocess ดีขึ้นหรือไม่
  ไม่ใส่ก็ไม่ผิด แต่จะไม่มีตัวเลข recall และ **ไม่มีทางวัดผลการเปลี่ยน detector ได้**

## 4. ปุ่มในหน้า Lab

หน้า Lab ถูกจัดใหม่เป็น **การ์ดต่อเคส** (ไม่ใช่ log ยาว ๆ แล้ว):

| ส่วน | แสดงอะไร |
|---|---|
| **Run all / Reload** | รันทุกเคส / อ่านโฟลเดอร์ `cases/` ใหม่ |
| **Import case / Accept golden / Export** | เพิ่มเคส / เขียน `expect.json` / เขียนผลรอบล่าสุด |
| **Entities** | สร้าง `ocrlab/entities.json` (ถ้ายังไม่มี) แล้วบอกจำนวน — เป็น dataset ที่ใช้ติดคำอธิบาย |
| **ช่อง “ชื่อเจ้าของ” + Save** | ตั้งชื่อเจ้าของ (คั่นด้วย `,`) — จำเป็นต่อการแยก “โอนตัวเอง” ออกจาก “รายจ่าย” (`PIPELINE.md §9`) |
| **การ์ดเคส** | docType/profile + bank + decision (เขียว/เหลือง/แดง) · ทุกฟิลด์เป็น `ชื่อ=ค่าจริง ✓/✗` · **recall** · reasons · timings + **`boxes/read/empty` + `det`** · **บรรทัดคำอธิบายอัตโนมัติ** (`โอนให้พ่อ · 1,640.00 บาท · 2026-11-30  [name:พ่อ]`) |
| **Boxes** | เปิดภาพ + **กล่อง OCR ทุกบรรทัด** ระบายสีตามบทบาท (ยอด/วันที่/ผู้รับ/ผู้โอน/บัญชี/อ้างอิง) + ตัวเลข confidence + รายละเอียด record |
| **Run this** | รันเคสเดียว (ไม่ต้องรอทั้งชุด) |
| **Expected** | แสดง `expect.json` ของเคสนั้นในบรรทัดสถานะ |
| **แถบสถานะ (ล่างสุด)** | progress, สรุปผลรอบ, path ของไฟล์ export |

### Boxes (ตัวช่วย debug ที่สำคัญที่สุด)

กล่องถูกวาดบนภาพจริงที่ตำแหน่ง `PageArtifact.lines[].box` และสีบอกว่า **บรรทัดนั้นถูกใช้เป็นอะไร**:

| สี | บทบาท |
|---|---|
| เขียว | ยอดเงิน (รวมค่าธรรมเนียม) |
| ฟ้า | วันที่ |
| ม่วง | ผู้รับ / ร้านค้า |
| ฟ้าเขียว | ผู้โอน |
| ส้ม | บัญชีที่ปิด (last4) |
| เหลือง | เลขอ้างอิง |
| **กล่องว่าง** | แดง | กล่องที่ detector จับได้ แต่อ่านไม่ออก — ใช้แยก “DET พลาด” กับ “REC อ่านไม่ออก” |

ดูละเอียดกว่านั้นในแผงข้อความใต้ภาพ: `amount / source / conf / evidence`, `date/time`, `payee`, `sender`, `last4`, `kind`, reasons และ **diagnostics ทุกบรรทัด** พร้อมรายการ `lines[index] conf text` ที่ใช้ index เดียวกับกล่อง

ผลที่พิมพ์ต่อเคส:

```
• case-20261208-064818 · SLIP/kbank_make · amount✓ date✓ kind✓ payee✓ ref✓ decision✓ · AUTO_OK · 1459ms (det=210 rec=1040 qr=48)
   reasons: AMOUNT_FOUND,AMOUNT_LABELED,AMOUNT_CONFIRMED,DATE_FROM_TEXT,DIRECTION_CONFIRMED,QR_PRESENT
```

- `det=… rec=… qr=…` คือเวลาของแต่ละ stage (มิลลิวินาที) — ถ้า `rec` โตผิดปกติ ให้ดูจำนวนบรรทัด/ความกว้างภาพ
- `profile` ต่อท้าย docType (`SLIP/kbank_make`) บอกว่าจับคู่กับ profile ไหน

สรุปท้ายรอบ:

```
— summary —
cases=24 autoOk=9 draft=14 reject=1 unsafe=0
meanCER=0.052
accuracy: amount=0.96 date=0.92 kind=0.92 payee=0.83 ref=0.71 decision=0.79
model=bundled/4500000B pipeline=finance-1
device=Google Pixel 7 / Android 15 (SDK 35)
```

## 5. วิธีใช้เป็น gate (สำคัญ)

กติกาของโปรเจกต์: **ห้าม merge/แจกจ่าย เมื่อ `unsafe > 0`**
และตัวเลข `accuracy` ต้องไม่ลดลงจากรอบก่อน

> เคสที่ pipeline อ่านวันที่ไม่ได้ จะใช้วันที่ของ **ไฟล์ภาพ** เป็น fallback
> (`expect.json` ไม่ต้องใส่อะไร) — ผลจะเป็น `DRAFT` + `DATE_FROM_FILE` เสมอ
> ถ้าเคสนั้นมี `dateIso` ใน `expect.json` และค่าตรงกับวันที่ไฟล์ ก็จะขึ้น date✓ พร้อมกับ DRAFT

| metric | ความหมาย | เป้าหมาย |
|---|---|---|
| `amount` | ยอดเงินตรงเป๊ะ (satang) | ≥ 0.99 |
| `kind` | ทิศทางเงินถูก | ≥ 0.99 |
| `date`, `payee`, `ref` | ฟิลด์ประกอบ | ≥ 0.90 |
| `unsafe` | auto-import ที่ยอดไม่ถูกยืนยัน | **0 เท่านั้น** |
| `meanCER` | คุณภาพตัวอ่าน (fold แล้ว) | ใช้ดูแนวโน้ม ไม่ใช่ gate |

ขั้นตอนทำงานจริง:

1. เปลี่ยนโค้ด (padding, bucket, normalizer, profile…)
2. Run all บนมือถือเครื่องเดิม
3. เทียบ `accuracy`/`unsafe` กับ `results/lab-*.json` ของรอบก่อน
4. ถ้าดีขึ้น → **Accept as golden** เฉพาะเคสที่พฤติกรรมเปลี่ยนอย่างตั้งใจ
5. commit `expect.json` ที่เปลี่ยน + ผลสรุป 1 บรรทัดใน PR/commit message

## 6. Replay โดยไม่รัน OCR ใหม่

`results/lab-*.json` เก็บ `RunRecord` เต็ม (รวม `PageArtifact`) เอาไว้
ถ้าจะแก้เฉพาะ parser/classification/safety:

```kotlin
val run = Json.decodeFromString(RunRecord.serializer(), file.readText())
val replayed = FinancePipeline.analyze(run.page, todayIso = "2026-01-20")
```

→ วัดผลได้ทันทีโดยไม่ต้องเปิดกล้อง/รัน ONNX บนมือถือ

## 7. Corrections (training loop)

หน้า Result เก็บทุกการแก้ข้อความของผู้ใช้ลง `corrections.jsonl`:

```json
{"caseId":"live-1768…","field":"rawText","parsed":"…","corrected":"…","engineVersion":"akson-thai/bundled/4500000B","createdAtEpochMs":1768…}
```

สองทางที่ใช้ข้อมูลนี้:

1. **ตอนนี้ (T1 — tune rules ไม่ train โมเดล)**: เอา correction มาทำเป็น `cases/*/expect.json`
   แล้วรัน lab → เห็นว่ากฎ/profile ไหนพลาด
2. **อนาคต (T2 — train/fine-tune)**: ต้องมีคู่ (crop บรรทัด, ข้อความที่ถูก) ซึ่งจะเก็บจาก
   provenance `lineIndex` ของฟิลด์ที่ผู้ใช้แก้ + `PageArtifact`

## 8. ข้อจำกัดที่รู้อยู่

- `ML Kit` และ `ONNX` ให้ผลต่างกันตามอุปกรณ์/เธรด → เทียบผลข้ามเครื่องไม่ได้แม่น 100 %
  ให้เทียบ "เครื่องเดิม + โมเดลเดิม" เท่านั้น
- เคสที่มี `expect.json` ว่าง/ไม่มี จะไม่ถูกนับใน `accuracy` (แต่ยังถูกนับใน `unsafe`)
- **golden ที่ accept ไว้ก่อนแก้ bug ต้อง accept ใหม่**: ถ้า `expect.json` ถูกเขียนจากรอบที่ผลยังผิด
  (เช่น `dateIso: null` หรือ `decision: "DRAFT"`) หลังแก้โค้ดมันจะกลายเป็น "ผิด" ทันที
  → วิธีที่ถูกคือ **run all → ตรวจว่าผลถูก → Accept as golden อีกรอบ** (หรือลบ `expect.json` ทิ้ง)
- `ocrText` ไม่ถูกเขียนตอน accept golden — ถ้าต้องการวัด CER ต้องเขียน transcript เองด้วยมือ
