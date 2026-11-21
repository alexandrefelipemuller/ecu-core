package io.ecucore.firmware

/**
 * STK500v2 (Atmel AVR068) no subconjunto que o bootloader "wiring" do Arduino Mega 2560
 * entende — o mesmo que `avrdude -cwiring` usa. Só lógica pura: frames, comandos e o plano
 * de páginas; o transporte serial (reset por DTR, timeouts) fica na plataforma.
 *
 * Frame: `1B seq sizeHi sizeLo 0E body... checksum`, checksum = XOR de todos os bytes anteriores.
 */
object Stk500v2 {
    const val MESSAGE_START: Int = 0x1B
    const val TOKEN: Int = 0x0E

    const val CMD_SIGN_ON: Int = 0x01
    const val CMD_LOAD_ADDRESS: Int = 0x06
    const val CMD_ENTER_PROGMODE_ISP: Int = 0x10
    const val CMD_LEAVE_PROGMODE_ISP: Int = 0x11
    const val CMD_PROGRAM_FLASH_ISP: Int = 0x13
    const val CMD_READ_FLASH_ISP: Int = 0x14
    const val CMD_READ_SIGNATURE_ISP: Int = 0x1B

    const val STATUS_CMD_OK: Int = 0x00

    /** Página de flash do ATmega2560 (bytes). */
    const val ATMEGA2560_PAGE_SIZE: Int = 256

    /** Assinatura do ATmega2560 (bytes 0..2). */
    val ATMEGA2560_SIGNATURE: ByteArray = byteArrayOf(0x1E, 0x98.toByte(), 0x01)

    private const val MAX_BODY = 275

    fun encodeFrame(sequence: Int, body: ByteArray): ByteArray {
        require(body.isNotEmpty() && body.size <= MAX_BODY) { "Corpo STK500v2 de ${body.size} bytes" }
        val frame = ByteArray(body.size + 6)
        frame[0] = MESSAGE_START.toByte()
        frame[1] = sequence.toByte()
        frame[2] = (body.size shr 8).toByte()
        frame[3] = body.size.toByte()
        frame[4] = TOKEN.toByte()
        body.copyInto(frame, 5)
        var checksum = 0
        for (i in 0 until frame.size - 1) checksum = checksum xor (frame[i].toInt() and 0xFF)
        frame[frame.size - 1] = checksum.toByte()
        return frame
    }

    // --- Comandos (parâmetros iguais aos que o avrdude envia para atmega2560) ---

    fun signOn(): ByteArray = byteArrayOf(CMD_SIGN_ON.toByte())

    fun enterProgMode(): ByteArray = bytes(
        CMD_ENTER_PROGMODE_ISP, 200, 100, 25, 32, 0, 0x53, 3, 0xAC, 0x53, 0x00, 0x00,
    )

    fun leaveProgMode(): ByteArray = bytes(CMD_LEAVE_PROGMODE_ISP, 1, 1)

    fun readSignatureByte(index: Int): ByteArray = bytes(CMD_READ_SIGNATURE_ISP, 4, 0x30, 0x00, index, 0x00)

    /**
     * Endereço em **palavras** (byte/2). O bit 31 sinaliza endereço estendido (>128 KB),
     * que o ATmega2560 exige — o avrdude sempre o liga quando a peça tem LOAD_EXT_ADDR.
     */
    fun loadAddress(byteAddress: Long): ByteArray {
        require(byteAddress >= 0 && byteAddress % 2 == 0L) { "Endereço deve ser par: $byteAddress" }
        val word = (byteAddress / 2) or 0x8000_0000L
        return byteArrayOf(
            CMD_LOAD_ADDRESS.toByte(),
            (word shr 24).toByte(), (word shr 16).toByte(), (word shr 8).toByte(), word.toByte(),
        )
    }

    fun programFlashPage(data: ByteArray): ByteArray {
        val header = bytes(
            CMD_PROGRAM_FLASH_ISP, data.size shr 8, data.size and 0xFF,
            0xC1, 10, 0x40, 0x4C, 0x20, 0x00, 0x00,
        )
        return header + data
    }

