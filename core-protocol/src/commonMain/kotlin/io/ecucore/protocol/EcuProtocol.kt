package io.ecucore.protocol

import kotlin.concurrent.Volatile

import io.ecucore.connection.ConnectionTrace
import io.ecucore.formatPageId
import io.ecucore.ecu.FirmwareHandshakeDomain
import io.ecucore.shared.Logger
import io.ecucore.connection.IEcuConnection
import io.ecucore.model.EcuFamily
import io.ecucore.model.FirmwareEra
import kotlinx.coroutines.delay
import io.ecucore.shared.Crc32Table
import io.ecucore.shared.MonotonicClock
import io.ecucore.shared.toHex02
import io.ecucore.shared.JvmSynchronized

/**
 * Implementação do protocolo de comunicação Speeduino
 *
 * Independente do transporte - funciona com qualquer implementação de IEcuConnection.
 * Suporta comandos Legacy (single-byte) e Modern (CRC32-based).
 *
 * Based on Speeduino firmware 202402
 */
class EcuProtocol(
    private val connection: IEcuConnection
) {

    companion object {
        // Master switch apenas para debug local. Manter false em produção:
        // USB/BT já forçam legado via supportsModernProtocol() = false
        // e TCP/Wi-Fi precisa de modern protocol (simulador e firmwares novos).
        private const val FORCE_LEGACY_PROTOCOL = false
        private const val VERBOSE_MODERN_FRAME_LOGS = false
        private const val PAGE_READ_CRC_MAX_ATTEMPTS = 3
        /** Tamanho máximo de um bloco de leitura de página (blockingFactor do INI para AVR). */
        private const val MAX_PAGE_READ_BLOCK = 251
        // Mesmo limite na escrita: 'M' + 6 bytes de cabeçalho + dados + envelope (2 + 4) tem que
        // caber no buffer serial de 264 bytes do AVR, senão o firmware ignora o frame inteiro.
        private const val MAX_PAGE_WRITE_BLOCK = 240
        private const val PAGE_READ_CRC_RETRY_DELAY_MS = 40L
        private const val PAGE_READ_TRUNCATED_RETRY_DELAY_MS = 300L

        // Response codes
        const val SERIAL_RC_OK = 0x00.toByte()
        const val SERIAL_RC_BURN_OK = 0x04.toByte()
        const val SERIAL_RC_TIMEOUT = 0x80.toByte()
        const val SERIAL_RC_CRC_ERR = 0x82.toByte()
        const val SERIAL_RC_UKWN_ERR = 0x83.toByte()
        const val SERIAL_RC_RANGE_ERR = 0x84.toByte()  // Value out of range (bins não crescentes, etc)
        const val SERIAL_RC_BUSY_ERR = 0x85.toByte()

        // Commands
        const val CMD_LIVE_DATA = 'A'
        const val CMD_PROTOCOL_VERSION = 'F'
        const val CMD_FIRMWARE_VERSION = 'Q'
        const val CMD_PRODUCT_STRING = 'S'
        const val CMD_CAN_ID = 'I'
        const val CMD_CAPABILITY = 'f'
        const val CMD_PAGE_CRC = 'd'
        const val CMD_PAGE_READ = 'p'
        const val CMD_PAGE_WRITE = 'M'
        const val CMD_PAGE_SET = 'P'
        const val CMD_PAGE_WRITE_LEGACY = 'W'
        const val CMD_BURN = 'B'
        const val CMD_OUTPUT_CHANNELS = 'r'

        const val LIVE_DATA_SIZE = 128
        private const val STREAM_READ_SLICE_MS = 250
        private const val LEGACY_ASCII_IDLE_MS = 40
        private const val LEGACY_ASCII_COALESCE_MAX_MS = 400L

        // MSnS-Extra hr_10/MS1 real firmware: 'P' selects a page by a raw byte 0-8 (not the
        // ASCII '0'-'9'/'A'-'F' char Speeduino's legacy 'P' expects), and page contents are
        // always read/written whole via 'V'/'W'/'X' - there is no offset/length 'p' command.
        private const val MSEXTRA_HR10_SCHEMA_ID = "msextra-hr10"
    }

    private var lastLegacyWrittenPage: Byte? = null
    @Volatile
    private var sessionLegacyPreferred = false
    @Volatile
    private var sessionEcuFamily: EcuFamily? = null
    @Volatile
    private var sessionSchemaId: String? = null
    @Volatile
    private var legacyPageReadUnsupported = false
    @Volatile
    private var legacyHandshakeUnsupported = false

    /**
     * Enquadramento serial confirmado pela era do firmware, definido depois do handshake.
     *
     * `null` = ainda desconhecido (handshake em andamento) → decide pelos flags do transporte.
     * Quando definido, ele **vence** os flags do transporte: qual enquadramento a ECU entende é
     * propriedade do firmware, não do meio físico. Ver [FirmwareEra.usesModernEnvelope].
     */
    @Volatile
    private var sessionModernEnvelope: Boolean? = null

    /**
     * Era do firmware confirmada no handshake (`null` = ainda desconhecida). Usada só para
     * restringir [sessionModernEnvelopeOverrideForConfigRead] a firmwares onde sabemos que o
     * legacy 'p' não existe mais (MODERN_2025/202501+) - ver comentário lá.
     */
    @Volatile
    private var sessionFirmwareEra: FirmwareEra? = null

    /**
     * `true` depois que o firmware respondeu (processou) um comando com envelope nesta sessão.
     *
     * Speeduino 202201+ (speeduino/comms.cpp, serialReceive): ao processar UM frame com CRC válido
     * o firmware faz `BIT_CLEAR(status4, BIT_STATUS4_ALLOW_LEGACY_COMMS)` - legacy fica travado até
     * a ECU ser desligada. Daí em diante um 'p'/'W'/'B' cru vira os 2 bytes de tamanho de um
     * envelope (0x70 0x00 = 28672) e a leitura de página só volta timeout: silêncio ou um frame de
     * 7 bytes `00 01 80 <CRC32>` (SERIAL_RC_TIMEOUT).
     *
     * Achado de campo 2026-09 (Speeduino 202310 via Bluetooth e USB): o live data dessas eras já
     * vai em envelope ('r' 0x30), então um download de páginas disparado com o dashboard rodando
     * mandava 'p' cru pra uma ECU já travada -> "Timeout: expected 256 bytes, received 7" em todas
     * as páginas. Em 202501+ não acontecia porque ali o config read já é moderno.
     *
     * Usado só por [sessionModernEnvelopeOverrideForConfigRead]: antes do lockout nada muda (o
     * download inicial continua legacy, como validado em bench); depois dele legacy é garantido
     * morto, então passar pro envelope não tem como piorar nada.
     */
    @Volatile
    private var legacyCommsLockedOut = false

    /**
     * Por que o handshake caiu para legacy depois de tentar o envelope moderno nesta sessão
     * (`null` = não caiu). Valores estáveis, usados como parâmetro de Analytics:
     * `legacy_ascii_reply` (o firmware respondeu o frame com ASCII cru), `modern_timeout`
     * (silêncio/resposta truncada) e `modern_error` (qualquer outra falha do envelope).
     */
    @Volatile
    private var handshakeFallbackReason: String? = null

    fun getHandshakeFallbackReason(): String? = handshakeFallbackReason

    fun resetHandshakeFallbackReason() {
        handshakeFallbackReason = null
    }

    private fun classifyModernHandshakeFailure(error: Throwable): String = when {
        error is LegacyAsciiModernResponseException -> "legacy_ascii_reply"
        error.message?.contains("timeout", ignoreCase = true) == true -> "modern_timeout"
        else -> "modern_error"
    }

    /** Nova sessão (desconexão): não dá pra saber se a ECU foi desligada, então volta ao default. */
    fun resetLegacyCommsLockout() {
        legacyCommsLockedOut = false
        handshakeFallbackReason = null
    }

    fun isLegacyCommsLockedOut(): Boolean = legacyCommsLockedOut

    fun setSessionLegacyPreferred(preferLegacy: Boolean) {
        sessionLegacyPreferred = preferLegacy
        legacyPageReadUnsupported = false
        legacyHandshakeUnsupported = false
    }

    fun setSessionModernEnvelope(usesModernEnvelope: Boolean?) {
        sessionModernEnvelope = usesModernEnvelope
    }

    fun setSessionFirmwareEra(era: FirmwareEra?) {
        sessionFirmwareEra = era
    }

    fun setSessionEcuFamily(family: EcuFamily?) {
        sessionEcuFamily = family
    }

    fun setSessionSchemaId(schemaId: String?) {
        sessionSchemaId = schemaId
    }

    /**
     * Misturar legacy e moderno na mesma sessão trava a ECU real. Achado em bench (2026-08-08),
     * confirmado lendo o firmware fonte (speeduino/comms/comms.cpp, função serialReceive):
     *
     *   if (incomingCrc == CRC32_serial.crc32(serialPayload, serialPayloadLength)) {
     *     processSerialCommand();
     *     currentStatus.allowLegacyComms = false; //Lock out legacy commands until next power cycle
     *   }
     *
     * Ou seja: assim que UM comando moderno (envelope [length][payload][CRC32]) é processado com
     * CRC válido, o firmware desliga `allowLegacyComms` até a ECU ser desligada e religada. A
     * partir daí, o dispatcher de `serialReceive` para de tratar bytes 'A'-'z' como comando
     * legacy — qualquer 'p' cru que o app mande depois vira, na visão do firmware, os 2 primeiros
     * bytes do campo de tamanho de um frame moderno. A ECU calcula um tamanho de payload absurdo
     * a partir disso e fica esperando bytes que nunca chegam: silêncio total pelo resto da sessão
     * (sintoma observado: todo `readPage`/`getSerialCapability` retornando "expected 2 bytes,
     * received 0", em qualquer perfil USB, mesmo com CRC do app matematicamente correto).
     *
     * IMPORTANTE: essa restrição vale só pra leitura de PÁGINA DE CONFIG (o fluxo onde
     * confirmamos em bench que legacy funciona e moderno não). Live data é o oposto nesse mesmo
     * firmware: o comando legacy 'A' é mal-interpretado como prefixo de tamanho e trava a ECU
     * (ver comentário em [canAttemptModernLiveData]), então moderno é obrigatório ali mesmo em
     * USB/BT - por isso só [isModernEnabled] e [canAttemptModernConfigRead] usam esse override
     * restrito; [canAttemptModernFallback] e [canAttemptModernLiveData] continuam deixando
     * `sessionModernEnvelope` vencer os flags do transporte normalmente.
     */
    private fun sessionModernEnvelopeOverrideForConfigRead(): Boolean? {
        if (connection.prefersLegacyProtocol()) {
            // EXCEÇÃO 202501+: esse firmware REMOVEU o comando legacy 'p' do código-fonte por
            // completo (ver CLAUDE.md "BREAKING CHANGE 2025-11-24"). Achado de campo via
            // Bluetooth em 2026-09-09: handshake moderno confirma era=MODERN_2025 (firmware
            // "Speeduino 2025.01.7" respondendo 'Q'/'S' com CRC32 normalmente), mas a leitura de
            // página cai no `null` de baixo e manda 'p' cru mesmo assim - a ECU não reconhece,
            // fica esperando o resto de um frame moderno que nunca chega, e cada página trava em
            // timeout (`download_failed`). Diferente do caso documentado no comentário grande
            // acima (bench 2026-08-08, firmwares < 202501): ali legacy funcionava e só o modern
            // quebrava a ECU. Em MODERN_2025 não existe mais opção legacy que funcione, então
            // aqui não estamos escolhendo "modern melhor que legacy" - estamos parando de tentar
            // um comando que o firmware já removeu. Restrito a essa era exata para não repetir a
            // regressão de 2026-08-18 (USB) em eras 202201-202412, onde o legacy 'p' ainda existe
            // e funciona, e o modern trava a ECU.
            // Também depois do lockout de legacy (ver [legacyCommsLockedOut]): o firmware já
            // não aceita mais 'p'/'W'/'B' cru até ser desligado, então só o envelope funciona.
            if (legacyCommsLockedOut && sessionModernEnvelope == true) return true
            return if (sessionFirmwareEra == FirmwareEra.MODERN_2025) sessionModernEnvelope else null
        }
        return sessionModernEnvelope
    }

    /*
     * ⚠️ PROBLEMA ABERTO (2026-08-18): Sync (download de páginas de config) via USB não funciona
     * em firmware Speeduino 202501+, e ainda não sabemos consertar sem quebrar outra coisa.
     *
     * Contexto: firmware 202501+ REMOVEU o comando legacy 'p' (leitura de página) do código-fonte
     * por completo (ver CLAUDE.md, seção "BREAKING CHANGE 2025-11-24"). Como `prefersLegacyProtocol()`
     * é hardcoded `true` pra USB (ver EcuUsbSerialConnection.kt), toda leitura de página nesse
     * transporte cai em `sessionModernEnvelopeOverrideForConfigRead() == null` -> legacy sempre,
     * mesmo com era do firmware confirmada como moderna. Na prática: a ECU não reconhece o 'p' cru,
     * ecoa/ignora, e cada página trava em timeout de 15s (2x por página, 15 páginas = ~7min de sync
     * que nunca termina) - ver incidente completo 2026-08-18.
     *
     * TENTATIVA JÁ FEITA e REVERTIDA: fazer `sessionModernEnvelope == true` vencer
     * `connection.prefersLegacyProtocol()` aqui (deixar firmware confirmada como moderna forçar
     * leitura de página em Modern Protocol mesmo no USB). Compilou, passou nos testes automatizados,
     * e resolveu o Sync - só que quebrou a conexão inicial rápida que funcionava bem (usuário
     * reportou "agora tudo ta com problema" depois de instalar). A causa mais provável: o comentário
     * grande logo acima desta função já documenta, com bench de 2026-08-08, que leitura de página em
     * Modern Protocol sobre USB falha ("expected 2 bytes, received 0") mesmo com CRC matematicamente
     * correto, por um motivo que nunca foi totalmente entendido - só que "nunca foi entendido" era
     * sobre firmware ANTES da 202501. Não sabemos se é o mesmo bug misterioso se manifestando nesse
     * firmware novo, ou algo diferente. A tentativa foi revertida sem investigar a fundo (sem
     * hardware 202501 real disponível pra bench no momento).
     *
     * PRA QUEM PEGAR ISSO DEPOIS: antes de tentar de novo, é preciso reproduzir em bancada com uma
     * ECU real rodando 202501 via USB e capturar o tráfego bruto (nível de bytes, não só logs do
     * app) de uma leitura de página em Modern Protocol que falhe, pra descobrir se é bug de framing
     * nosso, interação ruim do adaptador CH34x com o buffer da ECU, ou outra coisa. Só depois disso
     * dá pra tentar religar o Modern Protocol pra leitura de config no USB com segurança. Até lá, o
     * Sync via USB em firmware 202501+ está com defeito conhecido e sem solução aplicada - o botão
     * continua visível no app por decisão explícita (ver conversa 2026-08-18), não foi escondido.
     */

    private fun isModernEnabled(): Boolean {
        if (FORCE_LEGACY_PROTOCOL) return false
        sessionModernEnvelopeOverrideForConfigRead()?.let { return it }
        return !sessionLegacyPreferred && connection.supportsModernProtocol()
    }

    private fun canAttemptModernFallback(ignoreSessionLegacyPreferred: Boolean = false): Boolean {
        if (FORCE_LEGACY_PROTOCOL) return false
        sessionModernEnvelope?.let { return it }
        return (ignoreSessionLegacyPreferred || !sessionLegacyPreferred) &&
            (connection.supportsModernProtocol() || connection.supportsModernProtocolFallback())
    }

    /**
     * O frame modern coloca no fio `[length 2B] + payload + [CRC32 4B]`. Se o firmware estiver
     * interpretando o stream em modo legacy ASCII, cada byte de length/CRC é consumido como um
     * comando legacy — inclusive 'E' (output test, que aciona injetores/bobinas), 'W'/'M'
     * (escrita na config em RAM) e 'B' (burn na EEPROM). Os bytes de CRC mudam a cada
     * requisição, então basta repetir o suficiente para acertar um deles.
     *
     * No handshake esse risco é aceito de propósito (acontece uma vez, na conexão, e é o único
     * caminho de recuperação para devices que falham no handshake legacy estrito). No live data
     * ele se repetiria a cada tick com o motor em funcionamento, então em transportes
     * legacy-first (Bluetooth/USB) o fallback modern fica bloqueado.
     */
    private fun canAttemptModernLiveData(): Boolean {
        if (FORCE_LEGACY_PROTOCOL) return false
        sessionModernEnvelope?.let { return it }
        return canAttemptModernFallback() &&
            (connection.supportsModernProtocol() || !connection.prefersLegacyProtocol())
    }

    private fun canAttemptModernConfigRead(ignoreSessionLegacyPreferred: Boolean = false): Boolean {
        if (FORCE_LEGACY_PROTOCOL) return false
        sessionModernEnvelopeOverrideForConfigRead()?.let { return it }
        return (ignoreSessionLegacyPreferred || !sessionLegacyPreferred) &&
            connection.supportsModernConfigReads()
    }

    /**
     * MS2/Extra, MegaSpeed e MS3 só leem/gravam/queimam config via 'r'/'w'/'b' em envelope - não
     * existe 'p'/'M'/'W' cru nessas famílias -, então o gate de transporte legacy-first não tem
     * alternativa a oferecer: bloquear só faz a operação falhar sem nada ir pro fio. Diferente do
     * Speeduino, o firmware newserial delas aceita o envelope [length][payload][CRC32] em paralelo
     * aos comandos legacy ('Q'/'S'/'A'), sem lockout de legacy depois - e o 1º byte do envelope
     * (0x00, tamanho alto) não é comando legacy nenhum. Achado de campo 2026-09-21 (MS2/Extra
     * 3.4.3 via Bluetooth): a ECU respondeu em envelope logo após o handshake legacy.
     * `FORCE_LEGACY_PROTOCOL` continua valendo (checado em [sendModernCommand]).
     */
    private fun isMsNewserialFamily(family: EcuFamily): Boolean =
        family == EcuFamily.MS2 || family == EcuFamily.MEGASPEED || family == EcuFamily.MS3

    private fun requireModernCommandSupport(operation: String, ignoreSessionLegacyPreferred: Boolean = false) {
        if (!canAttemptModernFallback(ignoreSessionLegacyPreferred)) {
            throw Exception("Modern protocol unavailable for $operation on this connection")
        }
    }

    /**
     * Obtém informações do firmware (comando 'Q')
     */
    suspend fun getFirmwareInfo(): String {
        return queryFirmwareInfoCandidates(
            commands = listOf('Q'.code.toByte(), 'S'.code.toByte()),
            label = "firmware info",
        )
    }

    /**
     * Consulta estrita legacy para assinatura de firmware (somente comando 'Q').
     * Usado no caminho de compatibilidade USB/serial para manter comportamento antigo.
     */
    suspend fun getFirmwareInfoLegacyStrict(): String {
        val response = sendLegacyCommand('Q'.code.toByte())
        if (response.isEmpty()) {
            throw Exception("Legacy firmware info returned empty response")
        }
        val parsed = parseLegacyStringResponse(response, "firmware info")
        if (parsed.isBlank()) {
            throw Exception("Legacy firmware info returned blank response")
        }
        return parsed
    }

    /**
     * Consulta legacy resiliente para assinatura de firmware.
     * Alguns ECUs/transportes devolvem melhor resposta em 'S' do que em 'Q',
     * ou misturam bytes espúrios no mesmo burst.
     */
    suspend fun getFirmwareInfoLegacyCandidates(): List<String> {
        val candidates = mutableListOf<String>()
        listOf('Q'.code.toByte(), 'S'.code.toByte()).forEach { cmd ->
            val parsed = runCatching { queryLegacyFirmwareCandidate(cmd, "firmware info") }
                .onFailure {
                    Logger.w(
                        "EcuProtocol",
                        "Legacy firmware candidate cmd=${cmd.toInt().toChar()} failed: ${it.message}"
                    )
                }
                .getOrNull()
            if (!parsed.isNullOrBlank()) {
                candidates += parsed
            }
        }
        return candidates
    }

    /**
     * Obtém string do produto (comando 'S')
     */
    suspend fun getProductString(): String {
        // O simulador rusEFI aceita o mesmo fluxo S/V antes dos reads de tabela; serve para os demais ECUs também.
        val commands = listOf('S'.code.toByte(), 'V'.code.toByte())
        return queryStringCandidates(commands, "product string")
    }

    /**
     * Obtém capacidades seriais (comando 'f')
     */
    suspend fun getSerialCapability(): SerialCapability {
        if (!isModernEnabled()) {
            Logger.w("EcuProtocol", "Modern protocol disabled, skipping serial capability query")
            return SerialCapability(0, 0, 0)
        }

        return try {
            val response = sendModernCommand('f'.code.toByte(), byteArrayOf(0x00))

            if (response.size >= 6 && response[0] == SERIAL_RC_OK) {
                val protocolVersion = response[1].toInt() and 0xFF
                val blockingFactor = ((response[2].toInt() and 0xFF) shl 8) or (response[3].toInt() and 0xFF)
                val tableBlockingFactor = ((response[4].toInt() and 0xFF) shl 8) or (response[5].toInt() and 0xFF)
                SerialCapability(protocolVersion, blockingFactor, tableBlockingFactor)
            } else {
                fallbackProtocolCapability()
            }
        } catch (e: Exception) {
            Logger.w("EcuProtocol", "Modern serial capability query failed, trying protocol-version fallback: ${e.message}")
            fallbackProtocolCapability()
        }
    }

    /**
     * Lê CRC32 de uma página (comando 'd')
     */
    suspend fun getPageCRC(pageNum: Byte): Long {
        if (!isModernEnabled()) {
            val response = sendLegacyCommand(
                'd'.code.toByte(),
                payload = byteArrayOf(0x00, pageNum),
                responseSize = 4
            )
            return if (response.size == 4) {
                readU32BE(response, 0)
            } else {
                0L
            }
        }

        // Firmware lê o número da página em serialPayload[2] ("d%2i" no .ini: 'd' + 0x00 + página).
        // Mandar só 'd' + página fazia a ECU calcular o CRC de outra página.
        val response = sendModernCommand('d'.code.toByte(), byteArrayOf(0x00, pageNum))

        return if (response.size >= 5 && response[0] == SERIAL_RC_OK) {
            readU32BE(response, 1)
        } else {
            0L
        }
    }

    /**
     * CRC32 de uma tabela MS2/MS3/MegaSpeed (comando 'k'): `'k' + canId + tableId + 00 00 00 04`
     * ("k%2i\x00\x00\x00\x04" no .ini). A ECU devolve status + CRC32 (BE) do bloco de 1 KiB da
     * tabela em RAM (ms3/serial.c). Retorna `null` se a ECU não confirmar.
     */
    suspend fun getMsTableCrc(tableId: Int, canId: Int = 0): Long? {
        val response = sendModernCommand(
            'k'.code.toByte(),
            byteArrayOf((canId and 0x0F).toByte(), (tableId and 0xFF).toByte(), 0x00, 0x00, 0x00, 0x04),
            bypassTransportGate = true,
        )
        return if (response.size >= 5 && response[0] == SERIAL_RC_OK) readU32BE(response, 1) else null
    }

    /**
     * Lê uma página completa (comando 'p')
     * @param pageNum Número da página (0-15)
     * @param offset Offset inicial
     * @param length Tamanho a ler
     */
    suspend fun readPage(
        pageNum: Byte,
        offset: Int,
        length: Int,
        allowPartial: Boolean = false,
        allowModernTransportFallback: Boolean = false,
    ): ByteArray {
        // Firmware AVR (buffer serial de 264 bytes) recusa leituras acima de ~263 bytes com
        // SERIAL_RC_RANGE_ERR (0x84). Páginas maiores (ex.: VE/AFR = 288) são lidas em blocos.
        if (length > MAX_PAGE_READ_BLOCK) {
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = minOf(MAX_PAGE_READ_BLOCK, length - done)
                val block = readPage(pageNum, offset + done, n, allowPartial, allowModernTransportFallback)
                block.copyInto(out, done, 0, minOf(block.size, n))
                done += n
            }
            return out
        }
        val pageLabel = formatPageId(pageNum)
        return try {
            val useModernPath = if (allowModernTransportFallback) {
                canAttemptModernConfigRead(ignoreSessionLegacyPreferred = true)
            } else {
                isModernEnabled() ||
                    (legacyPageReadUnsupported && connection.supportsModernProtocolFallback())
            }
            if (!useModernPath) {
                Logger.d("EcuProtocol", "readPage (LEGACY): pageNum=$pageLabel, offset=$offset, length=$length")
                val data = if (sessionSchemaId == MSEXTRA_HR10_SCHEMA_ID) {
                    readPageMs1Legacy(pageNum, pageLabel)
                } else {
                    val payload = ByteArray(6)
                    payload[0] = 0x00
                    payload[1] = pageNum
                    payload[2] = (offset and 0xFF).toByte()
                    payload[3] = ((offset shr 8) and 0xFF).toByte()
                    payload[4] = (length and 0xFF).toByte()
                    payload[5] = ((length shr 8) and 0xFF).toByte()
                    sendLegacyCommand('p'.code.toByte(), payload = payload, expectResponse = false)
                    // 'p' legacy sempre devolve exatamente `length` bytes (não é um dump de
                    // tamanho variável como o 'V' do MS1) - leitura bloqueante e precisa, igual
                    // ao comportamento validado em bench real. O polling com heurística de
                    // "silêncio" em readLegacyPageData() existe pro dump MS1 (tamanho
                    // desconhecido) e não deveria ser usado aqui: introduz timeouts/lentidão
                    // desnecessários quando já sabemos o tamanho exato esperado.
                    connection.receive(length)
                }.let { fullOrRequested ->
                    if (sessionSchemaId == MSEXTRA_HR10_SCHEMA_ID) {
                        if (offset + length > fullOrRequested.size) {
                            throw Exception(
                                "MS1 page response too short: expected offset+length=${offset + length} received=${fullOrRequested.size}"
                            )
                        }
                        fullOrRequested.copyOfRange(offset, offset + length)
                    } else {
                        fullOrRequested
                    }
                }
                if (!allowPartial && data.size < length) {
                    throw Exception("short legacy page response: expected=$length received=${data.size}")
                }
                if (data.size > length) {
                    Logger.w(
                        "EcuProtocol",
                        "legacy page response larger than requested; trimming page=$pageLabel expected=$length received=${data.size}"
                    )
                    data.copyOf(length)
                } else {
                    data
                }
            } else {
                readPageModern(pageNum, offset, length, allowConfigReadFallback = allowModernTransportFallback)
            }
        } catch (e: Exception) {
            // Não tentar fallback moderno em transportes legacy-first (USB/BT): um comando
            // moderno bem-sucedido trava o firmware em "só moderno" pelo resto do power cycle da
            // ECU (ver comentário em sessionModernEnvelopeOverrideForConfigRead), e todas as
            // leituras legacy seguintes nesta mesma sessão passariam a travar em silêncio.
            if (!isModernEnabled() && connection.supportsModernProtocolFallback() && !connection.prefersLegacyProtocol()) {
                Logger.w(
                    "EcuProtocol",
                    "Legacy page read failed, trying modern fallback page=$pageLabel offset=$offset length=$length: ${e.message}"
                )
                return try {
                    readPageModern(pageNum, offset, length).also {
                        legacyPageReadUnsupported = true
                    }
                } catch (fallbackError: Exception) {
                    throw Exception(
                        "Page read failed page=$pageLabel offset=$offset length=$length detail=${fallbackError.message ?: e.message ?: "unknown"}",
                        fallbackError
                    )
                }
            }
            throw Exception(
                "Page read failed page=$pageLabel offset=$offset length=$length detail=${e.message ?: "unknown"}",
                e
            )
        }
    }

    private suspend fun readPageModern(
        pageNum: Byte,
        offset: Int,
        length: Int,
        allowConfigReadFallback: Boolean = false,
    ): ByteArray {
        var attempt = 0
        while (true) {
            try {
                return readPageModernOnce(pageNum, offset, length, allowConfigReadFallback)
            } catch (e: ModernCrcMismatchException) {
                attempt++
                if (attempt >= PAGE_READ_CRC_MAX_ATTEMPTS) throw e
                Logger.w(
                    "EcuProtocol",
                    "readPage CRC mismatch page=${formatPageId(pageNum)} attempt=$attempt/$PAGE_READ_CRC_MAX_ATTEMPTS, repetindo: ${e.message}"
                )
                delay(PAGE_READ_CRC_RETRY_DELAY_MS)
            } catch (e: ModernResponseReadException) {
                // Cabeçalho (length) chegou mas o payload/CRC ficou pela metade: a ECU está viva e o
                // frame foi truncado no link (achado de campo 2026-11, CH340 a 115200: "expected 252
                // bytes, received 194"). Leitura é idempotente - descarta o resto, espera a ECU
                // largar o frame e repete. Sem cabeçalho = ECU muda: não repete (custaria 5 s/tentativa).
                if (e.stage == "length") throw e
                attempt++
                if (attempt >= PAGE_READ_CRC_MAX_ATTEMPTS) throw e
                Logger.w(
                    "EcuProtocol",
                    "readPage frame truncado page=${formatPageId(pageNum)} attempt=$attempt/$PAGE_READ_CRC_MAX_ATTEMPTS, repetindo: ${e.message}"
                )
                runCatching { connection.clearInputBuffer() }
                delay(PAGE_READ_TRUNCATED_RETRY_DELAY_MS)
                runCatching { connection.clearInputBuffer() }
            }
        }
    }

    private fun readPageModernOnce(
        pageNum: Byte,
        offset: Int,
        length: Int,
        allowConfigReadFallback: Boolean,
    ): ByteArray {
        val pageLabel = formatPageId(pageNum)
        val ecuFamily = sessionEcuFamily
        val useTableEnvelope = ecuFamily == EcuFamily.MS2 || ecuFamily == EcuFamily.MEGASPEED || ecuFamily == EcuFamily.MS3
        val response = if (useTableEnvelope) {
            val payload = ByteArray(6)
            payload[0] = 0x00
            payload[1] = pageNum
            payload[2] = ((offset shr 8) and 0xFF).toByte()
            payload[3] = (offset and 0xFF).toByte()
            payload[4] = ((length shr 8) and 0xFF).toByte()
            payload[5] = (length and 0xFF).toByte()

            Logger.d("EcuProtocol", "readPage (TABLE): pageNum=$pageLabel, offset=$offset, length=$length, family=${ecuFamily.name}")
            Logger.d("EcuProtocol", "Payload bytes: ${payload.joinToString(" ") { "0x${it.toHex02()}" }}")

            sendModernCommand(
                'r'.code.toByte(),
                payload,
                ignoreSessionLegacyPreferred = allowConfigReadFallback,
                allowConfigReadFallback = allowConfigReadFallback,
                strictCrc = true,
            )
        } else {
            val payload = ByteArray(6)
            payload[0] = 0x00  // Padding byte
            payload[1] = pageNum

            // Offset (2 bytes, little-endian)
            payload[2] = (offset and 0xFF).toByte()           // LSB first
            payload[3] = ((offset shr 8) and 0xFF).toByte()   // MSB second

            // Length (2 bytes, little-endian)
            payload[4] = (length and 0xFF).toByte()           // LSB first
            payload[5] = ((length shr 8) and 0xFF).toByte()   // MSB second

            Logger.d("EcuProtocol", "readPage: pageNum=$pageLabel, offset=$offset, length=$length")
            Logger.d("EcuProtocol", "Payload bytes: ${payload.joinToString(" ") { "0x${it.toHex02()}" }}")

            sendModernCommand(
                'p'.code.toByte(),
                payload,
                ignoreSessionLegacyPreferred = allowConfigReadFallback,
                allowConfigReadFallback = allowConfigReadFallback,
                strictCrc = true,
            )
        }

        Logger.d("EcuProtocol", "Response size: ${response.size} bytes")
        Logger.d("EcuProtocol", "Response first bytes: ${response.take(10).joinToString(" ") { "0x${it.toHex02()}" }}")

        if (response.isEmpty() || response[0] != SERIAL_RC_OK) {
            throw Exception("unexpected response code=${response.getOrNull(0)?.toUByte()?.toString(16) ?: "null"}")
        }

        val data = response.copyOfRange(1, response.size)
        if (data.size != length) {
            throw Exception("short modern page response: expected=$length received=${data.size}")
        }
        return data
    }

    /**
     * Lê uma tabela/genpage via protocolo moderno ('r' + table id).
     * Usado por ECUs MS3/newserial.
     */
    suspend fun readTable(tableId: Byte, offset: Int, length: Int): ByteArray {
        return readTable(tableId.toInt() and 0xFF, offset, length, EcuFamily.MS3)
    }

    suspend fun readTable(
        tableId: Int,
        offset: Int,
        length: Int,
        family: EcuFamily,
        allowPartial: Boolean = false,
        allowModernTransportFallback: Boolean = false,
    ): ByteArray {
        val bypassTransportGate = isMsNewserialFamily(family)
        if (bypassTransportGate) {
            // sem gate de transporte - ver isMsNewserialFamily()
        } else if (allowModernTransportFallback) {
            if (!canAttemptModernConfigRead(ignoreSessionLegacyPreferred = true)) {
                throw Exception("Modern config read unavailable for table read on this connection")
            }
        } else {
            requireModernCommandSupport("table read", ignoreSessionLegacyPreferred = family == EcuFamily.RUSEFI)
        }
        val tableLabel = formatPageId(tableId)
        return try {
            val response = if (family == EcuFamily.RUSEFI) {
                val payload = byteArrayOf(
                    (tableId and 0xFF).toByte(),
                    ((tableId shr 8) and 0xFF).toByte(),
                    (offset and 0xFF).toByte(),
                    ((offset shr 8) and 0xFF).toByte(),
                    (length and 0xFF).toByte(),
                    ((length shr 8) and 0xFF).toByte(),
                )
                sendModernCommand(
                    'R'.code.toByte(),
                    payload,
                    ignoreSessionLegacyPreferred = true,
                    allowConfigReadFallback = allowModernTransportFallback,
                )
            } else {
                val payload = ByteArray(6)
                payload[0] = 0x00
                payload[1] = (tableId and 0xFF).toByte()
                payload[2] = ((offset shr 8) and 0xFF).toByte()
                payload[3] = (offset and 0xFF).toByte()
                payload[4] = ((length shr 8) and 0xFF).toByte()
                payload[5] = (length and 0xFF).toByte()
                sendModernCommand(
                    'r'.code.toByte(),
                    payload,
                    allowConfigReadFallback = allowModernTransportFallback,
                    bypassTransportGate = bypassTransportGate,
                )
            }

            if (response.isEmpty() || response[0] != SERIAL_RC_OK) {
                throw Exception("unexpected response code=${response.getOrNull(0)?.toUByte()?.toString(16) ?: "null"}")
            }

            val data = response.copyOfRange(1, response.size)
            if (!allowPartial && data.size != length) {
                throw Exception("short table response: expected=$length received=${data.size}")
            }
            if (allowPartial && data.size > length) data.copyOf(length) else data
        } catch (e: Exception) {
            throw Exception(
                "Table read failed table=$tableLabel family=${family.name} offset=$offset length=$length detail=${e.message ?: "unknown"}",
                e
            )
        }
    }

    /**
     * Lê dados em tempo real (comando 'A' legacy)
     * ⚠️ DEPRECATED: Speeduino modernas (202402+) podem ter isso desabilitado
     */
    suspend fun readLiveData(expectedSize: Int = LIVE_DATA_SIZE): ByteArray {
        require(expectedSize > 0) { "Invalid live data size: $expectedSize" }
        val response = try {
            sendLegacyCommand('A'.code.toByte(), responseSize = expectedSize)
        } catch (e: Exception) {
            if (!isZeroByteTimeout(e, expectedSize)) {
                throw e
            }

            Logger.w(
                "EcuProtocol",
                "LiveData timeout 0 bytes (expected=$expectedSize), flushing input and retrying once"
            )
            connection.clearInputBuffer()
            delay(25)
            sendLegacyCommand('A'.code.toByte(), responseSize = expectedSize)
        }

        return if (response.size >= expectedSize) {
            response
        } else {
            throw Exception("Incomplete live data response: ${response.size}/$expectedSize bytes")
        }
    }

    private fun isZeroByteTimeout(error: Exception, expectedSize: Int): Boolean {
        val message = error.message ?: return false
        return message.contains("Timeout: expected $expectedSize bytes, received 0")
    }

    /**
     * Lê dados em tempo real usando Modern Protocol (comando 'r' + Output Channels)
     * ✅ RECOMENDADO: Comando usado pelo TunerStudio
     *
     * Formato: 'r' + CAN_ID + Subcmd + Offset(LSB/MSB) + Length(LSB/MSB)
     *          0x72  0x00    0x30    0x0000        0x007F (127 bytes)
     */
    suspend fun readLiveDataModern(length: Int): ByteArray {
        if (!canAttemptModernLiveData()) {
            throw Exception("Modern protocol unavailable for modern live data on this connection")
        }
        require(length > 0) { "Invalid live data length: $length" }

        val lengthLsb = (length and 0xFF).toByte()
        val lengthMsb = ((length shr 8) and 0xFF).toByte()

        // Payload: 'r' + CAN_ID(0x00) + Subcmd(0x30) + Offset(0x0000) + Length
        val payload = byteArrayOf(
            0x00,        // CAN ID (always 0 for standard Speeduino)
            0x30.toByte(), // Subcmd: Output Channels (48 decimal)
            0x00,        // Offset LSB (start at byte 0)
            0x00,        // Offset MSB
            lengthLsb,   // Length LSB
            lengthMsb    // Length MSB
        )

        val response = sendModernCommand('r'.code.toByte(), payload)

        return if (response.isNotEmpty() && response[0] == SERIAL_RC_OK) {
            // Retorna dados sem o response code
            response.sliceArray(1 until response.size)
        } else {
            val code = response.getOrNull(0)?.toInt()?.and(0xFF)
            throw Exception("Modern live data read failed: response code = ${code?.let { "0x${it.toString(16)}" } ?: "null"}")
        }
    }

    suspend fun readRusefiOutputChannels(length: Int, offset: Int = 0): ByteArray {
        requireModernCommandSupport("rusEFI output channels", ignoreSessionLegacyPreferred = true)
        require(length > 0) { "Invalid rusEFI output length: $length" }

        val payload = byteArrayOf(
            (offset and 0xFF).toByte(),
            ((offset shr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte(),
            ((length shr 8) and 0xFF).toByte(),
        )

        val response = sendModernCommand(
            'O'.code.toByte(),
            payload,
            maxResponseSize = length + 1,
            ignoreSessionLegacyPreferred = true
        )
        return if (response.isNotEmpty() && response[0] == SERIAL_RC_OK) {
            response.copyOfRange(1, response.size)
        } else {
            val code = response.getOrNull(0)?.toInt()?.and(0xFF)
            throw Exception("rusEFI output channels read failed: ${code?.let { "0x${it.toString(16)}" } ?: "null"}")
        }
    }

    suspend fun sendLegacyPassthrough(
        command: ByteArray,
        expectResponse: Boolean = false,
        responseSize: Int? = null,
    ): ByteArray {
        require(command.isNotEmpty()) { "Comando legacy vazio" }
        val payload = if (command.size > 1) {
            command.copyOfRange(1, command.size)
        } else {
            byteArrayOf()
        }
        return sendLegacyCommand(
            cmd = command[0],
            payload = payload,
            responseSize = responseSize,
            expectResponse = expectResponse,
        )
    }

    /**
     * Envia comando legacy (single-byte)
     */
    // Base de conhecimento (USB serial/OTG): sem serialização global, chamadas paralelas
    // (ex.: stream + write/refresh) podem misturar TX/RX no mesmo canal e corromper frame.
    @JvmSynchronized
    private fun sendLegacyCommand(
        cmd: Byte,
        payload: ByteArray = byteArrayOf(),
        responseSize: Int? = null,
        expectResponse: Boolean = true
    ): ByteArray {
        if (!connection.isConnected()) {
            throw Exception("Not connected")
        }

        val packet = if (payload.isEmpty()) {
            byteArrayOf(cmd)
        } else {
            byteArrayOf(cmd) + payload
        }

        connection.send(packet)
        if (!expectResponse) {
            return ByteArray(0)
        }

        return if (responseSize != null) {
            connection.receive(responseSize)
        } else {
            connection.receive()
        }
    }

    /**
     * `receive()` sem tamanho devolve só o 1º segmento que chegar. Uma ponte serial-TCP lenta (ou o
     * simulador, que emite um byte por segmento) entrega a assinatura ASCII em pedaços, e o resto
     * seria descartado pelo `clearInputBuffer` da consulta seguinte (sintoma: `peeduino 202402`).
     * Junta o que chegar em seguida, até [LEGACY_ASCII_IDLE_MS] de silêncio.
     */
    private fun coalesceLegacyAsciiReply(first: ByteArray): ByteArray {
        if (first.isEmpty()) return first
        val chunks = mutableListOf(first)
        val deadline = MonotonicClock.nowMillis() + LEGACY_ASCII_COALESCE_MAX_MS
        while (MonotonicClock.nowMillis() < deadline) {
            val more = runCatching { connection.readAvailable(maxBytes = 256, timeoutMs = LEGACY_ASCII_IDLE_MS) }
                .getOrNull() ?: break
            if (more.isEmpty()) break
            chunks += more
        }
        return if (chunks.size == 1) first else concatChunks(chunks)
    }

    private fun parseLegacyStringResponse(response: ByteArray, label: String): String {
        val framedString = parseModernFrameString(response, label)
        if (framedString != null) {
            return framedString
        }

        val directText = extractAsciiPrefix(response)
        val printableText = extractPrintableAsciiText(response)
        val knownFirmwareText = extractKnownFirmwareText(printableText)

        return when {
            !knownFirmwareText.isNullOrBlank() -> knownFirmwareText
            isMeaningfulLegacyText(directText) -> directText
            isMeaningfulLegacyText(printableText) -> printableText
            else -> directText.ifBlank { printableText }
        }
    }

    private fun isKnownErrorResponseCode(code: Byte): Boolean = code == SERIAL_RC_TIMEOUT ||
        code == SERIAL_RC_CRC_ERR ||
        code == SERIAL_RC_UKWN_ERR ||
        code == SERIAL_RC_RANGE_ERR ||
        code == SERIAL_RC_BUSY_ERR

    private fun parseModernFrameString(response: ByteArray, label: String): String? {
        if (response.size < 7) {
            return null
        }

        val length = ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
        if (length <= 0 || length > 2048) {
            return null
        }

        val expectedSize = 2 + length + 4
        if (response.size < expectedSize) {
            Logger.w("EcuProtocol", "Legacy $label frame incomplete: ${response.size}/$expectedSize bytes")
            return null
        }

        val payload = response.copyOfRange(2, 2 + length)
        val crcBytes = response.copyOfRange(2 + length, 2 + length + 4)
        val receivedCrc = readU32BE(crcBytes, 0)
        val calculatedCrc = calculateCRC32(payload)

        if (receivedCrc != 0L && receivedCrc != calculatedCrc) {
            Logger.w(
                "EcuProtocol",
                "Legacy $label frame CRC mismatch (received=0x${receivedCrc.toString(16)}, calculated=0x${calculatedCrc.toString(16)})"
            )
        }

        if (payload.size == 1 && isKnownErrorResponseCode(payload[0])) {
            legacyHandshakeUnsupported = true
            Logger.w(
                "EcuProtocol",
                "Legacy $label frame carries modern error code 0x${(payload[0].toInt() and 0xFF).toString(16)}; " +
                    "not a firmware signature, marking legacy handshake unsupported"
            )
            return ""
        }

        val payloadText = if (payload[0] == SERIAL_RC_OK) {
            payload.copyOfRange(1, payload.size)
        } else {
            payload
        }

        val zeroIndex = payloadText.indexOf(0)
        val lengthText = if (zeroIndex >= 0) zeroIndex else payloadText.size
        return payloadText.decodeToString(0, lengthText).trim()
    }

    private fun queryStringCandidates(commands: List<Byte>, label: String): String {
        val legacyFirst = connection.prefersLegacyProtocol()

        commands.forEach { cmd ->
            if (legacyFirst) {
                val legacyValue = runCatching { queryLegacyString(cmd, label) }
                    .onFailure { Logger.w("EcuProtocol", "Legacy $label cmd=${cmd.toInt().toChar()} failed: ${it.message}") }
                    .getOrNull()
                if (!legacyValue.isNullOrBlank() && !legacyValue.equals("Unknown", ignoreCase = true)) {
                    return legacyValue
                }

                val modernValue = runCatching { queryModernString(cmd) }
                    .onFailure {
                        Logger.w("EcuProtocol", "Modern $label cmd=${cmd.toInt().toChar()} failed: ${it.message}")
                        delayAfterLegacyAsciiModernResponse()
                    }
                    .getOrNull()
                if (!modernValue.isNullOrBlank()) {
                    return modernValue
                }
            } else {
                val modernValue = runCatching { queryModernString(cmd) }
                    .onFailure {
                        Logger.w("EcuProtocol", "Modern $label cmd=${cmd.toInt().toChar()} failed: ${it.message}")
                        delayAfterLegacyAsciiModernResponse()
                    }
                    .getOrNull()
                if (!modernValue.isNullOrBlank()) {
                    return modernValue
                }

                val legacyValue = runCatching { queryLegacyString(cmd, label) }
                    .onFailure { Logger.w("EcuProtocol", "Legacy $label cmd=${cmd.toInt().toChar()} failed: ${it.message}") }
                    .getOrNull()
                if (!legacyValue.isNullOrBlank() && !legacyValue.equals("Unknown", ignoreCase = true)) {
                    return legacyValue
                }
            }
        }

        return "Unknown"
    }

    private fun queryModernString(cmd: Byte): String? {
        if (!canAttemptModernFallback()) return null

        clearInputBufferBeforeAsciiQuery()
        var response = sendModernCommand(cmd, byteArrayOf())
        if (response.size == 1 && isKnownErrorResponseCode(response[0])) {
            // Possible stale error frame queued from an earlier legacy attempt; drain and retry once.
            Logger.w(
                "EcuProtocol",
                "Modern string query cmd=${cmd.toInt().toChar()} got stale error frame 0x${(response[0].toInt() and 0xFF).toString(16)}, retrying after drain"
            )
            clearInputBufferBeforeAsciiQuery()
            response = sendModernCommand(cmd, byteArrayOf())
        }
        if (response.isEmpty() || response[0] != SERIAL_RC_OK || response.size <= 1) {
            return null
        }

        val payload = response.copyOfRange(1, response.size)
        val directText = extractAsciiPrefix(payload)
        val printableText = extractPrintableAsciiText(payload)
        val knownFirmwareText = extractKnownFirmwareText(printableText)

        return when {
            !knownFirmwareText.isNullOrBlank() -> knownFirmwareText
            isMeaningfulLegacyText(directText) -> directText
            isMeaningfulLegacyText(printableText) -> printableText
            else -> directText.ifBlank { printableText }
        }.takeIf { it.isNotBlank() }
    }

    private fun queryFirmwareInfoCandidates(commands: List<Byte>, label: String): String {
        val legacyFirst = connection.prefersLegacyProtocol()

        commands.forEach { cmd ->
            if (legacyFirst) {
                val legacyValue = runCatching { queryLegacyFirmwareCandidate(cmd, label) }
                    .onFailure { Logger.w("EcuProtocol", "Legacy $label cmd=${cmd.toInt().toChar()} failed: ${it.message}") }
                    .getOrNull()
                if (!legacyValue.isNullOrBlank() && !legacyValue.equals("Unknown", ignoreCase = true)) {
                    return legacyValue
                }

                val modernValue = runCatching { queryFirmwareModernCandidate(cmd) }
                    .onFailure { Logger.w("EcuProtocol", "Modern $label cmd=${cmd.toInt().toChar()} failed: ${it.message}") }
                    .getOrNull()
                if (!modernValue.isNullOrBlank()) {
                    return modernValue
                }
            } else {
                var modernFailure: String? = null
                val modernValue = runCatching { queryFirmwareModernCandidate(cmd) }
                    .recoverCatching { error ->
                        modernFailure = classifyModernHandshakeFailure(error)
                        if (error is LegacyAsciiModernResponseException) {
                            sessionLegacyPreferred = true
                            Logger.w(
                                "EcuProtocol",
                                "Modern $label cmd=${cmd.toInt().toChar()} received legacy ASCII, retrying legacy"
                            )
                            delayAfterLegacyAsciiModernResponse()
                            return@recoverCatching queryLegacyFirmwareCandidate(cmd, label)
                        }
                        delayAfterLegacyAsciiModernResponse()
                        throw error
                    }
                    .onFailure {
                        if (modernFailure == null) modernFailure = classifyModernHandshakeFailure(it)
                        Logger.w("EcuProtocol", "Modern $label cmd=${cmd.toInt().toChar()} failed: ${it.message}")
                        delayAfterLegacyAsciiModernResponse()
                    }
                    .getOrNull()
                if (!modernValue.isNullOrBlank()) {
                    // recoverCatching devolve a resposta legacy quando o frame foi respondido em ASCII.
                    modernFailure?.let { handshakeFallbackReason = it }
                    return modernValue
                }

                val legacyValue = runCatching { queryLegacyFirmwareCandidate(cmd, label) }
                    .onFailure { Logger.w("EcuProtocol", "Legacy $label cmd=${cmd.toInt().toChar()} failed: ${it.message}") }
                    .getOrNull()
                if (!legacyValue.isNullOrBlank() && !legacyValue.equals("Unknown", ignoreCase = true)) {
                    // Só conta como fallback se o legacy respondeu depois de o envelope falhar.
                    modernFailure?.let { handshakeFallbackReason = it }
                    return legacyValue
                }
            }
        }

        return "Unknown"
    }

    private fun queryFirmwareModernCandidate(cmd: Byte): String? {
        if (!canAttemptModernFallback()) return null

        clearInputBufferBeforeAsciiQuery()
        val response = sendModernCommand(cmd, byteArrayOf())
        if (response.isEmpty() || response[0] != SERIAL_RC_OK || response.size <= 1) {
            return null
        }

        val payload = response.copyOfRange(1, response.size)
        val directText = extractAsciiPrefix(payload)
        val printableText = extractPrintableAsciiText(payload)
        val knownFirmwareText = extractKnownFirmwareText(printableText)

        val candidate = when {
            !knownFirmwareText.isNullOrBlank() -> knownFirmwareText
            FirmwareHandshakeDomain.normalizeSignature(directText) != null -> FirmwareHandshakeDomain.normalizeSignature(directText)
            FirmwareHandshakeDomain.normalizeSignature(printableText) != null -> FirmwareHandshakeDomain.normalizeSignature(printableText)
            else -> null
        }

        return candidate?.takeIf { it.isNotBlank() }
    }

    private fun delayAfterLegacyAsciiModernResponse() {
        connection.clearInputBuffer()
        io.ecucore.shared.sleepMillis(30)
        connection.clearInputBuffer()
    }

    private fun clearInputBufferBeforeAsciiQuery() {
        runCatching { connection.clearInputBuffer() }
    }

    private fun queryLegacyString(cmd: Byte, label: String): String? {
        if (legacyHandshakeUnsupported) {
            Logger.w("EcuProtocol", "Skipping legacy $label query, firmware already proved modern-only")
            return null
        }
        clearInputBufferBeforeAsciiQuery()
        val response = coalesceLegacyAsciiReply(sendLegacyCommand(cmd))
        if (response.isEmpty()) {
            Logger.w("EcuProtocol", "Legacy $label returned empty response")
            traceLegacyHandshake(
                cmd = cmd,
                label = label,
                response = response,
                parsed = null,
            )
            return null
        }

        val parsed = parseLegacyStringResponse(response, label).takeIf { it.isNotBlank() }
        traceLegacyHandshake(
            cmd = cmd,
            label = label,
            response = response,
            parsed = parsed,
        )
        return parsed
    }

    private fun queryLegacyFirmwareCandidate(cmd: Byte, label: String): String? {
        if (legacyHandshakeUnsupported) {
            Logger.w("EcuProtocol", "Skipping legacy $label candidate, firmware already proved modern-only")
            return null
        }
        clearInputBufferBeforeAsciiQuery()
        val response = coalesceLegacyAsciiReply(sendLegacyCommand(cmd))
        if (response.isEmpty()) {
            Logger.w("EcuProtocol", "Legacy $label returned empty response")
            traceLegacyHandshake(
                cmd = cmd,
                label = label,
                response = response,
                parsed = null,
            )
            return null
        }

        val parsed = parseLegacyStringResponse(response, label)
        val normalized = FirmwareHandshakeDomain.normalizeSignature(parsed)
        val knownFirmware = extractKnownFirmwareText(parsed)
        val candidate = normalized ?: knownFirmware?.let(FirmwareHandshakeDomain::normalizeSignature)

        traceLegacyHandshake(
            cmd = cmd,
            label = label,
            response = response,
            parsed = candidate,
        )
        return candidate
    }

    private fun traceLegacyHandshake(
        cmd: Byte,
        label: String,
        response: ByteArray,
        parsed: String?,
    ) {
        val transport = inferTraceTransport()
        val rawHex = response.joinToString(" ") { it.toHex02() }.ifBlank { "<empty>" }
        val sanitized = parsed?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        ConnectionTrace.info(
            transport,
            "legacy_handshake cmd=${cmd.toInt().toChar()} label=$label len=${response.size} raw=$rawHex parsed=${if (sanitized.isBlank()) "<blank>" else sanitized.take(120)}"
        )
    }

    private fun inferTraceTransport(): String {
        val info = connection.getConnectionInfo().lowercase()
        return when {
            info.startsWith("bluetooth:") -> "bluetooth"
            info.startsWith("tcp:") -> "tcp"
            info.startsWith("usb") -> "usb"
            else -> "protocol"
        }
    }

    private fun extractAsciiPrefix(response: ByteArray): String {
        val zeroIndex = response.indexOf(0)
        val length = if (zeroIndex >= 0) zeroIndex else response.size
        return response.decodeToString(0, length).trim()
    }

    private fun extractPrintableAsciiText(response: ByteArray): String {
        return response.map { byte ->
            when (val value = byte.toInt() and 0xFF) {
                0x09, 0x0A, 0x0D, 0x00 -> ' '
                in 0x20..0x7E -> value.toChar()
                else -> ' '
            }
        }.joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun extractKnownFirmwareText(text: String): String? {
        val patterns = listOf(
            Regex("""(?i)\b[a-z]*duino\s*[_-]?\s*20\d{4}(?:[._-]?[a-z0-9]+)?"""),
            Regex("""(?i)\b[a-z]*duino\s*[_-]?\s*20\d{2}\.\d{2}(?:[._-]?[a-z0-9]+)?"""),
            Regex("""(?i)\bMS2Extra\s+MegaSpeed\b"""),
            Regex("""(?i)\bMS2Extra\s+comms[0-9a-z]+\b"""),
            Regex("""(?i)\bMS\/Extra\s+format\s+hr_10\b(?:\s+\*+)?"""),
            Regex("""(?i)\bMS\/Extra\s+format\s+hr_11d\b(?:\s+\*+)?"""),
            Regex("""(?i)\bMS3\s+Format\s+[0-9]{4}\.[0-9]{2}[a-z]?\b"""),
            Regex("""(?i)\brusEFI\s+[A-Za-z0-9._-]+\b(?:\.[A-Za-z0-9._-]+)*"""),
        )

        return patterns.firstNotNullOfOrNull { pattern ->
            pattern.find(text)?.value?.trim()
        }
    }

    private fun isMeaningfulLegacyText(text: String): Boolean {
        return text.length >= 4 && text.any(Char::isLetterOrDigit)
    }

    private fun fallbackProtocolCapability(): SerialCapability {
        Logger.w(
            "EcuProtocol",
            "Skipping protocol-version fallback probe; using default serial capability for legacy-compatible connection"
        )
        return SerialCapability(
            protocolVersion = 1,
            blockingFactor = 256,
            tableBlockingFactor = 256,
        )
    }

    /**
     * Envia comando modern (CRC32-based)
     */
    // Mantém atomicidade send+receive também no caminho modern.
    @JvmSynchronized
    internal fun sendModernCommand(
        cmd: Byte,
        extraPayload: ByteArray,
        maxResponseSize: Int = 2048,
        ignoreSessionLegacyPreferred: Boolean = false,
        allowConfigReadFallback: Boolean = false,
        bypassTransportGate: Boolean = false,
        strictCrc: Boolean = false,
    ): ByteArray {
        val modernAllowed = if (bypassTransportGate) {
            !FORCE_LEGACY_PROTOCOL
        } else if (allowConfigReadFallback) {
            canAttemptModernConfigRead(ignoreSessionLegacyPreferred)
        } else {
            canAttemptModernFallback(ignoreSessionLegacyPreferred)
        }
        if (!modernAllowed) {
            throw Exception("Modern protocol disabled for this connection")
        }
        if (!connection.isConnected()) {
            throw Exception("Not connected")
        }

        val payload = byteArrayOf(cmd) + extraPayload
        val crc = calculateCRC32(payload)

        // Length (2 bytes, big-endian)
        val lengthBytes = writeU16BE(payload.size)

        // CRC32 (4 bytes, big-endian)
        val crcBytes = writeU32BE(crc)

        // Send: length + payload + crc
        val packet = lengthBytes + payload + crcBytes
        connection.send(packet)

        val response = try {
            readModernResponse(cmd, maxResponseSize, strictCrc)
        } catch (e: ModernCrcMismatchException) {
            // O frame chegou inteiro: o firmware processou o comando (e travou legacy) mesmo que
            // os bytes tenham corrompido no caminho de volta.
            noteModernCommandProcessed(e.payload)
            throw e
        }
        return response.also(::noteModernCommandProcessed)
    }

    /**
     * Resposta em envelope = o firmware processou o frame (CRC ok) e travou legacy - exceto
     * SERIAL_RC_CRC_ERR (frame rejeitado) e SERIAL_RC_TIMEOUT (frame incompleto), que o
     * serialReceive devolve sem chegar no processSerialCommand/BIT_CLEAR.
     */
    private fun noteModernCommandProcessed(response: ByteArray) {
        val rejected = response.size == 1 &&
            (response[0] == SERIAL_RC_CRC_ERR || response[0] == SERIAL_RC_TIMEOUT)
        if (response.isNotEmpty() && !rejected && !legacyCommsLockedOut) {
            legacyCommsLockedOut = true
            Logger.d("EcuProtocol", "Firmware processou comando em envelope: legacy travado até power cycle")
        }
    }

    /**
     * Lê resposta modern (length + payload + crc32)
     */
    private fun readModernResponse(cmd: Byte, maxResponseSize: Int = 2048, strictCrc: Boolean = false): ByteArray {
        // Read length (2 bytes, big-endian)
        val lengthBytes = try {
            readExactly(2, "modern length cmd=0x${cmd.toInt().and(0xFF).toString(16)}")
        } catch (e: Exception) {
            throw ModernResponseReadException("length", cmd, 2, e)
        }
        if (VERBOSE_MODERN_FRAME_LOGS) {
            Logger.d("EcuProtocol", "Length bytes: ${lengthBytes.joinToString(" ") { "0x${it.toHex02()}" }}")
        }

        val length = readU16BE(lengthBytes, 0)

        if (VERBOSE_MODERN_FRAME_LOGS) {
            Logger.d("EcuProtocol", "Payload length: $length bytes")
        }

        if (length > maxResponseSize) {
            if (looksLikeLegacyAscii(lengthBytes)) {
                connection.clearInputBuffer()
                throw LegacyAsciiModernResponseException(lengthBytes)
            }
            connection.clearInputBuffer()
            throw Exception("Response too large: $length bytes")
        }

        // Read payload
        val payload = try {
            readExactly(length, "modern payload cmd=0x${cmd.toInt().and(0xFF).toString(16)}")
        } catch (e: Exception) {
            throw ModernResponseReadException("payload", cmd, length, e)
        }
        if (VERBOSE_MODERN_FRAME_LOGS) {
            Logger.d("EcuProtocol", "Payload bytes: ${payload.joinToString(" ") { "0x${it.toHex02()}" }}")
        }

        // Read CRC32 (4 bytes, big-endian)
        val crcBytes = try {
            readExactly(4, "modern crc cmd=0x${cmd.toInt().and(0xFF).toString(16)}")
        } catch (e: Exception) {
            throw ModernResponseReadException("crc", cmd, 4, e)
        }
        if (VERBOSE_MODERN_FRAME_LOGS) {
            Logger.d("EcuProtocol", "CRC bytes: ${crcBytes.joinToString(" ") { "0x${it.toHex02()}" }}")
        }

        val receivedCrc = readU32BE(crcBytes, 0)

        val calculatedCrc = calculateCRC32(payload)

        if (VERBOSE_MODERN_FRAME_LOGS) {
            Logger.d("EcuProtocol", "CRC received: 0x${receivedCrc.toString(16)}, calculated: 0x${calculatedCrc.toString(16)}")
        }

        // ⚠️ IMPORTANTE: Ignorar validação se CRC = 0 (Speeduino não envia CRC em alguns comandos)
        if (receivedCrc != 0L && receivedCrc != calculatedCrc) {
            if (strictCrc) {
                // Leitura de config: um byte trocado no caminho vira uma célula absurda na tabela
                // (e vai pro cache persistente de páginas). Descarta e deixa o chamador repetir.
                connection.clearInputBuffer()
                throw ModernCrcMismatchException(cmd, receivedCrc, calculatedCrc, payload)
            }
            Logger.w("EcuProtocol", "CRC mismatch, mas continuando (received=0x${receivedCrc.toString(16)}, calculated=0x${calculatedCrc.toString(16)})")
            // throw Exception("CRC error: received=0x${receivedCrc.toString(16)}, calculated=0x${calculatedCrc.toString(16)}")
        }

        return payload
    }

    private fun readExactly(size: Int, context: String, totalTimeoutMs: Int = 5000): ByteArray {
        if (size <= 0) {
            return ByteArray(0)
        }

        val data = ByteArray(size)
        var copied = 0
        val deadline = MonotonicClock.nowMillis() + totalTimeoutMs.toLong()

        while (copied < size) {
            val remaining = size - copied
            val remainingMs = (deadline - MonotonicClock.nowMillis()).coerceAtLeast(1L)
            val chunk = connection.readAvailable(
                maxBytes = remaining,
                timeoutMs = minOf(remainingMs.toInt(), STREAM_READ_SLICE_MS),
            )
            if (chunk.isNotEmpty()) {
                val bytesToCopy = minOf(chunk.size, remaining)
                chunk.copyInto(data, copied, 0, bytesToCopy)
                copied += bytesToCopy
                continue
            }
            if (MonotonicClock.nowMillis() >= deadline) {
                throw Exception("Timeout: expected $size bytes, received $copied ($context)")
            }
        }

        return data
    }

    private fun readLegacyPageData(
        pageLabel: String,
        totalTimeoutMs: Int = 5000,
        idleTimeoutMs: Int = 150,
        idlePollLimit: Int = 3,
    ): ByteArray {
        val chunks = mutableListOf<ByteArray>()
        var sawData = false
        var idlePolls = 0
        val deadline = MonotonicClock.nowMillis() + totalTimeoutMs.toLong()

        while (MonotonicClock.nowMillis() < deadline) {
            val remainingMs = (deadline - MonotonicClock.nowMillis()).coerceAtLeast(1L)
            val pollTimeoutMs = if (sawData) {
                minOf(idleTimeoutMs, remainingMs.toInt())
            } else {
                minOf(maxOf(idleTimeoutMs, 500), remainingMs.toInt())
            }
            val chunk = connection.readAvailable(
                maxBytes = 1024,
                timeoutMs = pollTimeoutMs,
            )
            if (chunk.isNotEmpty()) {
                chunks += chunk
                sawData = true
                idlePolls = 0
                continue
            }

            if (!sawData) {
                continue
            }

            idlePolls++
            if (idlePolls >= idlePollLimit) {
                break
            }
        }

        val pageData = concatChunks(chunks)
        if (pageData.isEmpty()) {
            throw Exception("Timeout: no data received for legacy page $pageLabel")
        }
        return pageData
    }

    private fun looksLikeLegacyAscii(bytes: ByteArray): Boolean {
        return bytes.isNotEmpty() && bytes.all { byte ->
            (byte.toInt() and 0xFF) in 0x20..0x7E
        }
    }

    class IncompleteResponseException(
        private val stage: String,
        private val expected: Int,
        private val received: Int,
        private val cmd: Byte
    ) : Exception(
        "Incomplete modern response ($stage) for cmd=0x${cmd.toInt().and(0xFF).toString(16)}: expected $expected bytes, received $received"
    )

    class ModernCrcMismatchException(
        cmd: Byte,
        receivedCrc: Long,
        calculatedCrc: Long,
        val payload: ByteArray,
    ) : Exception(
        "Modern response CRC mismatch for cmd=0x${cmd.toInt().and(0xFF).toString(16)}: " +
            "received=0x${receivedCrc.toString(16)}, calculated=0x${calculatedCrc.toString(16)}"
    )

    /**
     * A ECU recusou um 'M'/'w' com um código de retorno != OK. [isFrameRejected] = o frame nem
     * chegou a ser processado (0x82 CRC_ERR ou 0x80 TIMEOUT): bytes perdidos/corrompidos no link.
     * Nesse caso o resto do frame pode continuar chegando na ECU depois do flush dela, então quem
     * retentar precisa esperar a ECU descartar esse lixo antes de mandar o próximo comando.
     */
    class PageWriteRejectedException(
        val pageId: Int,
        val responseCode: Int,
        message: String,
    ) : Exception(message) {
        val isFrameRejected: Boolean
            get() = responseCode == (SERIAL_RC_CRC_ERR.toInt() and 0xFF) ||
                responseCode == (SERIAL_RC_TIMEOUT.toInt() and 0xFF)
    }

    class ModernResponseReadException(
        val stage: String,
        private val cmd: Byte,
        private val expected: Int,
        cause: Exception
    ) : Exception(
        "Modern response read failed ($stage) for cmd=0x${cmd.toInt().and(0xFF).toString(16)}: expected $expected bytes; ${cause.message ?: "unknown"}",
        cause
    )

    /**
     * Grava dados em uma página (comando 'M' - MODERN PROTOCOL)
     *
     * ⚠️ BREAKING CHANGE: Speeduino 202501+ EXIGE Modern Protocol (com CRC wrapper)!
     *
     * Formato: M + pageId(2 bytes) + offset(2 LSB) + length(2 LSB) + [dados]
     * Enviado via Modern Protocol: length + payload + CRC32
     *
     * @param pageNum Número da página (1-15)
     * @param offset Offset inicial
     * @param data Dados a gravar
     */
    suspend fun writePage(pageNum: Byte, offset: Int, data: ByteArray) {
        val useLegacyWrite = !isModernEnabled() &&
            !(legacyPageReadUnsupported && connection.supportsModernProtocolFallback())
        if (useLegacyWrite) {
            writePageLegacy(pageNum, offset, data)
            return
        }

        val ecuFamily = sessionEcuFamily
        val useTableEnvelope = ecuFamily == EcuFamily.MS2 || ecuFamily == EcuFamily.MEGASPEED || ecuFamily == EcuFamily.MS3
        if (!useTableEnvelope && data.size > MAX_PAGE_WRITE_BLOCK) {
            var done = 0
            while (done < data.size) {
                val n = minOf(MAX_PAGE_WRITE_BLOCK, data.size - done)
                writePage(pageNum, offset + done, data.copyOfRange(done, done + n))
                done += n
            }
            return
        }

        // Criar payload (M + pageId(2 bytes) + offset + length + data)
        val extraPayload = ByteArray(6 + data.size)
        extraPayload[0] = 0x00 // Page identifier high byte (always 0)
        extraPayload[1] = pageNum

        // Offset (2 bytes, little-endian)
        extraPayload[2] = (offset and 0xFF).toByte()           // LSB first
        extraPayload[3] = ((offset shr 8) and 0xFF).toByte()   // MSB second

        // Length (2 bytes, little-endian)
        val length = data.size
        extraPayload[4] = (length and 0xFF).toByte()           // LSB first
        extraPayload[5] = ((length shr 8) and 0xFF).toByte()   // MSB second

        // Data bytes
        data.copyInto(extraPayload, 6)

        Logger.d(
            "EcuProtocol",
            "writePage (${if (useTableEnvelope) "TABLE" else "MODERN"}): pageNum=${formatPageId(pageNum)}, offset=$offset, length=$length, family=${ecuFamily?.name ?: "unknown"}"
        )
        Logger.d("EcuProtocol", "Payload bytes: ${extraPayload.take(10).joinToString(" ") { "0x${it.toHex02()}" }}... (${extraPayload.size} total)")

        // Enviar via Modern Protocol (com CRC wrapper)
        val response = if (useTableEnvelope) {
            sendModernCommand('w'.code.toByte(), extraPayload)
        } else {
            sendModernCommand('M'.code.toByte(), extraPayload)
        }

        // Verificar resposta (Speeduino 202501+ retorna resposta)
        if (response.isEmpty()) {
            Logger.w("EcuProtocol", "⚠️  Write page não retornou resposta (compatibilidade legacy)")
        } else if (response[0] != SERIAL_RC_OK) {
            val responseCode = response[0].toInt() and 0xFF
            val errorMsg = when (response[0]) {
                SERIAL_RC_RANGE_ERR -> "RANGE_ERR (0x84): value out of range or bins not in ascending order. Check RPM/Load bins!"
                SERIAL_RC_CRC_ERR -> "CRC_ERR (0x82): CRC error"
                SERIAL_RC_UKWN_ERR -> "UKWN_ERR (0x83): unknown command"
                SERIAL_RC_BUSY_ERR -> "BUSY_ERR (0x85): ECU busy"
                SERIAL_RC_TIMEOUT -> "TIMEOUT (0x80): ECU did not acknowledge the write; treating as missing ACK"
                else -> "response code = 0x${responseCode.toString(16)}"
            }
            if (responseCode == (SERIAL_RC_TIMEOUT.toInt() and 0xFF)) {
                Logger.w(
                    "EcuProtocol",
                    "⚠️  Page ${formatPageId(pageNum)} respondeu 0x80; seguindo como escrita sem ACK explícito: $errorMsg"
                )
            } else {
                throw PageWriteRejectedException(
                    pageId = pageNum.toInt() and 0xFF,
                    responseCode = responseCode,
                    message = "Page ${formatPageId(pageNum)} write failed: $errorMsg",
                )
            }
        } else {
            val responseCode = response[0].toInt() and 0xFF
            Logger.d("EcuProtocol", "✅ Page ${formatPageId(pageNum)} gravada com resposta (code: 0x${responseCode.toString(16)})")
        }
    }

    /**
     * Grava uma tabela/newserial page via protocolo MS3 ('w').
     */
    suspend fun writeTable(tableId: Byte, offset: Int, data: ByteArray) {
        writeTable(tableId.toInt() and 0xFF, offset, data, EcuFamily.MS3)
    }

    suspend fun writeTable(tableId: Int, offset: Int, data: ByteArray, family: EcuFamily) {
        val bypassTransportGate = isMsNewserialFamily(family)
        if (!bypassTransportGate) {
            requireModernCommandSupport("table write", ignoreSessionLegacyPreferred = family == EcuFamily.RUSEFI)
        }

        val response = if (family == EcuFamily.RUSEFI) {
            val payload = ByteArray(6 + data.size)
            payload[0] = (tableId and 0xFF).toByte()
            payload[1] = ((tableId shr 8) and 0xFF).toByte()
            payload[2] = (offset and 0xFF).toByte()
            payload[3] = ((offset shr 8) and 0xFF).toByte()
            payload[4] = (data.size and 0xFF).toByte()
            payload[5] = ((data.size shr 8) and 0xFF).toByte()
            data.copyInto(payload, 6)
            sendModernCommand('C'.code.toByte(), payload, ignoreSessionLegacyPreferred = true)
        } else {
            val payload = ByteArray(6 + data.size)
            payload[0] = 0x00
            payload[1] = (tableId and 0xFF).toByte()
            payload[2] = ((offset shr 8) and 0xFF).toByte()
            payload[3] = (offset and 0xFF).toByte()
            payload[4] = ((data.size shr 8) and 0xFF).toByte()
            payload[5] = (data.size and 0xFF).toByte()
            data.copyInto(payload, 6)
            sendModernCommand('w'.code.toByte(), payload, bypassTransportGate = bypassTransportGate)
        }

        if (response.isEmpty() || response[0] != SERIAL_RC_OK) {
            val responseCode = response.getOrNull(0)?.toInt()?.and(0xFF)
            if (responseCode == (SERIAL_RC_TIMEOUT.toInt() and 0xFF)) {
                Logger.w(
                    "EcuProtocol",
                    "⚠️  Tabela ${formatPageId(tableId)} respondeu 0x80; seguindo como escrita sem ACK explícito."
                )
            } else {
                throw Exception(
                    "Table ${formatPageId(tableId)} write failed: " +
                        (responseCode?.let { "response code=0x${it.toString(16)}" } ?: "no response")
                )
            }
        }
    }

    /**
     * Executa burn de uma tabela MS3/newserial ('b').
     */
    suspend fun burnTable(tableId: Byte) {
        burnTable(tableId.toInt() and 0xFF, EcuFamily.MS3)
    }

    suspend fun burnTable(tableId: Int, family: EcuFamily) {
        val bypassTransportGate = isMsNewserialFamily(family)
        if (!bypassTransportGate) {
            requireModernCommandSupport("table burn", ignoreSessionLegacyPreferred = family == EcuFamily.RUSEFI)
        }

        val response = if (family == EcuFamily.RUSEFI) {
            val payload = byteArrayOf(
                (tableId and 0xFF).toByte(),
                ((tableId shr 8) and 0xFF).toByte(),
            )
            sendModernCommand('B'.code.toByte(), payload, ignoreSessionLegacyPreferred = true)
        } else {
            val payload = byteArrayOf(0x00, (tableId and 0xFF).toByte())
            sendModernCommand('b'.code.toByte(), payload, bypassTransportGate = bypassTransportGate)
        }
        if (response.isEmpty()) {
            throw Exception("Table ${formatPageId(tableId)} burn: no response")
        }

        val responseCode = response[0].toInt() and 0xFF
        if (responseCode != (SERIAL_RC_OK.toInt() and 0xFF) &&
            responseCode != (SERIAL_RC_BURN_OK.toInt() and 0xFF) &&
            responseCode != 0x80) {
            throw Exception(
                "Table ${formatPageId(tableId)} burn failed: code=0x${responseCode.toString(16)}"
            )
        }
    }

    /**
     * Queima páginas Speeduino individualmente com 'b' + número da página. O comando 'B' sem
     * payload é rejeitado pelo firmware atual (RANGE_ERR 0x84), então o caminho moderno não o usa.
     * No transporte legacy cai no [burnConfig] original.
     */
    suspend fun burnSpeeduinoPages(pageIds: List<Int>) {
        val useLegacyBurn = !isModernEnabled() &&
            !(legacyPageReadUnsupported && connection.supportsModernProtocolFallback())
        if (useLegacyBurn) {
            burnConfig()
            return
        }
        pageIds.distinct().forEach { burnTable(it, EcuFamily.SPEEDUINO) }
    }

    /**
     * Grava (burn) configurações na EEPROM (comando 'B')
     */
    suspend fun burnConfig() {
        val useLegacyBurn = !isModernEnabled() &&
            !(legacyPageReadUnsupported && connection.supportsModernProtocolFallback())
        if (useLegacyBurn) {
            val pageToBurn = lastLegacyWrittenPage
                ?: throw Exception("Legacy burn requires the previously written page")
            sendLegacyCommand(
                'B'.code.toByte(),
                expectResponse = false
            )
            Logger.d("EcuProtocol", "Legacy burn solicitado para page $pageToBurn")
            return
        }

        val response = sendModernCommand('B'.code.toByte(), byteArrayOf())

        // Speeduino pode retornar diferentes códigos de sucesso:
        // - 0x00 (OK) em versões antigas
        // - 0x04 (BURN_OK) em versões recentes
        // - 0x80 (undocumented) em algumas implementações
        if (response.isEmpty()) {
            throw Exception("Burn: no response received")
        }

        val responseCode = response[0].toInt() and 0xFF
        Logger.d("EcuProtocol", "Burn response code: 0x${responseCode.toString(16)}")

        // Aceitar 0x00, 0x04 ou 0x80 como sucesso
        if (responseCode != (SERIAL_RC_OK.toInt() and 0xFF) &&
            responseCode != (SERIAL_RC_BURN_OK.toInt() and 0xFF) &&
            responseCode != 0x80) {
            val errorMsg = when (response[0]) {
                SERIAL_RC_RANGE_ERR -> "RANGE_ERR (0x84): value out of range or bins not in ascending order."
                SERIAL_RC_CRC_ERR -> "CRC_ERR (0x82): CRC error"
                SERIAL_RC_UKWN_ERR -> "UKWN_ERR (0x83): unknown command"
                SERIAL_RC_BUSY_ERR -> "BUSY_ERR (0x85): ECU busy"
                SERIAL_RC_TIMEOUT -> "TIMEOUT (0x80): ECU did not respond"
                else -> "response code = 0x${responseCode.toString(16)}"
            }
            throw Exception("Burn failed: $errorMsg")
        }

        Logger.d("EcuProtocol", "✅ Burn executado com sucesso (code: 0x${responseCode.toString(16)})")
    }

    private fun writePageLegacy(pageNum: Byte, offset: Int, data: ByteArray) {
        val isMs1 = sessionSchemaId == MSEXTRA_HR10_SCHEMA_ID
        val pageSelector = if (isMs1) ms1PageSelector(pageNum) else legacyPageChar(pageNum)
        sendLegacyCommand(CMD_PAGE_SET.code.toByte(), payload = byteArrayOf(pageSelector), expectResponse = false)

        val useExtendedOffset = !isMs1 && (offset + data.size) > 0xFF
        for (i in data.indices) {
            val valueOffset = offset + i
            val payload = if (useExtendedOffset) {
                byteArrayOf(
                    (valueOffset and 0xFF).toByte(),
                    ((valueOffset shr 8) and 0xFF).toByte(),
                    data[i]
                )
            } else {
                byteArrayOf(
                    (valueOffset and 0xFF).toByte(),
                    data[i]
                )
            }
            sendLegacyCommand(CMD_PAGE_WRITE_LEGACY.code.toByte(), payload = payload, expectResponse = false)
        }

        lastLegacyWrittenPage = pageNum
        Logger.d("EcuProtocol", "writePage (LEGACY): pageNum=${formatPageId(pageNum)}, offset=$offset, length=${data.size}")
    }

    private fun legacyPageChar(pageNum: Byte): Byte {
        val value = pageNum.toInt() and 0xFF
        return when {
            value in 0..9 -> ('0'.code + value).toByte()
            value in 10..15 -> ('A'.code + (value - 10)).toByte()
            else -> '0'.code.toByte()
        }
    }

    /**
     * MSnS-Extra hr_10/MS1 real firmware's 'P' selector is the raw page index minus one
     * (msns-extra.asm TXMODE_C: "sta page; add #$E0" builds the table address straight off the
     * incoming byte, no permutation) - our page IDs are the 1-indexed logical page number.
     */
    private fun ms1PageSelector(pageNum: Byte): Byte {
        return ((pageNum.toInt() and 0xFF) - 1).toByte()
    }

    /**
     * MSnS-Extra hr_10/MS1 real firmware has no offset/length 'p' read command - 'P' selects the
     * page and 'V' always returns the whole page. Callers slice the requested [offset, length)
     * window out of the full page afterwards.
     */
    private fun readPageMs1Legacy(pageNum: Byte, pageLabel: String): ByteArray {
        sendLegacyCommand(CMD_PAGE_SET.code.toByte(), payload = byteArrayOf(ms1PageSelector(pageNum)), expectResponse = false)
        sendLegacyCommand('V'.code.toByte(), expectResponse = false)
        return readLegacyPageData(pageLabel)
    }

    /**
     * Calcula CRC32 checksum
     */
    private fun calculateCRC32(data: ByteArray): Long = Crc32Table.compute(data)

    private fun readU16BE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readU32BE(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun writeU16BE(value: Int): ByteArray = byteArrayOf(
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun writeU32BE(value: Long): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun concatChunks(chunks: List<ByteArray>): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var pos = 0
        for (c in chunks) {
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }

    class LegacyAsciiModernResponseException(
        private val prefix: ByteArray,
    ) : Exception("Modern response was legacy ASCII: ${prefix.toAsciiPreview()}") {
        companion object {
            private fun ByteArray.toAsciiPreview(): String {
                return map { byte ->
                    val value = byte.toInt() and 0xFF
                    if (value in 0x20..0x7E) value.toChar() else '.'
                }.joinToString("")
            }
        }
    }
}
