package com.aksonocr.scan.domain

import com.aksonocr.scan.domain.parser.ThaiIdCardParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThaiIdCardParserTest {

    private val fullCard = """
        เลขประจำตัวประชาชน 1-1017-00202-65-8
        ชื่อตัวและชื่อสกุล นายสมชาย ใจดี
        ชื่อสกุลเดิม
        เกิดวันที่ 1 ม.ค. 2530
        ที่อยู่ 123 หมู่ที่ 4 ต.บางรัก อ.เมือง จ.กรุงเทพฯ 10500
    """.trimIndent()

    @Test
    fun `parses every field from a complete transcript`() {
        val info = ThaiIdCardParser.parse(fullCard)

        assertEquals("1-1017-00202-65-8", info.citizenId)
        assertTrue(info.checksumValid)
        assertEquals("นาย", info.prefix)
        assertEquals("สมชาย ใจดี", info.fullName)
        assertEquals("1 ม.ค. 2530", info.birthDate)
        assertEquals("1987-01-01", info.birthDateIso)
        assertNotNull(info.address)
        assertTrue(info.address!!.startsWith("123 หมู่ที่ 4"))
        assertTrue(info.issues.isEmpty())
        assertFalse(info.needsReview)
    }

    @Test
    fun `flags a wrong checksum and keeps the digits for review`() {
        val info = ThaiIdCardParser.parse(
            """
            เลขประจำตัวประชาชน 1-1017-00202-65-9
            ชื่อตัวและชื่อสกุล นางสาวสมหญิง ดีงาม
            เกิดวันที่ 5 ก.พ. 2530
            """.trimIndent(),
        )

        assertEquals("1-1017-00202-65-9", info.citizenId)
        assertFalse(info.checksumValid)
        assertTrue(info.needsReview)
        assertTrue(info.issues.any { it.contains("checksum") })
        assertEquals("นางสาว", info.prefix)
        assertEquals("สมหญิง ดีงาม", info.fullName)
    }

    @Test
    fun `finds ids that ocr spaced out between every digit`() {
        val info = ThaiIdCardParser.parse(
            """
            เลขประจำตัวประชาชน 1 1 0 1 7 0 0 2 0 2 6 5 8
            ชื่อตัวและชื่อสกุล นายสมชาย ใจดี
            """.trimIndent(),
        )

        assertEquals("1-1017-00202-65-8", info.citizenId)
        assertTrue(info.checksumValid)
    }

    @Test
    fun `reports missing fields instead of crashing`() {
        val info = ThaiIdCardParser.parse("ข้อความอื่นที่ไม่ใช่บัตรประชาชน")

        assertNull(info.citizenId)
        assertFalse(info.checksumValid)
        assertNull(info.fullName)
        assertNull(info.birthDate)
        assertNull(info.address)
        assertTrue(info.needsReview)
        assertTrue(info.issues.contains("ไม่พบเลขประจำตัวประชาชน"))
    }

    @Test
    fun `supports child prefixes and names on the following line`() {
        val info = ThaiIdCardParser.parse(
            """
            ชื่อตัวและชื่อสกุล
            ด.ช. เด็กชายสมบูรณ์ ใจกล้า
            """.trimIndent(),
        )

        assertNotNull(info.prefix)
        assertTrue(info.fullName!!.contains("สมบูรณ์"))
    }

    @Test
    fun `prefers the birth date over the issue and expiry dates on the same row`() {
        val info = ThaiIdCardParser.parse(
            """
            เลขประจำตัวประชาชน 1-1017-00202-65-8
            ชื่อตัวและชื่อสกุล นายสมชาย ใจดี
            เกิดวันที่ 1 ม.ค. 2530 วันออกบัตร 15 มี.ค. 2560 วันหมดอายุ 14 มี.ค. 2570
            """.trimIndent(),
        )

        assertEquals("1 ม.ค. 2530", info.birthDate)
        assertEquals("1987-01-01", info.birthDateIso)
    }

    @Test
    fun `ignores the former surname line when picking the name`() {
        val info = ThaiIdCardParser.parse(
            """
            ชื่อสกุลเดิม นางสาวสมหญิง ใจดี
            ชื่อตัวและชื่อสกุล นายสมชาย ใจดี
            """.trimIndent(),
        )

        assertEquals("นาย", info.prefix)
        assertEquals("สมชาย ใจดี", info.fullName)
    }

    @Test
    fun `handles empty text`() {
        val info = ThaiIdCardParser.parse("")
        assertNull(info.citizenId)
        assertEquals(4, info.issues.size)
    }
}