    fun readFlash(length: Int): ByteArray = bytes(CMD_READ_FLASH_ISP, length shr 8, length and 0xFF, 0x20)

    /** Uma página a gravar: [address] em bytes, [data] com exatamente pageSize bytes. */
    class Page(val address: Long, val data: ByteArray)

    /**
     * Divide a imagem em páginas alinhadas, completando com 0xFF. Não há chip erase (como o
     * `-D` do avrdude): o bootloader apaga só a página que grava. Por isso páginas 0xFF só são
     * puladas com [skipBlank] — pulá-las deixaria ali o conteúdo do firmware antigo.
     */
    fun planPages(image: FirmwareImage, pageSize: Int = ATMEGA2560_PAGE_SIZE, skipBlank: Boolean = false): List<Page> {
        require(pageSize > 0 && pageSize % 2 == 0)
        val start = image.baseAddress - image.baseAddress % pageSize
        val pages = mutableListOf<Page>()
        var address = start
        while (address < image.endAddressExclusive) {
            val page = ByteArray(pageSize) { 0xFF.toByte() }
            for (i in 0 until pageSize) {
                val offset = address + i - image.baseAddress
                if (offset >= 0 && offset < image.size) page[i] = image.data[offset.toInt()]
            }
            if (!skipBlank || page.any { it != 0xFF.toByte() }) pages += Page(address, page)
            address += pageSize
        }
        return pages
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}

/** Resposta decodificada: [body] começa pelo id do comando ecoado, seguido do status. */
class Stk500v2Response(val sequence: Int, val body: ByteArray) {
    val command: Int get() = body[0].toInt() and 0xFF
    val status: Int get() = if (body.size > 1) body[1].toInt() and 0xFF else -1
    val isOk: Boolean get() = status == Stk500v2.STATUS_CMD_OK
}

/**
 * Decodificador incremental de respostas. Alimente byte a byte com [feed]; devolve a resposta
 * quando um frame completo e com checksum válido chega. Lixo antes do MESSAGE_START (comum
 * logo após o reset) é descartado; frame com checksum errado lança [FirmwareFormatException].
 */
class Stk500v2FrameDecoder {
    private enum class State { START, SEQ, SIZE_HI, SIZE_LO, TOKEN, BODY, CHECKSUM }

    private var state = State.START
    private var sequence = 0
    private var size = 0
    private var body = ByteArray(0)
    private var bodyIndex = 0
    private var checksum = 0

    fun reset() {
        state = State.START
    }

    fun feed(byte: Byte): Stk500v2Response? {
        val b = byte.toInt() and 0xFF
        when (state) {
            State.START -> if (b == Stk500v2.MESSAGE_START) {
                checksum = b
                state = State.SEQ
            }
            State.SEQ -> { sequence = b; checksum = checksum xor b; state = State.SIZE_HI }
            State.SIZE_HI -> { size = b shl 8; checksum = checksum xor b; state = State.SIZE_LO }
            State.SIZE_LO -> {
                size = size or b
                checksum = checksum xor b
                state = if (size in 1..MAX_RESPONSE) State.TOKEN else State.START
            }
            State.TOKEN -> if (b == Stk500v2.TOKEN) {
                checksum = checksum xor b
                body = ByteArray(size)
                bodyIndex = 0
                state = State.BODY
            } else {
                state = State.START
            }
            State.BODY -> {
                body[bodyIndex++] = byte
                checksum = checksum xor b
                if (bodyIndex == size) state = State.CHECKSUM
            }
            State.CHECKSUM -> {
                state = State.START
                if (checksum != b) throw FirmwareFormatException("Checksum STK500v2 inválido na resposta $sequence")
                return Stk500v2Response(sequence, body)
            }
        }
        return null
    }

    private companion object {
        const val MAX_RESPONSE = 300
    }
}
