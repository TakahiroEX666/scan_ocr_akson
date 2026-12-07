บทบาท:
คุณคือ Senior Android/Kotlin Engineer ผู้เชี่ยวชาญด้าน Computer Vision, CameraX, ML Kit และ ONNX Runtime

เป้าหมาย:
สร้างโปรเจกต์ Android ด้วยภาษา Kotlin สำหรับระบบ OCR แบบ Offline 100% โดยใช้สถาปัตยกรรม:
- ML Kit Text Recognition v2 ใช้ "เฉพาะ Detection" เพื่อหาตำแหน่งข้อความ (Bounding Box) เท่านั้น
- ONNX Runtime ใช้ "เฉพาะ Recognition" ด้วยโมเดล AksonOCR-Lite `rec.onnx` เพื่ออ่านตัวอักษรไทย
- ห้ามใช้ ML Kit ในการอ่านข้อความภาษาไทย และให้ "ignore" ข้อความที่ ML Kit ปล่อยออกมาทั้งหมด
- ใช้ ML Kit เป็นเพียงตัวหา Bounding Box ของบรรทัดข้อความ แล้ว crop ภาพจาก Bitmap ต้นฉบับไปเข้า ONNX

ขอบเขตฟีเจอร์:
1) โหมด Realtime Camera OCR
   - ใช้ CameraX + PreviewView + ImageAnalysis
   - แสดง Preview กล้องพร้อมกรอบไกด์สำหรับสแกนบัตร/เอกสาร
   - ตรวจจับข้อความแบบ real-time ด้วย ML Kit
   - crop เฉพาะบรรทัดข้อความ แล้วส่งเข้า ONNX Recognition
   - แสดงผลข้อความที่อ่านได้ซ้อนบน preview หรือแสดงใน TextView
   - มี Auto-capture เมื่อผลลัพธ์ผ่านเงื่อนไข เช่น อ่านเลขบัตรประชาชน 13 หลักได้และ checksum ถูกต้องติดกัน N เฟรม
   - ต้อง throttle ไม่ให้ประมวลผลทุกเฟรม และต้องปิด ImageProxy ทุกครั้ง

2) โหมดสแกนภาพนิ่ง/เอกสาร
   - รองรับการเลือกภาพจาก Gallery และ/หรือถ่ายภาพนิ่ง
   - แนะนำให้ใช้ ML Kit Document Scanner เพื่อ crop/deskew เอกสารก่อน แล้วนำ Bitmap ที่ได้เข้าสู่ pipeline เดียวกัน
   - ถ้าไม่ใช้ Document Scanner ให้ใช้ ML Kit Text Recognition หา Bounding Box จากภาพนิ่งแล้ว crop เข้า ONNX

3) โหมดสแกนบัตรประชาชน
   - ใช้ pipeline เดียวกัน แต่เพิ่มการ parse ข้อมูลจากข้อความที่ได้
   - ดึงเลขบัตรประชาชน 13 หลัก รองรับรูปแบบมีขีดหรือเว้นวรรค
   - ตรวจสอบ checksum แบบ Mod 11 ของบัตรประชาชนไทย
   - ดึงคำนำหน้าชื่อ/ชื่อ-นามสกุลภาษาไทย, วันเกิด และที่อยู่ ด้วย Regex
   - แสดงผลลัพธ์ใน UI ที่แก้ไขได้ พร้อมปุ่มยืนยัน
   - ถ้า validation ไม่ผ่าน ให้แจ้งเตือนและให้สแกนใหม่หรือแก้ไขมือ

สถาปัตยกรรมที่ต้องการ:
UI (Activity/Compose)
  -> ViewModel (StateFlow)
    -> OcrRepository
      -> MlKitDetector (หา Bounding Box เท่านั้น)
      -> OnnxRecognitionEngine (อ่านข้อความไทย)
      -> IdCardParser + ChecksumValidator
      -> ResultAggregator

ข้อกำหนดด้านเทคนิค:
- ภาษา Kotlin เท่านั้น ไม่ใช้ Java
- ใช้ Coroutines/Flow
- ใช้ CameraX เวอร์ชันล่าสุด
- ใช้ ML Kit Text Recognition v2 สำหรับ Detection
- ใช้ ONNX Runtime Android สำหรับ Inference
- โหลดโมเดล `rec.onnx` จาก `assets/`
- โหลด charset จาก `assets/rec_charset.json` หรือไฟล์ที่กำหนด
- ห้ามเรียก cloud API ทั้งหมด
- ต้องรองรับการทำงานแบบ offline

