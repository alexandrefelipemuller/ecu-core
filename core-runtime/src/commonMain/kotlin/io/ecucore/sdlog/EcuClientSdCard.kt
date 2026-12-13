package io.ecucore.sdlog

import io.ecucore.EcuClient
import io.ecucore.model.EcuFamily
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** O log no SD está desligado na configuração da central; o cartão nem é inicializado. */
class SdLoggingDisabledException : Exception("SD logging desabilitado na ECU")

private const val LOG_CONFIG_PAGE = 13
private const val LOG_CONFIG_OFFSET = 116
private const val LOG_STYLE_MASK = 0x0C

/**
 * Executa [block] com o canal reservado para o cartão SD: pausa o live data e impede que ele volte
 * sozinho. Quem chama reinicia o stream depois.
 *
 * Nenhum comando SD é enviado com o log desligado: o firmware consultaria um cartão não inicializado.
 */
suspend fun <T> EcuClient.withSdCard(block: suspend (SdLogReader) -> T): T {
    check(getFirmwareInfoCached()?.family == EcuFamily.SPEEDUINO) { "Cartão SD só em Speeduino" }
    pauseLiveDataStream()
    beginExclusiveAccess("sd_card")
    try {
        return withEcuIoLock {
            // Direto do protocolo: o cache de páginas pode estar desatualizado.
            val style = protocol.readPage(LOG_CONFIG_PAGE.toByte(), LOG_CONFIG_OFFSET, 1)[0].toInt()
            if (style and LOG_STYLE_MASK == 0) throw SdLoggingDisabledException()
            block(SdLogReader(protocol, ::clearInput))
        }
    } finally {
        withContext(NonCancellable) {
            // Um download cancelado pode deixar o último bloco ainda chegando.
            drainStaleResponses()
            endExclusiveAccess()
        }
    }
}
