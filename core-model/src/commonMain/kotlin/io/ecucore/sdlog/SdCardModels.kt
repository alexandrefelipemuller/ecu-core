package io.ecucore.sdlog

/** Estado do cartão SD da central (Speeduino, comando `r 0x11`). */
data class SdCardStatus(
    val present: Boolean,
    val ready: Boolean,
    val logging: Boolean,
    val error: Boolean,
    val sectorSize: Int,
    val fileCount: Int,
)

/** Data e hora de criação gravadas pelo relógio da central. */
data class SdTimestamp(val year: Int, val month: Int, val day: Int, val hour: Int, val minute: Int)

/**
 * Um arquivo de log no cartão. [startSector] é o primeiro setor do arquivo: a leitura é feita por setores,
 * o que só funciona porque o firmware pré-aloca os logs em área contígua.
 */
data class SdLogEntry(
    val name: String,
    val startSector: Long,
    val sizeBytes: Long,
    /** Nulo quando o relógio da central nunca foi acertado. */
    val created: SdTimestamp?,
)
