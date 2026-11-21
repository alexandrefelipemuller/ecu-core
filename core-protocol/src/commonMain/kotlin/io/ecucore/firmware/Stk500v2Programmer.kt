package io.ecucore.firmware

/**
 * Porta serial vista pelo programador. Implementações bloqueantes (jSerialComm no Desktop,
 * usb-serial no Android); o programador deve rodar fora da thread de UI.
 */
interface FirmwareSerialPort {
    /** Pulso em DTR/RTS que reinicia o Mega e o deixa ~1 s no bootloader. */
    fun resetToBootloader()

    fun write(data: ByteArray)

    /** Lê até `buffer.size` bytes, esperando no máximo [timeoutMs]. Retorna 0 se nada chegou. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    fun discardInput()
}

enum class FlashPhase { CONNECTING, WRITING, VERIFYING, DONE }

data class FlashProgress(val phase: FlashPhase, val done: Int, val total: Int) {
    /** 0..100 sobre o processo inteiro (escrita = 0..50, verificação = 50..100). */
    val overallPercent: Int
        get() {
            val fraction = if (total == 0) 0.0 else done.toDouble() / total
            return when (phase) {
                FlashPhase.CONNECTING -> 0
                FlashPhase.WRITING -> (fraction * 50).toInt()
                FlashPhase.VERIFYING -> 50 + (fraction * 50).toInt()
                FlashPhase.DONE -> 100
            }
        }
}

class FlashException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind {
        /** Bootloader não respondeu ao SIGN_ON (porta errada, placa sem bootloader, driver). */
        NO_SYNC,
        WRONG_SIGNATURE,
        COMMAND_FAILED,
        TIMEOUT,
        VERIFY_FAILED,
        CANCELLED,
    }
}

/**
 * Grava uma imagem no ATmega2560 via bootloader wiring, como `avrdude -cwiring -D`:
 * reset → SIGN_ON → ENTER_PROGMODE → assinatura → páginas → leitura de verificação → LEAVE_PROGMODE.
 */
