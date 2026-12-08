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
}
