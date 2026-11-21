package io.ecucore.firmware

/**
 * Parser de Intel HEX (formato dos firmwares AVR/Teensy da Speeduino).
 *
 * Suporta registros 00 (dados), 01 (EOF), 02 (segmento estendido), 03/05 (endereço de
 * início, ignorados) e 04 (endereço linear estendido). Valida checksum de cada linha,
 * rejeita sobreposição de dados e exige o registro EOF.
 */
object IntelHexParser {

    /** Teto de segurança contra .hex malformado gerando uma imagem gigante. */
    private const val MAX_IMAGE_SIZE = 16 * 1024 * 1024

    fun parse(text: String): FirmwareImage {
        val chunks = mutableListOf<Pair<Long, ByteArray>>()
        var upperBase = 0L
        var sawEof = false

        text.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val lineNo = index + 1
            if (sawEof) throw FirmwareFormatException("Linha $lineNo: dados após o registro EOF")
            if (line[0] != ':') throw FirmwareFormatException("Linha $lineNo: não começa com ':'")
            val bytes = decodeHex(line.substring(1), lineNo)
            if (bytes.size < 5) throw FirmwareFormatException("Linha $lineNo: registro curto demais")
            val count = bytes[0]
            if (bytes.size != count + 5) {
                throw FirmwareFormatException("Linha $lineNo: tamanho declarado $count não confere")
            }
            if (bytes.sum() and 0xFF != 0) throw FirmwareFormatException("Linha $lineNo: checksum inválido")

            val offset = (bytes[1] shl 8) or bytes[2]
            val payload = bytes.subList(4, 4 + count)
            when (val type = bytes[3]) {
                0x00 -> chunks += (upperBase + offset) to ByteArray(count) { payload[it].toByte() }
                0x01 -> sawEof = true
                0x02 -> upperBase = (word(payload, lineNo).toLong()) shl 4
                0x04 -> upperBase = (word(payload, lineNo).toLong()) shl 16
                0x03, 0x05 -> Unit
                else -> throw FirmwareFormatException("Linha $lineNo: tipo de registro desconhecido $type")
            }
        }

        if (!sawEof) throw FirmwareFormatException("Arquivo sem registro EOF (truncado?)")
        if (chunks.isEmpty()) throw FirmwareFormatException("Arquivo sem dados")

        chunks.sortBy { it.first }
        val base = chunks.first().first
        val end = chunks.maxOf { it.first + it.second.size }
        val total = end - base
        if (total > MAX_IMAGE_SIZE) {
            throw FirmwareFormatException("Imagem de $total bytes excede o limite (endereços espalhados demais)")
        }

        val data = ByteArray(total.toInt()) { 0xFF.toByte() }
        var lastEnd = base
        for ((address, chunk) in chunks) {
            if (address < lastEnd) {
                throw FirmwareFormatException("Dados sobrepostos em 0x${address.toString(16)}")
            }
            chunk.copyInto(data, (address - base).toInt())
            lastEnd = address + chunk.size
        }
        return FirmwareImage(base, data)
    }

    private fun word(payload: List<Int>, lineNo: Int): Int {
        if (payload.size != 2) throw FirmwareFormatException("Linha $lineNo: registro de endereço deve ter 2 bytes")
        return (payload[0] shl 8) or payload[1]
    }

    private fun decodeHex(hex: String, lineNo: Int): List<Int> {
        if (hex.length % 2 != 0) throw FirmwareFormatException("Linha $lineNo: número ímpar de dígitos")
        return List(hex.length / 2) { i ->
            val hi = hex[2 * i].digitToIntOrNull(16)
            val lo = hex[2 * i + 1].digitToIntOrNull(16)
            if (hi == null || lo == null) throw FirmwareFormatException("Linha $lineNo: caractere não hexadecimal")
            (hi shl 4) or lo
        }
    }
}
