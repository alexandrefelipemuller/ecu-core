package io.ecucore.sdlog

/** Interpreta as respostas do firmware (`comms.cpp` / `SD_logger.cpp`), já sem o byte de código de retorno. */
object SdCardParser {
    const val SECTOR_SIZE = 512
    const val DIRECTORY_ENTRY_SIZE = 32
    const val FILES_PER_CHUNK = 16
    private const val STATUS_SIZE = 16
    private const val MIN_VALID_YEAR = 2020

    fun parseStatus(data: ByteArray): SdCardStatus {
        require(data.size >= STATUS_SIZE) { "Status do SD com ${data.size} bytes" }
        val flags = data.u8(0)
        return SdCardStatus(
            present = flags and 0x01 != 0,
            ready = flags and 0x04 != 0,
            logging = flags and 0x08 != 0,
            error = flags and 0x10 != 0,
            sectorSize = (data.u8(2) shl 8) or data.u8(3),
            // O firmware manda "quantidade - 1"; sem arquivos isso dá a volta para 65535.
            fileCount = (((data.u8(8) shl 8) or data.u8(9)) + 1) and 0xFFFF,
        )
    }

    /** Entradas de um bloco do diretório. Os 2 últimos bytes são o número do bloco. */
    fun parseDirectory(data: ByteArray): List<SdLogEntry> {
        val count = ((data.size - 2) / DIRECTORY_ENTRY_SIZE).coerceIn(0, FILES_PER_CHUNK)
        return (0 until count).map { index -> parseEntry(data, index * DIRECTORY_ENTRY_SIZE) }
    }

    private fun parseEntry(data: ByteArray, at: Int): SdLogEntry {
        val base = data.decodeToString(at, at + 8).trim('\u0000', ' ')
        val extension = data.decodeToString(at + 8, at + 11).trim('\u0000', ' ')
        return SdLogEntry(
            name = "$base.$extension",
            startSector = data.u32le(at + 18),
            sizeBytes = data.u32le(at + 28),
            created = parseFatTimestamp(time = data.u16le(at + 14), date = data.u16le(at + 16)),
        )
    }

    private fun parseFatTimestamp(time: Int, date: Int): SdTimestamp? {
        val year = 1980 + (date shr 9)
        val month = (date shr 5) and 0x0F
        val day = date and 0x1F
        if (year < MIN_VALID_YEAR || month !in 1..12 || day == 0) return null
        return SdTimestamp(year, month, day, hour = time shr 11, minute = (time shr 5) and 0x3F)
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF
    private fun ByteArray.u16le(at: Int) = u8(at) or (u8(at + 1) shl 8)
    private fun ByteArray.u32le(at: Int) = u16le(at).toLong() or (u16le(at + 2).toLong() shl 16)
}