รายละเอียด ML Kit Detection:
- ใช้ `TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)`
- รับ `InputImage.fromMediaImage(mediaImage, rotationDegrees)` สำหรับ realtime
- รับ `InputImage.fromBitmap(bitmap, 0)` สำหรับภาพนิ่ง
- ดึง `Text.TextBlock` -> `Text.Line` -> `line.boundingBox`
- ทิ้ง `line.text` และ `block.text` ทั้งหมด เพราะไม่ใช้ผล Recognition จาก ML Kit
- ถ้า boundingBox เป็น null ให้ข้าม
- ขยาย boundingBox ด้วย padding ประมาณ 10-15% ก่อน crop
- ต้องจัดการ coordinate mapping ให้ถูกต้องเมื่อภาพถูก rotate หรือมี cropRect
- crop จาก Bitmap ต้นฉบับที่ตั้งตรงแล้ว (upright bitmap)

รายละเอียด ONNX Recognition:
- สร้าง `OrtEnvironment` และ `OrtSession` ครั้งเดียว แล้ว reuse
- อ่าน metadata ของโมเดลเพื่อกำหนดชื่อ input/output และ shape
- รองรับ input แบบ NCHW เป็น Float32
- Preprocessing:
  - แปลง crop เป็น Bitmap
  - แปลงเป็น grayscale หรือ RGB ตามที่โมเดลกำหนด
  - resize โดยรักษาสัดส่วน แล้ว pad ให้ได้ขนาด input ของโมเดล
  - normalize ตาม mean/std ที่โมเดลกำหนด
  - แปลงเป็น FloatArray ตามลำดับ NCHW
- Inference:
  - สร้าง `OnnxTensor`
  - เรียก `session.run(mapOf(inputName to tensor))`
- Postprocessing:
  - รองรับ CTC Greedy Decode เป็นค่าเริ่มต้น
  - ลบ blank token และ collapse ตัวอักษรซ้ำที่ติดกัน
  - map index -> ตัวอักษรด้วย charset
  - รองรับ Unicode ไทย/สระ/วรรณยุกต์
  - ถ้าโมเดลเป็น seq2seq ให้แยก decoder ออกมาและอธิบายวิธีปรับ
- Confidence:
  - คำนวณ average confidence จาก logits/probabilities
  - ถ้า confidence ต่ำกว่า threshold ให้ทำเครื่องหมายว่า "ต้องตรวจสอบ"

การประมวลผลหลายบรรทัด:
- เรียง Line ตามตำแหน่งบนลงล่าง ซ้ายไปขวา
- ส่ง ONNX ทีละบรรทัดหรือ batch ตามที่โมเดลรองรับ
- รวมผลลัพธ์เป็นข้อความหลายบรรทัด
- เก็บข้อมูล `RecognizedLine(text, confidence, boundingBox)` ไว้ debug

การ parse บัตรประชาชน:
- เลขบัตรประชาชน:
  - Regex รองรับ `\d[\s-]?\d{4}[\s-]?\d{5}[\s-]?\d{2}[\s-]?\d`
  - ลบช่องว่างและขีดก่อน validate
  - ตรวจ checksum Mod 11:
    sum = Σ digit[i] * (13 - i) สำหรับ i = 0..11
    check = (11 - sum % 11) % 10
    ต้องเท่ากับ digit[12]
- ชื่อ-นามสกุล:
  - ค้นหาคำนำหน้า นาย / นาง / นางสาว / ด.ช. / ด.ญ.
- วันเกิด:
  - รองรับรูปแบบวันที่ไทย เช่น 1 ม.ค. 2530 หรือ 01/01/2530
- ที่อยู่:
  - ดึงข้อความหลังคำว่า "ที่อยู่" จนถึงบรรทัดว่างหรือคำสำคัญถัดไป
- คืนค่าเป็น data class `IdCardInfo`
- ถ้าฟิลด์ใด null หรือ checksum ไม่ผ่าน ให้ส่งสถานะ `needsReview`

