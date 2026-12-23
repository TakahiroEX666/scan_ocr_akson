package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Party extraction guards that came out of the first KTB slip:
 * the bank's own Thai name was taken as the sender, and the payer's honorific stuck to the payee.
 */
class PartyExtractorTest {

    @Test
    fun `a bank name is never a person`() {
        assertNull(PartyExtractor.cleanedName("กรุงไทย", 0))
        assertNull(PartyExtractor.cleanedName("ธนาคารกสิกรไทย", 0))
        assertNull(PartyExtractor.cleanedName("Kasikornbank Public Company", 0))
    }

    @Test
    fun `a shop that merely contains bay is still a name`() {
        // Abbreviations are not used for the bank-name check for exactly this reason.
        assertEquals("Bayer Co Ltd", PartyExtractor.cleanedName("Bayer Co Ltd", 0)?.value)
    }

    @Test
    fun `a shop that starts with a bank word is not a bank line`() {
        // The Thai rule is equality or a short suffix, not `contains`.
        assertEquals("กรุงเทพการพิมพ์", PartyExtractor.cleanedName("กรุงเทพการพิมพ์", 0)?.value)
        assertNull(PartyExtractor.cleanedName("กรุงไทย จำกัด", 0))
    }

    @Test
    fun `a qr caption is not a payee`() {
        // SCB prints this under the code; it used to become the payee.
        assertNull(PartyExtractor.cleanedName("ผู้รับเงินสามารถสแกนคิวอาร์โค้ดนี้เพื่อ", 9))
        assertNull(PartyExtractor.cleanedName("ตรวจสอบสถานะการโอนเงิน", 10))
    }

    @Test
    fun `a bank line with the short prefix is rejected`() {
        // KBank prints `ธ.กสิกรไทย` on the line above the account.
        assertNull(PartyExtractor.cleanedName("ธ.กสิกรไทย", 2))
    }

    @Test
    fun `a date line is never a name`() {
        assertNull(PartyExtractor.cleanedName("1 ธ.ค. 69 19:48 น.", 1))
        assertNull(PartyExtractor.cleanedName("30 พ.ย. 69, 04:04", 2))
    }

    @Test
    fun `a leading honorific is dropped from the payee`() {
        assertEquals("พรทิพย์ งามอารมย์", PartyExtractor.stripHonorific("นางสาว พรทิพย์ งามอารมย์"))
        assertEquals("สมชาย ใจดี", PartyExtractor.stripHonorific("นายสมชาย ใจดี"))
        assertEquals("SOMCHAI JAIDEE", PartyExtractor.stripHonorific("MR. SOMCHAI JAIDEE"))
        // `นาง` must not eat the `นาง` of `นางสาว`.
        assertEquals("สาว สมศรี", PartyExtractor.stripHonorific("นาง สาว สมศรี"))
    }

    @Test
    fun `an honorific alone is not a name`() {
        assertNull(PartyExtractor.cleanedName("นางสาว", 0))
    }

    @Test
    fun `the promptpay logo is not a payee`() {
        // ML Kit reads the logo beside a name and splits it: `Prompt` + `Pay-`.
        assertNull(PartyExtractor.cleanedName("Prompt", 6))
        assertNull(PartyExtractor.cleanedName("Prompt Pay", 6))
        assertNull(PartyExtractor.cleanedName("Pay-", 8))
        // A real name on the line next to it is unaffected.
        assertEquals(
            "ชรินทิพย์ สิขัณฑกสมิต",
            PartyExtractor.cleanedName("ชรินทิพย์ สิขัณฑกสมิต", 7)?.value,
        )
        // A shop called `Promptly` is not the logo.
        assertEquals("Promptly Coffee", PartyExtractor.cleanedName("Promptly Coffee", 0)?.value)
    }

    @Test
    fun `a bill slip names the receiver account holder`() {
        // SCB bill slip: the shop is in the product parentheses, and the receiver account holder is
        // printed under a `ชื่อบัญชี` label. The label line itself must never become the name.
        val result = PartyExtractor.extract(
            listOf(
                "จ่ายเงินสำเร็จ",
                "จาก",
                "XXX-X-X2914-X",
                "SCB มณี SHOP (แดฟโฟดิล เบฟแอนด์เบคส์)",
                "ชื่อบัญชี : ชิงชัย เมฆทิพย์พาชัย",
                "Biller ID : 010753600010286",
            ),
        )

        assertEquals("ชิงชัย เมฆทิพย์พาชัย", result.receiver.value)
    }

