package io.ecucore.firmware

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Bootloader wiring simulado: responde como o stk500v2 do Mega (eco do comando + STATUS_CMD_OK)
 * e guarda a flash gravada, para testar o programador de ponta a ponta sem hardware.
 */
private class FakeWiringBootloader(
    private val signature: ByteArray = Stk500v2.ATMEGA2560_SIGNATURE,
    /** Quantos SIGN_ON ignorar depois do reset (simula o bootloader ainda subindo). */
    private var ignoreSignOns: Int = 0,
    private val corruptReadAt: Long? = null,
    private val silent: Boolean = false,
) : FirmwareSerialPort {
    val flash = ByteArray(256 * 1024) { 0xFF.toByte() }
    var resets = 0
    var leftProgMode = false
    private var wordAddress = 0L
    private val pending = ArrayDeque<Byte>()
    private val decoder = HostFrameDecoder()

    override fun resetToBootloader() { resets++ }
    override fun discardInput() { pending.clear() }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        var n = 0
        while (n < buffer.size && pending.isNotEmpty()) buffer[n++] = pending.removeFirst()
        return n
    }

    override fun write(data: ByteArray) {
        if (silent) return
        for (b in data) decoder.feed(b)?.let { (seq, body) -> handle(seq, body) }
    }

    private fun reply(seq: Int, body: ByteArray) {
        Stk500v2.encodeFrame(seq, body).forEach { pending.addLast(it) }
    }

    private fun handle(seq: Int, body: ByteArray) {
        val cmd = body[0].toInt() and 0xFF
        val ok = byteArrayOf(body[0], 0x00)
        when (cmd) {
            Stk500v2.CMD_SIGN_ON -> {
                if (ignoreSignOns > 0) { ignoreSignOns--; return }
                reply(seq, ok + byteArrayOf(8) + "AVRISP_2".encodeToByteArray())
            }
            Stk500v2.CMD_ENTER_PROGMODE_ISP -> reply(seq, ok)
            Stk500v2.CMD_LEAVE_PROGMODE_ISP -> { leftProgMode = true; reply(seq, ok) }
            Stk500v2.CMD_READ_SIGNATURE_ISP -> reply(seq, ok + byteArrayOf(signature[body[4].toInt()], 0x00))
            Stk500v2.CMD_LOAD_ADDRESS -> {
                wordAddress = ((body[1].toLong() and 0x7F) shl 24) or ((body[2].toLong() and 0xFF) shl 16) or
                    ((body[3].toLong() and 0xFF) shl 8) or (body[4].toLong() and 0xFF)
                reply(seq, ok)
            }
            Stk500v2.CMD_PROGRAM_FLASH_ISP -> {
                val len = ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
                body.copyInto(flash, (wordAddress * 2).toInt(), 10, 10 + len)
                reply(seq, ok)
            }
            Stk500v2.CMD_READ_FLASH_ISP -> {
                val len = ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
                val start = (wordAddress * 2).toInt()
                val data = flash.copyOfRange(start, start + len)
                if (corruptReadAt != null && corruptReadAt in start until start + len) {
                    data[(corruptReadAt - start).toInt()] = (data[(corruptReadAt - start).toInt()] + 1).toByte()
                }
                reply(seq, ok + data + byteArrayOf(0x00))
            }
            else -> reply(seq, byteArrayOf(body[0], 0xC0.toByte()))
        }
    }

    /** Decoder do lado do dispositivo (mesmo formato de frame). */
    private class HostFrameDecoder {
        private val inner = Stk500v2FrameDecoder()
        fun feed(b: Byte): Pair<Int, ByteArray>? = inner.feed(b)?.let { it.sequence to it.body }
    }
}

class Stk500v2ProgrammerTest {

    private fun image(size: Int, base: Long = 0) = FirmwareImage(base, ByteArray(size) { (it * 7 + 3).toByte() })

    @Test
    fun `grava e verifica a imagem inteira`() {
        val device = FakeWiringBootloader()
        val img = image(70_000) // cruza a fronteira de 64 KB (endereço estendido)
        val progress = mutableListOf<FlashProgress>()
        Stk500v2Programmer(device).flash(img, onProgress = { progress += it })

        assertContentEquals(img.data, device.flash.copyOfRange(0, img.size))
        assertEquals(0xFF.toByte(), device.flash[img.size]) // resto da última página completado com FF
        assertEquals(1, device.resets)
        assertTrue(device.leftProgMode)
        assertEquals(FlashPhase.DONE, progress.last().phase)
        assertEquals(100, progress.last().overallPercent)
        assertTrue(progress.any { it.phase == FlashPhase.VERIFYING })
    }

    @Test
    fun `tenta SIGN_ON de novo enquanto o bootloader sobe`() {
        val device = FakeWiringBootloader(ignoreSignOns = 3)
        Stk500v2Programmer(device, syncTimeoutMs = 20).flash(image(512))
        assertEquals(0x03.toByte(), device.flash[0])
    }

    @Test
    fun `sem resposta vira NO_SYNC`() {
        val e = assertFailsWith<FlashException> {
            Stk500v2Programmer(FakeWiringBootloader(silent = true), syncAttempts = 2, syncTimeoutMs = 10).flash(image(256))
        }
        assertEquals(FlashException.Kind.NO_SYNC, e.kind)
    }

    @Test
    fun `assinatura de outro chip e recusada antes de gravar`() {
        val device = FakeWiringBootloader(signature = byteArrayOf(0x1E, 0x95.toByte(), 0x0F)) // ATmega328P
        val e = assertFailsWith<FlashException> { Stk500v2Programmer(device).flash(image(256)) }
        assertEquals(FlashException.Kind.WRONG_SIGNATURE, e.kind)
        assertEquals(0xFF.toByte(), device.flash[0])
        assertTrue(device.leftProgMode)
    }

    @Test
    fun `divergencia na leitura vira VERIFY_FAILED`() {
        val device = FakeWiringBootloader(corruptReadAt = 600)
        val e = assertFailsWith<FlashException> { Stk500v2Programmer(device).flash(image(1024)) }
        assertEquals(FlashException.Kind.VERIFY_FAILED, e.kind)
        assertTrue(e.message!!.contains("0x258"))
    }

    @Test
    fun `cancelamento interrompe a escrita`() {
        val device = FakeWiringBootloader()
        var pages = 0
        val e = assertFailsWith<FlashException> {
            Stk500v2Programmer(device).flash(
                image(4096),
                isCancelled = { pages >= 2 },
                onProgress = { if (it.phase == FlashPhase.WRITING) pages = it.done },
            )
        }
        assertEquals(FlashException.Kind.CANCELLED, e.kind)
        assertEquals(0xFF.toByte(), device.flash[512])
    }
}
