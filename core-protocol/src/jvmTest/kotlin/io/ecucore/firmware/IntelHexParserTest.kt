package io.ecucore.firmware

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IntelHexParserTest {

    @Test
    fun `parse registros de dados simples`() {
        val hex = """
            :0400000001020304F2
            :00000001FF
        """.trimIndent()
        val image = IntelHexParser.parse(hex)
        assertEquals(0L, image.baseAddress)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), image.data)
    }

    @Test
    fun `lacunas sao preenchidas com FF`() {
        val hex = ":0200000011AA43\n:02000400BBCC73\n:00000001FF\n"
        val image = IntelHexParser.parse(hex)
        assertContentEquals(
            byteArrayOf(0x11, 0xAA.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xBB.toByte(), 0xCC.toByte()),
            image.data,
        )
    }

    @Test
    fun `endereco linear estendido desloca a base`() {
        // 04: upper = 0x6000 -> base 0x60000000 (Teensy 4.1)
        val hex = ":020000046000 9A\n:0100100042AD\n:00000001FF".replace(" ", "")
        val image = IntelHexParser.parse(hex)
        assertEquals(0x6000_0010L, image.baseAddress)
        assertContentEquals(byteArrayOf(0x42), image.data)
    }

    @Test
    fun `endereco de segmento estendido`() {
        // 02: segmento 0x1000 -> base 0x10000 (comum em .hex de AVR > 64 KB)
        val hex = ":020000021000EC\n:0100000055AA\n:00000001FF"
        assertEquals(0x10000L, IntelHexParser.parse(hex).baseAddress)
    }

    @Test
    fun `aceita CRLF e linhas em branco`() {
        val image = IntelHexParser.parse(":0400000001020304F2\r\n\r\n:00000001FF\r\n")
        assertEquals(4, image.size)
    }

    @Test
    fun `checksum invalido falha`() {
        assertFailsWith<FirmwareFormatException> { IntelHexParser.parse(":0400000001020304F3\n:00000001FF") }
    }

    @Test
    fun `sem EOF falha`() {
        assertFailsWith<FirmwareFormatException> { IntelHexParser.parse(":0400000001020304F2") }
    }

    @Test
    fun `dados apos EOF falham`() {
        assertFailsWith<FirmwareFormatException> {
            IntelHexParser.parse(":00000001FF\n:0400000001020304F2")
        }
    }

    @Test
    fun `sobreposicao falha`() {
        assertFailsWith<FirmwareFormatException> {
            IntelHexParser.parse(":0400000001020304F2\n:0100020009F4\n:00000001FF")
        }
    }

    @Test
    fun `tamanho declarado divergente falha`() {
        assertFailsWith<FirmwareFormatException> { IntelHexParser.parse(":05000000010203F3\n:00000001FF") }
    }

    @Test
    fun `caractere invalido falha`() {
        assertFailsWith<FirmwareFormatException> { IntelHexParser.parse(":04000000010203ZZF2\n:00000001FF") }
    }

    @Test
    fun `bin usa a base informada`() {
        val image = FirmwareImage.fromBin(byteArrayOf(1, 2), 0x0800_0000L)
        assertEquals(0x0800_0002L, image.endAddressExclusive)
    }
}