    @Test
    fun `a decorated sender keeps only its name`() {
        // SCB prints `จาก @ นางสาว จิติรัตน์ L.`; KTB garbles `นาย` into `มาย`.
        assertEquals("จิติรัตน์ L.", PartyExtractor.stripHonorific("@ นางสาว จิติรัตน์ L."))
        assertEquals("ชาโลม อิบช้อย", PartyExtractor.stripHonorific("มาย ชาโลม อิบช้อย"))
        assertEquals("วิโรจน์", PartyExtractor.stripHonorific("วิโรจน์ 1"))
    }

    @Test
    fun `an account mask read as letters is not a name`() {
        // 063924's payee became `X XXXX XXXX8 17 7` — a masked account, not a merchant.
        assertNull(PartyExtractor.cleanedName("X XXXX XXXX8 17 7", 0))
    }

    @Test
    fun `a truncated leading nor is restored`() {
        // 064046/063950: `ายชาโลม` is `นายชาโลม` with the first consonant lost.
        assertEquals("ชาโลม อ", PartyExtractor.cleanedName("ายชาโลม อ", 0)?.value)
    }

    @Test
    fun `a store name with an underscore survives`() {
        // ttb bill slip 170743: `LAWSON108_ P3576 -MRT KLON` — the underscore is printed.
        assertEquals(
            "LAWSON108_ P3576 -MRT KLON",
            PartyExtractor.cleanedName("LAWSON108_ P3576 -MRT KLON", 0)?.value,
        )
    }

    @Test
    fun `the receiver is the longest name between the two accounts`() {
        // BBL slip 170831: `ไบที่` (a garbled `ไปยัง`) sits above `น.ส. ฐิติรัตน์ ไซยทิศ`.
        val result = PartyExtractor.extract(
            listOf(
                "จาก",
                "น.ส. ฐิติรัตน์",
                "909-0-xxx444",
                "ธนาคารกรุงเทพ",
                "ไบที่",
                "น.ส. ฐิติรัตน์ ไซยทิศ",
                "163-2-xxx077",
                "ธนาคารกสิกรไทย",
            ),
        )

        assertEquals("ฐิติรัตน์ ไซยทิศ", result.receiver.value)
    }

    @Test
    fun `a shop name with a terminal number survives`() {
        // 064012 prints `LAWSON1O8 P3576 -MRT KLON`: a store name plus an EDC terminal id.
        assertEquals(
            "LAWSON1O8 P3576 -MRT KLON",
            PartyExtractor.cleanedName("LAWSON1O8 P3576 -MRT KLON", 0)?.value,
        )
    }

    @Test
    fun `a reference line is never a party`() {
        // 063953 filed `รหัสอ้างอิง: 20` as its sender because only two digits followed the label.
        assertNull(PartyExtractor.cleanedName("รหัสอ้างอิง: 20", 0))
        assertNull(PartyExtractor.cleanedName("รหัสธุรกรรม : APIC1775540036367NXZ", 0))
    }

    @Test
    fun `a latin code with digits is not a name`() {
        // 064009's payee was `nLVK9krqo8` — a code, not the printed merchant.
        assertNull(PartyExtractor.cleanedName("nLVK9krqo8", 0))
    }

    @Test
    fun `brackets stay part of a printed receiver name`() {
        // The rule the user set: keep the receiver exactly as printed, brackets included.
        assertEquals("TUNGNGERN (SAKYAI)", PartyExtractor.cleanedName("TUNGNGERN (SAKYAI)", 0)?.value)
    }

    @Test
    fun `a bracketed product code is never the payee`() {
        // `(EWO1)` is printed under the real receiver line and used to be picked as the payee.
        assertNull(PartyExtractor.cleanedName("(EWO1)", 0))
    }

    @Test
    fun `observed vowel confusions in names are corrected`() {
        assertEquals("วิโรจน์", PartyExtractor.cleanedName("วิโรจุน์", 0)?.value)
        assertEquals("ชาโลม อินช้อย", PartyExtractor.cleanedName("ชาโลม อิบช้อย", 0)?.value)
        assertEquals("ฐิติรัตน์ ไชยทิศ", PartyExtractor.cleanedName("จิติรัตน์ ไชยทิศ", 0)?.value)
    }