UI ที่ต้องการ:
- หน้า Camera Scanner
  - PreviewView
  - Overlay กรอบบัตร/เอกสาร
  - แสดงสถานะ "กำลังสแกน..."
  - แสดงข้อความที่อ่านได้แบบ real-time
  - ปุ่มสลับไฟฉาย
  - ปุ่มสแกนภาพนิ่ง/เลือกจาก Gallery
- หน้า Result
  - แสดงข้อความดิบ
  - แสดงฟิลด์ที่ parse ได้
  - ช่องแก้ไขข้อความ
  - ปุ่มยืนยัน/คัดลอก
- ใช้ ViewBinding หรือ Jetpack Compose อย่างใดอย่างหนึ่ง และอธิบายเหตุผล


ข้อกำหนดด้านประสิทธิภาพ:
- ใช้ `STRATEGY_KEEP_ONLY_LATEST`
- ใช้ flag `isProcessing` ป้องกันประมวลผลซ้อน
- รัน ONNX บน `Dispatchers.Default`
- ปิด `ImageProxy` ใน `addOnCompleteListener` ทุกกรณี
- จำกัด resolution ของ ImageAnalysis ประมาณ 1280x720 หรือต่ำกว่า
- ไม่โหลดโมเดลใหม่ทุกเฟรม
- หลีกเลี่ยงการ allocate Bitmap ใหญ่โดยไม่จำเป็น
- ต้องมี try/catch และ log ที่อ่านได้

ข้อกำหนดด้านคุณภาพ:
- เขียนโค้ดสะอาด แยก responsibility ชัดเจน
- มี comment อธิบายจุดสำคัญ
- มี unit test สำหรับ:
  - Thai ID checksum
  - CTC decode
  - Regex parser
- มี sample `rec_charset.json`
- มีคำอธิบายวิธีวางไฟล์โมเดลใน `assets/`

ข้อห้าม:
- ห้ามใช้ ML Kit Thai Text Recognizer
- ห้ามใช้ข้อความจาก ML Kit เป็นผลลัพธ์สุดท้าย
- ห้ามใช้ cloud OCR
- ห้ามเดาชื่อ input/output ของ ONNX โดยไม่ตรวจ metadata
- ห้ามเขียนโค้ดที่จะ crash เมื่อ boundingBox เป็น null

มีกฎสำคัญที่ต้องอธิบายเพิ่มเติม
 - ทุกอย่างอยู่ในระบบ Environment ของ Github และ Build ผ่าน Github Action เท่านั้น
 - ต้องเขียนให้ User รัน Workflow เป็นแบบ Manual เท่านั้นไม่ให้การรันจากการ commit เข้าไปเด็ดขาด
 - ต้องออกแบบให้ตรงตาม Github Action ที่รันได้ ***ต้องเน้นย้ำ
 - ออกแบบ workflow เป็นลำดับสุดท้าย
 - อย่าลืมตรวจสอบความถูกต้องของโค้ดด้วย
 - เรื่อง assets ให้ user ใส่เองภายใน external storage เท่านั้นจะไม่มีการใส่ assets ไว้ตั้งแต่แรก แต่ถ้าอยากได้ข้อมูล AksornOCR ให้ดูจากลิงค์นี้ https://huggingface.co/Remtir/AksonOCR-Lite/tree/main
 - ถ้าตรงไหนไม่เข้าใจหรือสับสน Requirements บางอย่างให้ใช้ Tool Question ถามได้ตลอดเพื่อความเข้าใจตรงกัน

---

## อัปเดต v1.1.0 (เปลี่ยนจากกฎเดิมข้างบนโดยตั้งใจ)

- โมเดลถูก **bundle ใน `assets/akson_ocr/`** (Apache-2.0) เพื่อให้ติดตั้งแล้วสแกนได้ทันที
  โดยยังเปิดทางให้ไฟล์ที่ผู้ใช้ "import" ทับได้ (`docs/MODELS.md`)
- เพิ่ม **finance pipeline** (PageArtifact → record → safety decision) — `docs/PIPELINE.md`
- เพิ่ม **OCR Lab** สำหรับวัดผลต่อ field บนเครื่องจริง — `docs/LAB.md`