package io.ecucore.sdlog

import io.ecucore.protocol.EcuProtocol
import io.ecucore.protocol.sdPrepareRead
import io.ecucore.protocol.sdReadBlock
import io.ecucore.protocol.sdReadDirectoryChunk
import io.ecucore.protocol.sdSelectDirectoryChunk
import io.ecucore.protocol.sdStatus
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Listagem e download de logs do SD, só leitura. Obtido por `EcuClient.withSdCard`.
 *
 * Atenção: o firmware ENCERRA o log em andamento ao listar o diretório; use só com o motor parado.
 */
class SdLogReader internal constructor(
    private val protocol: EcuProtocol,
    private val clearInput: () -> Unit,
    private val retryDelayMs: Long = RETRY_DELAY_MS,
) {
    fun status(): SdCardStatus = SdCardParser.parseStatus(protocol.sdStatus())

    /** Arquivos na ordem do cartão. O firmware para de listar no primeiro número que faltar. */
    suspend fun list(): List<SdLogEntry> {
        val entries = mutableListOf<SdLogEntry>()
        for (chunk in 0 until MAX_CHUNKS) {
            coroutineContext.ensureActive()
            protocol.sdSelectDirectoryChunk(chunk)
            val page = SdCardParser.parseDirectory(protocol.sdReadDirectoryChunk())
            entries += page
            if (page.size < SdCardParser.FILES_PER_CHUNK) break
        }
        return entries
    }

    /**
     * Baixa [entry] a partir de [offset] (múltiplo de [BLOCK_SIZE], para retomar), entregando os blocos em ordem.
     *
     * O firmware soma os setores a cada pedido, então um bloco não pode ser simplesmente repetido:
     * a cada falha a leitura é preparada de novo a partir do ponto onde parou.
     */
    suspend fun download(entry: SdLogEntry, offset: Long = 0, onBlock: (data: ByteArray, done: Long) -> Unit) {
        require(offset % BLOCK_SIZE == 0L) { "Offset de retomada inválido: $offset" }
        var done = offset
        var failures = 0
        var nextBlock: Int? = null
        while (done < entry.sizeBytes) {
            coroutineContext.ensureActive()
            val data = try {
                val block = nextBlock ?: prepare(entry, done)
                val read = protocol.sdReadBlock(block)
                val expected = minOf(BLOCK_SIZE.toLong(), entry.sizeBytes - done).toInt()
                if (read.size < expected) throw Exception("SD devolveu bloco curto: ${read.size}/$expected")
                nextBlock = block + 1
                read.copyOf(expected)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (++failures > MAX_RETRIES) throw e
                nextBlock = null
                delay(retryDelayMs)
                clearInput()
                continue
            }
            failures = 0
            done += data.size
            onBlock(data, done)
        }
    }

    private fun prepare(entry: SdLogEntry, done: Long): Int {
        val sector = SdCardParser.SECTOR_SIZE
        val total = (entry.sizeBytes + sector - 1) / sector
        protocol.sdPrepareRead(entry.startSector + done / sector, total - done / sector)
        return 0
    }

    companion object {
        const val BLOCK_SIZE = 4 * SdCardParser.SECTOR_SIZE
        private const val MAX_CHUNKS = 625 // 9999 arquivos
        private const val MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 500L
    }
}