    @Test
    fun `the longest name above the account is the sender`() {
        // 064113 printed `ฐิติรัตน์ ไ` but the sweep also produced the fragment `ธตรตน`; the longer
        // reading is the name.
        val result = PartyExtractor.extract(
            listOf(
                "เติมเงินสำเร็จ",
                "1 ธ.ค. 69 19:48 น.",
                "ฐิติรัตน์ ไ",
                "ธตรตน",
                "ธ.กสิกรไทย",
                "XXX-X-X4166-x",
                "F ADVANCE MPAY CO.,LTD.",
            ),
        )

        assertEquals("ฐิติรัตน์ ไ", result.sender.value)
    }

    @Test
    fun `a garbled bank line is never the sender`() {
        val result = PartyExtractor.extract(
            listOf(
                "โอนเงินสำเร็จ",
                "จักรินทร์ เ",
                "ธ.กสิกรไทยทร",
                "ธ.กสิกรไทย",
                "XXX-X-X7547-x",
                "วิโรจน์ เฟื่องสินธ์",
                "xXX-X-x2914-x",
            ),
        )

        assertEquals("จักรินทร์ เ", result.sender.value)
    }

    @Test
    fun `a wrapped name is not joined with a duplicate reading of itself`() {
        val field = PartyExtractor.cleanedName("รานนองหอมจัง(ร้านกฟก้อพ", 0)!!
        val joined = PartyExtractor.completeWrappedName(
            field,
            listOf(
                "รานนองหอมจัง(ร้านกฟก้อพ",
                "ร้านน้องหอมจัง(ร้านกิ๊ฟก๊อฟ์",
                "บาร์เบอร์)",
            ),
        )

        // The richer reading wins and is not concatenated with itself.
        assertEquals("ร้านน้องหอมจัง(ร้านกิ๊ฟก๊อฟ์", joined.value)
    }

    @Test
    fun `a page with a sender but no receiver asks for recovery`() {
        // The sender is found, but the payee line was never boxed: the sweep is the only way to
        // complete the record, so it must run (receiver missing = trigger).
        assertTrue(
            PartyExtractor.needsRecovery(
                listOf("โอนเงินสำเร็จ", "ชรินทิพย์ สิขัณฑกสมิต", "XXX-X-x2914-x", "จำนวนเงิน 500.00 บาท"),
            ),
        )
    }

    @Test
    fun `a page with no sender or receiver asks for recovery`() {
        // 063919: the merchant under `ไปยัง` was never boxed, so the payee has to be re-read.
        assertTrue(
            PartyExtractor.needsRecovery(
                listOf("08 เม.ย. 2569 - 12:49", "XXX-X-X2914-x", "จำนวนเงิน", "65.00"),
            ),
        )
    }

    @Test
    fun `a payer block with no name line asks for recovery`() {
        // The real KBank slips: header, account mask, date, amount, bank line — and no name.
        assertTrue(
            PartyExtractor.needsRecovery(
                listOf(
                    "โอนเงินสำเร็จ",
                    "XXX-X-x2914-x",
                    "1 ธ.ค. 69 19:48 น.",
                    "จำนวนเงิน 500.00 บาท",
                    "ธ.กสิกรไทย",
                ),
            ),
        )
    }

    @Test
    fun `a payment rail is the channel and the merchant behind it is the payee`() {
        // Real SCB bill slip 063917: the money went to Wongnai Media through LINE Pay.
        val result = PartyExtractor.extract(
            listOf(
                "จ่ายบิลสำเร็จ",
                "19 เม.ย. 2569 - 12:20",
                "รหัสอ้างอิง: 202604193DxGOr7GAfyLOhsTR",
                "าย ชาโลม อ.",
                "Z-6LOXXX-XXX",
                "LINE Pay",
                "Biller ID : 013555400922078",
                "จำนวนเงิน",
                "164.00",
                "บริษัท วงใน มีเดีย จำกัด",
                "FOOD_ORDER",
            ),
        )

        assertEquals("บริษัท วงใน มีเดีย จำกัด", result.receiver.value)
        assertEquals("LINE Pay", result.channel.value)
    }

    @Test
    fun `a payment rail with no merchant printed stays as both`() {
        // Nothing is invented: with no company on the page the rail is what the slip says.
        val result = PartyExtractor.extract(
            listOf("จาก", "XXX-X-X2914-X", "LINE Pay", "จำนวนเงิน", "100.00"),
        )

        assertEquals("LINE Pay", result.receiver.value)
        assertEquals("LINE Pay", result.channel.value)
    }