class Stk500v2Programmer(
    private val port: FirmwareSerialPort,
    private val pageSize: Int = Stk500v2.ATMEGA2560_PAGE_SIZE,
    private val expectedSignature: ByteArray = Stk500v2.ATMEGA2560_SIGNATURE,
    private val responseTimeoutMs: Int = 1000,
    private val syncAttempts: Int = 10,
    private val syncTimeoutMs: Int = 200,
    private val log: (String) -> Unit = {},
) {
    private val decoder = Stk500v2FrameDecoder()
    private val readBuffer = ByteArray(512)
    private var sequence = 0

    fun flash(
        image: FirmwareImage,
        verify: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onProgress: (FlashProgress) -> Unit = {},
    ) {
        val pages = Stk500v2.planPages(image, pageSize)
        onProgress(FlashProgress(FlashPhase.CONNECTING, 0, pages.size))
        sync()
        try {
            expectOk(Stk500v2.enterProgMode(), "ENTER_PROGMODE")
            checkSignature()

            pages.forEachIndexed { index, page ->
                if (isCancelled()) throw FlashException(FlashException.Kind.CANCELLED, "Gravação cancelada")
                expectOk(Stk500v2.loadAddress(page.address), "LOAD_ADDRESS")
                expectOk(Stk500v2.programFlashPage(page.data), "PROGRAM_FLASH @0x${page.address.toString(16)}")
                onProgress(FlashProgress(FlashPhase.WRITING, index + 1, pages.size))
            }
            log("${pages.size} páginas gravadas")

            if (verify) {
                pages.forEachIndexed { index, page ->
                    if (isCancelled()) throw FlashException(FlashException.Kind.CANCELLED, "Verificação cancelada")
                    expectOk(Stk500v2.loadAddress(page.address), "LOAD_ADDRESS")
                    val response = expectOk(Stk500v2.readFlash(pageSize), "READ_FLASH")
                    // Resposta: cmd, status, dados[pageSize], status
                    if (response.body.size < pageSize + 2) {
                        throw FlashException(FlashException.Kind.COMMAND_FAILED, "READ_FLASH curto: ${response.body.size}")
                    }
                    val read = response.body.copyOfRange(2, 2 + pageSize)
                    val mismatch = read.indices.firstOrNull { read[it] != page.data[it] }
                    if (mismatch != null) {
                        throw FlashException(
                            FlashException.Kind.VERIFY_FAILED,
                            "Verificação falhou em 0x${(page.address + mismatch).toString(16)}",
                        )
                    }
                    onProgress(FlashProgress(FlashPhase.VERIFYING, index + 1, pages.size))
                }
                log("Verificação OK")
            }
        } finally {
            // Sair do modo de programação faz o bootloader pular para o firmware. Melhor esforço:
            // se a conexão já caiu, a falha original é a que importa.
            runCatching { transact(Stk500v2.leaveProgMode(), responseTimeoutMs) }
        }
        onProgress(FlashProgress(FlashPhase.DONE, pages.size, pages.size))
    }

    private fun sync() {
        port.resetToBootloader()
        repeat(syncAttempts) { attempt ->
            port.discardInput()
            decoder.reset()
            val response = runCatching { transact(Stk500v2.signOn(), syncTimeoutMs) }.getOrNull()
            if (response != null && response.command == Stk500v2.CMD_SIGN_ON && response.isOk) {
                val name = if (response.body.size > 3) {
                    val len = response.body[2].toInt() and 0xFF
                    response.body.copyOfRange(3, minOf(response.body.size, 3 + len)).decodeToString()
                } else ""
                log("Bootloader respondeu (${name.ifBlank { "?" }}) na tentativa ${attempt + 1}")
                return
            }
        }
        throw FlashException(
            FlashException.Kind.NO_SYNC,
            "O bootloader não respondeu após $syncAttempts tentativas",
        )
    }

    private fun checkSignature() {
        val signature = ByteArray(3) { i ->
            val response = expectOk(Stk500v2.readSignatureByte(i), "READ_SIGNATURE")
            if (response.body.size < 3) throw FlashException(FlashException.Kind.COMMAND_FAILED, "Assinatura curta")
            response.body[2]
        }
        val hex = signature.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        if (!signature.contentEquals(expectedSignature)) {
            throw FlashException(FlashException.Kind.WRONG_SIGNATURE, "Assinatura do chip inesperada: $hex")
        }
        log("Assinatura $hex (ATmega2560)")
    }

    private fun expectOk(body: ByteArray, label: String): Stk500v2Response {
        val response = transact(body, responseTimeoutMs)
        if (response.command != (body[0].toInt() and 0xFF) || !response.isOk) {
            throw FlashException(
                FlashException.Kind.COMMAND_FAILED,
                "$label falhou (cmd=0x${response.command.toString(16)}, status=0x${response.status.toString(16)})",
            )
        }
        return response
    }

    /** Envia um comando e espera a resposta com a mesma sequência (respostas antigas são descartadas). */
    private fun transact(body: ByteArray, timeoutMs: Int): Stk500v2Response {
        val seq = sequence
        sequence = (sequence + 1) and 0xFF
        port.write(Stk500v2.encodeFrame(seq, body))
        var waited = 0
        while (waited < timeoutMs) {
            val slice = minOf(50, timeoutMs - waited)
            val n = port.read(readBuffer, slice)
            // Lixo contínuo na linha também consome o prazo, senão o laço nunca terminaria.
            waited += if (n == 0) slice else 5
            for (i in 0 until n) {
                val response = try {
                    decoder.feed(readBuffer[i])
                } catch (e: FirmwareFormatException) {
                    throw FlashException(FlashException.Kind.COMMAND_FAILED, e.message ?: "Resposta corrompida")
                } ?: continue
                if (response.sequence == seq) return response
            }
        }
        throw FlashException(FlashException.Kind.TIMEOUT, "Sem resposta ao comando 0x${(body[0].toInt() and 0xFF).toString(16)}")
    }
}
