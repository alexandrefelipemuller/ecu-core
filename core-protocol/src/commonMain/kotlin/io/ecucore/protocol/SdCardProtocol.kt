package io.ecucore.protocol

/*
 * Comandos do cartão SD da Speeduino (`comms_sd.h` do firmware, 202207+, só placas com SD).
 * Só existem no envelope CRC32. Argumentos são U16 big-endian, diferente do offset/length do live data.
 */

private const val SD_PAGE: Int = 0x11
private const val SD_FILE_PAGE: Int = 0x14
private const val SD_BLOCK_RESPONSE_MAX = 2048 + 3

private fun EcuProtocol.sdCommand(
    command: Char,
    page: Int,
    arg1: Int,
    arg2: Int,
    data: ByteArray = ByteArray(0),
): ByteArray {
    val args = byteArrayOf(
        0x00, page.toByte(),
        (arg1 shr 8).toByte(), arg1.toByte(),
        (arg2 shr 8).toByte(), arg2.toByte(),
    )
    val response = sendModernCommand(
        command.code.toByte(),
        args + data,
        maxResponseSize = SD_BLOCK_RESPONSE_MAX,
        bypassTransportGate = true,
        strictCrc = true,
    )
    if (response.isEmpty() || response[0] != 0.toByte()) {
        throw Exception("SD recusado pela ECU: ${response.firstOrNull()?.toInt()?.and(0xFF)}")
    }
    return response.copyOfRange(1, response.size)
}

fun EcuProtocol.sdStatus(): ByteArray = sdCommand('r', SD_PAGE, 0x0000, 0x0010)

fun EcuProtocol.sdSelectDirectoryChunk(chunk: Int) {
    sdCommand('w', SD_PAGE, 0x0001, 0x0002, byteArrayOf((chunk shr 8).toByte(), chunk.toByte()))
}

fun EcuProtocol.sdReadDirectoryChunk(): ByteArray = sdCommand('r', SD_PAGE, 0x0000, 0x0202)

/** O setor inicial vai little-endian e a quantidade big-endian (assim o firmware lê). */
fun EcuProtocol.sdPrepareRead(startSector: Long, sectorCount: Long) {
    val data = ByteArray(8) { i ->
        if (i < 4) (startSector shr (8 * i)).toByte() else (sectorCount shr (8 * (7 - i))).toByte()
    }
    sdCommand('w', SD_PAGE, 0x0005, 0x0008, data)
}

/** Bloco de até 4 setores. A resposta repete o número do bloco antes dos dados. */
fun EcuProtocol.sdReadBlock(block: Int): ByteArray {
    val response = sdCommand('r', SD_FILE_PAGE, block, 0x0800)
    if (response.size < 2) throw Exception("SD sem dados no bloco $block")
    val echoed = ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
    if (echoed != block) throw Exception("SD devolveu o bloco $echoed, esperado $block")
    return response.copyOfRange(2, response.size)
}