    @Test
    fun `a footer line does not count as a party`() {
        // `ขอบคุณที่ใช้บริการ` is name-like on its own; it must not satisfy the extractor, or the
        // strip sweep would be skipped on exactly the slips that need it.
        assertTrue(
            PartyExtractor.needsRecovery(
                listOf("XXX-X-x2914-x", "1 ธ.ค. 69 19:48 น.", "ขอบคุณที่ใช้บริการ"),
            ),
        )
    }

    @Test
    fun `a name masked with asterisks keeps its letters`() {
        // KTB prints `นาย วีโรจน์ เ * * *`; the asterisks are a privacy mask, not junk.
        assertEquals("วีโรจน์ เ", PartyExtractor.stripHonorific("นาย วีโรจน์ เ * * *"))
        assertEquals("วีโรจน์ เ", PartyExtractor.cleanedName("นาย วีโรจน์ เ * * *", 0)?.value)
    }

    @Test
    fun `junk read by the strip sweep is not a name`() {
        // Real strip output: a crop that caught the end of one printed line and the start of the
        // next. The characters are the tell.
        assertNull(PartyExtractor.cleanedName("เอคจลากร9+.an", 0))
        assertNull(PartyExtractor.cleanedName("โอมเงิมสำเร็จ. าO<e", 0))
        // A garbled account line: six digits, so it is never a name (the old limit of eight let it
        // through and it became a payee candidate).
        assertNull(PartyExtractor.cleanedName("3/58-X2914-x", 0))
        // A garbled status line is still a status line: `โดนเงินสำเร็จ` is `โอนเงินสำเร็จ`.
        assertNull(PartyExtractor.cleanedName("โดนเงินสำเร็จ", 6))
        // Real names beside them must survive, including one with digits and a hyphen.
        assertEquals("วิโรจน์ เฟื่องสินธ์", PartyExtractor.cleanedName("วิโรจน์ เฟื่องสินธ์", 6)?.value)
        assertEquals(
            "บีเอสอาร์ซี-พรภาวินี 2024",
            PartyExtractor.cleanedName("บีเอสอาร์ซี-พรภาวินี 2024", 8)?.value,
        )
    }

    @Test
    fun `a name split over two lines is joined when the parenthesis is open`() {
        val field = PartyExtractor.cleanedName("WONGNAI MERCHANT (QR", 3)!!
        val joined = PartyExtractor.completeWrappedName(
            field,
            listOf("ชำระเงินสำเร็จ", "07 ธ.ค. 2569 22:29", "XXX-X-x2914-x", "WONGNAI MERCHANT (QR", "BY TTB)"),
        )

        assertEquals("WONGNAI MERCHANT (QR BY TTB)", joined.value)
    }

    @Test
    fun `a bank word inside a parenthetical does not reject the shop`() {
        // Real make slip: `WONGNAI MERCHANT (QR BY TTB)` is a shop that accepts TTB QR.
        assertEquals(
            "WONGNAI MERCHANT (QR BY TTB)",
            PartyExtractor.cleanedName("WONGNAI MERCHANT (QR BY TTB)", 8)?.value,
        )
        // A bare bank line is still rejected.
        assertNull(PartyExtractor.cleanedName("TTB", 0))
    }

    @Test
    fun `a garbled account mask is not a name`() {
        // KBank printed this where the receiver's account should be; it used to become the payee.
        assertNull(PartyExtractor.cleanedName("X-7L6ZX-X-XXX", 6))
        assertNull(PartyExtractor.cleanedName("S-ZZ9XXX-XXX", 5))
    }

    @Test
    fun `a name with an honorific is stored without it`() {
        assertEquals(
            "พรทิพย์ งามอารมย์",
            PartyExtractor.cleanedName("นางสาว พรทิพย์ งามอารมย์", 3)?.value,
        )
    }

    @Test
    fun `an amount or a mask line is never a name`() {
        assertNull(PartyExtractor.cleanedName("34.00 บาท", 0))
        assertNull(PartyExtractor.cleanedName("XXX-X-X2914-X", 0))
    }

    @Test
    fun `the merchant inside a product line wins over the product`() {
        val merchant = PartyExtractor.merchantPayee(listOf("SCB มณี SHOP (ปุ๊ เรือสำเภา)"))
        assertTrue(merchant.value?.contains("ปุ๊") == true)
    }
}
