package io.ecucore.firmware

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Stk500v2Test {

    @Test
    fun `frame de SIGN_ON igual ao do avrdude`() {
        // avrdude -cwiring envia: 1B 01 00 01 0E 01 14
        assertContentEquals(
            byteArrayOf(0x1B, 0x01, 0x00, 0x01, 0x0E, 0x01, 0x14),
            Stk500v2.encodeFrame(1, Stk500v2.signOn()),
        )
    }

    @Test
    fun `load address em palavras com bit estendido`() {
        assertContentEquals(
            byteArrayOf(0x06, 0x80.toByte(), 0x00, 0x80.toByte(), 0x00),
            Stk500v2.loadAddress(0x10000L),
        )
        assertContentEquals(byteArrayOf(0x06, 0x80.toByte(), 0, 0, 0), Stk500v2.loadAddress(0))
        assertFailsWith<IllegalArgumentException> { Stk500v2.loadAddress(3) }
    }

    @Test
    fun `program flash leva cabecalho e dados`() {
        val body = Stk500v2.programFlashPage(ByteArray(256) { 0x55 })
        assertEquals(10 + 256, body.size)
        assertEquals(0x13, body[0].toInt())
        assertEquals(0x01, body[1].toInt())
        assertEquals(0x00, body[2].toInt())
        assertEquals(0x55, body[10].toInt())
    }

    @Test
    fun `decoder le resposta valida e ignora lixo antes do inicio`() {
        val decoder = Stk500v2FrameDecoder()
        val reply = Stk500v2.encodeFrame(7, byteArrayOf(0x01, 0x00, 0x08) + "AVRISP_2".encodeToByteArray())
        val garbage = byteArrayOf(0x00, 0x7F, 0x42)
        var response: Stk500v2Response? = null
        for (b in garbage + reply) {
            val r = decoder.feed(b)
            if (r != null) response = r
        }
        requireNotNull(response)
        assertEquals(7, response.sequence)
        assertEquals(Stk500v2.CMD_SIGN_ON, response.command)
        assertTrue(response.isOk)
        assertEquals("AVRISP_2", response.body.copyOfRange(3, 11).decodeToString())
    }

    @Test
    fun `decoder rejeita checksum errado`() {
        val decoder = Stk500v2FrameDecoder()
        val frame = Stk500v2.encodeFrame(1, byteArrayOf(0x01, 0x00))
        frame[frame.size - 1] = (frame.last() + 1).toByte()
        frame.dropLast(1).forEach { assertNull(decoder.feed(it)) }
        assertFailsWith<FirmwareFormatException> { decoder.feed(frame.last()) }
    }

    @Test
    fun `decoder volta ao inicio com token errado`() {
        val decoder = Stk500v2FrameDecoder()
        byteArrayOf(0x1B, 0x01, 0x00, 0x02, 0x0F).forEach { assertNull(decoder.feed(it)) }
        val ok = Stk500v2.encodeFrame(2, byteArrayOf(0x11, 0x00))
        val result = ok.map { decoder.feed(it) }.last()
        assertEquals(Stk500v2.CMD_LEAVE_PROGMODE_ISP, result?.command)
    }

    @Test
    fun `plano de paginas alinha e completa com FF`() {
        val image = FirmwareImage(0x10L, ByteArray(300) { 1 })
        val pages = Stk500v2.planPages(image, pageSize = 256)
        assertEquals(listOf(0L, 256L), pages.map { it.address })
        assertEquals(0xFF.toByte(), pages[0].data[0x0F])
        assertEquals(1, pages[0].data[0x10].toInt())
        assertEquals(1, pages[1].data[0x10 + 300 - 256 - 1].toInt())
        assertEquals(0xFF.toByte(), pages[1].data[0x10 + 300 - 256])
    }

    @Test
    fun `skipBlank pula paginas vazias`() {
        val data = ByteArray(512) { 0xFF.toByte() }.also { it[300] = 0 }
        val pages = Stk500v2.planPages(FirmwareImage(0, data), 256, skipBlank = true)
        assertEquals(listOf(256L), pages.map { it.address })
        assertEquals(2, Stk500v2.planPages(FirmwareImage(0, data), 256).size)
    }
}
