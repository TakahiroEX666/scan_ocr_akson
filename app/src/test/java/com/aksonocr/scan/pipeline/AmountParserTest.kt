package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmountParserTest {

    @Test
    fun `grouped amount becomes satang`() {
        assertEquals(123450L, AmountParser.toSatang("1,234.50"))
        assertEquals(125000L, AmountParser.toSatang("1,250"))
        assertEquals(9990L, AmountParser.toSatang("99.9"))
    }

    @Test
    fun `ocr comma read as period is repaired`() {
        // "3,981.11" misread as "3.981.11": the last dot is the decimal separator.
        assertEquals(398111L, AmountParser.toSatang("3.981.11"))
    }

    @Test
    fun `three decimals is not money`() {
        assertNull(AmountParser.toSatang("12.345"))
    }

    @Test
    fun `zero is rejected`() {
        assertNull(AmountParser.toSatang("0.00"))
    }

    @Test
    fun `labelled amount wins over the fee and the balance`() {
        val lines = listOf(
            "โอนเงินสำเร็จ",
            "จำนวนเงิน 1,250.00 บาท",
            "ค่าธรรมเนียม 10.00",
            "คงเหลือ 5,000.00",
        )
        val candidates = AmountParser.candidates(lines)
        val main = AmountParser.pickMain(candidates)

        assertNotNull(main)
        assertEquals(125000L, main!!.satang)
        assertEquals(1, main.lineIndex)
        assertTrue(main.hasLabel)
    }

    @Test
    fun `thai digits are read as money`() {
        val lines = listOf("จำนวนเงิน ๑,๒๕๐.๐๐ บาท")
        val main = AmountParser.pickMain(AmountParser.candidates(lines))
        assertEquals(125000L, main?.satang)
    }

    @Test
    fun `reference line is never money`() {
        val lines = listOf("เลขที่รายการ 0123456789012")
        assertTrue(AmountParser.candidates(lines).isEmpty())
    }

    @Test
    fun `a time printed with a dot and thai marker is not money`() {
        val lines = listOf("เวลา 19.51 น.")
        assertTrue(AmountParser.candidates(lines).isEmpty())
    }

    @Test
    fun `same amount on two lines counts as confirmed`() {
        val lines = listOf(
            "จำนวนเงิน 1,250.00 บาท",
            "ยอดชำระ 1,250.00 บาท",
        )
        val candidates = AmountParser.candidates(lines)
        assertTrue(AmountParser.isConfirmedTwice(candidates, 125000L))
        assertTrue(!AmountParser.isConfirmedTwice(candidates, 100000L))
    }

    @Test
    fun `an unlabelled bare integer is only money when marked as currency`() {
        val bare = AmountParser.candidates(listOf("250"))
        assertTrue(AmountParser.pickMain(bare) == null)

        val withBaht = AmountParser.candidates(listOf("250 บาท"))
        assertEquals(25000L, AmountParser.pickMain(withBaht)?.satang)
    }

    @Test
    fun `a label on the line above still labels the amount`() {
        // make by KBank / K PLUS print `จำนวน` above the value.
        val lines = listOf("จำนวน", "587.27 บาท", "ค่าธรรมเนียม", "0.00 บาท")
        val main = AmountParser.pickMain(AmountParser.candidates(lines))

        assertEquals(58727L, main?.satang)
        assertEquals(1, main?.lineIndex)
        assertEquals(true, main?.hasLabel)
        assertEquals(true, main?.labelFromPreviousLine)
        assertEquals(true, main?.hasCurrency)
    }

    @Test
    fun `a balance label above is not an amount label`() {
        val candidates = AmountParser.candidates(listOf("คงเหลือ", "5,000.00"))
        assertEquals(false, candidates.any { it.hasLabel })
    }

    @Test
    fun `a label above with its own number does not label the next line`() {
        val candidates = AmountParser.candidates(listOf("ยอดชำระ 1,250.00", "250.00"))
        val second = candidates.firstOrNull { it.lineIndex == 1 }
        assertEquals(false, second?.labelFromPreviousLine)
    }

    @Test
    fun `a bank profile can add its own amount labels`() {
        // A label only one bank prints: the generic rules do not know it, the profile does.
        val lines = listOf("ยอดที่ต้องชำระ", "1,234.00")

        assertEquals(false, AmountParser.candidates(lines).any { it.hasLabel })
        assertEquals(
            true,
            AmountParser.candidates(lines, listOf("ยอดที่ต้องชำระ")).any { it.hasLabel },
        )
    }

    @Test
    fun `a label two lines above still labels the amount`() {
        val lines = listOf("จำนวน", "•", "587.27 บาท")
        val main = AmountParser.pickMain(AmountParser.candidates(lines))

        assertEquals(58727L, main?.satang)
        assertEquals(true, main?.hasLabel)
    }

    @Test
    fun `a numeric line above stops the label search`() {
        // `250.00` ends the search: the label above it belongs to that number, not to 587.27.
        val second = AmountParser.candidates(listOf("จำนวน", "250.00", "587.27"))
            .firstOrNull { it.lineIndex == 2 }
        assertEquals(false, second?.hasLabel)
    }

    @Test
    fun `a misread baht is still a currency marker`() {
        val main = AmountParser.pickMain(AmountParser.candidates(listOf("587.27 ung")))
        assertEquals(58727L, main?.satang)
        assertEquals(true, main?.hasCurrency)
    }

    @Test
    fun `a word that merely contains un is not a currency`() {
        // `Sunday`/`University` must not make a bare number look like money.
        assertEquals(false, AmountParser.hasCurrencyMarker("Sunday Market 250"))
        assertEquals(false, AmountParser.hasCurrencyMarker("Bangkok University"))
        assertEquals(true, AmountParser.hasCurrencyMarker("587.27 ung"))
    }

    @Test
    fun `an amount glued to its currency code is still read`() {
        // Bangkok Bank prints `15,640.00THB` with no space: the amount must survive.
        val main = AmountParser.pickMain(
            AmountParser.candidates(listOf("จำนวนเงิน", "15,640.00THB")),
        )
        assertEquals(1564000L, main?.satang)
        assertEquals(true, main?.hasLabel)
        assertEquals(true, main?.hasCurrency)
    }

    @Test
    fun `a year is not money`() {
        // `08 ธ.ค. 2569` must not offer 2,569.00 as a candidate.
        val candidates = AmountParser.candidates(listOf("08 ธ.ค. 2569 00:49"))
        assertEquals(false, candidates.any { it.satang == 256900L })
        assertEquals(null, AmountParser.pickMain(candidates))
    }

    @Test
    fun `a labelled year like amount is still money`() {
        // The guard is skipped when a label says it is money.
        val main = AmountParser.pickMain(AmountParser.candidates(listOf("ยอดโอน 2500")))
        assertEquals(250000L, main?.satang)
    }

    @Test
    fun `a per-scheme amount label is recognised`() {
        // เป๋าตัง prints `จำนวนเงินที่ชำระ` above the amount actually paid.
        val main = AmountParser.pickMain(AmountParser.candidates(listOf("จำนวนเงินที่ชำระ 105.00")))
        assertEquals(10500L, main?.satang)
        assertEquals(true, main?.hasLabel)
    }

    @Test
    fun `a goods subtotal is not the amount label`() {
        // เป๋าตัง has three money-shaped numbers (goods 105 / discount -63 / paid 42). Only the paid
        // amount is labelled as such, and that is what must win — a generic `ค่าสินค้า` would tie
        // with it and pick the goods value instead.
        val lines = listOf("ค่าสินค้า", "105.00", "จำนวนเงินที่ชำระ", "42.00")
        val candidates = AmountParser.candidates(lines)

        assertEquals(false, candidates.any { it.lineIndex == 1 && it.hasLabel })
        assertEquals(true, candidates.any { it.lineIndex == 3 && it.hasLabel })
        assertEquals(4200L, AmountParser.pickMain(candidates)?.satang)
    }

    @Test
    fun `a trailing period after the amount is punctuation, not part of the number`() {
        // Real KBank slip 20261225-192408: `จำนวน` / `44.00.` / `บาท` — the amount went missing
        // completely because a `.` right after the number was rejected as a longer token.
        val candidates = AmountParser.candidates(listOf("จำนวน", "44.00.", "บาท"))

        assertEquals(4400L, AmountParser.pickMain(candidates)?.satang)
        // A period that continues the number is still refused.
        val continued = AmountParser.candidates(listOf("จำนวน", "44.00.5", "บาท"))
        assertTrue(continued.none { it.satang == 4400L && it.lineIndex == 1 })
    }
}
