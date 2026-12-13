package io.ecucore

import kotlin.concurrent.Volatile

import io.ecucore.model.MegaSpeedWritableField
import io.ecucore.model.IniCurveCodec
import io.ecucore.model.IniWritableCurve
import io.ecucore.model.Ms2WritableFields
import io.ecucore.model.Ms3GenericSensors
import io.ecucore.model.Ms3GenericSensorConfig
import io.ecucore.model.Ms3GenericSensorsSnapshot
import io.ecucore.definition.IniDefinition
import io.ecucore.definition.SpeeduinoLayoutExpectations
import io.ecucore.definition.IniLayoutCheck
import io.ecucore.definition.FieldExpectation
import io.ecucore.definition.IniFieldKind
import io.ecucore.ecu.FirmwareConsensus
import io.ecucore.ecu.FirmwareHandshakeDomain
import io.ecucore.ecu.FirmwareInfo
import io.ecucore.shared.Crc32Table
import io.ecucore.shared.Logger
import io.ecucore.cache.EcuConfigPageCache
import io.ecucore.cache.NoopEcuConfigPageCache
import io.ecucore.connection.ConnectionTrace
import io.ecucore.connection.IEcuConnection
import io.ecucore.model.FirmwareEra
import io.ecucore.model.EcuAntiTheft
import io.ecucore.model.MegaSpeedAntiTheft
import io.ecucore.model.SpeeduinoAntiTheft
import io.ecucore.model.BatteryCorrectionLayout
import io.ecucore.model.EngineConstants
import io.ecucore.model.Algorithm
import io.ecucore.model.EcuCapabilities
import io.ecucore.model.EcuDefinition
import io.ecucore.model.EcuDefinitionRegistry
import io.ecucore.model.EcuFamily
import io.ecucore.model.EcuConfigReadMode
import io.ecucore.model.OutputField
import io.ecucore.model.EcuOutputChannels
import io.ecucore.model.MsTemperatureUnits
import io.ecucore.model.EcuTableDefinitions
import io.ecucore.model.EngineProtectionConfig
import io.ecucore.model.EngineProtectionMapper
import io.ecucore.model.ClosedLoopCorrectionConfig
import io.ecucore.model.ClosedLoopCorrectionMapper
import io.ecucore.model.MegaSpeedIniTableDefinitions
import io.ecucore.model.MsExtraIniTableDefinitions
import io.ecucore.model.Ms2TableDefinitions
import io.ecucore.model.PinLayoutDetector
import io.ecucore.model.PinLayoutInfo
import io.ecucore.model.TableDefinitions
import io.ecucore.model.TableMetadata
import io.ecucore.model.TableValidator
import io.ecucore.model.UnsupportedFirmwareException
import io.ecucore.model.ConfigValidator
import io.ecucore.model.SerializedMs2Table
import io.ecucore.model.SerializedMs3Table
import io.ecucore.model.SerializedRusefiTable
import io.ecucore.model.TableChangeAnalyzer
import io.ecucore.model.TableChangeAssessment
import io.ecucore.model.TableChangeKind
import io.ecucore.model.ValidationException
import io.ecucore.model.SecondarySerialConfig
import io.ecucore.model.IgnitionTable
import io.ecucore.model.AfrTable
import io.ecucore.model.DwellTable
import io.ecucore.model.IdleControlLayout
import io.ecucore.model.IdleControlSettings
import io.ecucore.model.Ms3TableDefinitions
import io.ecucore.model.PressureCalibration
import io.ecucore.model.RusefiF407DiscoveryDefinitions
import io.ecucore.model.RusefiIniTableDefinitions
import io.ecucore.model.RusefiTableDefinitions
import io.ecucore.model.RusefiInputOutputConfig
import io.ecucore.model.MegaSpeedIdleConfig
import io.ecucore.model.MegaSpeedProtectionConfig
import io.ecucore.model.MegaSpeedWritableFields
import io.ecucore.model.MegaSpeedSensorsConfig
import io.ecucore.model.MegaSpeedIoConfig
import io.ecucore.model.MegaSpeedLogCapture
import io.ecucore.model.MegaSpeedLogDecoder
import io.ecucore.model.MegaSpeedLiveChannels
import io.ecucore.model.MegaSpeedLoggerKind
import io.ecucore.model.MegaSpeedOutputTest
import io.ecucore.model.MegaSpeedOutputTestGuard
import io.ecucore.model.MegaSpeedIdleTestParams
import io.ecucore.model.MegaSpeedTestCommand
import io.ecucore.model.MegaSpeedTestDecision
import io.ecucore.model.MegaSpeedTestKind
import io.ecucore.model.MegaSpeedTestParams
import io.ecucore.model.MegaSpeedTestStatus
import io.ecucore.model.IniConfigView
import io.ecucore.model.MegaSpeedConfigView
import io.ecucore.model.RusefiInputOutputSnapshot
import io.ecucore.model.RusefiIniUiParsers
import io.ecucore.model.EcuIniDefinitions
import io.ecucore.transport.MapSelectionSupport
import io.ecucore.model.TpsCalibration
import io.ecucore.model.MS2_TPS_TABLE
import io.ecucore.model.MS2_TPS_MIN_OFFSET
import io.ecucore.model.SPEEDUINO_TPS_OWNED_OFFSETS
import io.ecucore.model.SPEEDUINO_PRESSURE_OWNED_OFFSETS
import io.ecucore.model.PageWriteGuard
import io.ecucore.model.MS2_TPS_BYTES
import io.ecucore.model.encodeMs2TpsCalibration
import io.ecucore.model.decodeMs2TpsCalibration
import io.ecucore.model.VeTable
import io.ecucore.model.TriggerSettings
import io.ecucore.model.afrTableLoadType
import io.ecucore.model.fuelTableLoadType
import io.ecucore.model.ignitionTableLoadType
import io.ecucore.protocol.SerialCapability
import io.ecucore.protocol.EcuProtocol
import io.ecucore.tables.TableDomainFacade
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import io.ecucore.shared.MonotonicClock
import io.ecucore.shared.WallClock
import io.ecucore.transport.ConfigPageCacheValidation
import io.ecucore.shared.formatDecimal
import io.ecucore.shared.toHex02

/**
 * Cliente principal para comunicação com Speeduino ECU
 *
 * Fachada de alto nível que combina:
 * - Camada de conexão (TCP, Bluetooth, USB, etc)
 * - Camada de protocolo (comandos Legacy e Modern)
 * - Stream contínuo de dados em tempo real
 *
 * Exemplo de uso:
 * ```
 * val connection = EcuTcpConnection("10.0.2.2", 5555)
 * val client = EcuClient(connection, onDataReceived, onConnectionStateChanged, onError)
 *
 * client.connect()
 * client.startLiveDataStream()
 * ```
 */
class EcuClient(
    private val connection: IEcuConnection,
    private val onDataReceived: (EcuLiveData) -> Unit,
    private val onConnectionStateChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val pageCache: EcuConfigPageCache = NoopEcuConfigPageCache,
    private val pageCacheTtlMs: Long = PAGE_CACHE_TTL_MS,
) : io.ecucore.transport.EcuTransport {
    companion object {
        /** Janela em que a aprovação de [preauthorizeWrite] vale (gravar + conferir + burn). */
        internal const val PREAUTHORIZED_WRITE_WINDOW_MS = 60_000L

        private const val TAG = "EcuClient"
        /** STATUS3_DONELOG do firmware: logger de dente/gatilho/composto terminou (status3 bit 1). */
        private const val DONELOG_BIT = 0x02
        private const val FIRMWARE_HANDSHAKE_DRAIN_DELAY_MS = 80L
        private const val FIRMWARE_HANDSHAKE_RETRY_DELAY_MS = 80L
        private const val LIVE_DATA_FAULT_REPORT_INTERVAL_MS = 30_000L
        private const val LIVE_DATA_FAULT_CONSECUTIVE_THRESHOLD = 3
        private const val LIVE_DATA_FAULT_RECOVERY_INTERVAL_MS = 10_000L
        private const val LIVE_DATA_STREAM_WARMUP_MS = 10_000L
        private const val LIVE_STREAM_RECOVERABLE_TIMEOUT_LIMIT = 3
        // Piso de espera entre comandos do live stream. Sem ele, quando uma leitura estoura o
        // intervalo alvo o ticker realinha o relógio e emite o comando seguinte colado no
        // anterior — num link Bluetooth lento isso vira uma rajada contínua sobre a ECU.
        private const val LIVE_STREAM_MIN_COMMAND_GAP_MS = 25L
        // Após um SERIAL_RC_CRC_ERR (0x82) a ECU ainda pode ter restos do frame corrompido no
        // buffer serial dela; um novo comando enviado logo em seguida é concatenado a esse lixo
        // e volta 0x82 de novo (ou 0x80 quando o "comprimento" lido do lixo nunca completa).
        // Esperar mais que o timeout de recepção serial do firmware (~400ms) deixa a ECU
        // descartar o frame parcial e voltar a aceitar comandos alinhados.
        private const val LIVE_DATA_DESYNC_RESYNC_DELAY_MS = 450L
        private const val ANTI_THEFT_BURN_MAX_ATTEMPTS = 3
        // Marcador estável na mensagem de erro quando o stream desiste por dessincronização
        // persistente num link que já estava funcionando. Usado pelo app para classificar a
        // falha como condição de link (ruído/perda de bytes), não como defeito de protocolo.
        const val LIVE_DATA_LINK_DESYNC_MARKER = "link_desync"
        private const val LIVE_DATA_CRC_ERR_RESPONSE = "response code = 0x82"
        private const val EMPTY_LIVE_DATA_RESPONSE = "response code = null"
        private const val LIVE_DATA_UNEXPECTED_SIZE_MARKER = "Live data modern com tamanho inesperado"
        // EcuProtocol.LegacyAsciiModernResponseException: length lido de bytes ASCII = stream desalinhado.
        private const val LEGACY_ASCII_RESPONSE_MARKER = "Modern response was legacy ASCII"
        private const val CONFIG_CHUNK_READ_MAX_ATTEMPTS = 2
        // MS2/MegaSpeed/MS3 com o stream ativo: o 'A' cru do live data divide o canal com o 'r'
        // de config, e uma resposta atrasada no buffer desalinha o envelope. 3 tentativas
        // espaçadas pelo resync (ver readConfigChunkUnlocked).
        private const val MS_CONFIG_CHUNK_READ_MAX_ATTEMPTS = 3
        // Espera, ao pausar o stream, pela resposta de live data já em trânsito (ver pauseLiveDataStream).
        private const val STREAM_PAUSE_DRAIN_SETTLE_MS = 120L
        // Frame MS isolado com >= 3 campos fora de faixa = desalinhado (ver shouldDropImplausibleMsSample).
        private const val MS_IMPLAUSIBLE_SAMPLE_MIN_SCORE = 3
        private const val MS_IMPLAUSIBLE_SAMPLE_MAX_CONSECUTIVE_DROPS = 2
        // "unexpected response code=1": código < 0x80 não é erro da ECU, é o 1º byte de outra
        // resposta (0x01 = realtime data, 0x03 = config error no newserial MS).
        private val FOREIGN_RESPONSE_CODE_REGEX = Regex("""unexpected response code=([0-9a-fA-F]{1,2})\b""")
        // Gravação de tabelas de tuning (VE/Ignição/AFR): chunks pequenos reduzem a chance de
        // perder bytes num frame grande via Bluetooth, e cada página é relida e comparada antes
        // do burn. Um 0x82 (CRC_ERR) deixa o resto do frame chegando na ECU depois do flush dela;
        // com legacy ainda liberado, bytes 'A'..'z' desse lixo viram comandos 'W' (escrita de 1
        // byte na RAM) - célula corrompida sem nenhum erro visível. Só o read-back pega isso.
        private const val TABLE_WRITE_CHUNK_SIZE = 64
        /** Menor bloco usado quando um passe inteiro foi ignorado pela ECU. */
        private const val TABLE_WRITE_MIN_CHUNK_SIZE = 16

        /** Respiro depois do burn antes de reler (a ECU está gravando a EEPROM e pode não responder). */
        private const val POST_BURN_SETTLE_MS = 150L

        /** SERIAL_RC_RANGE_ERR do Speeduino: a ECU recusou o valor (fora de faixa / bins fora de ordem). */
        private const val RANGE_ERR_RESPONSE_CODE = 0x84
        private const val TABLE_WRITE_CHUNK_MAX_ATTEMPTS = 3
        private const val TABLE_WRITE_VERIFY_MAX_PASSES = 2
        private const val CONFIG_CHUNK_READ_RETRY_DELAY_MS = 40L
        private const val RUSEFI_CONFIG_READ_CHUNK_SIZE = 64
        // MS2/Extra e MegaSpeed: `blockingFactor = 256 ; 256 is max read/write data size for
        // MS2/Extra` no .ini. Um 'r'/'w' maior (ex.: advanceTable1 S16 12x12 = 288 bytes) volta
        // 0x84 (out of range). Achado de campo 2026-11 (MicroSquirt comms342hU): sync inicial
        // falhava com `page=10 length=288 ... code=84` e a gravação da ignição nunca passava.
        private const val MS2_MAX_TABLE_TRANSFER_SIZE = 256
        private const val MS_PAGE1_TABLE_ID = 0x04
        private const val RUSEFI_RECONNECT_SETTLE_DELAY_MS = 3_000L
        private const val GLOBAL_RECONNECT_SETTLE_DELAY_MS = 1_000L
        // TTL padrão do cache de páginas de configuração: 30 dias. Seguro porque um download
        // completo explícito ("Sincronizar") sempre invalida o cache antes de ler
        // (ver invalidateConfigPageCache()/ConfigManager.downloadAllConfigs) — o TTL só governa
        // leituras avulsas sob demanda (ex.: abrir uma tela de config individual).
        const val PAGE_CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000
        private val PARTIAL_TIMEOUT_REGEX = Regex("""Timeout: expected (\d+) bytes, received (\d+)""")
        // Lançada por EcuProtocol.readLiveData() quando a resposta legacy vem truncada.
        private val INCOMPLETE_LIVE_DATA_REGEX = Regex("""Incomplete live data response: (\d+)/(\d+)""")

        @Volatile
        private var lastGlobalDisconnectWasActive: Boolean = false

        @Volatile
        private var lastGlobalDisconnectAtMs: Long = 0L
    }

    internal val protocol = EcuProtocol(connection)

    internal fun clearInput() = connection.clearInputBuffer()

    private var _isStreaming = false
    private var streamJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Firmware info and table definitions (set after connect)
    private var firmwareInfo: FirmwareInfo? = null
    private var ecuDefinition: EcuDefinition? = null
    private var tableDefinitions: TableDefinitions? = null
    private var outputChannelFields: List<OutputField>? = null
    private var activeIniDefinition: IniDefinition? = null
    private var speeduinoIniCatalog: EcuIniDefinitions.Catalog? = null
    private var megaSpeedIniCatalog: MegaSpeedIniTableDefinitions.Catalog? = null
    private var msExtraIniCatalog: MsExtraIniTableDefinitions.Catalog? = null
    private var rusefiIniCatalog: RusefiIniTableDefinitions.Catalog? = null
    private var pendingRusefiVeTableReadback: VeTable? = null
    private var pendingRusefiIgnitionTableReadback: IgnitionTable? = null
    private val pendingSpeeduinoPageReadbacks = mutableMapOf<Int, ByteArray>()

    /**
     * Recebe [PageWriteAnomaly] quando o read-back de uma tabela diverge ou a escrita falha -
     * inclusive quando a regravação corrige. É o único sinal de corrupção que de outra forma
     * seria silenciosa; o app deve mandar isso pra telemetria.
     */
    @Volatile
    var pageWriteAnomalyListener: ((PageWriteAnomaly) -> Unit)? = null

    /**
     * Falhas de integridade ao redor do burn (ver [WriteIntegrityKind]). Quem escuta decide o destino
     * (log da sessão, Crashlytics). Exceções do listener nunca interrompem a gravação.
     */
    var writeIntegrityListener: ((WriteIntegrityEvent) -> Unit)? = null

    private val writeLedger = WriteLedger()

    private val connectionHealth = ConnectionHealth()

    /** Fotografia tirada no início do [disconnect], antes de a identidade/protocolo serem zerados. */
    @Volatile
    private var finalHealth: ConnectionHealthSnapshot? = null

    /**
     * Registro único para erro tratado sem propagar. Antes cada `runCatching` decidia sozinho; agora
     * todo erro engolido vai para o trace da sessão e para o resumo de saúde (`swallowedErrors`).
     */
    private fun noteSwallowed(where: String, e: Throwable) {
        connectionHealth.recordSwallowed(where, e.message)
        ConnectionTrace.info("swallowed", "where=$where msg=${e.message ?: e::class.simpleName}")
        Logger.w(TAG, "$where: ${e.message}")
    }

    private fun buildHealthSnapshot(): ConnectionHealthSnapshot =
        connectionHealth.snapshot(protocol.getHandshakeFallbackReason(), protocol.isLegacyCommsLockedOut())

    /** Saúde da sessão atual (ou da última, depois do disconnect). Ver [ConnectionHealthSnapshot]. */
    override fun getConnectionHealth(): ConnectionHealthSnapshot = finalHealth ?: buildHealthSnapshot()

    /**
     * Onde guardar o que cada burn deixou (CRC por região, por ECU). Com ele, a próxima gravação da
     * mesma região confere o que a ECU realmente tem antes de sobrescrever ([WriteIntegrityKind.PREVIOUS_BURN_DIVERGED]).
     */
    var burnRecordStore: BurnRecordStore? = null

    /** Regiões queimadas pelo último burn (para conferir na próxima conexão). Vazio se nenhuma. */
    fun getLastBurnedRegions(): List<WriteLedgerEntry> = writeLedger.lastBurned()

    /**
     * Confirmação opcional de mudanças grandes em VE/Ignição/AFR (Speeduino). Quando definido, antes
     * de gravar o client compara a tabela nova com a da ECU; se alguma célula mudar além do limite
     * de [TableChangeAnalyzer], o callback decide (true = prosseguir). Falso lança
     * [TableChangeRejectedException] sem enviar nada. Nulo (padrão) = sem checagem, nem leitura extra.
     */
    var tableChangeGuard: (suspend (TableChangeAssessment) -> Boolean)? = null

    /**
     * Autorização opcional antes de qualquer escrita/burn (ex.: aviso de uso, veículo em movimento).
     * Recebe o nome da operação; false cancela com [WriteNotPermittedException] antes de enviar algo.
     * Chamada depois do modo somente leitura. Nulo (padrão) = sem checagem.
     */
    var writeGuard: (suspend (operation: String) -> Boolean)? = null

    /** Até quando o [writeGuard] já aprovado em [preauthorizeWrite] dispensa nova pergunta. */
    private var writeGuardApprovedUntilMs: Long = 0L

    /** "Mudança grande" já confirmada em [preauthorizeWrite]: uso único, mesma tabela e valores. */
    private var preapprovedTableChange: Pair<TableChangeKind, List<List<Int>>>? = null

    override suspend fun preauthorizeWrite(
        operation: String,
        kind: TableChangeKind?,
        values: List<List<Int>>?,
        mapIndex: Int,
    ) {
        writeGuard?.let { guard ->
            if (!guard(operation)) throw WriteNotPermittedException(operation)
            writeGuardApprovedUntilMs = MonotonicClock.nowMillis() + PREAUTHORIZED_WRITE_WINDOW_MS
        }
        if (kind == null || values == null) return
        confirmTableChange(kind, values) {
            when (kind) {
                TableChangeKind.VE -> readVeTable(mapIndex).values
                TableChangeKind.IGNITION -> readIgnitionTable(mapIndex).values
                TableChangeKind.AFR -> readAfrTable().values
            }
        }
        preapprovedTableChange = kind to values
    }

    private suspend fun confirmTableChange(
        kind: TableChangeKind,
        updated: List<List<Int>>,
        readCurrent: suspend () -> List<List<Int>>,
    ) {
        val guard = tableChangeGuard ?: return
        if (preapprovedTableChange?.let { it.first == kind && it.second == updated } == true) {
            preapprovedTableChange = null
            return
        }
        val current = try {
            readCurrent()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Tabela atual ilegível; checagem de mudança grande ignorada: ${e.message}")
            return
        }
        val assessment = TableChangeAnalyzer.assess(kind, current, updated)
        if (assessment.requiresConfirmation && !guard(assessment)) {
            throw TableChangeRejectedException(assessment)
        }
    }
    private var lastDisconnectWasRusefi: Boolean = false
    private var lastDisconnectAtMs: Long = 0L
    private var cachedEngineConstants: EngineConstants? = null
    private var pinLayoutInfo: PinLayoutInfo? = null
    private val connectMutex = Mutex()

    // Serializa OPERAÇÕES LÓGICAS no canal (write+burn+releitura de uma página), não
    // frames isolados. Sem isso o live stream ou a sincronização podiam intercalar um
    // comando entre o write e o burn da mesma página.
    private val ioMutex = Mutex()

    // Modo exclusivo (reset de fábrica): o live stream não volta sozinho enquanto ativo.
    @Volatile
    private var exclusiveAccessReason: String? = null

    /** Marca "esta coroutine já é dona do canal", tornando [withEcuIo] reentrante. */
    private class EcuIoOwner : AbstractCoroutineContextElement(EcuIoOwner) {
        companion object Key : CoroutineContext.Key<EcuIoOwner>
    }

    // I/O de transporte é bloqueante (Thread.sleep/read): nunca pode rodar na thread do chamador,
    // que pode ser a Main (ex.: teste de saídas da UI) e gerar ANR.
    private suspend fun <T> withEcuIo(block: suspend () -> T): T {
        if (currentCoroutineContext()[EcuIoOwner] != null) return block()
        return ioMutex.withLock { withContext(Dispatchers.IO + EcuIoOwner()) { block() } }
    }

    /** Como [withEcuIo], mas desiste (null) se o canal está ocupado. Usado pelo live stream. */
    private suspend fun <T> withEcuIoOrNull(block: suspend () -> T): T? {
        if (currentCoroutineContext()[EcuIoOwner] != null) return block()
        if (!ioMutex.tryLock()) return null
        return try {
            withContext(Dispatchers.IO + EcuIoOwner()) { block() }
        } finally {
            ioMutex.unlock()
        }
    }

    override suspend fun <T> withEcuIoLock(block: suspend () -> T): T = withEcuIo(block)

    /**
     * Só diagnóstico (telemetria de [PageWriteAnomaly]): quem tem o canal agora. `foreign_busy`
     * numa gravação que não está sob [withEcuIo] indica operação paralela (p.ex. live stream).
     */
    private suspend fun ioLockState(): String = when {
        currentCoroutineContext()[EcuIoOwner] != null -> "owned"
        ioMutex.isLocked -> "foreign_busy"
        else -> "free"
    }

    override suspend fun drainStaleResponses() {
        withEcuIo {
            runCatching { connection.clearInputBuffer() }
            delay(FIRMWARE_HANDSHAKE_DRAIN_DELAY_MS)
            runCatching { connection.clearInputBuffer() }
        }
    }

    override fun beginExclusiveAccess(reason: String) {
        exclusiveAccessReason = reason
        Logger.w(TAG, "Acesso exclusivo à ECU adquirido por: $reason")
        stopLiveDataStream()
    }

    override fun endExclusiveAccess() {
        val reason = exclusiveAccessReason
        exclusiveAccessReason = null
        if (reason != null) Logger.w(TAG, "Acesso exclusivo à ECU liberado (era: $reason)")
    }

    override fun isExclusiveAccessActive(): Boolean = exclusiveAccessReason != null
    private var liveDataSampleCounter = 0
    private var consecutiveFaultyLiveDataSamples = 0
    private var manualFirmwareProfile: String? = null
    private var readOnlySafeModeEnabled = false
    private var lastLiveDataStreamStartedAtMs = 0L
    private var pendingLiveDataRecoveryReason: String? = null
    private var lastFaultRecoveryAtMs = 0L
    @Volatile
    private var liveDataStreamStopRequested = false

    /**
     * Filtro de frame isolado implausível no stream MS (ver [shouldDropImplausibleMsSample]).
     * `Int.MAX_VALUE` = ainda sem amostra de referência neste stream.
     */
    private var lastAcceptedMsSampleScore = Int.MAX_VALUE
    private var consecutiveDroppedMsSamples = 0

    /** Já recebemos ao menos um frame modern do tamanho exato do OCH nesta conexão. */
    private var fullModernLiveFrameSeen = false
    @Volatile
    private var forceLegacyFirmwareHandshakeAfterModernDisconnect = false

    init {
        connection.setOnConnectionStateChanged(onConnectionStateChanged)
        connection.setOnError(onError)
    }

    /**
     * Conecta ao Speeduino e valida firmware
     *
     * @throws UnsupportedFirmwareException se firmware não for suportado
     */
    override suspend fun connect() {
        connectMutex.withLock {
            if (connection.isConnected()) {
                Logger.d(TAG, "Conexao ja estabelecida, ignorando novo connect")
                return
            }

            // Uma tentativa nova nunca herda a identidade da sessão anterior. Sem isso, se o
            // handshake falha (o ramo de erro só fecha o transporte, não passa por disconnect()),
            // firmwareInfo/definições da última sincronização com sucesso - ex.: uma MS2Extra -
            // continuam valendo, e um backup salvo depois sai com a família errada.
            clearEcuIdentity()
            connectionHealth.reset()
            finalHealth = null

            // Uma stream de live data de uma conexão anterior pode ainda estar em uma
            // leitura/escrita USB bloqueante (I/O síncrono nativo, ex: usb-serial-for-android)
            // quando o usuário desconecta e reconecta rápido. streamJob?.cancel() sozinho
            // (usado em stopLiveDataStream/disconnect) só marca a coroutine como cancelada -
            // isso não interrompe a chamada bloqueante em andamento, que só "percebe" o
            // cancelamento no próximo ponto de suspensão, e I/O bloqueante não tem um.
            // Resultado observado em bench (2026-08-08): a escrita antiga completa (ou falha)
            // bem no meio do handshake da conexão nova, ambas mexendo no mesmo objeto de
            // conexão compartilhado - corrompendo a escrita nova e derrubando a conexão nova no
            // meio do handshake. cancelAndJoin() aqui garante que essa I/O antiga realmente
            // terminou (com sucesso ou erro) antes de abrirmos a porta de novo.
            streamJob?.cancelAndJoin()
            streamJob = null
            _isStreaming = false

            // 1. Estabelecer conexão física
            connection.connect()
            val shouldSettleAfterRusefiDisconnect = lastDisconnectWasRusefi || lastGlobalDisconnectWasActive
            if (shouldSettleAfterRusefiDisconnect) {
                val settleDelayMs = (MonotonicClock.nowMillis() - maxOf(lastDisconnectAtMs, lastGlobalDisconnectAtMs)).let { elapsed ->
                    if (elapsed < RUSEFI_RECONNECT_SETTLE_DELAY_MS) {
                        RUSEFI_RECONNECT_SETTLE_DELAY_MS - elapsed
                    } else if (elapsed < GLOBAL_RECONNECT_SETTLE_DELAY_MS) {
                        GLOBAL_RECONNECT_SETTLE_DELAY_MS - elapsed
                    } else {
                        0L
                    }
                }
                if (settleDelayMs > 0L) {
                    Logger.d(TAG, "Aguardando $settleDelayMs ms para assentamento rusEFI após disconnect")
                    delay(settleDelayMs)
                }
                lastDisconnectWasRusefi = false
                lastGlobalDisconnectWasActive = false
            }

            // 2. Obter informações do firmware
            // Legacy serial (USB/BT/desktop serial) fica mais estável com handshake simples
            // como no fluxo antigo (uma assinatura válida já é suficiente).
            val forcedLegacyHandshake = forceLegacyFirmwareHandshakeAfterModernDisconnect
            val useLegacyHandshakeCore = shouldUseLegacyHandshakeCore()
            val firmwareSamples: List<String>
            val firmwareConsensus: FirmwareConsensus?
            val detectedFirmwareSignature = if (useLegacyHandshakeCore) {
                firmwareSamples = try {
                    readLegacyFirmwareSignatureSamples()
                } catch (legacyError: CancellationException) {
                    // Nunca tratar cancelamento como "handshake falhou, tenta modern fallback":
                    // isso deixava a coroutine seguir mandando comandos USB (protocol.getFirmwareInfo())
                    // depois que o chamador já tinha pedido pra parar (ex.: usuário tocou em
                    // "Cancelar conexão"), correndo em paralelo com o disconnect() síncrono do
                    // cancelamento na mesma porta - o resultado observado era "Connection closed"
                    // (incidente relatado em 2026-08-18). CancellationException sempre propaga.
                    throw legacyError
                } catch (legacyError: Exception) {
                    if (connection.supportsModernProtocolFallback()) {
                        Logger.w(TAG, "Legacy handshake falhou, tentando modern fallback: ${legacyError.message}")
                        listOf(protocol.getFirmwareInfo())
                    } else {
                        throw legacyError
                    }
                }
                firmwareConsensus = resolveFirmwareConsensus(firmwareSamples)
                firmwareConsensus.signature
                    ?: firmwareSamples.lastOrNull()
                    ?: "Unknown"
            } else {
                firmwareSamples = readFirmwareSignatureSamples()
                firmwareConsensus = resolveFirmwareConsensus(firmwareSamples)
                firmwareConsensus.signature
                    ?: firmwareSamples.lastOrNull()
                    ?: "Unknown"
            }
            val effectiveFirmwareSignature = manualFirmwareProfile ?: detectedFirmwareSignature

            val productString = if (forcedLegacyHandshake) {
                Logger.w(TAG, "Pulando product string modern após queda no handshake modern anterior")
                "Unknown"
            } else {
                try {
                    protocol.getProductString()
                } catch (e: Exception) {
                    Logger.w(TAG, "Não foi possível obter product string: ${e.message}")
                    "Unknown"
                }
            }

            Logger.d(TAG, "Firmware detectado: $detectedFirmwareSignature")
            Logger.d(TAG, "Product string: $productString")
            if (effectiveFirmwareSignature.startsWith("rusEFI", ignoreCase = true)) {
                drainInputBufferQuietly()
            }
            if (useLegacyHandshakeCore) {
                val reason = if (forcedLegacyHandshake) {
                    "apos queda no handshake modern anterior"
                } else {
                    "para transporte sem modern protocol"
                }
                Logger.d(TAG, "Legacy handshake core ativo $reason")
            }
            if (!useLegacyHandshakeCore) {
                forceLegacyFirmwareHandshakeAfterModernDisconnect = false
            }
            if (manualFirmwareProfile != null) {
                Logger.w(
                    TAG,
                    "⚠️ Usando perfil manual de firmware: $manualFirmwareProfile (safe mode read-only)"
                )
            }

            // 3. Validar compatibilidade e carregar definitions
            try {
                if (manualFirmwareProfile == null) {
                    validateFirmwareConsensus(firmwareConsensus, firmwareSamples)
                }
                val resolvedDefinition = EcuDefinitionRegistry.resolve(
                    signature = effectiveFirmwareSignature,
                    productString = productString
                )
                val definitions = resolvedDefinition.tableDefinitions
                val era = when (resolvedDefinition.family) {
                    EcuFamily.SPEEDUINO -> EcuTableDefinitions.detectFirmwareEra(effectiveFirmwareSignature)
                    EcuFamily.MS2 -> FirmwareEra.MS2
                    EcuFamily.MEGASPEED -> FirmwareEra.MS2
                    EcuFamily.MS3 -> FirmwareEra.MS3
                    EcuFamily.RUSEFI -> FirmwareEra.RUSEFI
                    else -> throw UnsupportedFirmwareException("Unsupported ECU family: ${resolvedDefinition.family}")
                }

                readOnlySafeModeEnabled = manualFirmwareProfile != null
                protocol.setSessionLegacyPreferred(
                    resolvedDefinition.runtime.configReadMode == EcuConfigReadMode.LEGACY_PAGE
                )
                // A partir daqui a era do firmware manda no enquadramento, não o transporte —
                // mas só onde temos evidência. Afirmamos `true` apenas para Speeduino 202201+,
                // onde o .ini declara `messageEnvelopeFormat = msEnvelope_1.0` e o campo foi
                // validado em ECU real. rusEFI também: só fala o protocolo em envelope, sem
                // alternativa legacy, então o perfil USB STABLE (sem fallback modern) não pode
                // bloqueá-lo (Crashlytics 1.6.4: "Modern protocol unavailable for rusEFI ..."). Todo o resto fica `null` = decide pelos flags do
                // transporte, exatamente como antes: nunca forçamos legacy num firmware que hoje
                // funciona em modern, porque isso seria uma mudança sem cobertura nenhuma.
                protocol.setSessionModernEnvelope(
                    if (era.usesModernEnvelope() &&
                        (resolvedDefinition.family == EcuFamily.SPEEDUINO || resolvedDefinition.family == EcuFamily.RUSEFI)
                    ) {
                        true
                    } else {
                        null
                    }
                )
                protocol.setSessionFirmwareEra(era)
                protocol.setSessionEcuFamily(resolvedDefinition.family)
                protocol.setSessionSchemaId(resolvedDefinition.runtime.schemaId)

                // Armazenar informações
                ecuDefinition = resolvedDefinition
                firmwareInfo = FirmwareInfo(
                    signature = effectiveFirmwareSignature,
                    productString = productString,
                    era = era,
                    family = resolvedDefinition.family,
                    capabilities = resolvedDefinition.capabilities
                )
                tableDefinitions = definitions

                // 4. Detect output channels block size and load field definitions
                outputChannelFields = definitions?.let { loadedDefinitions ->
                    EcuOutputChannels.getDefinition(loadedDefinitions.ochBlockSize)
                }
                preloadPinLayoutInfoIfPossible()
                preloadMsTemperatureUnitsIfPossible()

                Logger.i(TAG, "✅ Firmware compatível: $effectiveFirmwareSignature (era: $era)")
                if (definitions != null) {
                    Logger.i(TAG, "✅ Table definitions carregadas: VE=Page${definitions.veTable.page}, Ignition=Page${definitions.ignitionTable.page}")
                    Logger.i(TAG, "✅ Output channels: ${definitions.ochBlockSize} bytes, ${outputChannelFields?.size} fields")
                } else {
                    Logger.i(TAG, "ℹ️ ECU ${resolvedDefinition.family} conectada sem definitions de tuning nesta PR")
                }
                if (readOnlySafeModeEnabled) {
                    Logger.w(TAG, "⚠️ Safe mode read-only habilitado (perfil manual)")
                }

                // Limpa qualquer byte tardio de consultas de firmware antes de iniciar downloads/stream.
                // Um único clear() aqui pode rodar antes que a última resposta do handshake (ex.: a
                // 2ª amostra de consenso da assinatura legacy) termine de chegar pela rede — os bytes
                // dela pousam no buffer LOGO DEPOIS do clear e se misturam com a 1ª leitura de página
                // (MS1 'V' não tem framing/length, então não há como distinguir depois). drainInputBufferQuietly
                // dá um respiro de 50ms entre dois clears para cobrir essa janela.
                drainInputBufferQuietly()

                connection.markHandshakeSuccess()

            } catch (e: UnsupportedFirmwareException) {
                // Desconectar se firmware incompatível
                connection.disconnect()
                readOnlySafeModeEnabled = false

                val originalMessage = e.message.orEmpty()
                val normalizedMessage = originalMessage.lowercase()
                val isChannelQualityError =
                    "assinatura de firmware" in normalizedMessage ||
                    "no readable legacy candidates" in normalizedMessage ||
                    "invalid legacy candidates" in normalizedMessage ||
                    "firmware signature" in normalizedMessage
                if (isChannelQualityError) {
                    Logger.e(TAG, originalMessage)
                    throw e
                }

                val supportedVersions = EcuDefinitionRegistry.getSupportedFamilies()
                val errorMessage = """
                ❌ Unsupported firmware: $effectiveFirmwareSignature

                Supported versions:
                ${supportedVersions.joinToString("\n") { "  • $it" }}

                Please update the ECU firmware or contact support.
            """.trimIndent()

                Logger.e(TAG, errorMessage)
                throw UnsupportedFirmwareException(errorMessage)
            }
        }
    }

    private fun shouldUseLegacyHandshakeCore(): Boolean {
        return forceLegacyFirmwareHandshakeAfterModernDisconnect ||
            FirmwareHandshakeDomain.shouldUseLegacyHandshakeCore(connection.supportsModernProtocol())
    }

    private suspend fun drainInputBufferQuietly() {
        runCatching { connection.clearInputBuffer() }
        delay(50)
        runCatching { connection.clearInputBuffer() }
    }

    private suspend fun readFirmwareSignatureSamples(maxAttempts: Int = 4): List<String> {
        val samples = mutableListOf<String>()
        var lastError: Exception? = null

        repeat(maxAttempts) { attempt ->
            try {
                drainInputBeforeFirmwareHandshake()
                val raw = protocol.getFirmwareInfo()
                val sanitized = FirmwareHandshakeDomain.sanitizeSignature(raw)
                if (sanitized.equals("Unknown", ignoreCase = true) && !connection.isConnected()) {
                    throw UnsupportedFirmwareException("Modern firmware handshake disconnected")
                }
                if (sanitized.isNotBlank()) {
                    samples.add(sanitized)
                }
                val consensus = resolveFirmwareConsensus(samples)
                if (consensus.signature != null && consensus.consensusHits >= 2) {
                    return samples
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Logger.w(TAG, "Falha ao ler assinatura de firmware (tentativa ${attempt + 1}/$maxAttempts): ${e.message}")
                if (!connection.isConnected()) {
                    forceLegacyFirmwareHandshakeAfterModernDisconnect = true
                    Logger.w(TAG, "Handshake modern desconectou; próxima tentativa usará legacy-first")
                    throw e
                }
            }

            if (attempt < maxAttempts - 1) {
                delay(FIRMWARE_HANDSHAKE_RETRY_DELAY_MS)
            }
        }

        if (samples.isEmpty()) {
            throw (lastError ?: UnsupportedFirmwareException("Unable to read firmware signature"))
        }

        return samples
    }

    private fun resolveFirmwareConsensus(samples: List<String>): FirmwareConsensus {
        return FirmwareHandshakeDomain.resolveConsensus(samples)
    }

    private suspend fun drainInputBeforeFirmwareHandshake() {
        runCatching { connection.clearInputBuffer() }
        delay(FIRMWARE_HANDSHAKE_DRAIN_DELAY_MS)
        runCatching { connection.clearInputBuffer() }
    }

    private suspend fun readLegacyFirmwareSignatureSamples(): List<String> {
        val maxAttempts = connection.legacyFirmwareHandshakeAttempts().coerceAtLeast(3)
        val retryDelayMs = connection.legacyFirmwareHandshakeRetryDelayMs()
            .coerceAtLeast(FIRMWARE_HANDSHAKE_RETRY_DELAY_MS)
        val samples = mutableListOf<String>()
        var lastError: Exception? = null

        repeat(maxAttempts) { attempt ->
            try {
                if (attempt > 0) {
                    connection.prepareHandshakeRetry(attempt)
                    Logger.w(TAG, "Retry legacy firmware handshake (${attempt + 1}/$maxAttempts)")
                    if (retryDelayMs > 0L) {
                        delay(retryDelayMs)
                    }
                }

                drainInputBeforeFirmwareHandshake()

                val candidates = protocol.getFirmwareInfoLegacyCandidates()
                val selectedSample = FirmwareHandshakeDomain.selectBestCandidate(candidates)
                ConnectionTrace.info(
                    inferHandshakeTraceTransport(),
                    "firmware_handshake attempt=${attempt + 1}/$maxAttempts candidates=${formatHandshakeCandidates(candidates)} selected=${selectedSample ?: "<none>"}"
                )
                if (!selectedSample.isNullOrBlank()) {
                    samples += selectedSample
                    val consensus = resolveFirmwareConsensus(samples)
                    ConnectionTrace.info(
                        inferHandshakeTraceTransport(),
                        "firmware_handshake_consensus attempt=${attempt + 1}/$maxAttempts samples=${formatHandshakeCandidates(samples)} signature=${consensus.signature ?: "<none>"} hits=${consensus.consensusHits}"
                    )
                    if (consensus.signature != null && consensus.consensusHits >= 2) {
                        return samples
                    }
                } else {
                    val cleanedCandidates = candidates
                        .map(FirmwareHandshakeDomain::sanitizeSignature)
                        .filter(String::isNotBlank)
                    val detail = if (cleanedCandidates.isEmpty()) {
                        "no readable legacy candidates"
                    } else {
                        "invalid legacy candidates: ${cleanedCandidates.joinToString(" | ")}"
                    }
                    lastError = UnsupportedFirmwareException(detail)
                    Logger.w(TAG, "Discarding legacy firmware sample (${attempt + 1}/$maxAttempts): $detail")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        if (samples.isNotEmpty()) {
            return samples
        }

        throw (lastError ?: UnsupportedFirmwareException("Unable to read legacy firmware signature"))
    }

    private fun inferHandshakeTraceTransport(): String {
        val info = connection.getConnectionInfo().lowercase()
        return when {
            info.startsWith("bluetooth:") -> "bluetooth"
            info.startsWith("tcp:") -> "tcp"
            info.startsWith("usb") -> "usb"
            else -> "handshake"
        }
    }

    private fun formatHandshakeCandidates(values: List<String>): String {
        return values.joinToString(" | ") { value ->
            FirmwareHandshakeDomain.sanitizeSignature(value).take(120).ifBlank { "<blank>" }
        }.ifBlank { "<none>" }
    }
    private fun validateFirmwareConsensus(
        consensus: FirmwareConsensus,
        samples: List<String>
    ) {
        try {
            FirmwareHandshakeDomain.validateConsensus(consensus, samples)
        } catch (error: UnsupportedFirmwareException) {
            connection.disconnect()
            Logger.e(TAG, error.message.orEmpty())
            throw error
        }
    }

    /**
     * MS2/MS3/MegaSpeed: lê o bit `tempUnits` da página 1. Com ele em 1, o live data lido com `A`
     * cru (modo compat do firmware) traz CLT/MAT em °C×10 em vez de °F×10 (ver [MsTemperatureUnits]).
     * Sem isso o app convertia de novo e mostrava `(°C − 32) / 1,8` (campo 2026-11, MicroSquirt
     * MS2/Extra 3.4.4).
     */
    private suspend fun preloadMsTemperatureUnitsIfPossible() {
        val family = firmwareInfo?.family ?: return
        if (ecuDefinition?.runtime?.schemaId == "msextra-hr10") return
        val offset = MsTemperatureUnits.offsetFor(family) ?: return
        try {
            val data = readConfigChunkUnlocked(MS_PAGE1_TABLE_ID, offset, 1)
            updateMsTemperatureUnits(family, data, offset, source = "connect")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Failed to read MS tempUnits on connect: ${e.message}")
        }
    }

    private fun updateMsTemperatureUnits(family: EcuFamily, data: ByteArray, pageOffset: Int, source: String) {
        val celsius = MsTemperatureUnits.decodeFlag(family, data, pageOffset) ?: return
        if (MsTemperatureUnits.celsius != celsius) {
            Logger.i(TAG, "MS tempUnits=${if (celsius) "°C" else "°F"} ($source): CLT/MAT in ${if (celsius) "°C×10" else "°F×10"}")
        }
        MsTemperatureUnits.celsius = celsius
    }

    private suspend fun preloadPinLayoutInfoIfPossible() {
        if ((firmwareInfo?.family ?: EcuFamily.UNKNOWN) != EcuFamily.SPEEDUINO) {
            return
        }
        if (pinLayoutInfo != null) {
            return
        }

        try {
            val pageData = readPage(pageNum = 1, offset = 0, length = 16)
            if (pageData.size >= 16) {
                pinLayoutInfo = PinLayoutDetector.fromPage1(pageData)
                Logger.d(
                    TAG,
                    "Pin layout detectado no connect: idx=${pinLayoutInfo?.index}, name=${pinLayoutInfo?.name}, mcu=${pinLayoutInfo?.mcuFamily}"
                )
            } else {
                Logger.w(TAG, "Nao foi possivel detectar pin layout no connect: resposta curta (${pageData.size} bytes)")
            }
        } catch (e: Exception) {
            Logger.w(TAG, "Falha ao detectar pin layout no connect: ${e.message}")
        }
    }

    /**
     * Obtém informações do firmware conectado
     * @return FirmwareInfo ou null se não conectado
     */
    override fun getFirmwareInfoCached(): FirmwareInfo? = firmwareInfo

    /**
     * Obtém definição genérica da ECU conectada.
     */
    fun getEcuDefinition(): EcuDefinition? = ecuDefinition

    /**
     * Obtém a família da ECU conectada.
     */
    override fun getEcuFamily(): EcuFamily = firmwareInfo?.family ?: EcuFamily.UNKNOWN

    /**
     * Obtém capacidades declaradas da ECU conectada.
     */
    override fun getEcuCapabilities(): EcuCapabilities? = firmwareInfo?.capabilities

    override fun getHandshakeFallbackReason(): String? = protocol.getHandshakeFallbackReason()

    /**
     * Obtém informações do pin layout detectado (Page 1).
     */
    override fun getPinLayoutInfoCached(): PinLayoutInfo? = pinLayoutInfo

    /**
     * Permite cachear pin layout detectado fora do fluxo padrão.
     */
    override fun cachePinLayoutInfo(info: PinLayoutInfo?) {
        pinLayoutInfo = info
    }

    /**
     * Descarta o cache persistente de páginas desta identidade de ECU. Usado antes de um
     * download completo pedido explicitamente pelo usuário ("Sincronizar"), para garantir que
     * ele sempre reflita o estado atual da ECU em vez de bytes em cache de até [pageCacheTtlMs].
     */
    override fun invalidateConfigPageCache() {
        cacheIdentity()?.let { pageCache.invalidateIdentity(it) }
    }

    /**
     * Páginas gravadas no cache com bytes lidos da ECU nesta conexão (candidatas a adotar o CRC).
     * Conjunto imutável reatribuído (commonMain não tem synchronized); perder uma entrada numa
     * corrida só faz a página ser relida na próxima conexão.
     */
    private var pagesCachedThisSession: Set<Int> = emptySet()

    override suspend fun validateConfigPageCache(adoptSessionReads: Boolean): ConfigPageCacheValidation = withEcuIo {
        val identity = cacheIdentity() ?: return@withEcuIo ConfigPageCacheValidation.NONE
        val family = firmwareInfo?.family ?: return@withEcuIo ConfigPageCacheValidation.NONE
        // Primeira validação da conexão: o que estava no cache veio de sessões anteriores.
        if (!adoptSessionReads) pagesCachedThisSession = emptySet()
        val sessionPages = pagesCachedThisSession
        val confirmed = mutableListOf<Int>()
        val invalidated = mutableListOf<Int>()
        val adopted = mutableListOf<Int>()
        val unverified = mutableListOf<Int>()
        val now = WallClock.nowEpochMillis()
        for (page in pageCache.cachedPages(identity).sorted()) {
            val ecuCrc = try {
                readEcuPageCrc(page, family)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "CRC da página ${formatPageId(page)} indisponível: ${e.message}")
                null
            }
            val storedCrc = pageCache.pageCrc(identity, page)
            when {
                ecuCrc == null -> unverified += page
                storedCrc == ecuCrc -> {
                    pageCache.touchPage(identity, page, now)
                    confirmed += page
                }
                storedCrc == null && adoptSessionReads && page in sessionPages -> {
                    pageCache.storePageCrc(identity, page, ecuCrc)
                    adopted += page
                }
                else -> {
                    pageCache.invalidatePage(identity, page)
                    // Próximas leituras desta conexão refletem este CRC.
                    pageCache.storePageCrc(identity, page, ecuCrc)
                    pagesCachedThisSession = pagesCachedThisSession - page
                    invalidated += page
                }
            }
        }
        val result = ConfigPageCacheValidation(confirmed, invalidated, adopted, unverified)
        Logger.d(TAG, "Validação CRC do cache: $result")
        result
    }

    private suspend fun readEcuPageCrc(page: Int, family: EcuFamily): Long? = when {
        family == EcuFamily.SPEEDUINO -> protocol.getPageCRC(page.toByte()).takeIf { it != 0L }
        isMs2Cacheable(family) -> protocol.getMsTableCrc(page)
        else -> null
    }

    private fun storeInPageCache(identity: String, page: Int, offset: Int, length: Int, data: ByteArray) {
        pageCache.store(identity, page, offset, length, data, WallClock.nowEpochMillis())
        pagesCachedThisSession = pagesCachedThisSession + page
    }

    /**
     * Obtém table definitions carregadas
     * @return TableDefinitions ou null se não conectado
     */
    override fun getTableDefinitions(): TableDefinitions? = tableDefinitions

    override suspend fun sendLegacyPassthrough(
        command: ByteArray,
        expectResponse: Boolean,
        responseSize: Int?,
    ): ByteArray = withContext(Dispatchers.IO) {
        protocol.sendLegacyPassthrough(
            command = command,
            expectResponse = expectResponse,
            responseSize = responseSize,
        )
    }

    /**
     * Obtém output channel fields carregados
     * @return List<OutputField> ou null se não conectado
     */
    fun getOutputChannelFields(): List<OutputField>? = outputChannelFields

    override fun applyIniDefinition(definition: IniDefinition): Boolean {
        activeIniDefinition = definition

        if (firmwareInfo?.family == EcuFamily.SPEEDUINO) {
            val catalog = EcuIniDefinitions.fromIni(definition) ?: return false
            speeduinoIniCatalog = catalog
            tableDefinitions = catalog.tableDefinitions
            ecuDefinition = ecuDefinition?.copy(
                runtime = ecuDefinition?.runtime?.copy(
                    blockSize = definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
                ) ?: return false,
                tableDefinitions = catalog.tableDefinitions,
                pageCatalog = catalog.pageCatalog.ifEmpty { ecuDefinition?.pageCatalog ?: emptyList() },
            )
            outputChannelFields = catalog.outputFields.ifEmpty {
                EcuOutputChannels.getDefinition(
                    definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
                )
            }
            EcuOutputChannels.registerRuntimeDefinition(
                definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize,
                outputChannelFields ?: emptyList(),
            )
            Logger.i(
                TAG,
                "✅ Layout Speeduino aplicado via .ini: VE=${catalog.tableDefinitions.veTable.page}, " +
                    "IGN=${catalog.tableDefinitions.ignitionTable.page}, AFR=${catalog.tableDefinitions.afrTable.page}"
            )
            return true
        }

        if (firmwareInfo?.family == EcuFamily.MS2 && ecuDefinition?.runtime?.schemaId == "msextra-hr10") {
            val catalog = MsExtraIniTableDefinitions.fromIni(definition) ?: return false
            msExtraIniCatalog = catalog
            Logger.i(
                TAG,
                "✅ Layout MS1/Extra aplicado via .ini: VE=${formatPageId(catalog.veTable.page)}, " +
                    "IGN=${formatPageId(catalog.ignitionTable.page)}"
            )
            return true
        }

        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            val catalog = MegaSpeedIniTableDefinitions.fromIni(definition) ?: return false
            megaSpeedIniCatalog = catalog
            tableDefinitions = catalog.tableDefinitions
            ecuDefinition = ecuDefinition?.copy(
                runtime = ecuDefinition?.runtime?.copy(
                    blockSize = definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
                ) ?: return false,
                tableDefinitions = catalog.tableDefinitions,
                pageCatalog = catalog.pageCatalog.ifEmpty { ecuDefinition?.pageCatalog ?: emptyList() },
            )
            outputChannelFields = EcuOutputChannels.getDefinition(
                definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
            )
            Logger.i(
                TAG,
                "✅ Layout MegaSpeed aplicado via .ini: VE=${catalog.veTable.metadata.page}, " +
                    "IGN=${catalog.ignitionTable.metadata.page}, AFR=${catalog.afrTable.metadata.page}"
            )
            return true
        }

        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            val catalog = RusefiIniTableDefinitions.fromIni(definition) ?: return false
            rusefiIniCatalog = catalog
            tableDefinitions = catalog.tableDefinitions
            ecuDefinition = ecuDefinition?.copy(
                runtime = ecuDefinition?.runtime?.copy(
                    blockSize = definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
                ) ?: return false,
                tableDefinitions = catalog.tableDefinitions,
                pageCatalog = catalog.pageCatalog.ifEmpty { ecuDefinition?.pageCatalog ?: emptyList() },
            )
            outputChannelFields = catalog.outputFields.ifEmpty {
                EcuOutputChannels.getDefinition(
                    definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize
                )
            }
            EcuOutputChannels.registerRuntimeDefinition(
                definition.ochBlockSize ?: catalog.tableDefinitions.ochBlockSize,
                outputChannelFields ?: emptyList(),
            )
            Logger.i(
                TAG,
                "✅ Layout rusEFI aplicado via .ini: VE=${formatPageId(catalog.veTable.metadata.page)}, " +
                    "IGN=${formatPageId(catalog.ignitionTable.metadata.page)}, AFR=${formatPageId(catalog.afrTable.metadata.page)}"
            )
            return true
        }

        return false
    }

    override fun setManualFirmwareProfile(signature: String, readOnly: Boolean) {
        val normalized = FirmwareHandshakeDomain.normalizeManualProfile(signature)
        manualFirmwareProfile = normalized
        readOnlySafeModeEnabled = readOnly
        Logger.w(TAG, "Perfil manual configurado: $normalized (readOnly=$readOnly)")
    }

    override fun clearManualFirmwareProfile() {
        manualFirmwareProfile = null
        readOnlySafeModeEnabled = false
    }

    fun getManualFirmwareProfile(): String? = manualFirmwareProfile

    override fun isReadOnlySafeMode(): Boolean = readOnlySafeModeEnabled

    /**
     * Desconecta do Speeduino
     */
    override fun disconnect() {
        if (finalHealth == null) finalHealth = buildHealthSnapshot()
        lastDisconnectWasRusefi = firmwareInfo?.family == EcuFamily.RUSEFI
        lastDisconnectAtMs = MonotonicClock.nowMillis()
        lastGlobalDisconnectWasActive = true
        lastGlobalDisconnectAtMs = lastDisconnectAtMs
        stopLiveDataStream()
        fullModernLiveFrameSeen = false
        connection.disconnect()
        protocol.setSessionLegacyPreferred(false)
        protocol.setSessionModernEnvelope(null)
        protocol.resetLegacyCommsLockout()
        protocol.setSessionFirmwareEra(null)
        protocol.setSessionEcuFamily(null)
        protocol.setSessionSchemaId(null)
        forceLegacyFirmwareHandshakeAfterModernDisconnect = false
        // NÃO cancelar o scope - apenas o job do stream
        // Isso permite reconectar e reiniciar o stream
        clearEcuIdentity()
        speeduinoIniCatalog = null
        megaSpeedIniCatalog = null
        msExtraIniCatalog = null
        rusefiIniCatalog = null
        EcuOutputChannels.clearAllRuntimeDefinitions()
        MsTemperatureUnits.celsius = false
    }

    /**
     * Esquece tudo que identifica a ECU da sessão anterior (família, firmware, definições de
     * tabela/canais, readbacks pendentes). Chamado no início de [connect] e em [disconnect].
     */
    private fun clearEcuIdentity() {
        protocol.resetHandshakeFallbackReason()
        writeLedger.clear()
        firmwareInfo = null
        ecuDefinition = null
        tableDefinitions = null
        outputChannelFields = null
        activeIniDefinition = null
        pendingRusefiVeTableReadback = null
        pendingRusefiIgnitionTableReadback = null
        pendingSpeeduinoPageReadbacks.clear()
        cachedEngineConstants = null
        pinLayoutInfo = null
    }

    /**
     * Verifica se está conectado
     */
    override fun isConnected(): Boolean = connection.isConnected()

    /**
     * Verifica se o stream de dados está ativo
     */
    override fun isStreaming(): Boolean = _isStreaming

    /**
     * Obtém informações da conexão
     */
    override fun getConnectionInfo(): String = connection.getConnectionInfo()

    override fun getConnectionProfileTag(): String? = connection.getConnectionProfileTag()

    override fun getLegacyConfigBlockSizeOverride(): Int? = connection.legacyConfigBlockSizeOverride()

    // ==================== Protocol Commands ====================

    /**
     * Obtém informações do firmware (comando 'Q')
     */
    override suspend fun getFirmwareInfo(): String {
        return protocol.getFirmwareInfo()
    }

    /**
     * Obtém string do produto (comando 'S')
     */
    override suspend fun getProductString(): String {
        return protocol.getProductString()
    }

    /**
     * Obtém capacidades seriais (comando 'f')
     */
    override suspend fun getSerialCapability(): SerialCapability {
        return when (getEcuFamily()) {
            EcuFamily.SPEEDUINO -> {
                protocol.getSerialCapability()
            }
            EcuFamily.RUSEFI -> {
                // rusEFI simulator/firmware compatibility profile used by this app.
                SerialCapability(protocolVersion = 1, blockingFactor = 1024, tableBlockingFactor = 1024)
            }
            EcuFamily.MS2,
            EcuFamily.MEGASPEED,
            EcuFamily.MS3 -> {
                // These families may close socket on unsupported 'f' capability command.
                // Use conservative defaults and avoid probing.
                SerialCapability(protocolVersion = 1, blockingFactor = 256, tableBlockingFactor = 256)
            }
            else -> {
                SerialCapability(protocolVersion = 1, blockingFactor = 256, tableBlockingFactor = 256)
            }
        }
    }

    /**
     * Lê CRC32 de uma página (comando 'd')
     */
    suspend fun getPageCRC(pageNum: Int): Long {
        require(pageNum in 0..0xFF) { "CRC page id fora do range legacy: ${formatPageId(pageNum)}" }
        return protocol.getPageCRC(pageNum.toByte())
    }

    suspend fun getPageCRC(pageNum: Byte): Long {
        return protocol.getPageCRC(pageNum)
    }

    /**
     * Lê uma página completa (comando 'p')
     * @param pageNum Número da página (0-15)
     * @param offset Offset inicial
     * @param length Tamanho a ler
     */
    suspend fun readPage(pageNum: Int, offset: Int, length: Int): ByteArray {
        require(pageNum in 0..0xFF) { "Legacy page read requires an 8-bit id: ${formatPageId(pageNum)}" }
        pendingSpeeduinoPageReadbacks.remove(pageNum)?.let { cached ->
            if (firmwareInfo?.family == EcuFamily.SPEEDUINO && offset == 0 && length == cached.size) {
                Logger.d(TAG, "Usando readback em cache para página ${formatPageId(pageNum)}")
                return cached.copyOf()
            } else {
                pendingSpeeduinoPageReadbacks[pageNum] = cached
            }
        }
        resolveMs2Alias(pageNum, offset, length)?.let { alias ->
            return readTableLimited(alias.pageId, alias.offset, length, getEcuFamily())
        }
        val family = firmwareInfo?.family ?: EcuFamily.UNKNOWN

        // Cache-through persistente: serve páginas frescas do disco sem tocar na ECU.
        val cacheIdentity = cacheIdentity()
        if (cacheIdentity != null) {
            pageCache.read(cacheIdentity, pageNum, offset, length, WallClock.nowEpochMillis(), pageCacheTtlMs)
                ?.let { cached ->
                    Logger.d(TAG, "Cache hit página ${formatPageId(pageNum)} offset=$offset length=$length")
                    return cached
                }
        }

        val readMode = resolveConfigReadMode(family)
        val result = if (family == EcuFamily.SPEEDUINO && readMode == EcuConfigReadMode.MODERN_TABLE) {
            protocol.readPage(
                pageNum = pageNum.toByte(),
                offset = offset,
                length = length,
                allowModernTransportFallback = shouldUseModernConfigReadTransport(family, readMode),
            )
        } else {
            protocol.readPage(pageNum.toByte(), offset, length)
        }

        if (cacheIdentity != null && result.size == length) {
            storeInPageCache(cacheIdentity, pageNum, offset, length, result)
        }
        return result
    }

    /**
     * Identidade do cache de páginas: assinatura de firmware + endereço de conexão.
     * Retorna `null` (cache desabilitado) para famílias diferentes de Speeduino/MS2/MegaSpeed ou quando o firmware
     * ainda não foi identificado.
     */
    private fun cacheIdentity(): String? {
        val info = firmwareInfo ?: return null
        if (info.family != EcuFamily.SPEEDUINO && !isMs2Cacheable(info.family)) return null
        val signature = info.signature.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
            ?: return null
        val address = connection.getConnectionInfo().ifBlank { "unknown" }
        return "${info.family.name}|$signature|$address"
    }

    private fun isMs2Cacheable(family: EcuFamily) = family == EcuFamily.MS2 || family == EcuFamily.MEGASPEED

    private fun invalidateCachedPage(pageNum: Int) {
        cacheIdentity()?.let { pageCache.invalidatePage(it, pageNum) }
    }

    /**
     * Grava uma página na ECU e invalida a entrada correspondente no cache persistente,
     * garantindo que a próxima leitura reflita o novo conteúdo.
     */
    private suspend fun writeConfigPage(pageNum: Byte, offset: Int, data: ByteArray) {
        protocol.writePage(pageNum = pageNum, offset = offset, data = data)
        invalidateCachedPage(pageNum.toInt() and 0xFF)
    }

    /**
     * Grava uma página de configuração e, em Speeduino, confere por read-back antes de o chamador
     * fazer burn (mesma garantia das tabelas VE/Ign/AFR). Divergência persistente lança
     * [PageWriteVerificationException]. Outras famílias mantêm a gravação simples.
     */
    private suspend fun writeConfigPageVerified(pageNum: Byte, offset: Int, data: ByteArray, label: String) {
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO) {
            writeSpeeduinoTableVerified(pageNum.toInt() and 0xFF, offset, data, label)
        } else {
            writeConfigPage(pageNum, offset, data)
            writeLedger.recordUnverified(pageNum.toInt() and 0xFF, offset, data, label)
        }
    }

    /**
     * Grava só depois de [PageWriteGuard] confirmar que [after] difere de [before] apenas nos offsets em [owned]
     * (os bytes que o escritor possui). Violação lança [UnownedBytesWriteException] e NADA é enviado à ECU.
     * [before] deve ser a cópia lida da ECU e não pode ser alterada pelo escritor.
     */
    private suspend fun writeOwnedConfigPage(
        pageNum: Int,
        offset: Int,
        before: ByteArray,
        after: ByteArray,
        owned: Set<Int>,
        label: String,
        layout: List<FieldExpectation> = emptyList(),
    ) {
        // 1) o .ini ATIVO tem de concordar com a página/offset/bits que o código usa; 2) só os bytes do escritor mudam.
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO) {
            activeIniDefinition?.let { IniLayoutCheck.require(label, it, layout) }
        }
        PageWriteGuard.requireOnlyOwned(label, pageNum, before, after, owned, offset)
        writeConfigPageVerified(pageNum.toByte(), offset, after, label)
    }

    suspend fun readPage(pageNum: Byte, offset: Int, length: Int): ByteArray {
        return readPage(pageNum.toInt() and 0xFF, offset, length)
    }

    suspend fun readConfigChunk(pageId: Int, offset: Int, length: Int): ByteArray = withEcuIo { readConfigChunkUnlocked(pageId, offset, length) }

    /** Cache-through persistente das tabelas de config do MS2/MegaSpeed (mesmo cache do Speeduino). */
    private suspend fun readMs2ConfigCached(pageId: Int, offset: Int, length: Int): ByteArray {
        val identity = cacheIdentity()
        if (identity != null) {
            pageCache.read(identity, pageId, offset, length, WallClock.nowEpochMillis(), pageCacheTtlMs)?.let {
                Logger.d(TAG, "Cache hit tabela ${formatPageId(pageId)} offset=$offset length=$length")
                return it
            }
        }
        val result = readTableLimited(pageId, offset, length, EcuFamily.MS2)
        if (identity != null && result.size == length) {
            storeInPageCache(identity, pageId, offset, length, result)
        }
        return result
    }

    private suspend fun readConfigChunkUnlocked(pageId: Int, offset: Int, length: Int): ByteArray {
        val pageLabel = formatPageId(pageId)
        val family = firmwareInfo?.family ?: EcuFamily.UNKNOWN
        val readMode = resolveConfigReadMode(family)
        var lastError: Exception? = null
        val shouldResyncRusEfi = family == EcuFamily.RUSEFI
        val configReadDelayMs = maxOf(CONFIG_CHUNK_READ_RETRY_DELAY_MS, connection.legacyConfigReadDelayMs())
        val preferModernConfigRead = shouldUseModernConfigReadTransport(family, readMode)

        if (shouldResyncRusEfi) {
            drainInputBufferQuietly()
        }

        // MS1/Extra's legacy 'V' page response has no framing/length header — it's just raw bytes
        // read until an idle gap. On this family the retry attempt always succeeds where the first
        // attempt fails, which points at a stray leftover byte from the (multi-round) firmware
        // handshake still landing in the socket buffer right as the first page request goes out.
        // Force the same pre-attempt drain used for noisy BLE links here too, on every attempt —
        // not just connection.shouldDrainBeforeLegacyConfigRead()'s default (false for TCP).
        val shouldDrainBeforeAttempt = readMode == EcuConfigReadMode.LEGACY_PAGE &&
            (connection.shouldDrainBeforeLegacyConfigRead() || ecuDefinition?.runtime?.schemaId == "msextra-hr10")

        // Achado de campo 2026-11 (MicroSquirt comms342hU, USB, v1.6.7): com o motor ligado e o
        // stream rodando, abrir WUE/marcha lenta falhava sempre com `code=1` (0x01 = realtime
        // data no newserial MS, resposta de live data) ou `code=null`. Resto de uma resposta do
        // 'A' cru no buffer desalinha o envelope do 'r'. Limpa
        // antes de cada tentativa e, entre tentativas, espera o timeout serial da ECU (~400 ms)
        // para ela descartar qualquer frame parcial. O drain prévio só vale com o stream ativo
        // (leitura intercalada com o live data sob o mesmo mutex); quem pausa o stream antes
        // (download completo, telas de config) já recebe o drain em pauseLiveDataStream().
        val isMsFamily = family == EcuFamily.MS2 || family == EcuFamily.MEGASPEED || family == EcuFamily.MS3
        val drainMsBeforeAttempt = isMsFamily && _isStreaming
        val maxAttempts = if (isMsFamily) MS_CONFIG_CHUNK_READ_MAX_ATTEMPTS else CONFIG_CHUNK_READ_MAX_ATTEMPTS
        val retryDelayMs = if (isMsFamily) maxOf(configReadDelayMs, LIVE_DATA_DESYNC_RESYNC_DELAY_MS) else configReadDelayMs

        repeat(maxAttempts) { attempt ->
            if (drainMsBeforeAttempt) {
                drainInputBufferQuietly()
            }
            try {
                if (shouldDrainBeforeAttempt) {
                    runCatching { connection.clearInputBuffer() }
                    delay(20)
                    runCatching { connection.clearInputBuffer() }
                }
                if (family == EcuFamily.RUSEFI && length > RUSEFI_CONFIG_READ_CHUNK_SIZE) {
                    return readConfigChunkChunked(pageId, offset, length, RUSEFI_CONFIG_READ_CHUNK_SIZE, EcuFamily.RUSEFI)
                }
                return if (readMode == EcuConfigReadMode.LEGACY_PAGE) {
                    protocol.readPage(
                        pageNum = (pageId and 0xFF).toByte(),
                        offset = offset,
                        length = length,
                        allowModernTransportFallback = preferModernConfigRead,
                    )
                } else {
                    when (family) {
                        EcuFamily.MS2, EcuFamily.MEGASPEED -> readMs2ConfigCached(pageId, offset, length)
                        EcuFamily.MS3 -> protocol.readTable(pageId, offset, length, EcuFamily.MS3)
                        EcuFamily.RUSEFI -> protocol.readTable(pageId, offset, length, EcuFamily.RUSEFI)
                        else -> protocol.readPage(
                            pageNum = (pageId and 0xFF).toByte(),
                            offset = offset,
                            length = length,
                            allowModernTransportFallback = preferModernConfigRead,
                        )
                    }
                }
            } catch (e: Exception) {
                lastError = e
                val canRetry = attempt < maxAttempts - 1 &&
                    (isRecoverableConfigChunkReadFailure(e) || family == EcuFamily.RUSEFI)
                if (!canRetry) {
                    throw Exception(
                        "Config chunk read failed page=$pageLabel family=${family.name} offset=$offset length=$length detail=${e.message ?: "unknown"}",
                        e
                    )
                }

                Logger.w(
                    TAG,
                    "Leitura parcial/timeout recuperável em config chunk page=$pageLabel offset=$offset length=$length; " +
                        "retry ${attempt + 2}/$maxAttempts: ${e.message}"
                )
                runCatching { connection.clearInputBuffer() }
                delay(retryDelayMs)
            }
        }

        val error = lastError ?: Exception("unknown")
        throw Exception(
            "Config chunk read failed page=$pageLabel family=${family.name} offset=$offset length=$length detail=${error.message ?: "unknown"}",
            error
        )
    }

    suspend fun readConfigChunk(pageId: Byte, offset: Int, length: Int): ByteArray {
        return readConfigChunk(pageId.toInt() and 0xFF, offset, length)
    }

    private suspend fun readConfigChunkChunked(
        pageId: Int,
        offset: Int,
        length: Int,
        chunkSize: Int,
        family: EcuFamily,
    ): ByteArray {
        val data = ByteArray(length)
        var copied = 0
        while (copied < length) {
            val chunkOffset = offset + copied
            val currentSize = minOf(chunkSize, length - copied)
            val chunk = protocol.readTable(pageId, chunkOffset, currentSize, family)
            chunk.copyInto(data, copied)
            copied += currentSize
            if (copied < length) {
                delay(10)
            }
        }
        return data
    }

    private fun isMs2TransferLimited(family: EcuFamily): Boolean =
        family == EcuFamily.MS2 || family == EcuFamily.MEGASPEED

    private fun resolveConfigReadMode(family: EcuFamily): EcuConfigReadMode {
        val baseMode = ecuDefinition?.runtime?.configReadMode ?: EcuConfigReadMode.MODERN_TABLE
        // Só Speeduino: o LEGACY_PAGE manda o 'p' cru, que é comando exclusivo do firmware
        // Speeduino. MS2/Extra, MegaSpeed e MS3 não têm 'p' - a leitura delas é 'r' (table read),
        // e em firmware newserial (ex.: "MS2Extra comms342h2") um 'p' cru é lido como o 1º byte
        // do tamanho de um envelope: 0x7000 bytes -> a ECU responde envelope com 0x84 (out of
        // range) e a página nunca baixa. Achado de campo 2026-09-21 via Bluetooth (MS2/Extra
        // 3.4.3): tx `70 00 04 00 00 00 01`, rx `00 01 84 <CRC32>`, download travado e watchdog
        // live_data_never_started. Essas famílias ficam no MODERN_TABLE -> protocol.readTable()
        // mesmo em USB/BT (ver comentário lá sobre o gate de transporte).
        if (
            family == EcuFamily.SPEEDUINO &&
            baseMode == EcuConfigReadMode.MODERN_TABLE &&
            !connection.supportsModernConfigReads() &&
            // Rebaixar para legacy por causa do transporte quebra firmware 202201+: a ECU lê os
            // dois primeiros bytes como comprimento, então um 'p' cru vira "esperando 28672
            // bytes" e ela trava. Se o firmware usa envelope, o transporte não tem voto.
            firmwareInfo?.era?.usesModernEnvelope() != true
        ) {
            return EcuConfigReadMode.LEGACY_PAGE
        }
        return baseMode
    }

    private fun shouldUseModernConfigReadTransport(
        family: EcuFamily,
        readMode: EcuConfigReadMode,
    ): Boolean {
        return family == EcuFamily.SPEEDUINO &&
            readMode == EcuConfigReadMode.MODERN_TABLE &&
            firmwareInfo?.era?.isModern() == true &&
            connection.supportsModernConfigReads()
    }

    private fun isRecoverableConfigChunkReadFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            val message = current.message.orEmpty()
            if (message.startsWith("Timeout: no data received")) {
                return true
            }
            if (message.startsWith("Timeout:", ignoreCase = true)) {
                return true
            }
            val partialTimeout = PARTIAL_TIMEOUT_REGEX.find(message)
            if (partialTimeout != null) {
                val expectedBytes = partialTimeout.groupValues.getOrNull(1)?.toIntOrNull() ?: return true
                val receivedBytes = partialTimeout.groupValues.getOrNull(2)?.toIntOrNull() ?: return true
                return receivedBytes in 0 until expectedBytes
            }
            // Envelope vazio (`code=null`) ou tamanho absurdo (ex.: 0x7201 = 29185 bytes): bytes
            // atrasados/desalinhados no buffer. O retry limpa o buffer antes de reenviar.
            if (
                message.contains("unexpected response code=null", ignoreCase = true) ||
                message.startsWith("Response too large", ignoreCase = true) ||
                message.contains("short legacy page response", ignoreCase = true) ||
                message.contains("short modern page response", ignoreCase = true) ||
                message.contains("short table response", ignoreCase = true)
            ) {
                return true
            }
            val foreignCode = FOREIGN_RESPONSE_CODE_REGEX.find(message)
                ?.groupValues?.getOrNull(1)?.toIntOrNull(16)
            if (foreignCode != null && foreignCode in 0x01..0x7F) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * Lê página completa em blocos (para páginas grandes)
     */
    override suspend fun readFullPage(pageNum: Int, pageSize: Int, blockSize: Int): ByteArray = withEcuIo { readFullPageUnlocked(pageNum, pageSize, blockSize) }

    private suspend fun readFullPageUnlocked(pageNum: Int, pageSize: Int, blockSize: Int): ByteArray = withContext(Dispatchers.IO) {
        val pageLabel = formatPageId(pageNum)
        val family = firmwareInfo?.family ?: EcuFamily.UNKNOWN
        val readMode = resolveConfigReadMode(family)
        if (readMode == EcuConfigReadMode.LEGACY_PAGE && connection.useWholePageLegacyConfigReads()) {
            return@withContext try {
                readConfigChunk(pageNum, 0, pageSize)
            } catch (e: Exception) {
                throw Exception(
                    "Full page read failed page=$pageLabel pageSize=$pageSize blockSize=$blockSize chunk=1/1 offset=0 length=$pageSize detail=${e.message ?: "unknown"}",
                    e
                )
            }
        }

        val pageData = ByteArray(pageSize)
        var offset = 0
        val interChunkDelayMs = maxOf(10L, connection.legacyConfigReadDelayMs())

        while (offset < pageSize) {
            val chunkSize = minOf(blockSize, pageSize - offset)
            val chunkStart = offset
            val chunkIndex = (chunkStart / blockSize) + 1
            val totalChunks = (pageSize + blockSize - 1) / blockSize
            val chunk = try {
                readConfigChunk(pageNum, chunkStart, chunkSize)
            } catch (e: Exception) {
                throw Exception(
                    "Full page read failed page=$pageLabel pageSize=$pageSize blockSize=$blockSize chunk=$chunkIndex/$totalChunks offset=$chunkStart length=$chunkSize detail=${e.message ?: "unknown"}",
                    e
                )
            }
            if (chunk.isEmpty()) {
                throw IllegalStateException(
                    "Full page read returned empty chunk page=$pageLabel chunk=$chunkIndex/$totalChunks offset=$chunkStart length=$chunkSize"
                )
            }

            if (chunk.size < chunkSize) {
                throw IllegalStateException(
                    "Short page chunk page=$pageLabel chunk=$chunkIndex/$totalChunks offset=$chunkStart expected=$chunkSize received=${chunk.size}"
                )
            }

            chunk.copyInto(pageData, offset, endIndex = chunkSize)
            offset += chunkSize

            // Small delay to avoid overwhelming the ECU
            if (offset < pageSize) {
                delay(interChunkDelayMs)
            }
        }

        if (pageNum == MS_PAGE1_TABLE_ID && family != EcuFamily.UNKNOWN && ecuDefinition?.runtime?.schemaId != "msextra-hr10") {
            updateMsTemperatureUnits(family, pageData, 0, source = "page 0x04")
        }
        pageData
    }

    suspend fun readFullPage(pageNum: Byte, pageSize: Int, blockSize: Int): ByteArray {
        return readFullPage(pageNum.toInt() and 0xFF, pageSize, blockSize)
    }

    override fun getEcuPageCatalog() = ecuDefinition?.pageCatalog ?: emptyList()

    /**
     * Lê Engine Constants (Page 1 - 128 bytes)
     */
    override suspend fun readEngineConstants(): EngineConstants {
        val rusefiSchemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val constants = when {
            // MS1/Extra is classified as EcuFamily.MS2 (era MS2) but its legacy page 4 is a small,
            // whole-page-only read (~189 bytes on real hardware/the fake ECU) — not the 1024-byte,
            // 4x256-chunk page real MS2/MS3 expose. Requesting the MS2 chunk size against it throws
            // ("MS1 page response too short") on the very first chunk and kills the connection.
            // MS1 engine-constants parsing isn't implemented yet, so bail out cleanly instead.
            ecuDefinition?.runtime?.schemaId == "msextra-hr10" ->
                throw UnsupportedOperationException("MS1/Extra Engine Constants are not mapped in this version")

            firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED || firmwareInfo?.family == EcuFamily.MS3 -> {
                Logger.d(TAG, "Lendo Engine Constants MS2/MS3 (Page 0x04)...")
                val pageData = readFullPage(pageNum = 0x04, pageSize = 1024, blockSize = 256)
                Logger.d(TAG, "Page 0x04 recebida: ${pageData.size} bytes")
                EngineConstants.fromMs2Page1(pageData)
            }

            firmwareInfo?.family == EcuFamily.RUSEFI -> {
                activeIniDefinition?.let { definition ->
                    val length = RusefiIniUiParsers.requiredBytesForEngine(definition)
                    Logger.d(TAG, "Lendo Engine Constants rusEFI via .ini (Page 0x0000 chunk 0..${length - 1})...")
                    val pageData = readConfigChunk(pageId = 0x0000, offset = 0, length = length)
                    RusefiIniUiParsers.parseEngineConstants(definition, pageData)
                } ?: run {
                    Logger.d(TAG, "Lendo Engine Constants rusEFI (Page 0x0000 chunk 0..555)...")
                    val pageData = readConfigChunk(pageId = 0x0000, offset = 0, length = 556)
                    EngineConstants.fromRusefiMainPage(pageData, rusefiSchemaId)
                }
            }

            else -> {
                requireModernPageLayout("readEngineConstants")
                Logger.d(TAG, "Lendo Engine Constants (Page 1)...")
                val pageData = readPage(pageNum = 1, offset = 0, length = 128)
                Logger.d(TAG, "Page 1 recebida: ${pageData.size} bytes")
                pinLayoutInfo = PinLayoutDetector.fromPage1(pageData)
                withBatteryCorrection(EngineConstants.fromPage1(pageData))
            }
        }

        cachedEngineConstants = constants
        return constants
    }

    /** `brvBins`/`injBatRates` ficam na página 6 do .ini (não na 1); sem .ini vale o layout 202008+. */
    private fun batteryCorrectionLayout(): BatteryCorrectionLayout? {
        val definition = activeIniDefinition ?: return BatteryCorrectionLayout.DEFAULT
        return BatteryCorrectionLayout.fromIni(definition)
    }

    /**
     * Completa [constants] com a correção de tensão de bateria. Falha na leitura da página 6 não pode derrubar as
     * constantes do motor: os campos ficam nos valores padrão, `batteryCorrectionLoaded` fica falso e a gravação
     * posterior não os envia.
     */
    private suspend fun withBatteryCorrection(constants: EngineConstants): EngineConstants {
        val layout = batteryCorrectionLayout() ?: return constants
        return runCatching {
            constants.withBatteryCorrection(readPage(pageNum = layout.page, offset = 0, length = layout.pageLength), layout)
        }.getOrElse {
            noteSwallowed("battery_correction_page_${layout.page}", it)
            constants
        }
    }

    /**
     * Lê calibração de pressão (MAP/Baro/EMAP) em Page 1.
     */
    override suspend fun readPressureCalibration(): PressureCalibration = withContext(Dispatchers.IO) {
        requireModernPageLayout("readPressureCalibration")
        val pageData = readPage(pageNum = 1, offset = 0, length = 128)
        PressureCalibration(
            mapMin = readS8(pageData, 46),
            mapMax = readU16(pageData, 47),
            baroMin = readS8(pageData, 64),
            baroMax = readU16(pageData, 65),
            emapMin = readS8(pageData, 67),
            emapMax = readU16(pageData, 68)
        )
    }

    /**
     * Grava calibração de pressão (MAP/Baro/EMAP) em Page 1 + burn.
     */
    override suspend fun writePressureCalibration(calibration: PressureCalibration, burn: Boolean) = withEcuIo {
        ensureWritable("writePressureCalibration")
        requireSpeeduinoLayout("writePressureCalibration")
        requireModernPageLayout("writePressureCalibration")
        ConfigValidator.requireValid(ConfigValidator.validatePressureCalibration(calibration))
        val before = readPage(pageNum = 1, offset = 0, length = 128)
        val basePage = before.copyOf()
        writeS8(basePage, 46, calibration.mapMin)
        writeU16(basePage, 47, calibration.mapMax)
        writeS8(basePage, 64, calibration.baroMin)
        writeU16(basePage, 65, calibration.baroMax)
        writeS8(basePage, 67, calibration.emapMin)
        writeU16(basePage, 68, calibration.emapMax)
        writeOwnedConfigPage(1, 0, before, basePage, SPEEDUINO_PRESSURE_OWNED_OFFSETS, "Pressure Calibration", SpeeduinoLayoutExpectations.SENSOR_CALIBRATION)
        if (burn) {
            delay(300)
            burnConfigGuarded()
        }
    }

    private fun isMs2TpsCalibrationFamily() =
        firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED

    /**
     * Lê calibração de TPS em Page 1.
     */
    override suspend fun readTpsCalibration(): TpsCalibration = withContext(Dispatchers.IO) {
        if (isMs2TpsCalibrationFamily()) {
            val raw = withEcuIo { protocol.readTable(MS2_TPS_TABLE.toInt(), MS2_TPS_MIN_OFFSET, MS2_TPS_BYTES, EcuFamily.MS2) }
            return@withContext decodeMs2TpsCalibration(raw)
        }
        requireModernPageLayout("readTpsCalibration")
        val pageData = readPage(pageNum = 1, offset = 0, length = 128)
        TpsCalibration(
            tpsMin = readU8(pageData, 44),
            tpsMax = readU8(pageData, 45)
        )
    }

    /**
     * Grava calibração de TPS em Page 1 + burn.
     */
    override suspend fun writeTpsCalibration(calibration: TpsCalibration, burn: Boolean) = withEcuIo {
        ensureWritable("writeTpsCalibration")
        if (isMs2TpsCalibrationFamily()) {
            val ms2Calibration = calibration.copy(adcMax = TpsCalibration.ADC_MAX_10BIT)
            ConfigValidator.requireValid(ConfigValidator.validateTpsCalibration(ms2Calibration))
            val data = encodeMs2TpsCalibration(ms2Calibration)
            writeMsTableVerified(
                TableRegions(
                    listOf(TableRegion(MS2_TPS_TABLE.toInt(), MS2_TPS_MIN_OFFSET, data)),
                    if (burn) setOf(MS2_TPS_TABLE.toInt()) else emptySet(),
                ),
                "TPS Calibration (MS2)",
            )
            return@withEcuIo
        }
        requireSpeeduinoLayout("writeTpsCalibration")
        requireModernPageLayout("writeTpsCalibration")
        ConfigValidator.requireValid(ConfigValidator.validateTpsCalibration(calibration))
        val before = readPage(pageNum = 1, offset = 0, length = 128)
        val basePage = before.copyOf()
        writeU8(basePage, 44, calibration.tpsMin)
        writeU8(basePage, 45, calibration.tpsMax)
        writeOwnedConfigPage(1, 0, before, basePage, SPEEDUINO_TPS_OWNED_OFFSETS, "TPS Calibration", SpeeduinoLayoutExpectations.SENSOR_CALIBRATION)
        if (burn) {
            delay(300)
            burnConfigGuarded()
        }
    }

    /**
     * Lê os 16 Generic Sensor Inputs da MS3 (tabela 0x05). Ver [Ms3GenericSensors].
     */
    override suspend fun readMs3GenericSensors(): Ms3GenericSensorsSnapshot = withContext(Dispatchers.IO) {
        val signature = requireMs3Signature("readMs3GenericSensors")
        val generation = Ms3GenericSensors.generationFor(signature)
        val page = readFullPage(
            pageNum = Ms3GenericSensors.TABLE_ID,
            pageSize = Ms3GenericSensors.PAGE_SIZE,
            blockSize = 256,
        )
        Ms3GenericSensorsSnapshot(
            generation = generation,
            boardInputs = Ms3GenericSensors.boardInputs(signature),
            sensors = Ms3GenericSensors.parse(page, generation),
        )
    }

    /**
     * Grava um slot de Generic Sensor da MS3 (read-modify-write da tabela 0x05) + burn.
     *
     * Só o trecho dos campos de sensores genéricos (662..773) vai pro fio - o resto da página
     * (idle, flex, ...) nunca é reenviado, então um byte lido errado ali não tem como ser gravado.
     */
    override suspend fun writeMs3GenericSensor(config: Ms3GenericSensorConfig, burn: Boolean) = withEcuIo {
        ensureWritable("writeMs3GenericSensor")
        val signature = requireMs3Signature("writeMs3GenericSensor")
        val generation = Ms3GenericSensors.generationFor(signature)
        val basePage = readFullPage(
            pageNum = Ms3GenericSensors.TABLE_ID,
            pageSize = Ms3GenericSensors.PAGE_SIZE,
            blockSize = 256,
        )
        val updated = Ms3GenericSensors.apply(basePage, config, generation)
        val span = Ms3GenericSensors.CONFIG_SPAN
        protocol.writeTable(
            tableId = Ms3GenericSensors.TABLE_ID,
            offset = span.first,
            data = updated.copyOfRange(span.first, span.last + 1),
            family = EcuFamily.MS3,
        )
        if (burn) {
            delay(300)
            protocol.burnTable(Ms3GenericSensors.TABLE_ID, EcuFamily.MS3)
        }
        Logger.d(TAG, "Sensor genérico MS3 #${config.index} gravado (source=${config.source} trans=${config.transform})")
    }

    private fun requireMs3Signature(operation: String): String {
        val info = firmwareInfo ?: throw IllegalStateException("$operation: ECU not connected")
        if (info.family != EcuFamily.MS3) {
            throw UnsupportedOperationException("$operation: available only for MS3 (connected: ${info.family})")
        }
        return info.signature
    }

    /** A marcha lenta simplificada segue o .ini do 202008+ (página 6); o 201609 tem outro layout. */
    private fun requireIdleSupported(operation: String) {
        if (firmwareInfo?.family != EcuFamily.SPEEDUINO) {
            throw UnsupportedOperationException("Simplified idle control is available only for Speeduino")
        }
        val era = firmwareInfo?.era
        if (era != null && !era.isModern()) {
            throw UnsupportedOperationException("$operation: idle control needs Speeduino 202008 or newer (layout of $era differs)")
        }
    }

    /**
     * Lê as configurações de controle de marcha lenta do Speeduino (página 6: modo, PWM/passo, RPM alvo e curva).
     */
    override suspend fun readIdleControlSettings(): IdleControlSettings = withContext(Dispatchers.IO) {
        requireIdleSupported("readIdleControlSettings")
        val layout = idleLayout()
        IdleControlSettings.fromPage(
            readPage(pageNum = layout.page, offset = 0, length = layout.pageLength),
            layout,
        )
    }

    /** Página e offsets da marcha lenta vêm do .ini do firmware conectado; sem .ini, vale o layout 202008+. */
    private fun idleLayout(): IdleControlLayout {
        val definition = activeIniDefinition ?: return IdleControlLayout.DEFAULT
        return IdleControlLayout.fromIni(definition)
            ?: throw UnsupportedOperationException("O .ini ${definition.sourceName} não define os campos de marcha lenta do Speeduino")
    }

    /**
     * Grava as configurações de marcha lenta no Speeduino: lê a página 6, troca só os campos de marcha lenta
     * e grava a página uma vez (as demais páginas não são tocadas).
     */
    override suspend fun writeIdleControlSettings(settings: IdleControlSettings, burn: Boolean) = withEcuIo {
        ensureWritable("writeIdleControlSettings")
        requireIdleSupported("writeIdleControlSettings")
        val layout = idleLayout()
        val page = readPage(pageNum = layout.page, offset = 0, length = layout.pageLength)
        writeOwnedConfigPage(
            layout.page, 0, page, settings.applyToPage(page, layout), layout.ownedOffsets,
            "Idle Control (Page ${layout.page})",
        )
        if (burn) {
            delay(300)
            burnConfigGuarded()
        }
    }

    /**
     * Lê Trigger Settings (Page 4 - 128 bytes)
     */
    override suspend fun readTriggerSettings(): TriggerSettings {
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            activeIniDefinition?.let { definition ->
                val length = RusefiIniUiParsers.requiredBytesForTrigger(definition)
                Logger.d(TAG, "Lendo Trigger Settings rusEFI via .ini (Page 0x0000 chunk 0..${length - 1})...")
                val pageData = readConfigChunk(pageId = 0x0000, offset = 0, length = length)
                return RusefiIniUiParsers.parseTriggerSettings(definition, pageData)
            }
            val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
            val isF407Discovery = schemaId == "rusefi-f407-discovery"
            val chunkOffset = if (isF407Discovery) 484 else 488
            val paddedSize = if (isF407Discovery) 1658 else 1686
            val length = paddedSize - chunkOffset
            Logger.d(TAG, "Lendo Trigger Settings rusEFI (Page 0x0000 chunk $chunkOffset..${paddedSize - 1})...")
            val pageData = readConfigChunk(pageId = 0x0000, offset = chunkOffset, length = length)
            val padded = ByteArray(paddedSize)
            pageData.copyInto(padded, destinationOffset = chunkOffset)
            return TriggerSettings.fromRusefiMainPage(padded, schemaId)
        }
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            Logger.d(TAG, "Lendo Trigger Settings MS2 (Page 0x04)...")
            val pageData = readFullPage(
                pageNum = TriggerSettings.MS2_PAGE_NUMBER,
                pageSize = 1024,
                blockSize = 256
            )
            Logger.d(TAG, "Trigger Settings MS2 recebidos: ${pageData.size} bytes")
            return TriggerSettings.fromMs2PageData(pageData)
        }

        requireModernPageLayout("readTriggerSettings")
        Logger.d(TAG, "Lendo Trigger Settings (Page 4)...")
        val pageData = readPage(
            pageNum = TriggerSettings.PAGE_NUMBER.toByte(),
            offset = 0,
            length = TriggerSettings.PAGE_LENGTH
        )
        Logger.d(TAG, "Trigger Settings recebidos: ${pageData.size} bytes")
        return TriggerSettings.fromPageData(pageData)
    }

    // ---- Teste de saídas MegaSpeed (bomba, bicos, bobinas, portas, atuador de lenta) -----------------
    // Regras puras e testadas em MegaSpeedOutputTestGuard. Aqui só há I/O: ler o estado ANTES de cada
    // acionamento, enviar o frame do .ini e manter o watchdog que desliga tudo se ninguém desligar.

    private var megaSpeedTestWatchdog: Job? = null

    /** Só para teste: substitui o prazo do watchdog para não depender de segundos reais. */
    internal var megaSpeedTestWatchdogOverrideMs: Long? = null

    // MS2/Extra 3.4.x usa os mesmos comandos (cmdtest*), a mesma página 4 (testop_*, iacpostest) e o
    // mesmo status3 @80 do MegaSpeed: conferido entre microsquirt.ini 3.4.4 e Atual_MegaSpeedMS2-X.ini.
    /** Algum teste que não o da lenta foi acionado neste client (exige a parada completa). */
    @kotlin.concurrent.Volatile
    private var nonIdleTestUsed = false

    private fun requireMegaSpeedTest() {
        val family = firmwareInfo?.family
        if (family != EcuFamily.MEGASPEED && family != EcuFamily.MS2) {
            throw UnsupportedOperationException("Output test is available only for MegaSpeed and MS2/Extra")
        }
    }

    override suspend fun readMegaSpeedTestStatus(): MegaSpeedTestStatus {
        requireMegaSpeedTest()
        val live = withEcuIo { readLiveData() }
        return MegaSpeedTestStatus.fromOutputChannels(live.rpm, live.outputChannelData)
            ?: throw IllegalStateException("Output block has no status3: cannot confirm test mode")
    }

    override suspend fun readMegaSpeedTestParams(): MegaSpeedTestParams {
        requireMegaSpeedTest()
        val bytes = readConfigChunk(MegaSpeedOutputTest.PARAMS_PAGE, 0, MegaSpeedTestParams.PARAMS_END)
        return MegaSpeedTestParams.fromPage(bytes)
    }

    override suspend fun writeMegaSpeedTestParams(params: MegaSpeedTestParams) {
        requireMegaSpeedTest()
        ensureWritable("writeMegaSpeedTestParams")
        invalidateConfigPageCache()
        // Lê, altera só os campos do teste (preserva outros bits) e grava a faixa 2..10 em RAM, sem burn.
        val current = readConfigChunk(MegaSpeedOutputTest.PARAMS_PAGE, 0, MegaSpeedTestParams.PARAMS_END)
        val updated = params.applyTo(current)
        val region = updated.copyOfRange(MegaSpeedTestParams.OFFSET_OP, MegaSpeedTestParams.PARAMS_END)
        withEcuIo {
            protocol.writeTable(MegaSpeedOutputTest.PARAMS_PAGE, MegaSpeedTestParams.OFFSET_OP, region, EcuFamily.MS2)
        }
        invalidateConfigPageCache()
    }

    override suspend fun readMegaSpeedIdleTestParams(): MegaSpeedIdleTestParams {
        requireMegaSpeedTest()
        invalidateConfigPageCache()
        val bytes = readConfigChunk(MegaSpeedOutputTest.PARAMS_PAGE, MegaSpeedIdleTestParams.OFFSET,
            MegaSpeedIdleTestParams.LENGTH)
        return MegaSpeedIdleTestParams.fromBytes(bytes)
    }

    override suspend fun writeMegaSpeedIdleTestParams(params: MegaSpeedIdleTestParams, pwm: Boolean) {
        requireMegaSpeedTest()
        params.validate(pwm)?.let { throw MegaSpeedTestRefusedException(it) }
        ensureWritable("writeMegaSpeedIdleTestParams")
        invalidateConfigPageCache()
        withEcuIo {
            protocol.writeTable(MegaSpeedOutputTest.PARAMS_PAGE, MegaSpeedIdleTestParams.OFFSET, params.toBytes(),
                EcuFamily.MS2)
        }
        invalidateConfigPageCache()
    }

    override suspend fun executeMegaSpeedTestCommand(command: MegaSpeedTestCommand) {
        requireMegaSpeedTest()
        if (!command.isOff) {
            ensureWritable("MegaSpeed output test: ${command.label}")
            // Estado lido AGORA, não o de um quadro antigo do stream.
            val status = runCatching { readMegaSpeedTestStatus() }.getOrNull()
            val needsParams = command.kind == MegaSpeedTestKind.SPARK || command.kind == MegaSpeedTestKind.INJECTOR
            val params = if (needsParams) runCatching { readMegaSpeedTestParams() }.getOrNull() else null
            when (val decision = MegaSpeedOutputTestGuard.evaluate(command, status, params)) {
                MegaSpeedTestDecision.Allowed -> Unit
                is MegaSpeedTestDecision.Refused -> {
                    Logger.w(TAG, "Teste de saída recusado (${command.label}): ${decision.reason}")
                    throw MegaSpeedTestRefusedException(decision.reason)
                }
            }
        }
        if (!command.isOff && command.kind != MegaSpeedTestKind.IDLE_ACTUATOR) nonIdleTestUsed = true
        sendMegaSpeedTestFrame(command)
        if (command.isOff) {
            // Desligar algo não cancela o watchdog (pode haver outra saída ligada); só STOP_TEST_MODE o encerra.
            if (command == MegaSpeedTestCommand.STOP_TEST_MODE) megaSpeedTestWatchdog?.cancel()
        } else if (command.autoOffMs > 0) {
            armMegaSpeedTestWatchdog(command.autoOffMs)
        }
    }

    override suspend fun emergencyStopMegaSpeedTest(): Int {
        requireMegaSpeedTest()
        megaSpeedTestWatchdog?.cancel()
        return sendMegaSpeedStopAll()
    }

    /**
     * Envia STOP_ALL sem mexer no watchdog. O próprio watchdog chama isto: cancelar o job que está
     * executando faria o envio abortar na primeira suspensão e nada seria desligado.
     */
    private suspend fun sendMegaSpeedStopAll(): Int {
        var failures = 0
        // Tudo é tentado mesmo que um falhe; sem ensureWritable: desligar nunca é bloqueado.
        // MS2/Extra: fora do modo de teste o firmware recusa tudo que não é da lenta (do_testmode) e cada recusa
        // custava ~1,2 s de canal parado (campo 2026-11: 8 falhas, 10 s sem live data). Se só a lenta foi usada
        // nesta conexão, basta devolver a válvula.
        val commands = if (firmwareInfo?.family == EcuFamily.MS2 && !nonIdleTestUsed) {
            listOf(MegaSpeedTestCommand.IDLE_OFF)
        } else {
            MegaSpeedTestCommand.STOP_ALL
        }
        for (command in commands) {
            try {
                sendMegaSpeedTestFrame(command)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                Logger.e(TAG, "Falha ao enviar '${command.label}' na parada de emergência: ${e.message}")
            }
        }
        return failures
    }

    private suspend fun sendMegaSpeedTestFrame(command: MegaSpeedTestCommand) {
        Logger.d(TAG, "Teste MegaSpeed: ${command.label} (0x${command.code.toString(16)})")
        withEcuIo {
            protocol.writeTable(
                tableId = MegaSpeedOutputTest.COMMAND_TABLE,
                offset = MegaSpeedOutputTest.COMMAND_OFFSET,
                data = command.data(),
                family = EcuFamily.MS2,
            )
        }
    }

    /** Se ninguém desligar em [afterMs], desliga TUDO (cada novo acionamento rearma o prazo). */
    private fun armMegaSpeedTestWatchdog(afterMs: Long) {
        megaSpeedTestWatchdog?.cancel()
        megaSpeedTestWatchdog = scope.launch {
            delay(megaSpeedTestWatchdogOverrideMs ?: afterMs)
            Logger.w(TAG, "Watchdog do teste de saídas expirou após ${afterMs}ms: desligando tudo")
            runCatching { sendMegaSpeedStopAll() }
        }
    }

    // ---- Loggers de dente/gatilho/composto (tabelas 0xF0..0xF3) -----------------------------------
    // Protocolo conforme serial.c/ms3_misc.c da MS3: cada leitura de 0xF0..0xF3 zera o DONELOG e, depois
    // de responder, limpa e REARMA a captura. Logo: 1ª leitura arma, espera status3 & 0x02, 2ª leitura
    // devolve o buffer completo. Ler antes de DONELOG reiniciaria a captura em andamento.

    /** Só para teste: intervalo entre consultas de status3 enquanto aguarda o buffer. */
    internal var megaSpeedLogPollMs: Long = 150L

    override suspend fun captureMegaSpeedLog(kind: MegaSpeedLoggerKind, timeoutMs: Long): MegaSpeedLogCapture {
        requireMegaSpeedLogger()
        Logger.d(TAG, "Logger MegaSpeed ${kind.label}: armando (tabela 0x${kind.table.toString(16)})...")
        withEcuIo { protocol.readTable(kind.table, 0, MegaSpeedLogDecoder.BUFFER_SIZE, EcuFamily.MS2) }

        val deadline = MonotonicClock.nowMillis() + timeoutMs
        while (true) {
            val block = withEcuIo { readLiveData() }.outputChannelData
            val status3 = MegaSpeedLiveChannels.status3(block)
                ?: throw IllegalStateException("Output block has no status3: cannot tell whether the logger finished")
            if (status3 and DONELOG_BIT != 0) break
            if (MonotonicClock.nowMillis() >= deadline) {
                throw IllegalStateException(
                    "Logger ${kind.label} did not complete in ${timeoutMs}ms (no RPM pulses or buffer not full)"
                )
            }
            delay(megaSpeedLogPollMs)
        }

        val buffer = withEcuIo { protocol.readTable(kind.table, 0, MegaSpeedLogDecoder.BUFFER_SIZE, EcuFamily.MS2) }
        return MegaSpeedLogDecoder.decode(kind, buffer)
    }

    private fun requireMegaSpeedLogger() {
        if (firmwareInfo?.family != EcuFamily.MEGASPEED) {
            throw UnsupportedOperationException("Tooth logger is available only for MegaSpeed")
        }
    }

    override suspend fun readMegaSpeedConfigView(view: MegaSpeedConfigView): IniConfigView {
        val family = firmwareInfo?.family
        if (family != EcuFamily.MEGASPEED && !(family == EcuFamily.MS2 && view == MegaSpeedConfigView.IDLE)) {
            throw UnsupportedOperationException("Configuration view is available only for MegaSpeed (and idle on MS2)")
        }
        val definition = activeIniDefinition
            ?: throw UnsupportedOperationException("This screen requires the CostaMegaSpeed .ini to be loaded")
        Logger.d(TAG, "Lendo $view MegaSpeed via .ini (páginas ${view.requiredPages.joinToString { formatPageId(it) }})...")
        val pages = view.requiredPages.associateWith { pageId ->
            readFullPage(pageNum = pageId, pageSize = 1024, blockSize = 256)
        }
        return when (view) {
            MegaSpeedConfigView.IDLE -> MegaSpeedIdleConfig.parse(definition, pages)
            MegaSpeedConfigView.PROTECTION -> MegaSpeedProtectionConfig.parse(definition, pages)
            MegaSpeedConfigView.SENSORS -> MegaSpeedSensorsConfig.parse(definition, pages)
        }
    }

    /**
     * Campo do .ini ativo (escalar U08/S08/U16/S16 big-endian ou `bits` de um byte), com a página
     * resolvida para o ID real na ECU. Em campo `bits`, [bitLow]/[bitHigh] delimitam o valor no byte.
     */
    private class MegaSpeedScalar(
        val pageId: Int,
        val offset: Int,
        val width: Int,
        val signed: Boolean,
        val scale: Double,
        val translate: Double,
        val bitLow: Int? = null,
        val bitHigh: Int? = null,
    ) {
        val isBits get() = bitLow != null
        val bitMask get() = ((1 shl (bitHigh!! - bitLow!! + 1)) - 1)
    }

    private fun megaSpeedScalar(name: String, requireWritable: Boolean = true): MegaSpeedScalar {
        if (requireWritable && writableFieldSpec(name) == null) {
            throw IllegalArgumentException("Field not allowed for writing: $name")
        }
        val definition = activeIniDefinition
            ?: throw UnsupportedOperationException("Esta operação requer o .ini da ECU carregado")
        val field = definition.fields.firstOrNull { it.section.equals("Constants", true) && it.name == name }
            ?: throw UnsupportedOperationException("Campo $name ausente no .ini")
        val type = field.dataType.uppercase()
        val pageId = definition.pageDefinitions.getOrNull((field.page ?: 0) - 1)?.resolvedId
            ?: throw UnsupportedOperationException("Page for field $name not resolved")
        val offset = field.offset ?: error("Campo $name sem offset")
        if (field.kind == io.ecucore.definition.IniFieldKind.BITS) {
            require(type == "U08") { "Field $name: bits only supported on U08 ($type)" }
            val low = field.bitLow ?: error("Campo $name sem bit inicial")
            val high = field.bitHigh ?: error("Campo $name sem bit final")
            require(low in 0..high && high <= 7) { "Field $name: invalid bit range" }
            return MegaSpeedScalar(pageId, offset, 1, false, 1.0, 0.0, low, high)
        }
        require(field.kind == io.ecucore.definition.IniFieldKind.SCALAR && type in setOf("S08", "U08", "S16", "U16")) {
            "Field $name is not an 8- or 16-bit scalar ($type)"
        }
        val scale = field.scale ?: 1.0
        require(scale > 0.0) { "Invalid scale for $name" }
        return MegaSpeedScalar(pageId, offset, if (type.endsWith("16")) 2 else 1, type.startsWith("S"), scale, field.translate ?: 0.0)
    }

    private fun requireMegaSpeedForFieldAccess() {
        val family = firmwareInfo?.family
        if (family != EcuFamily.MEGASPEED && family != EcuFamily.MS2) {
            throw UnsupportedOperationException("Configuration fields are available only for MegaSpeed and MS2")
        }
    }

    /** Whitelist de campos escalares graváveis da família conectada. */
    private fun writableFieldSpec(name: String): MegaSpeedWritableField? =
        if (firmwareInfo?.family == EcuFamily.MS2) Ms2WritableFields.byName(name) else MegaSpeedWritableFields.byName(name)

    private class IniCurve(val pageId: Int, val offset: Int, val count: Int, val width: Int, val signed: Boolean, val scale: Double, val translate: Double)

    private fun iniCurve(spec: IniWritableCurve): IniCurve {
        val definition = activeIniDefinition
            ?: throw UnsupportedOperationException("This operation requires a loaded .ini")
        val candidates = definition.fields.filter {
            it.section.equals("Constants", true) && it.name == spec.name && it.kind == io.ecucore.definition.IniFieldKind.ARRAY
        }
        // O parser não avalia `#if`: com duas definições (ex.: tempTable °C/°F) escolhe pela unidade.
        val field = (spec.unitSuffix?.let { suf -> candidates.firstOrNull { it.units?.trim()?.endsWith(suf, true) == true } }
            ?: candidates.firstOrNull())
            ?: throw UnsupportedOperationException("Curva ${spec.name} ausente no .ini")
        val type = field.dataType.uppercase()
        require(type in setOf("S08", "U08", "S16", "U16")) { "Curve ${spec.name}: unsupported type $type" }
        val shape = field.shape ?: error("Curva ${spec.name} sem tamanho")
        require(shape.columns == 1) { "Curve ${spec.name} is not 1D" }
        val pageId = definition.pageDefinitions.getOrNull((field.page ?: 0) - 1)?.resolvedId
            ?: throw UnsupportedOperationException("Page for curve ${spec.name} not resolved")
        val scale = field.scale ?: 1.0
        require(scale > 0.0) { "Invalid scale for ${spec.name}" }
        return IniCurve(pageId, field.offset ?: error("Curva ${spec.name} sem offset"), shape.rows,
            if (type.endsWith("16")) 2 else 1, type.startsWith("S"), scale, field.translate ?: 0.0)
    }

    private fun curveSpec(name: String): IniWritableCurve {
        if (firmwareInfo?.family != EcuFamily.MS2) throw UnsupportedOperationException(".ini curves are available only for MS2")
        return Ms2WritableFields.curveByName(name)
            ?: throw IllegalArgumentException("Curve not allowed for writing: $name")
    }

    override suspend fun readIniCurve(name: String): List<Double> {
        val c = iniCurve(curveSpec(name))
        return IniCurveCodec.decode(readConfigChunk(c.pageId, c.offset, c.count * c.width), c.width, c.signed, c.scale, c.translate)
    }

    override suspend fun writeIniCurve(name: String, values: List<Double>) {
        ensureWritable("writeIniCurve")
        withEcuIo { writeIniCurveUnlocked(name, values) }
    }

    private suspend fun writeIniCurveUnlocked(name: String, values: List<Double>) {
        ensureWritable("writeIniCurve")
        val spec = curveSpec(name)
        val c = iniCurve(spec)
        require(values.size == c.count) { "${spec.label}: esperado ${c.count} pontos, recebido ${values.size}" }
        values.forEach {
            require(it.isFinite() && it >= spec.min && it <= spec.max) {
                "${spec.label}: valor $it fora do limite permitido (${spec.min}..${spec.max} ${spec.unit})"
            }
        }
        val newBytes = IniCurveCodec.encode(values, c.width, c.signed, c.scale, c.translate)
        val current = readConfigChunk(c.pageId, c.offset, newBytes.size)
        val first = newBytes.indices.firstOrNull { current[it] != newBytes[it] }
        if (first == null) {
            Logger.d(TAG, "Curva $name já está igual; nada a gravar")
            return
        }
        val last = newBytes.indices.last { current[it] != newBytes[it] }
        val data = newBytes.copyOfRange(first, last + 1)
        Logger.d(TAG, "Gravando curva $name tabela=0x${c.pageId.toString(16)} off=${c.offset + first} len=${data.size}")
        writeMsTableVerified(
            TableRegions(listOf(TableRegion(c.pageId, c.offset + first, data)), setOf(c.pageId)),
            "Curva $name",
        )
    }

    override suspend fun readMegaSpeedFieldValues(fields: List<String>): Map<String, Double> {
        requireMegaSpeedForFieldAccess()
        return fields.associateWith { name ->
            val f = megaSpeedScalar(name)
            val bytes = readConfigChunk(f.pageId, f.offset, f.width)
            if (f.isBits) {
                return@associateWith (((bytes[0].toInt() and 0xFF) shr f.bitLow!!) and f.bitMask).toDouble()
            }
            var raw = if (f.width == 2) ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF) else bytes[0].toInt() and 0xFF
            if (f.signed && raw >= (1 shl (8 * f.width - 1))) raw -= 1 shl (8 * f.width)
            (raw + f.translate) * f.scale
        }
    }

    override suspend fun writeMegaSpeedConfigField(field: String, value: Double) {
        ensureWritable("writeMegaSpeedConfigField")
        withEcuIo { writeMegaSpeedConfigFieldUnlocked(field, value) }
    }

    private suspend fun writeMegaSpeedConfigFieldUnlocked(field: String, value: Double) {
        ensureWritable("writeMegaSpeedConfigField")
        requireMegaSpeedForFieldAccess()
        invalidateConfigPageCache() // lê o valor atual direto da ECU antes de decidir o que gravar
        val spec = writableFieldSpec(field)
            ?: throw IllegalArgumentException("Field not allowed for writing: $field")
        require(value.isFinite() && value >= spec.min && value <= spec.max) {
            "${spec.label}: valor ${value} fora do limite permitido (${spec.min}..${spec.max} ${spec.unit})"
        }
        val f = megaSpeedScalar(field)
        val current = readConfigChunk(f.pageId, f.offset, f.width)
        val raw: Int
        val newBytes: ByteArray
        if (f.isBits) {
            val bits = kotlin.math.round(value).toInt()
            require(bits in 0..f.bitMask) { "${spec.label}: valor fora do alcance do campo" }
            raw = bits
            // Os demais bits do byte (ex.: outros RevLimOption_*) são preservados a partir da leitura.
            val keep = (f.bitMask shl f.bitLow!!).inv()
            newBytes = byteArrayOf((((current[0].toInt() and 0xFF) and keep) or (bits shl f.bitLow)).toByte())
        } else {
            raw = kotlin.math.round(value / f.scale - f.translate).toInt()
            val range = if (f.signed) -(1 shl (8 * f.width - 1)) until (1 shl (8 * f.width - 1)) else 0 until (1 shl (8 * f.width))
            require(raw in range) { "${spec.label}: valor fora do alcance do campo" }
            newBytes = if (f.width == 2) {
                byteArrayOf(((raw shr 8) and 0xFF).toByte(), (raw and 0xFF).toByte())
            } else {
                byteArrayOf((raw and 0xFF).toByte())
            }
        }
        writeMegaSpeedChangedBytes(f, current, newBytes, "$field=$value (raw=$raw)", "MegaSpeed $field")
    }

    /** Igual ao TunerStudio: só os bytes que mudaram vão para a ECU, com releitura de conferência e burn. */
    private suspend fun writeMegaSpeedChangedBytes(
        f: MegaSpeedScalar,
        current: ByteArray,
        newBytes: ByteArray,
        description: String,
        label: String,
    ) {
        val indices = newBytes.indices
        val first = indices.firstOrNull { current[it] != newBytes[it] }
        if (first == null) {
            Logger.d(TAG, "MegaSpeed $description já gravado; nada a gravar")
            return
        }
        val last = indices.last { current[it] != newBytes[it] }
        val data = newBytes.copyOfRange(first, last + 1)
        Logger.d(TAG, "Gravando MegaSpeed $description tabela=0x${f.pageId.toString(16)} off=${f.offset + first} len=${data.size}")
        writeMsTableVerified(
            TableRegions(listOf(TableRegion(f.pageId, f.offset + first, data)), setOf(f.pageId)),
            label,
        )
    }

    /**
     * Campos do antifurto no .ini ativo e os vizinhos do espaço livre; recusa se algum não estiver
     * onde a trava espera, para nunca gravar em outro lugar.
     */
    private fun requireMegaSpeedAntiTheftLayout() {
        requireMegaSpeedForFieldAccess()
        for (expected in MegaSpeedAntiTheft.ALL_FIELDS + MegaSpeedAntiTheft.STASH_NEIGHBORS) {
            val f = try {
                megaSpeedScalar(expected.name, requireWritable = false)
            } catch (e: IllegalArgumentException) {
                throw UnsupportedOperationException("Antifurto: ${expected.name} inválido no .ini (${e.message})")
            } catch (e: IllegalStateException) {
                throw UnsupportedOperationException("Antifurto: ${expected.name} inválido no .ini (${e.message})")
            }
            val shapeMatches = if (expected.isBits) {
                f.bitLow == expected.bitLow && f.bitHigh == expected.bitLow!! + expected.bitCount - 1
            } else {
                !f.isBits && f.width == expected.width && (!expected.signed || f.signed)
            }
            if (f.pageId != MegaSpeedAntiTheft.TABLE_ID || f.offset != expected.offset || !shapeMatches) {
                throw UnsupportedOperationException("Antifurto: ${expected.name} do .ini não confere com o esperado")
            }
        }
    }

    override suspend fun readAntiTheftLocked(): Boolean = when (firmwareInfo?.family) {
        EcuFamily.MEGASPEED -> readMegaSpeedAntiTheft().locked
        EcuFamily.SPEEDUINO -> readSpeeduinoAntiTheft().locked
        else -> throw UnsupportedOperationException("Antifurto disponível apenas para MegaSpeed e Speeduino")
    }

    override suspend fun lockAntiTheft(): Int {
        ensureWritable(EcuAntiTheft.OP_LOCK)
        return when (firmwareInfo?.family) {
            EcuFamily.MEGASPEED -> lockMegaSpeedAntiTheft()
            EcuFamily.SPEEDUINO -> lockSpeeduinoAntiTheft()
            else -> throw UnsupportedOperationException("Antifurto disponível apenas para MegaSpeed e Speeduino")
        }
    }

    override suspend fun unlockAntiTheft(originalRaw: Int?) {
        ensureWritable(EcuAntiTheft.OP_UNLOCK)
        when (firmwareInfo?.family) {
            EcuFamily.MEGASPEED -> unlockMegaSpeedAntiTheft(originalRaw)
            EcuFamily.SPEEDUINO -> unlockSpeeduinoAntiTheft(originalRaw)
            else -> throw UnsupportedOperationException("Antifurto disponível apenas para MegaSpeed e Speeduino")
        }
    }

    /** Travada, a ECU corta a injeção com o motor girando também: trava-se só com o carro parado. */
    private suspend fun requireEngineStoppedForAntiTheft() {
        val rpm = withEcuIo { readLiveData() }.rpm
        check(rpm == 0) { "Anti-theft: turn the engine off to lock (current speed $rpm RPM)" }
    }

    private class MegaSpeedAntiTheftState(val marker: Int, val revLimit: Int, val optionsByte: Int) {
        val locked get() = MegaSpeedAntiTheft.isLocked(marker)
    }

    private suspend fun readMegaSpeedAntiTheft(): MegaSpeedAntiTheftState {
        requireMegaSpeedAntiTheftLayout()
        // Estado do antifurto é crítico de segurança: sempre lido da ECU, nunca do cache.
        invalidateConfigPageCache()
        val stash = readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, MegaSpeedAntiTheft.MARKER_OFFSET, MegaSpeedAntiTheft.STASH_LENGTH)
        return MegaSpeedAntiTheftState(
            marker = stash[0].toInt() and 0xFF,
            revLimit = MegaSpeedAntiTheft.decode(readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, MegaSpeedAntiTheft.REV_LIMIT.offset, 2)),
            optionsByte = readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, MegaSpeedAntiTheft.OPTIONS_OFFSET, 1)[0].toInt() and 0xFF,
        )
    }

    /** Grava e confere na RAM, sem burn: a trava/destrava queima a tabela uma vez só no fim ([burnMegaSpeedAntiTheft]). */
    private suspend fun writeMegaSpeedAntiTheftBytes(offset: Int, data: ByteArray, label: String) {
        val current = readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, offset, data.size)
        if (current.contentEquals(data)) return
        writeMsTableVerified(
            TableRegions(listOf(TableRegion(MegaSpeedAntiTheft.TABLE_ID, offset, data)), emptySet()),
            "MegaSpeed antifurto ($label)",
        )
    }

    /**
     * Achado de campo 2026-11 (MegaSpeed via Wi-Fi): o ACK do 'b' chegou como lixo (`0x0D0A` lido
     * como tamanho, "Response too large: 3338 bytes") depois de a ECU já ter aplicado a trava. A
     * exceção abortava a sequência no meio e o app achava que não tinha travado. O burn é
     * idempotente: com a RAM já conferida, um ACK ilegível é repetido após limpar o buffer.
     */
    private suspend fun burnMegaSpeedAntiTheft(label: String) {
        var lastError: Exception? = null
        repeat(ANTI_THEFT_BURN_MAX_ATTEMPTS) { attempt ->
            try {
                protocol.burnTable(MegaSpeedAntiTheft.TABLE_ID, EcuFamily.MS3)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Logger.w(TAG, "Antifurto ($label): burn ${attempt + 1}/$ANTI_THEFT_BURN_MAX_ATTEMPTS falhou: ${e.message}")
                delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS)
                runCatching { connection.clearInputBuffer() }
            }
        }
        throw Exception("Antifurto ($label): gravado na RAM, mas o burn não confirmou: ${lastError?.message}", lastError)
    }

    private suspend fun readAntiTheftOptionsByte(): Int =
        readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, MegaSpeedAntiTheft.OPTIONS_OFFSET, 1)[0].toInt() and 0xFF

    /**
     * Originais antes da assinatura: ela é o que diz "travada", então só entra com os originais já
     * gravados. Depois as opções e, por último, o limite em 0.
     */
    private suspend fun lockMegaSpeedAntiTheft(): Int {
        val state = readMegaSpeedAntiTheft()
        requireEngineStoppedForAntiTheft()
        check(!state.locked) { "Antifurto: a ECU já está travada" }
        require(state.revLimit != MegaSpeedAntiTheft.LOCKED_REV_LIMIT) {
            "Antifurto: o limitador de giro (${MegaSpeedAntiTheft.REV_LIMIT.name}) já está em 0 RPM; confira a configuração"
        }
        val options = state.optionsByte
        val original = MegaSpeedAntiTheft.Original(
            revLimit = state.revLimit,
            cltBased = MegaSpeedAntiTheft.REV_LIMIT_CLT_BASED.read(options),
            fuelProg = MegaSpeedAntiTheft.REV_LIMIT_FUEL_PROG.read(options),
            fuelCut = MegaSpeedAntiTheft.REV_LIMIT_FUEL_CUT.read(options),
        )
        writeMegaSpeedAntiTheftBytes(
            MegaSpeedAntiTheft.MARKER_OFFSET,
            byteArrayOf(original.markerByte().toByte()) + MegaSpeedAntiTheft.encode(original.revLimit),
            "assinatura e original",
        )
        var locked = MegaSpeedAntiTheft.REV_LIMIT_CLT_BASED.write(options, MegaSpeedAntiTheft.LOCKED_CLT_BASED)
        locked = MegaSpeedAntiTheft.REV_LIMIT_FUEL_PROG.write(locked, MegaSpeedAntiTheft.LOCKED_FUEL_PROG)
        locked = MegaSpeedAntiTheft.REV_LIMIT_FUEL_CUT.write(locked, MegaSpeedAntiTheft.LOCKED_FUEL_CUT)
        writeMegaSpeedAntiTheftBytes(MegaSpeedAntiTheft.OPTIONS_OFFSET, byteArrayOf(locked.toByte()), "opções do limitador")
        writeMegaSpeedAntiTheftBytes(
            MegaSpeedAntiTheft.REV_LIMIT.offset,
            MegaSpeedAntiTheft.encode(MegaSpeedAntiTheft.LOCKED_REV_LIMIT),
            "limite em 0 RPM",
        )
        burnMegaSpeedAntiTheft("travar")
        return original.toRaw()
    }

    /** Devolve o limite e as opções e só então apaga a assinatura: interrompido no meio, continua travada. */
    private suspend fun unlockMegaSpeedAntiTheft(originalRaw: Int?) {
        val state = readMegaSpeedAntiTheft()
        if (!state.locked) {
            // RAM já destravada: queima mesmo assim, porque uma destrava anterior pode ter parado
            // no burn e deixado a flash travada (voltaria a travar no próximo liga/desliga).
            Logger.d(TAG, "Antifurto: ECU já destravada na RAM; só confirma o burn")
            burnMegaSpeedAntiTheft("destravar (só burn)")
            return
        }
        val stash = readConfigChunk(MegaSpeedAntiTheft.TABLE_ID, MegaSpeedAntiTheft.MARKER_OFFSET, MegaSpeedAntiTheft.STASH_LENGTH)
        val original = if (originalRaw != null) {
            MegaSpeedAntiTheft.Original.fromRaw(originalRaw)
        } else {
            MegaSpeedAntiTheft.Original.fromStored(
                markerByte = state.marker,
                revLimit = MegaSpeedAntiTheft.decode(stash, 1) and 0xFFFF,
            )
        }
        writeMegaSpeedAntiTheftBytes(
            MegaSpeedAntiTheft.REV_LIMIT.offset,
            MegaSpeedAntiTheft.encode(original.revLimit),
            "limite original",
        )
        var options = readAntiTheftOptionsByte()
        options = MegaSpeedAntiTheft.REV_LIMIT_CLT_BASED.write(options, original.cltBased)
        options = MegaSpeedAntiTheft.REV_LIMIT_FUEL_PROG.write(options, original.fuelProg)
        options = MegaSpeedAntiTheft.REV_LIMIT_FUEL_CUT.write(options, original.fuelCut)
        writeMegaSpeedAntiTheftBytes(MegaSpeedAntiTheft.OPTIONS_OFFSET, byteArrayOf(options.toByte()), "opções originais")
        writeMegaSpeedAntiTheftBytes(MegaSpeedAntiTheft.MARKER_OFFSET, ByteArray(MegaSpeedAntiTheft.STASH_LENGTH), "apaga assinatura")
        burnMegaSpeedAntiTheft("destravar")
    }

    private class SpeeduinoAntiTheftState(val marker: Int, val revLimitStored: Int, val protectMinRpmStored: Int) {
        val locked get() = SpeeduinoAntiTheft.isLocked(marker)
    }

    /** Campos do antifurto no .ini ativo; recusa se algum não estiver onde a trava espera. */
    private fun requireSpeeduinoAntiTheftLayout() {
        for (expected in SpeeduinoAntiTheft.ALL_FIELDS) {
            val name = expected.name
            val f = try {
                megaSpeedScalar(name, requireWritable = false)
            } catch (e: IllegalArgumentException) {
                throw UnsupportedOperationException("Antifurto: $name inválido no .ini (${e.message})")
            } catch (e: IllegalStateException) {
                throw UnsupportedOperationException("Antifurto: $name inválido no .ini (${e.message})")
            }
            val bitsMatch = if (expected.isBits) {
                f.bitLow == expected.bitLow && f.bitHigh == expected.bitLow!! + expected.bitCount - 1
            } else {
                !f.isBits && !f.signed
            }
            if (f.pageId != expected.page || f.offset != expected.offset || f.width != 1 || !bitsMatch) {
                throw UnsupportedOperationException("Antifurto: $name do .ini não confere com o esperado")
            }
        }
    }

    private suspend fun readSpeeduinoByte(field: SpeeduinoAntiTheft.Field): Int =
        readConfigChunk(field.page, field.offset, 1)[0].toInt() and 0xFF

    private suspend fun readSpeeduinoAntiTheft(): SpeeduinoAntiTheftState {
        requireSpeeduinoAntiTheftLayout()
        val stash = readConfigChunk(SpeeduinoAntiTheft.MARKER_FIELD.page, SpeeduinoAntiTheft.MARKER_FIELD.offset, 2)
        return SpeeduinoAntiTheftState(
            marker = stash[0].toInt() and 0xFF,
            revLimitStored = stash[1].toInt() and 0xFF,
            protectMinRpmStored = readSpeeduinoByte(SpeeduinoAntiTheft.PROTECT_MIN_RPM_ORIGINAL_FIELD),
        )
    }

    private suspend fun writeSpeeduinoAntiTheftBytes(page: Int, offset: Int, data: ByteArray, label: String) {
        writeConfigPageVerified(pageNum = page.toByte(), offset = offset, data = data, label = label)
        invalidateCachedPage(page)
        burnConfigGuarded()
    }

    /** Grava o campo (bits sem mexer nos vizinhos do mesmo byte); pula se já estiver no valor. */
    private suspend fun writeSpeeduinoAntiTheftField(field: SpeeduinoAntiTheft.Field, value: Int, label: String) {
        val current = readSpeeduinoByte(field)
        val updated = field.write(current, value)
        if (updated == current) return
        writeSpeeduinoAntiTheftBytes(field.page, field.offset, byteArrayOf(updated.toByte()), "Speeduino antifurto ($label)")
    }

    /**
     * Originais antes da assinatura: ela é o que diz "travada", então só entra com os originais já
     * gravados. Depois os campos, com o limite em 0 por último.
     */
    private suspend fun lockSpeeduinoAntiTheft(): Int {
        val state = readSpeeduinoAntiTheft()
        requireEngineStoppedForAntiTheft()
        check(!state.locked) { "Antifurto: a ECU já está travada" }
        val revLimit = readSpeeduinoByte(SpeeduinoAntiTheft.REV_LIMIT)
        require(revLimit != SpeeduinoAntiTheft.LOCKED_REV_LIMIT) {
            "Antifurto: o limitador de giro (${SpeeduinoAntiTheft.REV_LIMIT.name}) já está em 0 RPM; confira a configuração"
        }
        val original = SpeeduinoAntiTheft.Original(
            revLimit = revLimit,
            protectMinRpm = readSpeeduinoByte(SpeeduinoAntiTheft.PROTECT_MIN_RPM),
            protectType = SpeeduinoAntiTheft.PROTECT_TYPE.read(readSpeeduinoByte(SpeeduinoAntiTheft.PROTECT_TYPE)),
            revMode = SpeeduinoAntiTheft.REV_MODE.read(readSpeeduinoByte(SpeeduinoAntiTheft.REV_MODE)),
            cutType = SpeeduinoAntiTheft.CUT_TYPE.read(readSpeeduinoByte(SpeeduinoAntiTheft.CUT_TYPE)),
        )
        writeSpeeduinoAntiTheftBytes(
            SpeeduinoAntiTheft.PROTECT_MIN_RPM_ORIGINAL_FIELD.page,
            SpeeduinoAntiTheft.PROTECT_MIN_RPM_ORIGINAL_FIELD.offset,
            byteArrayOf(original.protectMinRpm.toByte()),
            "Speeduino antifurto (rotação mínima da proteção original)",
        )
        writeSpeeduinoAntiTheftBytes(
            SpeeduinoAntiTheft.MARKER_FIELD.page,
            SpeeduinoAntiTheft.MARKER_FIELD.offset,
            byteArrayOf(original.markerByte().toByte(), original.revLimit.toByte()),
            "Speeduino antifurto (assinatura)",
        )
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.CUT_TYPE, SpeeduinoAntiTheft.LOCKED_CUT_TYPE, "corte total")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.PROTECT_TYPE, SpeeduinoAntiTheft.LOCKED_PROTECT_TYPE, "corta faísca e injeção")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.REV_MODE, SpeeduinoAntiTheft.LOCKED_REV_MODE, "limite fixo")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.PROTECT_MIN_RPM, SpeeduinoAntiTheft.LOCKED_PROTECT_MIN_RPM, "proteção desde 0 RPM")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.REV_LIMIT, SpeeduinoAntiTheft.LOCKED_REV_LIMIT, "travar")
        return original.toRaw()
    }

    /** Campos de volta aos originais e só então a assinatura apagada, pelo mesmo motivo da trava. */
    private suspend fun unlockSpeeduinoAntiTheft(originalRaw: Int?) {
        val state = readSpeeduinoAntiTheft()
        if (!state.locked) {
            // Destrava anterior pode ter parado no burn: conclui só o que esta conexão gravou e não
            // queimou. Sem pendência não grava nada.
            if (writeLedger.pending().isNotEmpty()) {
                Logger.d(TAG, "Antifurto: ECU já destravada na RAM; conclui o burn pendente")
                burnConfigGuarded()
            } else {
                Logger.d(TAG, "Antifurto: ECU já destravada; nada a gravar")
            }
            return
        }
        val original = try {
            originalRaw?.let { SpeeduinoAntiTheft.Original.fromRaw(it) }
                ?: SpeeduinoAntiTheft.Original.fromStored(state.marker, state.revLimitStored, state.protectMinRpmStored)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Antifurto: ${e.message}", e)
        }
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.REV_LIMIT, original.revLimit, "destravar")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.PROTECT_MIN_RPM, original.protectMinRpm, "rotação mínima da proteção")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.REV_MODE, original.revMode, "modo do limitador")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.PROTECT_TYPE, original.protectType, "tipo de proteção")
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.CUT_TYPE, original.cutType, "tipo de corte")
        writeSpeeduinoAntiTheftBytes(
            SpeeduinoAntiTheft.MARKER_FIELD.page,
            SpeeduinoAntiTheft.MARKER_FIELD.offset,
            byteArrayOf(0, 0),
            "Speeduino antifurto (limpar assinatura)",
        )
        writeSpeeduinoAntiTheftField(SpeeduinoAntiTheft.PROTECT_MIN_RPM_ORIGINAL_FIELD, 0, "limpar rotação mínima original")
    }

    override suspend fun readRusefiInputOutputSnapshot(): RusefiInputOutputSnapshot {
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            // MegaSpeed reaproveita o contêiner de snapshot do rusEFI: a pinagem vem do .ini ativo.
            val definition = activeIniDefinition
                ?: throw UnsupportedOperationException("MegaSpeed pinout requires the CostaMegaSpeed .ini to be loaded")
            Logger.d(TAG, "Lendo pinagem MegaSpeed via .ini (páginas ${MegaSpeedIoConfig.REQUIRED_PAGES.joinToString { formatPageId(it) }})...")
            val pages = MegaSpeedIoConfig.REQUIRED_PAGES.associateWith { pageId ->
                readFullPage(pageNum = pageId, pageSize = 1024, blockSize = 256)
            }
            return MegaSpeedIoConfig.parse(definition, pages)
        }
        if (firmwareInfo?.family != EcuFamily.RUSEFI) {
            throw UnsupportedOperationException("I/O snapshot is available only for rusEFI")
        }
        activeIniDefinition?.let { definition ->
            val length = RusefiIniUiParsers.requiredBytesForInputOutput(definition)
            Logger.d(TAG, "Lendo rusEFI Input/Output snapshot via .ini (Page 0x0000 chunk 0..${length - 1})...")
            val pageData = readConfigChunk(pageId = 0x0000, offset = 0, length = length)
            return RusefiIniUiParsers.parseInputOutputSnapshot(definition, pageData)
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val chunkOffset = if (isF407Discovery) 52 else 56
        val paddedSize = if (isF407Discovery) 1640 else 1668
        val length = paddedSize - chunkOffset
        Logger.d(TAG, "Lendo rusEFI Input/Output snapshot (Page 0x0000 chunk $chunkOffset..${paddedSize - 1})...")
        val pageData = readConfigChunk(pageId = 0x0000, offset = chunkOffset, length = length)
        val padded = ByteArray(paddedSize)
        pageData.copyInto(padded, destinationOffset = chunkOffset)
        return RusefiInputOutputConfig.fromMainPage(padded, schemaId)
    }

    /**
     * Lê configuração do Secondary Serial (Page 9, offset 0)
     */
    override suspend fun readSecondarySerialConfig(): SecondarySerialConfig = withContext(Dispatchers.IO) {
        requireModernPageLayout("readSecondarySerialConfig")
        Logger.d(TAG, "Lendo Secondary Serial Config (Page 9)...")
        val data = readPage(
            pageNum = SecondarySerialConfig.PAGE_NUMBER.toByte(),
            offset = SecondarySerialConfig.OFFSET,
            length = 1
        )
        val value = data.firstOrNull()?.toInt()?.and(0xFF) ?: 0
        SecondarySerialConfig.fromByte(value)
    }

    /**
     * Lê Engine Protection/Limiters (Page 6)
     */
    override suspend fun readEngineProtectionConfig(): EngineProtectionConfig {
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            throw UnsupportedOperationException("rusEFI Engine Protection is not mapped in this version")
        }
        Logger.d(TAG, "Lendo Engine Protection (Page 6)...")
        val pageData = readPage(
            pageNum = EngineProtectionMapper.PAGE_NUMBER.toByte(),
            offset = 0,
            length = EngineProtectionMapper.PAGE_SIZE
        )
        val era = firmwareInfo?.era ?: FirmwareEra.MODERN_2025
        val base = EngineProtectionMapper.fromPage(pageData, era)
        if (!era.isModern()) return base
        // Os demais campos moram nas páginas 1, 4, 9 e 10; falha aqui não pode quebrar a leitura da
        // página 6 (a config volta com extendedPagesLoaded=false e as páginas extras não são gravadas).
        return runCatching {
            val page1 = readPage(EngineProtectionMapper.CUT_TYPE_PAGE_NUMBER, 0, EngineProtectionMapper.CUT_TYPE_PAGE_SIZE)
            val page4 = readPage(EngineProtectionMapper.RPM_PAGE_NUMBER, 0, EngineProtectionMapper.RPM_PAGE_SIZE)
            val page9 = readPage(EngineProtectionMapper.HARD_REV_MODE_PAGE_NUMBER, 0, EngineProtectionMapper.HARD_REV_MODE_PAGE_SIZE)
            val page10 = readPage(EngineProtectionMapper.OIL_PAGE_NUMBER, 0, EngineProtectionMapper.OIL_PAGE_SIZE)
            EngineProtectionMapper.withExtendedPages(
                base, era, page1, page4, page9, page10,
                hasPage9 = EngineProtectionMapper.hasPage9Protection(era, activeIniDefinition),
            )
        }.getOrElse {
            noteSwallowed("engine_protection_pages", it)
            base
        }
    }

    /**
     * Lê correções AFR/O2 em malha fechada (Page 6)
     */
    override suspend fun readClosedLoopCorrectionConfig(): ClosedLoopCorrectionConfig {
        val era = firmwareInfo?.era ?: FirmwareEra.MODERN_2025
        if (!ClosedLoopCorrectionMapper.isSupported(era)) {
            throw UnsupportedOperationException("Correcoes AFR/O2 requerem firmware Speeduino moderno")
        }
        Logger.d(TAG, "Lendo Closed Loop Corrections (Page 6)...")
        val pageData = readPage(
            pageNum = ClosedLoopCorrectionMapper.PAGE_NUMBER.toByte(),
            offset = 0,
            length = ClosedLoopCorrectionMapper.PAGE_SIZE
        )
        val base = ClosedLoopCorrectionMapper.fromPage(pageData, era)
        if (!ClosedLoopCorrectionMapper.hasMapWindowPage(era)) return base
        // A janela de MAP (egoMAPMax/Min) mora na página 9; falhar aqui falha a leitura inteira, senão
        // a gravação seguinte escreveria 0 nesses campos.
        val page9 = readPage(
            pageNum = ClosedLoopCorrectionMapper.MAP_WINDOW_PAGE_NUMBER.toByte(),
            offset = 0,
            length = ClosedLoopCorrectionMapper.MAP_WINDOW_PAGE_SIZE
        )
        return ClosedLoopCorrectionMapper.withMapWindow(base, page9)
    }

    /**
     * Grava Engine Protection/Limiters (Page 6) + Burn
     */
    override suspend fun writeEngineProtectionConfig(config: EngineProtectionConfig, burn: Boolean) {
        ensureWritable("writeEngineProtectionConfig")
        withEcuIo { writeEngineProtectionConfigUnlocked(config, burn) }
    }

    private suspend fun writeEngineProtectionConfigUnlocked(config: EngineProtectionConfig, burn: Boolean) {
        ensureWritable("writeEngineProtectionConfig")
        requireSpeeduinoLayout("writeEngineProtectionConfig")
        ConfigValidator.requireValid(ConfigValidator.validateEngineProtection(config))
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            throw UnsupportedOperationException("rusEFI Engine Protection is not mapped in this version")
        }
        Logger.d(TAG, "Gravando Engine Protection (Page 6)...")
        val basePage = readPage(
            pageNum = EngineProtectionMapper.PAGE_NUMBER.toByte(),
            offset = 0,
            length = EngineProtectionMapper.PAGE_SIZE
        )
        val era = firmwareInfo?.era ?: FirmwareEra.MODERN_2025
        val updatedData = EngineProtectionMapper.applyToPage(basePage, config)
        writeOwnedConfigPage(
            EngineProtectionMapper.PAGE_NUMBER, 0, basePage, updatedData,
            EngineProtectionMapper.PAGE6_OWNED_OFFSETS, "Engine Protection", SpeeduinoLayoutExpectations.ENGINE_PROTECTION,
        )
        // Páginas 1/4/9/10 só são tocadas se a config foi lida delas (extendedPagesLoaded): sem isso os
        // campos estariam em valor padrão e a gravação zeraria limites que o app nunca viu.
        if (era.isModern() && config.extendedPagesLoaded) {
            writeEngineProtectionExtraPage(EngineProtectionMapper.CUT_TYPE_PAGE_NUMBER, EngineProtectionMapper.CUT_TYPE_PAGE_SIZE, EngineProtectionMapper.PAGE1_OWNED_OFFSETS, burn) {
                EngineProtectionMapper.applyToPage1(it, config)
            }
            writeEngineProtectionExtraPage(EngineProtectionMapper.RPM_PAGE_NUMBER, EngineProtectionMapper.RPM_PAGE_SIZE, EngineProtectionMapper.PAGE4_OWNED_OFFSETS, burn) {
                EngineProtectionMapper.applyToPage4(it, config)
            }
            val hasPage9 = EngineProtectionMapper.hasPage9Protection(era, activeIniDefinition)
            if (hasPage9) {
                writeEngineProtectionExtraPage(EngineProtectionMapper.HARD_REV_MODE_PAGE_NUMBER, EngineProtectionMapper.HARD_REV_MODE_PAGE_SIZE, EngineProtectionMapper.PAGE9_OWNED_OFFSETS, burn) {
                    EngineProtectionMapper.applyToPage9(it, config, era, hasPage9)
                }
            }
            writeEngineProtectionExtraPage(EngineProtectionMapper.OIL_PAGE_NUMBER, EngineProtectionMapper.OIL_PAGE_SIZE, EngineProtectionMapper.PAGE10_OWNED_OFFSETS, burn) {
                EngineProtectionMapper.applyToPage10(it, config)
            }
        }
        if (burn) {
            delay(300)
            burnConfigGuarded()
            Logger.d(TAG, "Engine Protection gravado e burn executado")
        } else {
            Logger.d(TAG, "Engine Protection gravado (sem burn)")
        }
    }

    private suspend fun writeEngineProtectionExtraPage(
        pageNum: Int,
        size: Int,
        owned: Set<Int>,
        burn: Boolean,
        transform: (ByteArray) -> ByteArray,
    ) {
        val before = readPage(pageNum = pageNum, offset = 0, length = size)
        val updated = transform(before)
        writeOwnedConfigPage(pageNum, 0, before, updated, owned, "Engine Protection page $pageNum", SpeeduinoLayoutExpectations.ENGINE_PROTECTION)
        if (burn) {
            delay(200)
            burnConfigGuarded()
        }
    }

    /**
     * Grava correções AFR/O2 em malha fechada (Page 6) + Burn
     */
    override suspend fun writeClosedLoopCorrectionConfig(config: ClosedLoopCorrectionConfig, burn: Boolean) {
        ensureWritable("writeClosedLoopCorrectionConfig")
        withEcuIo { writeClosedLoopCorrectionConfigUnlocked(config, burn) }
    }

    private suspend fun writeClosedLoopCorrectionConfigUnlocked(config: ClosedLoopCorrectionConfig, burn: Boolean) {
        ensureWritable("writeClosedLoopCorrectionConfig")
        val era = firmwareInfo?.era ?: FirmwareEra.MODERN_2025
        if (!ClosedLoopCorrectionMapper.isSupported(era)) {
            throw UnsupportedOperationException("Correcoes AFR/O2 requerem firmware Speeduino moderno")
        }
        Logger.d(TAG, "Gravando Closed Loop Corrections (Page 6)...")
        val basePage = readPage(
            pageNum = ClosedLoopCorrectionMapper.PAGE_NUMBER.toByte(),
            offset = 0,
            length = ClosedLoopCorrectionMapper.PAGE_SIZE
        )
        val updatedData = ClosedLoopCorrectionMapper.applyToPage(basePage, config, era)
        writeOwnedConfigPage(
            ClosedLoopCorrectionMapper.PAGE_NUMBER, 0, basePage, updatedData,
            ClosedLoopCorrectionMapper.PAGE6_OWNED_OFFSETS, "Closed Loop Corrections", SpeeduinoLayoutExpectations.CLOSED_LOOP,
        )
        if (ClosedLoopCorrectionMapper.hasMapWindowPage(era)) {
            val basePage9 = readPage(
                pageNum = ClosedLoopCorrectionMapper.MAP_WINDOW_PAGE_NUMBER.toByte(),
                offset = 0,
                length = ClosedLoopCorrectionMapper.MAP_WINDOW_PAGE_SIZE
            )
            writeOwnedConfigPage(
                ClosedLoopCorrectionMapper.MAP_WINDOW_PAGE_NUMBER, 0, basePage9,
                ClosedLoopCorrectionMapper.applyMapWindowToPage9(basePage9, config),
                ClosedLoopCorrectionMapper.PAGE9_OWNED_OFFSETS, "Closed Loop Corrections MAP window",
                SpeeduinoLayoutExpectations.CLOSED_LOOP,
            )
        }
        if (burn) {
            delay(300)
            burnConfigGuarded()
            Logger.d(TAG, "Closed Loop Corrections gravadas e burn executado")
        } else {
            Logger.d(TAG, "Closed Loop Corrections gravadas (sem burn)")
        }
    }

    /**
     * Grava Trigger Settings (Page 4) + Burn
     */
    override suspend fun writeTriggerSettings(settings: TriggerSettings, burn: Boolean) {
        ensureWritable("writeTriggerSettings")
        withEcuIo { writeTriggerSettingsUnlocked(settings, burn) }
    }

    private suspend fun writeTriggerSettingsUnlocked(settings: TriggerSettings, burn: Boolean) {
        ensureWritable("writeTriggerSettings")
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO) requireModernPageLayout("writeTriggerSettings")
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            throw UnsupportedOperationException("rusEFI Trigger Settings are not mapped in this version")
        }
        val isMs2Trigger = firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED
        ConfigValidator.requireValid(ConfigValidator.validateTrigger(settings, ms2 = isMs2Trigger))
        if (isMs2Trigger) {
            Logger.d(TAG, "Gravando Trigger Settings MS2 (Page 0x04)...")
            val basePage = readFullPage(
                pageNum = TriggerSettings.MS2_PAGE_NUMBER,
                pageSize = 1024,
                blockSize = 256
            )
            val updatedData = settings.toMs2PageData(basePage)
            val changed = updatedData.indices.filter { it >= basePage.size || updatedData[it] != basePage[it] }.toSet()
            val tableId = TriggerSettings.MS2_PAGE_NUMBER.toInt() and 0xFF
            writeMsTableVerified(
                TableRegions(
                    listOf(TableRegion(tableId, 0, updatedData)),
                    if (burn) setOf(tableId) else emptySet(),
                    verifyOnly = changed,
                ),
                "Trigger Settings MS2",
            )
            if (burn) {
                Logger.d(TAG, "Trigger Settings MS2 gravados e burn executado")
            } else {
                Logger.d(TAG, "Trigger Settings MS2 gravados (sem burn)")
            }
            return
        }

        Logger.d(TAG, "Gravando Trigger Settings (Page 4)...")
        val basePage = readPage(
            pageNum = TriggerSettings.PAGE_NUMBER.toByte(),
            offset = 0,
            length = TriggerSettings.PAGE_LENGTH
        )
        val updatedData = settings.toPageData(basePage)
        writeOwnedConfigPage(
            TriggerSettings.PAGE_NUMBER, 0, basePage, updatedData, TriggerSettings.PAGE4_OWNED_OFFSETS, "Trigger Settings",
            SpeeduinoLayoutExpectations.TRIGGER,
        )
        if (burn) {
            delay(300)
            burnConfigGuarded()
            Logger.d(TAG, "Trigger Settings gravados e burn executado")
        } else {
            Logger.d(TAG, "Trigger Settings gravados (sem burn)")
        }
    }

    /**
     * Grava configuração do Secondary Serial (Page 9, offset 0) + Burn
     */
    override suspend fun writeSecondarySerialConfig(config: SecondarySerialConfig, burn: Boolean) = withEcuIo {
        ensureWritable("writeSecondarySerialConfig")
        requireSpeeduinoLayout("writeSecondarySerialConfig")
        requireModernPageLayout("writeSecondarySerialConfig")
        Logger.d(TAG, "Gravando Secondary Serial Config (Page 9)...")
        val baseData = readPage(
            pageNum = SecondarySerialConfig.PAGE_NUMBER.toByte(),
            offset = SecondarySerialConfig.OFFSET,
            length = 1
        )
        val original = baseData.firstOrNull()?.toInt()?.and(0xFF) ?: 0
        val updated = config.applyToByte(original)

        writeOwnedConfigPage(
            SecondarySerialConfig.PAGE_NUMBER, SecondarySerialConfig.OFFSET,
            byteArrayOf(original.toByte()), byteArrayOf(updated.toByte()),
            SecondarySerialConfig.OWNED_OFFSETS, "Secondary Serial", SpeeduinoLayoutExpectations.SECONDARY_SERIAL,
        )

        if (burn) {
            delay(300)
            burnConfigGuarded()
            Logger.d(TAG, "Secondary Serial Config gravado e burn executado")
        } else {
            Logger.d(TAG, "Secondary Serial Config gravado (sem burn)")
        }
    }

    /**
     * Lê VE Table usando definitions dinâmicas
     *
     * IMPORTANT: Uses dynamic page number based on firmware version!
     * - Legacy (2016): Page 1
     * - Modern (2020+): Page 2
     *
     * Format:
     * - Modern firmware (288 bytes): VE values first, axes stored as single-byte bins
     * - Legacy firmware (304 bytes): RPM bins (U16) + load bins precede the table
     *
     * @throws IllegalStateException if not connected
     */
    override suspend fun readVeTable(mapIndex: Int): VeTable {
        if (ecuDefinition?.runtime?.schemaId == "msextra-hr10") {
            val catalog = msExtraIniCatalog
                ?: throw UnsupportedOperationException(
                    "MS1/Extra VE Table requires a loaded .ini definition (Settings > .ini definition)"
                )
            val layout = catalog.veTable
            val pageSize = ecuDefinition?.pageCatalog?.firstOrNull { it.id == layout.page }?.size ?: 189
            Logger.d(TAG, "Lendo VE Table MS1/Extra via .ini (Page ${formatPageId(layout.page)}, $pageSize bytes)...")
            val pageData = readPage(pageNum = layout.page, offset = 0, length = pageSize)
            val loadType = if (layout.loadField.name.startsWith("tpsBins", ignoreCase = true)) {
                VeTable.LoadType.TPS
            } else {
                VeTable.LoadType.MAP
            }
            return MsExtraIniTableDefinitions.decodeVeTable(layout, pageData, loadType)
        }
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            return readMs2VeTable()
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            return readMs3VeTable()
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            return readRusefiVeTable()
        }

        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")

        val fallbackMetadata = defs.veTable
        val metadata = if (mapIndex == 1) {
            fallbackMetadata
        } else {
            resolveSpeeduinoTableMetadata(
                tableNames = listOf("veTable$mapIndex"),
                fallback = fallbackMetadata,
                displayName = "VE Table $mapIndex"
            )
        }

        Logger.d(
            TAG,
            "Lendo VE Table $mapIndex (Page ${metadata.page}, offset ${metadata.offset}, ${metadata.totalSize} bytes)..."
        )
        val pageData = readPage(
            pageNum = metadata.page.toByte(),
            offset = metadata.offset,
            length = metadata.totalSize
        )
        Logger.d(TAG, "VE Table $mapIndex recebida: ${pageData.size} bytes")

        val storageFormat = VeTable.StorageFormat.fromTotalSize(metadata.totalSize)
        val loadType = resolveVeLoadType(mapIndex)
        return VeTable.fromPageData(pageData, storageFormat, loadType)
    }

    /**
     * Lê Ignition Table usando definitions dinâmicas
     *
     * IMPORTANT: Uses dynamic page number based on firmware version!
     * - All versions: Page 3 (stable across all versions)
     *
     * Format:
     * - Modern firmware (288 bytes): table first, axes compacted em 1 byte
     * - Legacy firmware (304 bytes): axes antes da tabela, com RPM em U16
     *
     * @throws IllegalStateException if not connected
     */
    override suspend fun readIgnitionTable(mapIndex: Int): IgnitionTable {
        if (ecuDefinition?.runtime?.schemaId == "msextra-hr10") {
            val catalog = msExtraIniCatalog
                ?: throw UnsupportedOperationException(
                    "MS1/Extra Ignition Table requires a loaded .ini definition (Settings > .ini definition)"
                )
            val layout = catalog.ignitionTable
            val pageSize = ecuDefinition?.pageCatalog?.firstOrNull { it.id == layout.page }?.size ?: 189
            Logger.d(TAG, "Lendo Ignition Table MS1/Extra via .ini (Page ${formatPageId(layout.page)}, $pageSize bytes)...")
            val pageData = readPage(pageNum = layout.page, offset = 0, length = pageSize)
            val loadType = if (layout.loadField.name.startsWith("tpsBins", ignoreCase = true)) {
                IgnitionTable.LoadType.TPS
            } else {
                IgnitionTable.LoadType.MAP
            }
            return MsExtraIniTableDefinitions.decodeIgnitionTable(layout, pageData, loadType)
        }
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            return readMs2IgnitionTable()
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            return readMs3IgnitionTable()
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            return readRusefiIgnitionTable()
        }

        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")

        val fallbackMetadata = defs.ignitionTable
        val metadata = if (mapIndex == 1) {
            fallbackMetadata
        } else {
            resolveSpeeduinoTableMetadata(
                tableNames = listOf("advTable$mapIndex"),
                fallback = fallbackMetadata,
                displayName = "Ignition Table $mapIndex"
            )
        }

        Logger.d(
            TAG,
            "Lendo Ignition Table $mapIndex (Page ${metadata.page}, offset ${metadata.offset}, ${metadata.totalSize} bytes)..."
        )
        val pageData = readPage(
            pageNum = metadata.page.toByte(),
            offset = metadata.offset,
            length = metadata.totalSize
        )
        Logger.d(TAG, "Ignition Table $mapIndex recebida: ${pageData.size} bytes")

        val storageFormat = IgnitionTable.StorageFormat.fromTotalSize(metadata.totalSize)
        val loadType = resolveIgnitionLoadType(mapIndex)
        return IgnitionTable.fromPageData(pageData, storageFormat, loadType)
    }

    /**
     * Lê Dwell Table (Page 12)
     *
     * A dwell map do Speeduino é pequena (4x4) e usa o mesmo eixo de carga da ignição.
     */
    override suspend fun readDwellTable(): DwellTable {
        if (firmwareInfo?.family != EcuFamily.SPEEDUINO) {
            throw UnsupportedOperationException("Dwell Table only supported on Speeduino")
        }
        val loadType = resolveIgnitionLoadType()
        requireDwellTableSupported("readDwellTable")
        Logger.d(TAG, "Lendo Dwell Table (Page 12, 192 bytes)...")
        val pageData = readPage(
            pageNum = 12,
            offset = 0,
            length = DwellTable.StorageFormat.PAGE_12_192.totalSize
        )
        Logger.d(TAG, "Dwell Table recebida: ${pageData.size} bytes")
        return DwellTable.fromPageData(pageData, loadType = loadType)
    }

    /**
     * Grava Engine Constants (Page 1 - 128 bytes) + Burn
     */
    override suspend fun writeEngineConstants(engineConstants: EngineConstants) {
        ensureWritable("writeEngineConstants")
        withEcuIo { writeEngineConstantsUnlocked(engineConstants) }
    }

    private suspend fun writeEngineConstantsUnlocked(engineConstants: EngineConstants) {
        ensureWritable("writeEngineConstants")
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            throw UnsupportedOperationException("rusEFI Engine Constants are not mapped in this version")
        }
        if (ecuDefinition?.runtime?.schemaId == "msextra-hr10") {
            throw UnsupportedOperationException("MS1/Extra Engine Constants are not mapped in this version")
        }
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED || firmwareInfo?.family == EcuFamily.MS3) {
            Logger.d(TAG, "Gravando Engine Constants MS2/MS3 (Page 0x04)...")
            val basePage = readFullPage(pageNum = 0x04, pageSize = 1024, blockSize = 256)
            val pageData = engineConstants.applyToMs2Page1(basePage)
            val changed = pageData.indices.filter { it >= basePage.size || pageData[it] != basePage[it] }.toSet()
            writeMsTableVerified(
                TableRegions(listOf(TableRegion(0x04, 0, pageData)), setOf(0x04), verifyOnly = changed),
                "Engine Constants (MS page 0x04)",
            )
            Logger.d(TAG, "Page 0x04 gravada com sucesso")
        } else {
            requireModernPageLayout("writeEngineConstants")
            Logger.d(TAG, "Gravando Engine Constants (Page 1)...")

            // Preserve existing settings on Page 1 and update only known fields
            val basePage = readPage(pageNum = 1, offset = 0, length = 128)
            val pageData = engineConstants.applyToPage1(basePage)
            Logger.d(TAG, "Page 1 serializada: ${pageData.size} bytes")

            // Write to ECU
            writeOwnedConfigPage(1, 0, basePage, pageData, EngineConstants.PAGE1_OWNED_OFFSETS, "Engine Constants (Page 1)", SpeeduinoLayoutExpectations.ENGINE_CONSTANTS)
            Logger.d(TAG, "Page 1 gravada com sucesso")

            // Correção de bateria mora na página 6: só vai se veio da ECU (batteryCorrectionLoaded) e só se algum
            // byte mudou; o resto da página 6 não é tocado.
            if (!engineConstants.batteryCorrectionLoaded) {
                Logger.d(TAG, "Correção de bateria não foi lida da ECU: página 6 não é gravada")
            }
            batteryCorrectionLayout()?.takeIf { engineConstants.batteryCorrectionLoaded }?.let { layout ->
                val page = readPage(pageNum = layout.page, offset = 0, length = layout.pageLength)
                val updated = engineConstants.applyBatteryCorrectionToPage(page, layout)
                if (!updated.contentEquals(page)) {
                    writeOwnedConfigPage(layout.page, 0, page, updated, layout.ownedOffsets, "Battery Correction (Page ${layout.page})")
                }
            }

            // Burn to EEPROM
            burnConfigGuarded()
            Logger.d(TAG, "Burn executado com sucesso")
        }
        cachedEngineConstants = engineConstants
    }

    /**
     * Grava uma página completa de configuração (backup/restore)
     */
    override suspend fun writeRawPage(pageNum: Int, data: ByteArray) = withEcuIo { writeRawPageUnlocked(pageNum, data) }

    private suspend fun writeRawPageUnlocked(pageNum: Int, data: ByteArray) {
        ensureWritable("writeRawPage")
        if (ecuDefinition?.runtime?.configReadMode == EcuConfigReadMode.LEGACY_PAGE) {
            writeRawConfigPage(pageNum, data)
            settleAfterConfigWrite()
            burnConfigGuarded()
            Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup e burn executado")
            return
        }
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO && isModernTablePage(pageNum, data.size)) {
            writeRawConfigPage(pageNum, data)
            pendingSpeeduinoPageReadbacks[pageNum] = data.copyOf()
            settleAfterConfigWrite()
            burnConfigGuarded()
            delay(150)
            runCatching { connection.clearInputBuffer() }
            Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup e burn executado")
            return
        }
        if (
            firmwareInfo?.family == EcuFamily.MS2 ||
            firmwareInfo?.family == EcuFamily.MEGASPEED ||
            firmwareInfo?.family == EcuFamily.MS3 ||
            firmwareInfo?.family == EcuFamily.RUSEFI
        ) {
            val alias = resolveMs2Alias(pageNum, 0, data.size)
            val tableId = alias?.pageId ?: pageNum
            val tableOffset = alias?.offset ?: 0
            writeTableLimited(tableId, tableOffset, data, getEcuFamily())
            settleAfterConfigWrite()
            burnTableIfSupported(tableId = tableId, family = getEcuFamily())
        } else {
            writeRawConfigPage(pageNum, data)
            settleAfterConfigWrite()
            burnConfigGuarded()
        }
        delay(150)
        runCatching { connection.clearInputBuffer() }
        Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup e burn executado")
    }

    suspend fun writeRawPage(pageNum: Byte, data: ByteArray) {
        writeRawPage(pageNum.toInt() and 0xFF, data)
    }

    /**
     * Grava uma página completa sem executar burn (para restauração em lote).
     */
    override suspend fun writeRawPageWithoutBurn(pageNum: Int, data: ByteArray) = withEcuIo { writeRawPageWithoutBurnUnlocked(pageNum, data) }

    private suspend fun writeRawPageWithoutBurnUnlocked(pageNum: Int, data: ByteArray) {
        ensureWritable("writeRawPageWithoutBurn")
        if (ecuDefinition?.runtime?.configReadMode == EcuConfigReadMode.LEGACY_PAGE) {
            writeRawConfigPage(pageNum, data)
            settleAfterConfigWrite()
            Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup (sem burn)")
            return
        }
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO && isModernTablePage(pageNum, data.size)) {
            writeRawConfigPage(pageNum, data)
            settleAfterConfigWrite()
            Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup (sem burn)")
            return
        }
        if (
            firmwareInfo?.family == EcuFamily.MS2 ||
            firmwareInfo?.family == EcuFamily.MEGASPEED ||
            firmwareInfo?.family == EcuFamily.MS3 ||
            firmwareInfo?.family == EcuFamily.RUSEFI
        ) {
            val alias = resolveMs2Alias(pageNum, 0, data.size)
            val tableId = alias?.pageId ?: pageNum
            val tableOffset = alias?.offset ?: 0
            writeTableLimited(tableId, tableOffset, data, getEcuFamily())
        } else {
            writeRawConfigPage(pageNum, data)
        }
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO && isModernTablePage(pageNum, data.size)) {
            pendingSpeeduinoPageReadbacks[pageNum] = data.copyOf()
        }
        settleAfterConfigWrite()
        delay(150)
        runCatching { connection.clearInputBuffer() }
        Logger.d(TAG, "Página ${formatPageId(pageNum)} gravada via backup (sem burn)")
    }

    suspend fun writeRawPageWithoutBurn(pageNum: Byte, data: ByteArray) {
        writeRawPageWithoutBurn(pageNum.toInt() and 0xFF, data)
    }

    /**
     * Grava uma pagina em blocos menores para contornar timeouts de recepcao
     * em firmwares que nao conseguem consumir um pacote legado inteiro a tempo.
     */
    override suspend fun writeRawPageChunkedWithoutBurn(pageNum: Int, data: ByteArray, chunkSize: Int, startOffset: Int) = withEcuIo { writeRawPageChunkedWithoutBurnUnlocked(pageNum, data, chunkSize, startOffset) }

    private suspend fun writeRawPageChunkedWithoutBurnUnlocked(pageNum: Int, data: ByteArray, chunkSize: Int, startOffset: Int) {
        ensureWritable("writeRawPageChunkedWithoutBurn")
        if (chunkSize <= 0) {
            throw IllegalArgumentException("chunkSize must be > 0")
        }
        if (firmwareInfo?.family != EcuFamily.SPEEDUINO) {
            writeRawPageWithoutBurn(pageNum, data)
            return
        }

        writeSpeeduinoTableVerified(pageNum, startOffset, data, "restore ${formatPageId(pageNum)}", chunkSize, rethrowRangeRejection = true)
        settleAfterConfigWrite()
        delay(150)
        runCatching { connection.clearInputBuffer() }
        Logger.d(TAG, "Pagina ${formatPageId(pageNum)} gravada em chunks sem burn")
    }

    /** @return erros de chunks que falharam mas foram recuperados por retry (vazio = limpo). */
    private suspend fun writePageChunksWithRetry(
        pageNum: Int,
        data: ByteArray,
        chunkSize: Int,
        startOffset: Int,
        failFastOnRange: Boolean = false,
    ): List<Exception> {
        val recoveredErrors = mutableListOf<Exception>()
        var offset = startOffset
        val end0 = startOffset + data.size
        var chunkIndex = 0
        while (offset < end0) {
            val end = minOf(offset + chunkSize, end0)
            val chunk = data.copyOfRange(offset - startOffset, end - startOffset)
            chunkIndex++
            Logger.d(TAG, "Gravando pagina ${formatPageId(pageNum)} em chunk #$chunkIndex offset=$offset size=${chunk.size}")
            var attempt = 0
            while (true) {
                attempt++
                try {
                    writeConfigPage(pageNum = pageNum.toByte(), offset = offset, data = chunk)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // RANGE_ERR é a ECU recusando o valor: reenviar não adianta e esconderia do
                    // chamador (restauração) a rejeição que ele precisa tratar.
                    if (failFastOnRange && isRangeRejection(e)) throw e
                    if (attempt >= TABLE_WRITE_CHUNK_MAX_ATTEMPTS) throw e
                    recoveredErrors += e
                    connectionHealth.recordWriteRetry()
                    Logger.w(TAG, "Chunk #$chunkIndex da pagina ${formatPageId(pageNum)} falhou (tentativa $attempt): ${e.message}; retentando")
                    runCatching { connection.abortPendingRead() }
                    delay(pageWriteRetryDelayMs(e, attempt))
                    runCatching { connection.clearInputBuffer() }
                }
            }
            offset = end
            if (offset < end0) {
                delay(60)
            }
        }
        return recoveredErrors
    }

    /**
     * Frame rejeitado (0x82/0x80): espera mais que o timeout serial do firmware (~400ms) para a
     * ECU descartar o resto do frame antes do próximo comando - retentar em 250ms concatenaria o
     * frame novo ao lixo e voltaria a falhar.
     */
    internal fun pageWriteRetryDelayMs(error: Exception, attempt: Int): Long {
        val base = 250L * attempt
        val frameRejected = (error as? EcuProtocol.PageWriteRejectedException)?.isFrameRejected == true ||
            isLiveDataLinkDesync(error)
        return if (frameRejected) maxOf(base, LIVE_DATA_DESYNC_RESYNC_DELAY_MS) else base
    }

    /**
     * Grava uma tabela de tuning Speeduino em chunks e confirma por read-back byte a byte antes
     * de liberar o burn. Divergência = regrava a região inteira (corrige também bytes que a ECU
     * escreveu a partir de lixo do link); persistindo, lança [PageWriteVerificationException]
     * e o chamador NÃO faz burn - a EEPROM continua com a tabela anterior, íntegra.
     */
    private suspend fun writeSpeeduinoTableVerified(
        pageNum: Int,
        offset: Int,
        data: ByteArray,
        label: String,
        chunkSize: Int = TABLE_WRITE_CHUNK_SIZE,
        rethrowRangeRejection: Boolean = false,
    ) {
        // Imagem anterior da região, para restaurar a RAM se a gravação não puder ser confirmada.
        val original = captureSpeeduinoRegion(pageNum, offset, data.size)
        checkPreviousBurn(pageNum, offset, data.size, original)
        var mismatches: List<Int> = emptyList()
        var lastWriteError: Exception? = null
        var retriedWriteError: Exception? = null
        val anomalies = mutableListOf<PageWriteAnomaly>()
        fun report(recovered: Boolean) = anomalies.forEach { anomaly ->
            val event = anomaly.copy(recovered = recovered)
            ConnectionTrace.info(
                "page_write",
                "anomaly page=${event.pageId} pass=${event.pass} mismatches=${event.mismatchedOffsets.size} recovered=$recovered"
            )
            runCatching { pageWriteAnomalyListener?.invoke(event) }.onFailure { noteSwallowed("listener_page_write_anomaly", it) }
        }
        var passChunkSize = chunkSize
        for (pass in 1..TABLE_WRITE_VERIFY_MAX_PASSES) {
            try {
                val retried = writePageChunksWithRetry(pageNum, data, passChunkSize, offset, failFastOnRange = rethrowRangeRejection)
                // Chunk rejeitado e recuperado no retry: o retry pode ter sobrescrito o lixo, mas
                // 0x82 no link continua sendo sinal que precisa chegar na telemetria.
                lastWriteError = null
                retriedWriteError = retried.lastOrNull()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Restauração: RANGE_ERR (0x84) é a ECU recusando o VALOR, não falha de link; o
                // chamador decide pela mensagem/tipo (ex.: sanitizar a página 6), então propaga intacto.
                if (rethrowRangeRejection && isRangeRejection(e)) throw e
                // Mesmo com a escrita falhando, relê: a RAM da ECU pode ter sido alterada pelo
                // lixo do frame rejeitado e o usuário precisa saber se ela diverge da tela.
                lastWriteError = e
                retriedWriteError = null
                Logger.w(TAG, "$label: escrita falhou no passe $pass: ${e.message}")
            }
            delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS)
            runCatching { connection.clearInputBuffer() }
            invalidateCachedPage(pageNum)
            pendingSpeeduinoPageReadbacks.remove(pageNum)
            var readBack = readPage(pageNum, offset, data.size)
            invalidateCachedPage(pageNum)
            mismatches = data.indices.filter { i -> i >= readBack.size || readBack[i] != data[i] }
            // Read-back desalinhado (lixo no buffer antes do quadro, comum em ponte Wi-Fi/TCP): o
            // conteúdo pode estar certo. Relê uma vez antes de concluir que a gravação falhou, senão
            // a restauração desfaz a RAM e regrava sem fim (campo 2026-11, 202501 via Wi-Fi, shift=-8).
            val firstShift = if (mismatches.isNotEmpty()) PageWriteDiagnostics.detectShift(data, readBack) else null
            if (firstShift != null) {
                Logger.w(TAG, "$label: read-back desalinhado (shift=$firstShift); relendo antes de concluir")
                delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS * 2)
                runCatching { connection.clearInputBuffer() }
                invalidateCachedPage(pageNum)
                val reread = readPage(pageNum, offset, data.size)
                invalidateCachedPage(pageNum)
                val rereadMismatches = data.indices.filter { i -> i >= reread.size || reread[i] != data[i] }
                if (rereadMismatches.size < mismatches.size) {
                    anomalies += PageWriteAnomaly(
                        pageId = pageNum,
                        label = label,
                        pass = pass,
                        mismatchedOffsets = mismatches,
                        expected = mismatches.take(16).map { data[it].toInt() and 0xFF },
                        actual = mismatches.take(16).map { readBack.getOrNull(it)?.toInt()?.and(0xFF) ?: -1 },
                        writeErrorMessage = null,
                        writeResponseCode = null,
                        recovered = false,
                        readBackSize = readBack.size,
                        shiftHint = firstShift,
                        ioLockState = ioLockState(),
                    )
                    readBack = reread
                    mismatches = rereadMismatches
                }
            }
            val passError = lastWriteError ?: retriedWriteError
            if (mismatches.isNotEmpty() || passError != null) {
                val shown = mismatches.take(16)
                anomalies += PageWriteAnomaly(
                    pageId = pageNum,
                    label = label,
                    pass = pass,
                    mismatchedOffsets = mismatches,
                    expected = shown.map { data[it].toInt() and 0xFF },
                    actual = shown.map { readBack.getOrNull(it)?.toInt()?.and(0xFF) ?: -1 },
                    writeErrorMessage = passError?.message,
                    writeResponseCode = (passError as? EcuProtocol.PageWriteRejectedException)?.responseCode,
                    recovered = false,
                    readBackSize = readBack.size,
                    shiftHint = PageWriteDiagnostics.detectShift(data, readBack),
                    ioLockState = ioLockState(),
                )
            }
            if (mismatches.isEmpty() && lastWriteError == null) {
                Logger.d(TAG, "$label: read-back confere (${data.size} bytes, passe $pass)")
                report(recovered = true)
                writeLedger.recordVerified(pageNum, offset, data, label)
                return
            }
            if (mismatches.isEmpty()) {
                // Bytes certos na RAM apesar do erro (ex.: ACK perdido na volta): pode seguir.
                Logger.w(TAG, "$label: read-back confere apesar do erro de escrita (${lastWriteError?.message})")
                report(recovered = true)
                writeLedger.recordVerified(pageNum, offset, data, label)
                return
            }
            // Todos os bytes divergentes = a ECU ignorou a escrita (frame grande demais pro buffer),
            // não ruído no link: repetir o mesmo envio não adianta, então o próximo passe usa blocos menores.
            if (mismatches.size == data.size && data.size > 1) {
                passChunkSize = (passChunkSize / 2).coerceAtLeast(TABLE_WRITE_MIN_CHUNK_SIZE)
            }
            Logger.w(
                TAG,
                "$label: read-back divergiu em ${mismatches.size} bytes no passe $pass " +
                    "(offsets ${mismatches.take(8).joinToString()}); regravando"
            )
        }
        // Não confirmou: devolve a RAM ao valor anterior (o burn nunca aconteceu, então a EEPROM
        // já está íntegra). Sem a imagem anterior, ou se nem a restauração confirmar, avisa.
        val rolledBack = original != null && original.size == data.size &&
            rollbackSpeeduinoRegion(pageNum, offset, original, label)
        report(recovered = false)
        throw PageWriteVerificationException(
            pageId = pageNum,
            label = label,
            mismatchedOffsets = mismatches,
            cause = lastWriteError,
            rolledBack = rolledBack,
        )
    }

    private fun isRangeRejection(e: Exception): Boolean =
        e is EcuProtocol.PageWriteRejectedException && e.responseCode == RANGE_ERR_RESPONSE_CODE

    /**
     * Gravação de página inteira de backup/restauração. Speeduino: mesma garantia das tabelas
     * (read-back antes do burn, rollback da RAM), em blocos de [TABLE_WRITE_CHUNK_SIZE] e com RANGE_ERR
     * propagado intacto. Demais famílias não têm read-back aqui: ficam como `unverified` no livro.
     */
    private suspend fun writeRawConfigPage(pageNum: Int, data: ByteArray) {
        val label = "restore ${formatPageId(pageNum)}"
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO) {
            // Em blocos, como a gravação de tabelas: a página inteira num só 'M' (288 + envelope ≈ 300
            // bytes) estoura o buffer serial de 264 bytes do AVR e a ECU ignora a escrita inteira
            // (campo 2026-11, restauração da AFR: 288/288 bytes divergentes no read-back).
            writeSpeeduinoTableVerified(pageNum, 0, data, label, chunkSize = TABLE_WRITE_CHUNK_SIZE, rethrowRangeRejection = true)
        } else {
            writeConfigPage(pageNum.toByte(), 0, data)
            writeLedger.recordUnverified(pageNum, 0, data, label)
        }
    }

    /** Lê a região atual da ECU antes de sobrescrevê-la; `null` se não foi possível. */
    private suspend fun captureSpeeduinoRegion(pageNum: Int, offset: Int, length: Int): ByteArray? {
        return try {
            invalidateCachedPage(pageNum)
            pendingSpeeduinoPageReadbacks.remove(pageNum)
            val bytes = readPage(pageNum, offset, length)
            invalidateCachedPage(pageNum)
            bytes.takeIf { it.size == length }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "Região anterior ilegível (página $pageNum); sem rollback automático: ${e.message}")
            null
        }
    }

    /** Regrava [original] e confere por read-back. Nunca faz burn. */
    private suspend fun rollbackSpeeduinoRegion(pageNum: Int, offset: Int, original: ByteArray, label: String): Boolean {
        return try {
            Logger.w(TAG, "$label: gravação não confirmada; restaurando o valor anterior na RAM")
            writePageChunksWithRetry(pageNum, original, TABLE_WRITE_CHUNK_SIZE, offset)
            delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS)
            runCatching { connection.clearInputBuffer() }
            invalidateCachedPage(pageNum)
            pendingSpeeduinoPageReadbacks.remove(pageNum)
            val readBack = readPage(pageNum, offset, original.size)
            invalidateCachedPage(pageNum)
            val restored = readBack.size >= original.size && original.indices.all { readBack[it] == original[it] }
            Logger.w(TAG, "$label: rollback ${if (restored) "confirmado" else "NÃO confirmado"}")
            restored
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "$label: rollback falhou: ${e.message}")
            false
        }
    }

    suspend fun writeRawPageChunkedWithoutBurn(pageNum: Byte, data: ByteArray, chunkSize: Int = 64, startOffset: Int = 0) {
        writeRawPageChunkedWithoutBurn(pageNum.toInt() and 0xFF, data, chunkSize, startOffset)
    }

    /**
     * Executa burn após gravações em lote.
     */
    /**
     * Único ponto de burn de configuração: (1) recusa se houver gravação Speeduino sem read-back
     * confirmado; (2) queima; (3) relê o que foi queimado e emite [WriteIntegrityEvent] se divergir.
     * A releitura é da RAM da ECU (ver [WriteIntegrityEvent]) e nunca lança: o burn já aconteceu.
     */
    private suspend fun burnConfigGuarded() {
        val isSpeeduino = firmwareInfo?.family == EcuFamily.SPEEDUINO
        if (isSpeeduino) {
            val unverified = writeLedger.pending().filter { !it.verified }
            if (unverified.isNotEmpty()) {
                unverified.forEach { emitWriteIntegrity(WriteIntegrityEvent(WriteIntegrityKind.BURN_BLOCKED_UNVERIFIED, it.pageId, it.offset, it.length, it.label, it.crc, null)) }
                throw UnverifiedBurnBlockedException(unverified)
            }
        }
        if (isSpeeduino) {
            protocol.burnSpeeduinoPages(writeLedger.pending().map { it.pageId })
        } else {
            protocol.burnConfig()
        }
        val burned = writeLedger.markBurned()
        if (isSpeeduino && burned.isNotEmpty()) {
            persistBurnRecords(burned)
            verifyAfterBurn(burned)
        }
    }

    private suspend fun verifyAfterBurn(entries: List<WriteLedgerEntry>) {
        delay(POST_BURN_SETTLE_MS)
        for (entry in entries) {
            try {
                runCatching { connection.clearInputBuffer() }
                invalidateCachedPage(entry.pageId)
                pendingSpeeduinoPageReadbacks.remove(entry.pageId)
                val readBack = readPage(entry.pageId, entry.offset, entry.length)
                invalidateCachedPage(entry.pageId)
                val actual = Crc32Table.compute(readBack)
                if (readBack.size != entry.length || actual != entry.crc) {
                    Logger.w(TAG, "${entry.label}: pós-burn DIVERGE (esperado ${entry.crc.toString(16)}, lido ${actual.toString(16)})")
                    emitWriteIntegrity(WriteIntegrityEvent(WriteIntegrityKind.POST_BURN_MISMATCH, entry.pageId, entry.offset, entry.length, entry.label, entry.crc, actual, "readBackSize=${readBack.size}"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "${entry.label}: pós-burn ilegível: ${e.message}")
                emitWriteIntegrity(WriteIntegrityEvent(WriteIntegrityKind.POST_BURN_UNREADABLE, entry.pageId, entry.offset, entry.length, entry.label, entry.crc, null, e.message))
            }
        }
    }

    private fun persistBurnRecords(burned: List<WriteLedgerEntry>) {
        val store = burnRecordStore ?: return
        val identity = cacheIdentity() ?: return
        runCatching {
            store.save(identity, BurnRecords.merge(store.load(identity), burned, WallClock.nowEpochMillis()))
        }.onFailure { noteSwallowed("persist_burn_record", it) }
    }

    /**
     * Antes de sobrescrever uma região, compara o que a ECU tem ([current], já lido por
     * [captureSpeeduinoRegion]) com o que o último burn dela deixou. Sem leitura extra.
     */
    private fun checkPreviousBurn(pageNum: Int, offset: Int, length: Int, current: ByteArray?) {
        val store = burnRecordStore ?: return
        val identity = cacheIdentity() ?: return
        if (current == null || current.size != length) return
        runCatching {
            val records = store.load(identity)
            val record = records.firstOrNull { it.sameRegion(pageNum, offset, length) } ?: return
            val actual = Crc32Table.compute(current)
            if (actual != record.crc) {
                val elapsed = WallClock.nowEpochMillis() - record.burnedAtEpochMs
                Logger.w(TAG, "${record.label}: a região difere do último burn (${record.crc.toString(16)} -> ${actual.toString(16)}, há ${elapsed / 1000}s)")
                emitWriteIntegrity(
                    WriteIntegrityEvent(
                        WriteIntegrityKind.PREVIOUS_BURN_DIVERGED, pageNum, offset, length, record.label,
                        record.crc, actual, "elapsedMs=$elapsed",
                    ),
                )
                // Reportado uma vez: o próximo burn desta região grava o registro novo.
                store.save(identity, records - record)
            }
        }
    }

    private fun emitWriteIntegrity(event: WriteIntegrityEvent) {
        ConnectionTrace.info("page_write", "integrity kind=${event.kind} page=${event.pageId} off=${event.offset} len=${event.length}")
        runCatching { writeIntegrityListener?.invoke(event) }.onFailure { noteSwallowed("listener_write_integrity", it) }
    }

    override suspend fun burnConfigs() = withEcuIo { burnConfigsUnlocked() }

    private suspend fun burnConfigsUnlocked() {
        ensureWritable("burnConfigs")
        if (
            firmwareInfo?.family == EcuFamily.MS2 ||
            firmwareInfo?.family == EcuFamily.MEGASPEED ||
            firmwareInfo?.family == EcuFamily.MS3 ||
            firmwareInfo?.family == EcuFamily.RUSEFI
        ) {
            throw IllegalStateException("${firmwareInfo?.family} requires page-specific burn; use table-specific write helpers.")
        }
        burnConfigGuarded()
        Logger.d(TAG, "Burn executado após restauração em lote")
    }

    override suspend fun burnLastWrittenLegacyPage() = withEcuIo { burnLastWrittenLegacyPageUnlocked() }

    private suspend fun burnLastWrittenLegacyPageUnlocked() {
        ensureWritable("burnLastWrittenLegacyPage")
        if (
            firmwareInfo?.family == EcuFamily.MS2 ||
            firmwareInfo?.family == EcuFamily.MEGASPEED ||
            firmwareInfo?.family == EcuFamily.MS3 ||
            firmwareInfo?.family == EcuFamily.RUSEFI
        ) {
            throw IllegalStateException("${firmwareInfo?.family} requires table-specific burn.")
        }
        burnConfigGuarded()
        Logger.d(TAG, "Burn legacy executado para a última página gravada")
    }

    /**
     * Grava VE Table (Page 1 - offset 0, 304 bytes) + Burn
     *
     * IMPORTANT: This method validates the table before writing.
     * If validation fails, it throws ValidationException.
     *
     * @param veTable VE Table to write
     * @throws ValidationException if table has critical errors
     */
    override suspend fun writeVeTable(veTable: VeTable, mapIndex: Int) {
        ensureWritable("writeVeTable")
        withEcuIo { writeVeTableUnlocked(veTable, mapIndex) }
    }

    private suspend fun writeVeTableUnlocked(veTable: VeTable, mapIndex: Int) {
        ensureWritable("writeVeTable")
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            writeMs2VeTable(veTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            writeMs3VeTable(veTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            writeRusefiVeTable(veTable)
            return
        }
        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")
        val metadata = if (mapIndex == 1) {
            defs.veTable
        } else {
            resolveSpeeduinoTableMetadata(
                tableNames = listOf("veTable$mapIndex"),
                fallback = defs.veTable,
                displayName = "VE Table $mapIndex"
            )
        }
        Logger.d(TAG, "Gravando VE Table $mapIndex (Page ${metadata.page})...")

        val pageData = TableDomainFacade.prepareVeWrite(metadata, veTable).data
        Logger.d(TAG, "VE Table serializada: ${pageData.size} bytes")

        confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(mapIndex).values }

        // Grava em chunks e confere por read-back; só faz burn se a RAM bater com a tabela.
        writeSpeeduinoTableVerified(metadata.page, metadata.offset, pageData, "VE Table $mapIndex")
        Logger.d(TAG, "VE Table $mapIndex gravada e conferida na Page ${metadata.page}")

        // Burn to EEPROM (também demora - grava na flash/EEPROM)
        burnConfigGuarded()
        Logger.d(TAG, "✅ Burn executado com sucesso!")
    }

    /**
     * Grava Ignition Table (Page 3 - offset 0, 304 bytes) + Burn
     *
     * CRITICAL: This method validates the table before writing.
     * Dangerous ignition advance values (>45°) will cause validation to FAIL.
     *
     * @param ignitionTable Ignition Table to write
     * @throws ValidationException if table has critical errors (esp. dangerous advance)
     */
    override suspend fun writeIgnitionTable(ignitionTable: IgnitionTable, mapIndex: Int) {
        ensureWritable("writeIgnitionTable")
        withEcuIo { writeIgnitionTableUnlocked(ignitionTable, mapIndex) }
    }

    private suspend fun writeIgnitionTableUnlocked(ignitionTable: IgnitionTable, mapIndex: Int) {
        ensureWritable("writeIgnitionTable")
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            writeMs2IgnitionTable(ignitionTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            writeMs3IgnitionTable(ignitionTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            writeRusefiIgnitionTable(ignitionTable)
            return
        }
        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")
        val metadata = if (mapIndex == 1) {
            defs.ignitionTable
        } else {
            resolveSpeeduinoTableMetadata(
                tableNames = listOf("advTable$mapIndex"),
                fallback = defs.ignitionTable,
                displayName = "Ignition Table $mapIndex"
            )
        }
        Logger.d(TAG, "Gravando Ignition Table $mapIndex (Page ${metadata.page})...")

        val pageData = TableDomainFacade.prepareIgnitionWrite(metadata, ignitionTable).data
        Logger.d(TAG, "Ignition Table serializada: ${pageData.size} bytes")

        confirmTableChange(TableChangeKind.IGNITION, ignitionTable.values) { readIgnitionTable(mapIndex).values }

        // 3. Grava em chunks e confere por read-back; só faz burn se a RAM bater com a tabela.
        writeSpeeduinoTableVerified(metadata.page, metadata.offset, pageData, "Ignition Table $mapIndex")
        Logger.d(TAG, "Ignition Table gravada e conferida")

        // 5. Burn to EEPROM
        burnConfigGuarded()
        Logger.d(TAG, "✅ Burn executado com sucesso!")
    }

    /**
     * Grava Dwell Table (Page 12 - 192 bytes) + Burn
     */
    override suspend fun writeDwellTable(dwellTable: DwellTable) {
        ensureWritable("writeDwellTable")
        withEcuIo { writeDwellTableUnlocked(dwellTable) }
    }

    private suspend fun writeDwellTableUnlocked(dwellTable: DwellTable) {
        ensureWritable("writeDwellTable")
        if (firmwareInfo?.family != EcuFamily.SPEEDUINO) {
            throw UnsupportedOperationException("Dwell Table only supported on Speeduino")
        }
        requireDwellTableSupported("writeDwellTable")
        Logger.d(TAG, "Gravando Dwell Table (Page 12)...")

        // A página 12 também guarda WMI e VVT2 (offsets 0..159): lê, troca só a dwell e grava de volta.
        val before = readPage(pageNum = 12, offset = 0, length = DwellTable.StorageFormat.PAGE_12_192.totalSize)
        val pageData = dwellTable.applyToPage(before)
        Logger.d(TAG, "Dwell Table serializada: ${pageData.size} bytes")

        writeOwnedConfigPage(12, 0, before, pageData, DwellTable.PAGE12_OWNED_OFFSETS, "Dwell Table", SpeeduinoLayoutExpectations.DWELL)
        Logger.d(TAG, "Dwell Table enviada")

        delay(1000)
        Logger.d(TAG, "Aguardou 1s para processamento do write")

        burnConfigGuarded()
        Logger.d(TAG, "✅ Burn executado com sucesso!")
    }

    /**
     * Lê AFR Target Table usando definitions dinâmicas
     *
     * IMPORTANT: Uses dynamic page number based on firmware version!
     * - All versions: Page 5 (stable across all versions)
     *
     * Format:
     * - Modern firmware (288 bytes): valores primeiro, eixos compactados
     * - Legacy firmware (304 bytes): eixos de 16 bits antes dos valores
     *
     * @throws IllegalStateException if not connected
     */
    override suspend fun readAfrTable(): AfrTable {
        if (ecuDefinition?.runtime?.schemaId == "msextra-hr10") {
            throw UnsupportedOperationException("MS1/Extra AFR Table is not mapped in this version")
        }
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            return readMs2AfrTable()
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            return readMs3AfrTable()
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            return readRusefiAfrTable()
        }

        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")

        val metadata = defs.afrTable

        Logger.d(TAG, "Lendo AFR Table (Page ${metadata.page}, offset ${metadata.offset}, ${metadata.totalSize} bytes)...")
        val pageData = readPage(
            pageNum = metadata.page.toByte(),
            offset = metadata.offset,
            length = metadata.totalSize
        )
        Logger.d(TAG, "AFR Table recebida: ${pageData.size} bytes")

        val storageFormat = AfrTable.StorageFormat.fromTotalSize(metadata.totalSize)
        val loadType = resolveAfrLoadType(isLegacyFormat = storageFormat == AfrTable.StorageFormat.LEGACY_304)
        return AfrTable.fromPageData(pageData, storageFormat, loadType)
    }

    private suspend fun readMs3VeTable(): VeTable {
        val loadType = if (isMapLoad()) VeTable.LoadType.MAP else VeTable.LoadType.TPS
        val layout = Ms3TableDefinitions.VE_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS3 VE Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms3TableDefinitions.parseVeTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readMs2VeTable(): VeTable {
        val loadType = if (isMapLoad()) VeTable.LoadType.MAP else VeTable.LoadType.TPS
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                Logger.d(TAG, "Lendo MegaSpeed VE Table 1 via .ini (${formatPageId(catalog.veTable.metadata.page)})...")
                val valuesData = readConfigChunk(catalog.veTable.metadata.page, catalog.veTable.metadata.offset, catalog.veTable.metadata.totalSize)
                val rpmAxisData = readConfigChunk(catalog.veTable.rpmAxis.pageId, catalog.veTable.rpmAxis.offset, catalog.veTable.rpmAxis.count * 2)
                val loadAxisData = readConfigChunk(catalog.veTable.loadAxis.pageId, catalog.veTable.loadAxis.offset, catalog.veTable.loadAxis.count * 2)
                return MegaSpeedIniTableDefinitions.parseVeTable(catalog.veTable, valuesData, rpmAxisData, loadAxisData, loadType)
            }
        }
        val layout = Ms2TableDefinitions.VE_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS2 VE Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms2TableDefinitions.parseVeTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readMs3IgnitionTable(): IgnitionTable {
        val loadType = if (isMapLoad()) IgnitionTable.LoadType.MAP else IgnitionTable.LoadType.TPS
        val layout = Ms3TableDefinitions.IGNITION_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS3 Ignition Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms3TableDefinitions.parseIgnitionTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readMs2IgnitionTable(): IgnitionTable {
        val loadType = if (isMapLoad()) IgnitionTable.LoadType.MAP else IgnitionTable.LoadType.TPS
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                Logger.d(TAG, "Lendo MegaSpeed Ignition Table 1 via .ini (${formatPageId(catalog.ignitionTable.metadata.page)})...")
                val valuesData = readConfigChunk(catalog.ignitionTable.metadata.page, catalog.ignitionTable.metadata.offset, catalog.ignitionTable.metadata.totalSize)
                val rpmAxisData = readConfigChunk(catalog.ignitionTable.rpmAxis.pageId, catalog.ignitionTable.rpmAxis.offset, catalog.ignitionTable.rpmAxis.count * 2)
                val loadAxisData = readConfigChunk(catalog.ignitionTable.loadAxis.pageId, catalog.ignitionTable.loadAxis.offset, catalog.ignitionTable.loadAxis.count * 2)
                return MegaSpeedIniTableDefinitions.parseIgnitionTable(catalog.ignitionTable, valuesData, rpmAxisData, loadAxisData, loadType)
            }
        }
        val layout = Ms2TableDefinitions.IGNITION_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS2 Ignition Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms2TableDefinitions.parseIgnitionTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readMs3AfrTable(): AfrTable {
        val loadType = if (isMapLoad()) AfrTable.LoadType.MAP else AfrTable.LoadType.TPS
        val layout = Ms3TableDefinitions.AFR_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS3 AFR Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms3TableDefinitions.parseAfrTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readMs2AfrTable(): AfrTable {
        val loadType = if (isMapLoad()) AfrTable.LoadType.MAP else AfrTable.LoadType.TPS
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                Logger.d(TAG, "Lendo MegaSpeed AFR Table 1 via .ini (${formatPageId(catalog.afrTable.metadata.page)})...")
                val valuesData = readConfigChunk(catalog.afrTable.metadata.page, catalog.afrTable.metadata.offset, catalog.afrTable.metadata.totalSize)
                val rpmAxisData = readConfigChunk(catalog.afrTable.rpmAxis.pageId, catalog.afrTable.rpmAxis.offset, catalog.afrTable.rpmAxis.count * 2)
                val loadAxisData = readConfigChunk(catalog.afrTable.loadAxis.pageId, catalog.afrTable.loadAxis.offset, catalog.afrTable.loadAxis.count * 2)
                return MegaSpeedIniTableDefinitions.parseAfrTable(catalog.afrTable, valuesData, rpmAxisData, loadAxisData, loadType)
            }
        }
        val layout = Ms2TableDefinitions.AFR_TABLE_1
        Logger.d(
            TAG,
            "Lendo MS2 AFR Table 1 (table 0x${layout.metadata.page.toString(16).uppercase()}, ${layout.metadata.totalSize} bytes)..."
        )
        val valuesData = readConfigChunk(
            pageId = layout.metadata.page.toByte(),
            offset = layout.metadata.offset,
            length = layout.metadata.totalSize
        )
        val rpmAxisData = readConfigChunk(
            pageId = layout.rpmAxis.tableId.toByte(),
            offset = layout.rpmAxis.offset,
            length = layout.rpmAxis.count * 2
        )
        val loadAxisData = readConfigChunk(
            pageId = layout.loadAxis.tableId.toByte(),
            offset = layout.loadAxis.offset,
            length = layout.loadAxis.count * 2
        )
        return Ms2TableDefinitions.parseAfrTable(
            valuesData = valuesData,
            rpmAxisData = rpmAxisData,
            loadAxisData = loadAxisData,
            loadType = loadType
        )
    }

    private suspend fun readRusefiVeTable(): VeTable {
        val loadType = if (isMapLoad()) VeTable.LoadType.MAP else VeTable.LoadType.TPS
        drainInputBufferQuietly()
        pendingRusefiVeTableReadback?.let { cached ->
            pendingRusefiVeTableReadback = null
            Logger.d(TAG, "Retornando rusEFI VE Table 1 em cache após write recente")
            return cached
        }
        rusefiIniCatalog?.let { catalog ->
            Logger.d(TAG, "Lendo rusEFI VE Table 1 via .ini (${formatPageId(catalog.veTable.metadata.page)})...")
            val valuesData = readConfigChunk(catalog.veTable.metadata.page, catalog.veTable.metadata.offset, catalog.veTable.metadata.totalSize)
            val rpmAxisData = readConfigChunk(catalog.veTable.rpmAxis.tableId, catalog.veTable.rpmAxis.offset, catalog.veTable.rpmAxis.count * 2)
            val loadAxisData = readConfigChunk(catalog.veTable.loadAxis.tableId, catalog.veTable.loadAxis.offset, catalog.veTable.loadAxis.count * 2)
            return RusefiTableDefinitions.parseVeTableWithLayout(catalog.veTable, valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val layout = if (isF407Discovery) RusefiF407DiscoveryDefinitions.VE_TABLE_1 else RusefiTableDefinitions.VE_TABLE_1
        Logger.d(TAG, "Lendo rusEFI VE Table 1 (${formatPageId(layout.metadata.page)})...")
        val valuesData = readConfigChunk(layout.metadata.page, layout.metadata.offset, layout.metadata.totalSize)
        val rpmAxisData = readConfigChunk(layout.rpmAxis.tableId, layout.rpmAxis.offset, layout.rpmAxis.count * 2)
        val loadAxisData = readConfigChunk(layout.loadAxis.tableId, layout.loadAxis.offset, layout.loadAxis.count * 2)
        return if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.parseVeTable(valuesData, rpmAxisData, loadAxisData)
        } else {
            RusefiTableDefinitions.parseVeTable(valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
    }

    private suspend fun readRusefiIgnitionTable(): IgnitionTable {
        val loadType = if (isMapLoad()) IgnitionTable.LoadType.MAP else IgnitionTable.LoadType.TPS
        drainInputBufferQuietly()
        pendingRusefiIgnitionTableReadback?.let { cached ->
            pendingRusefiIgnitionTableReadback = null
            Logger.d(TAG, "Retornando rusEFI Ignition Table 1 em cache após write recente")
            return cached
        }
        rusefiIniCatalog?.let { catalog ->
            Logger.d(TAG, "Lendo rusEFI Ignition Table 1 via .ini (${formatPageId(catalog.ignitionTable.metadata.page)})...")
            val valuesData = readConfigChunk(catalog.ignitionTable.metadata.page, catalog.ignitionTable.metadata.offset, catalog.ignitionTable.metadata.totalSize)
            val rpmAxisData = readConfigChunk(catalog.ignitionTable.rpmAxis.tableId, catalog.ignitionTable.rpmAxis.offset, catalog.ignitionTable.rpmAxis.count * 2)
            val loadAxisData = readConfigChunk(catalog.ignitionTable.loadAxis.tableId, catalog.ignitionTable.loadAxis.offset, catalog.ignitionTable.loadAxis.count * 2)
            return RusefiTableDefinitions.parseIgnitionTableWithLayout(catalog.ignitionTable, valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val layout = if (isF407Discovery) RusefiF407DiscoveryDefinitions.IGNITION_TABLE_1 else RusefiTableDefinitions.IGNITION_TABLE_1
        Logger.d(TAG, "Lendo rusEFI Ignition Table 1 (${formatPageId(layout.metadata.page)})...")
        val valuesData = readConfigChunk(layout.metadata.page, layout.metadata.offset, layout.metadata.totalSize)
        val rpmAxisData = readConfigChunk(layout.rpmAxis.tableId, layout.rpmAxis.offset, layout.rpmAxis.count * 2)
        val loadAxisData = readConfigChunk(layout.loadAxis.tableId, layout.loadAxis.offset, layout.loadAxis.count * 2)
        return if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.parseIgnitionTable(valuesData, rpmAxisData, loadAxisData)
        } else {
            RusefiTableDefinitions.parseIgnitionTable(valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
    }

    private suspend fun readRusefiAfrTable(): AfrTable {
        val loadType = if (isMapLoad()) AfrTable.LoadType.MAP else AfrTable.LoadType.TPS
        drainInputBufferQuietly()
        rusefiIniCatalog?.let { catalog ->
            Logger.d(TAG, "Lendo rusEFI AFR Table 1 via .ini (${formatPageId(catalog.afrTable.metadata.page)})...")
            val valuesData = readConfigChunk(catalog.afrTable.metadata.page, catalog.afrTable.metadata.offset, catalog.afrTable.metadata.totalSize)
            val rpmAxisData = readConfigChunk(catalog.afrTable.rpmAxis.tableId, catalog.afrTable.rpmAxis.offset, catalog.afrTable.rpmAxis.count * 2)
            val loadAxisData = readConfigChunk(catalog.afrTable.loadAxis.tableId, catalog.afrTable.loadAxis.offset, catalog.afrTable.loadAxis.count * 2)
            return RusefiTableDefinitions.parseAfrTableWithLayout(catalog.afrTable, valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val layout = if (isF407Discovery) RusefiF407DiscoveryDefinitions.AFR_TABLE_1 else RusefiTableDefinitions.AFR_TABLE_1
        Logger.d(TAG, "Lendo rusEFI AFR Table 1 (${formatPageId(layout.metadata.page)})...")
        val valuesData = readConfigChunk(layout.metadata.page, layout.metadata.offset, layout.metadata.totalSize)
        val rpmAxisData = readConfigChunk(layout.rpmAxis.tableId, layout.rpmAxis.offset, layout.rpmAxis.count * 2)
        val loadAxisData = readConfigChunk(layout.loadAxis.tableId, layout.loadAxis.offset, layout.loadAxis.count * 2)
        return if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.parseAfrTable(valuesData, rpmAxisData, loadAxisData)
        } else {
            RusefiTableDefinitions.parseAfrTable(valuesData, rpmAxisData, loadAxisData, loadType = loadType)
        }
    }

    /**
     * Grava AFR Target Table (Page 5 - offset 0, 304 bytes) + Burn
     *
     * Note: AFR Table doesn't require as strict validation as Ignition,
     * but extreme values (too rich/lean) will generate warnings.
     *
     * @param afrTable AFR Target Table to write
     * @throws IllegalStateException if not connected
     */
    override suspend fun writeAfrTable(afrTable: AfrTable) {
        ensureWritable("writeAfrTable")
        withEcuIo { writeAfrTableUnlocked(afrTable) }
    }

    private suspend fun writeAfrTableUnlocked(afrTable: AfrTable) {
        ensureWritable("writeAfrTable")
        if (firmwareInfo?.family == EcuFamily.MS2 || firmwareInfo?.family == EcuFamily.MEGASPEED) {
            writeMs2AfrTable(afrTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.MS3) {
            writeMs3AfrTable(afrTable)
            return
        }
        if (firmwareInfo?.family == EcuFamily.RUSEFI) {
            writeRusefiAfrTable(afrTable)
            return
        }
        val defs = tableDefinitions
            ?: throw IllegalStateException("Not connected! Call connect() first.")

        val metadata = defs.afrTable

        Logger.d(TAG, "Gravando AFR Table (Page ${metadata.page})...")

        val pageData = TableDomainFacade.prepareAfrWrite(metadata, afrTable).data
        Logger.d(TAG, "AFR Table serializada: ${pageData.size} bytes")

        confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }

        // Grava em chunks e confere por read-back; só faz burn se a RAM bater com a tabela.
        writeSpeeduinoTableVerified(metadata.page, metadata.offset, pageData, "AFR Table")
        Logger.d(TAG, "AFR Table gravada e conferida na Page ${metadata.page}")

        // Burn to EEPROM
        burnConfigGuarded()
        Logger.d(TAG, "✅ Burn executado com sucesso!")
    }

    // ---- Escrita verificada de tabelas MS2/MS3/MegaSpeed/rusEFI --------------------------------------------------

    private class TableRegion(val tableId: Int, val offset: Int, val data: ByteArray)

    /**
     * [verifyOnly]: índices (no dado concatenado) que o read-back deve conferir. `null` = todos.
     * Usado em páginas de configuração inteiras, onde a ECU pode recalcular campos que não
     * fazem parte da alteração (conferir tudo geraria falso erro).
     */
    private class TableRegions(
        val list: List<TableRegion>,
        val burnTableIds: Set<Int>,
        val verifyOnly: Set<Int>? = null,
    )

    private fun SerializedMs2Table.toRegions() = TableRegions(
        listOf(
            TableRegion(valuesTableId, valuesOffset, valuesData),
            TableRegion(rpmAxisTableId, rpmAxisOffset, rpmAxisData),
            TableRegion(loadAxisTableId, loadAxisOffset, loadAxisData),
        ),
        burnTableIds,
    )

    private fun SerializedMs3Table.toRegions() = TableRegions(
        listOf(
            TableRegion(valuesTableId, valuesOffset, valuesData),
            TableRegion(rpmAxisTableId, rpmAxisOffset, rpmAxisData),
            TableRegion(loadAxisTableId, loadAxisOffset, loadAxisData),
        ),
        burnTableIds,
    )

    private fun SerializedRusefiTable.toRegions() = TableRegions(
        listOf(
            TableRegion(valuesTableId, valuesOffset, valuesData),
            TableRegion(rpmAxisTableId, rpmAxisOffset, rpmAxisData),
            TableRegion(loadAxisTableId, loadAxisOffset, loadAxisData),
        ),
        burnTableIds,
    )

    private suspend fun writeMsTableVerified(regions: TableRegions, label: String) =
        writeRegionsVerified(
            regions = regions,
            label = label,
            write = { region -> writeMsTableRegion(region) },
            burn = { protocol.burnTable(it.toByte()) },
        )

    private suspend fun writeMsTableRegion(region: TableRegion) =
        writeTableLimited(region.tableId, region.offset, region.data, EcuFamily.MS3)

    /** Tabelas de config do MS2/MegaSpeed (os buffers de logger 0xF0+ aceitam 1024 bytes de uma vez). */
    private fun ms2TransferLimit(tableId: Int): Int? {
        val family = firmwareInfo?.family ?: return null
        return if (isMs2TransferLimited(family) && tableId in 0 until 0xF0) MS2_MAX_TABLE_TRANSFER_SIZE else null
    }

    /**
     * protocol.writeTable respeitando o limite de bytes por 'w' do MS2/Extra e MegaSpeed
     * ([MS2_MAX_TABLE_TRANSFER_SIZE]); demais famílias gravam num comando só.
     */
    private suspend fun writeTableLimited(tableId: Int, offset: Int, data: ByteArray, family: EcuFamily) {
        invalidateConfigPageCache()
        val limit = ms2TransferLimit(tableId)
        if (limit == null || data.size <= limit) {
            protocol.writeTable(tableId, offset, data, family)
            return
        }
        var written = 0
        while (written < data.size) {
            val size = minOf(limit, data.size - written)
            protocol.writeTable(tableId, offset + written, data.copyOfRange(written, written + size), family)
            written += size
            if (written < data.size) delay(10)
        }
    }

    /** protocol.readTable respeitando o limite de bytes por 'r' do MS2/Extra e MegaSpeed. */
    private suspend fun readTableLimited(tableId: Int, offset: Int, length: Int, family: EcuFamily): ByteArray {
        val limit = ms2TransferLimit(tableId)
        if (limit == null || length <= limit) return protocol.readTable(tableId, offset, length, family)
        return readConfigChunkChunked(tableId, offset, length, limit, family)
    }

    private suspend fun writeRusefiTableVerified(regions: TableRegions, label: String) =
        writeRegionsVerified(
            regions = regions,
            label = label,
            write = { protocol.writeTable(it.tableId, it.offset, it.data, EcuFamily.RUSEFI) },
            burn = { burnTableIfSupported(it, EcuFamily.RUSEFI) },
        )

    /**
     * Mesma garantia do Speeduino para as demais famílias: grava as regiões da tabela (valores e
     * eixos), confere por read-back antes do burn e, se a RAM não confirmar após regravar, devolve
     * as regiões ao valor anterior (sem burn) e lança [PageWriteVerificationException].
     */
    private suspend fun writeRegionsVerified(
        regions: TableRegions,
        label: String,
        write: suspend (TableRegion) -> Unit,
        burn: suspend (Int) -> Unit,
    ) {
        val originals = captureRegions(regions)
        var mismatches: List<Int> = emptyList()
        var lastError: Exception? = null
        val anomalies = mutableListOf<PageWriteAnomaly>()
        val expected = regions.list.fold(ByteArray(0)) { acc, r -> acc + r.data }
        for (pass in 1..TABLE_WRITE_VERIFY_MAX_PASSES) {
            var writeError: Exception? = null
            try {
                regions.list.forEach { write(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                writeError = e
                Logger.w(TAG, "$label: escrita falhou no passe $pass: ${e.message}")
            }
            delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS)
            runCatching { connection.clearInputBuffer() }
            var readError: Exception? = null
            val actual = try {
                regions.list.fold(ByteArray(0)) { acc, r -> acc + readConfigChunk(r.tableId, r.offset, r.data.size) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readError = e
                null
            }
            lastError = readError ?: writeError
            val checked = regions.verifyOnly?.sorted() ?: expected.indices.toList()
            mismatches = if (actual == null) {
                checked
            } else {
                checked.filter { it >= actual.size || actual[it] != expected[it] }
            }
            if (mismatches.isEmpty() && readError == null) {
                if (writeError != null) {
                    Logger.w(TAG, "$label: read-back confere apesar do erro de escrita (${writeError.message})")
                }
                anomalies.forEach { event ->
                    runCatching { pageWriteAnomalyListener?.invoke(event.copy(recovered = true)) }.onFailure { noteSwallowed("listener_page_write_anomaly", it) }
                }
                delay(300)
                regions.burnTableIds.sorted().forEach { burn(it) }
                return
            }
            val shown = mismatches.take(16)
            anomalies += PageWriteAnomaly(
                pageId = regions.list.first().tableId,
                label = label,
                pass = pass,
                mismatchedOffsets = mismatches,
                expected = shown.map { expected[it].toInt() and 0xFF },
                actual = shown.map { actual?.getOrNull(it)?.toInt()?.and(0xFF) ?: -1 },
                writeErrorMessage = lastError?.message,
                writeResponseCode = (writeError as? EcuProtocol.PageWriteRejectedException)?.responseCode,
                recovered = false,
                readBackSize = actual?.size ?: -1,
                shiftHint = PageWriteDiagnostics.detectShift(expected, actual),
                ioLockState = ioLockState(),
            )
            Logger.w(TAG, "$label: read-back divergiu em ${mismatches.size} bytes no passe $pass; regravando")
        }
        val rolledBack = originals != null && rollbackRegions(regions, originals, write, label)
        anomalies.forEach { event -> runCatching { pageWriteAnomalyListener?.invoke(event) }.onFailure { noteSwallowed("listener_page_write_anomaly", it) } }
        throw PageWriteVerificationException(
            pageId = regions.list.first().tableId,
            label = label,
            mismatchedOffsets = mismatches,
            cause = lastError,
            rolledBack = rolledBack,
        )
    }

    private suspend fun captureRegions(regions: TableRegions): List<ByteArray>? = try {
        regions.list.map { readConfigChunk(it.tableId, it.offset, it.data.size) }
            .takeIf { read -> read.indices.all { read[it].size == regions.list[it].data.size } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.w(TAG, "Regiões anteriores ilegíveis; sem rollback automático: ${e.message}")
        null
    }

    private suspend fun rollbackRegions(
        regions: TableRegions,
        originals: List<ByteArray>,
        write: suspend (TableRegion) -> Unit,
        label: String,
    ): Boolean = try {
        Logger.w(TAG, "$label: gravação não confirmada; restaurando o valor anterior na RAM")
        regions.list.forEachIndexed { i, r -> write(TableRegion(r.tableId, r.offset, originals[i])) }
        delay(LIVE_DATA_DESYNC_RESYNC_DELAY_MS)
        runCatching { connection.clearInputBuffer() }
        val restored = regions.list.indices.all { i ->
            val r = regions.list[i]
            readConfigChunk(r.tableId, r.offset, originals[i].size).contentEquals(originals[i])
        }
        Logger.w(TAG, "$label: rollback ${if (restored) "confirmado" else "NÃO confirmado"}")
        restored
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.w(TAG, "$label: rollback falhou: ${e.message}")
        false
    }

    private suspend fun writeMs3VeTable(veTable: VeTable) {
        val validationResult = TableValidator(Ms3TableDefinitions.VE_TABLE_1.metadata)
            .validateBeforeWrite(veTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(1).values }

        val serialized = Ms3TableDefinitions.serializeVeTable(veTable)
        writeMsTableVerified(serialized.toRegions(), "MS3 VE Table 1")
        Logger.d(TAG, "✅ MS3 VE Table 1 gravada e burn executado")
    }

    private suspend fun writeMs2VeTable(veTable: VeTable) {
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                val validationResult = TableValidator(catalog.veTable.metadata).validateBeforeWrite(veTable)
                if (!validationResult.isValid) {
                    throw ValidationException(validationResult)
                }
                confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(1).values }
                val serialized = MegaSpeedIniTableDefinitions.serializeVeTable(catalog.veTable, veTable)
                writeMsTableVerified(serialized.toRegions(), "MegaSpeed VE Table 1")
                Logger.d(TAG, "✅ MegaSpeed VE Table 1 gravada via .ini e burn executado")
                return
            }
        }
        val validationResult = TableValidator(Ms2TableDefinitions.VE_TABLE_1.metadata)
            .validateBeforeWrite(veTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(1).values }

        val serialized = Ms2TableDefinitions.serializeVeTable(veTable)
        writeMsTableVerified(serialized.toRegions(), "MS2 VE Table 1")
        Logger.d(TAG, "✅ MS2 VE Table 1 gravada e burn executado")
    }

    private suspend fun writeMs3IgnitionTable(ignitionTable: IgnitionTable) {
        val validationResult = TableValidator(Ms3TableDefinitions.IGNITION_TABLE_1.metadata)
            .validateBeforeWrite(ignitionTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.IGNITION, ignitionTable.values) { readIgnitionTable(1).values }

        val serialized = Ms3TableDefinitions.serializeIgnitionTable(ignitionTable)
        writeMsTableVerified(serialized.toRegions(), "MS3 Ignition Table 1")
        Logger.d(TAG, "✅ MS3 Ignition Table 1 gravada e burn executado")
    }

    private suspend fun writeMs2IgnitionTable(ignitionTable: IgnitionTable) {
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                val validationResult = TableValidator(catalog.ignitionTable.metadata).validateBeforeWrite(ignitionTable)
                if (!validationResult.isValid) {
                    throw ValidationException(validationResult)
                }
                confirmTableChange(TableChangeKind.IGNITION, ignitionTable.valuesInWholeDegrees()) { readIgnitionTable(1).valuesInWholeDegrees() }
                val serialized = MegaSpeedIniTableDefinitions.serializeIgnitionTable(catalog.ignitionTable, ignitionTable)
                writeMsTableVerified(serialized.toRegions(), "MegaSpeed Ignition Table 1")
                Logger.d(TAG, "✅ MegaSpeed Ignition Table 1 gravada via .ini e burn executado")
                return
            }
        }
        val validationResult = TableValidator(Ms2TableDefinitions.IGNITION_TABLE_1.metadata)
            .validateBeforeWrite(ignitionTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.IGNITION, ignitionTable.valuesInWholeDegrees()) { readIgnitionTable(1).valuesInWholeDegrees() }

        val serialized = Ms2TableDefinitions.serializeIgnitionTable(ignitionTable)
        writeMsTableVerified(serialized.toRegions(), "MS2 Ignition Table 1")
        Logger.d(TAG, "✅ MS2 Ignition Table 1 gravada e burn executado")
    }

    private suspend fun writeMs3AfrTable(afrTable: AfrTable) {
        ConfigValidator.requireValid(TableValidator(Ms3TableDefinitions.AFR_TABLE_1.metadata).validateBeforeWrite(afrTable))
        confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }
        val serialized = Ms3TableDefinitions.serializeAfrTable(afrTable)
        writeMsTableVerified(serialized.toRegions(), "MS3 AFR Table 1")
        Logger.d(TAG, "✅ MS3 AFR Table 1 gravada e burn executado")
    }

    private suspend fun writeMs2AfrTable(afrTable: AfrTable) {
        if (firmwareInfo?.family == EcuFamily.MEGASPEED) {
            megaSpeedIniCatalog?.let { catalog ->
                ConfigValidator.requireValid(TableValidator(catalog.afrTable.metadata).validateBeforeWrite(afrTable))
                confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }
                val serialized = MegaSpeedIniTableDefinitions.serializeAfrTable(catalog.afrTable, afrTable)
                writeMsTableVerified(serialized.toRegions(), "MegaSpeed AFR Table 1")
                Logger.d(TAG, "✅ MegaSpeed AFR Table 1 gravada via .ini e burn executado")
                return
            }
        }
        ConfigValidator.requireValid(TableValidator(Ms2TableDefinitions.AFR_TABLE_1.metadata).validateBeforeWrite(afrTable))
        confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }
        val serialized = Ms2TableDefinitions.serializeAfrTable(afrTable)
        writeMsTableVerified(serialized.toRegions(), "MS2 AFR Table 1")
        Logger.d(TAG, "✅ MS2 AFR Table 1 gravada e burn executado")
    }

    private suspend fun writeRusefiVeTable(veTable: VeTable) {
        rusefiIniCatalog?.let { catalog ->
            val validationResult = TableValidator(catalog.veTable.metadata).validateBeforeWrite(veTable)
            if (!validationResult.isValid) {
                throw ValidationException(validationResult)
            }
            confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(1).values }
            val serialized = RusefiTableDefinitions.serializeVeTableWithLayout(
                layout = catalog.veTable,
                table = veTable,
                signedValues = false,
                valueScale = 10,
            )
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI VE Table 1")
        pendingRusefiVeTableReadback = veTable.copy()
        Logger.d(TAG, "✅ rusEFI VE Table 1 gravada via .ini e burn executado")
        return
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val metadata = if (isF407Discovery) RusefiF407DiscoveryDefinitions.VE_TABLE_1.metadata else RusefiTableDefinitions.VE_TABLE_1.metadata
        val validationResult = TableValidator(metadata)
            .validateBeforeWrite(veTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.VE, veTable.values) { readVeTable(1).values }

        val serialized = if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.serializeVeTable(veTable)
        } else {
            RusefiTableDefinitions.serializeVeTable(veTable)
        }
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI VE Table 1")
        pendingRusefiVeTableReadback = veTable.copy()
        Logger.d(TAG, "✅ rusEFI VE Table 1 gravada e burn executado")
    }

    private suspend fun writeRusefiIgnitionTable(ignitionTable: IgnitionTable) {
        rusefiIniCatalog?.let { catalog ->
            val validationResult = TableValidator(catalog.ignitionTable.metadata).validateBeforeWrite(ignitionTable)
            if (!validationResult.isValid) {
                throw ValidationException(validationResult)
            }
            confirmTableChange(TableChangeKind.IGNITION, ignitionTable.values) { readIgnitionTable(1).values }
            val serialized = RusefiTableDefinitions.serializeIgnitionTableWithLayout(catalog.ignitionTable, ignitionTable)
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI Ignition Table 1")
        pendingRusefiIgnitionTableReadback = ignitionTable.copy()
        Logger.d(TAG, "✅ rusEFI Ignition Table 1 gravada via .ini e burn executado")
        return
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        val metadata = if (isF407Discovery) RusefiF407DiscoveryDefinitions.IGNITION_TABLE_1.metadata else RusefiTableDefinitions.IGNITION_TABLE_1.metadata
        val validationResult = TableValidator(metadata)
            .validateBeforeWrite(ignitionTable)
        if (!validationResult.isValid) {
            throw ValidationException(validationResult)
        }
        confirmTableChange(TableChangeKind.IGNITION, ignitionTable.values) { readIgnitionTable(1).values }

        val serialized = if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.serializeIgnitionTable(ignitionTable)
        } else {
            RusefiTableDefinitions.serializeIgnitionTable(ignitionTable)
        }
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI Ignition Table 1")
        pendingRusefiIgnitionTableReadback = ignitionTable.copy()
        Logger.d(TAG, "✅ rusEFI Ignition Table 1 gravada e burn executado")
    }

    private suspend fun writeRusefiAfrTable(afrTable: AfrTable) {
        rusefiIniCatalog?.let { catalog ->
            ConfigValidator.requireValid(TableValidator(catalog.afrTable.metadata).validateBeforeWrite(afrTable))
            confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }
            val serialized = RusefiTableDefinitions.serializeAfrTableWithLayout(catalog.afrTable, afrTable)
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI AFR Table 1")
        Logger.d(TAG, "✅ rusEFI AFR Table 1 gravada via .ini e burn executado")
        return
        }
        val schemaId = ecuDefinition?.runtime?.schemaId ?: "rusefi-main"
        val isF407Discovery = schemaId == "rusefi-f407-discovery"
        ConfigValidator.requireValid(TableValidator((if (isF407Discovery) RusefiF407DiscoveryDefinitions.AFR_TABLE_1.metadata else RusefiTableDefinitions.AFR_TABLE_1.metadata)).validateBeforeWrite(afrTable))
        confirmTableChange(TableChangeKind.AFR, afrTable.values) { readAfrTable().values }
        val serialized = if (isF407Discovery) {
            RusefiF407DiscoveryDefinitions.serializeAfrTable(afrTable)
        } else {
            RusefiTableDefinitions.serializeAfrTable(afrTable)
        }
        writeRusefiTableVerified(serialized.toRegions(), "rusEFI AFR Table 1")
        Logger.d(TAG, "✅ rusEFI AFR Table 1 gravada e burn executado")
    }

    /**
     * Lê dados em tempo real
     * Em conexões legacy-first (USB/Bluetooth), tenta Legacy primeiro e Modern como fallback.
     * Nas demais, tenta Modern primeiro e faz fallback para Legacy.
     */
    suspend fun readLiveData(): EcuLiveData = withContext(Dispatchers.IO) {
        val ecuFamily = firmwareInfo?.family ?: EcuFamily.UNKNOWN
        val outputSize = ecuDefinition?.runtime?.liveDataBlockSize
            ?: ecuDefinition?.runtime?.blockSize
            ?: tableDefinitions?.ochBlockSize
            ?: 0
        val isModernEra = firmwareInfo?.era?.isModern() == true
        // Firmware com envelope (202201+) não entende comando legacy solto: 'A' é lido como o
        // byte alto de um comprimento, e a ECU trava esperando um payload gigante. Nesses casos
        // o live data é modern, em qualquer transporte, e nunca tenta legacy primeiro.
        val usesModernEnvelope = firmwareInfo?.era?.usesModernEnvelope() == true
        val canTryModern = ecuFamily == EcuFamily.SPEEDUINO &&
            (
                usesModernEnvelope ||
                    connection.supportsModernProtocol() ||
                    connection.supportsModernProtocolFallback()
                ) &&
            outputSize > 0 &&
            isModernEra
        val preferLegacyFirst = connection.prefersLegacyProtocol() && !usesModernEnvelope
        var usedModernRead = false

        val data = if (ecuFamily == EcuFamily.RUSEFI) {
            try {
                drainInputBufferQuietly()
                protocol.readRusefiOutputChannels(outputSize)
            } catch (e: Exception) {
                if (connection.isConnected()) {
                    connection.clearInputBuffer()
                }
                throw e
            }
        } else if (canTryModern && preferLegacyFirst) {
            try {
                protocol.readLiveData(outputSize.takeIf { it > 0 } ?: 128)
            } catch (legacyError: Exception) {
                if (shouldSkipLiveDataFallback(legacyError)) {
                    throw legacyError
                }
                if (isRecoverableLiveDataTimeout(legacyError)) {
                    throw legacyError
                }
                if (!connection.isConnected()) {
                    Logger.e(TAG, "Conexão perdida durante fallback para modern live data")
                    throw Exception("Not connected")
                }

                Logger.w(TAG, "Legacy live data falhou, tentando modern fallback: ${legacyError.message}")
                connection.clearInputBuffer()
                val maxAttempts = 2
                var attempt = 0
                var modernData: ByteArray? = null
                var lastModernError: Exception? = null

                while (attempt < maxAttempts && modernData == null) {
                    attempt++
                    try {
                        modernData = protocol.readLiveDataModern(outputSize)
                        usedModernRead = true
                    } catch (modernError: Exception) {
                        lastModernError = modernError
                        Logger.w(TAG, "Modern fallback falhou (tentativa $attempt/$maxAttempts): ${modernError.message}")
                        if (attempt < maxAttempts) {
                            connection.clearInputBuffer()
                            delay(liveDataRetryDelayMs(modernError))
                        }
                    }
                }

                modernData ?: throw Exception(
                    "Legacy live data failed (${legacyError.message}); modern fallback also failed (${lastModernError?.message})"
                )
            }
        } else if (canTryModern) {
            var lastError: Exception? = null
            val maxAttempts = 2
            var attempt = 0
            var modernData: ByteArray? = null

            while (attempt < maxAttempts && modernData == null) {
                attempt++
                try {
                    // ✅ Tenta Modern Protocol primeiro (Speeduino 2020+)
                    modernData = protocol.readLiveDataModern(outputSize)
                    usedModernRead = true
                } catch (e: Exception) {
                    if (shouldSkipLiveDataFallback(e)) {
                        throw e
                    }
                    if (!connection.isConnected()) {
                        Logger.e(TAG, "Conexão perdida durante leitura de live data")
                        throw Exception("Not connected")
                    }

                    lastError = e
                    Logger.w(TAG, "Modern Protocol falhou (tentativa $attempt/$maxAttempts): ${e.message}")
                    connectionHealth.recordModernLiveFailure(e.message)
                    connection.clearInputBuffer()
                    if (attempt < maxAttempts) {
                        delay(liveDataRetryDelayMs(e))
                    }
                }
            }

            if (modernData == null && usesModernEnvelope) {
                // Nunca cair para legacy num firmware com envelope: o 'A' solto seria lido como
                // byte alto de um comprimento e deixaria a ECU presa esperando payload.
                throw lastError ?: Exception("Modern live data failed after $maxAttempts attempts")
            } else if (modernData == null) {
                Logger.w(TAG, "Modern Protocol falhou após $maxAttempts tentativas, tentando Legacy: ${lastError?.message}")
                connectionHealth.recordProtocolSwitch("modern", "legacy", "live_data_modern_failed")
                // ⚠️ Fallback para Legacy Protocol (versões antigas)
                protocol.readLiveData(outputSize.takeIf { it > 0 } ?: 128)
            } else {
                modernData
            }
        } else {
            protocol.readLiveData(outputSize.takeIf { it > 0 } ?: 128)
        }

        if (outputSize > 0 && data.size != outputSize) {
            // Link que já entregou frames completos e agora devolve outro tamanho = frame
            // desalinhado (CRC de live data é lenient): descartar em vez de parsear lixo como
            // live data, sem emitir oc_mismatch (que vira non-fatal). O stream trata como
            // dessincronização recuperável (limpa buffer, repete e reconecta se persistir).
            if (usedModernRead && fullModernLiveFrameSeen && data.size < outputSize) {
                connection.clearInputBuffer()
                throw Exception(
                    "$LIVE_DATA_UNEXPECTED_SIZE_MARKER: expected=$outputSize actual=${data.size}"
                )
            }
            val mode = if (canTryModern) "modern_or_fallback" else "legacy"
            val message = "oc_mismatch family=${ecuFamily.name} mode=$mode expected=$outputSize actual=${data.size}"
            Logger.w(TAG, "⚠ $message")
            ConnectionTrace.info("live_data", message)
        } else if (usedModernRead && outputSize > 0) {
            fullModernLiveFrameSeen = true
        }

        val isModernData = usedModernRead && data.size == outputSize
        // When legacy command returns exactly ochBlockSize bytes for a known modern-era ECU,
        // the data is still the modern OCH block — use the modern parser (not fromLegacyFrame).
        val isModernFrameBySize = !usedModernRead &&
            isModernEra &&
            ecuFamily == EcuFamily.SPEEDUINO &&
            outputSize > 0 &&
            data.size == outputSize
        if (isModernFrameBySize) {
            ConnectionTrace.info("live_data", "legacy command returned modern-sized frame; using modern parser (size=$outputSize)")
        }
        val liveData = when {
            ecuDefinition?.runtime?.configReadMode == EcuConfigReadMode.LEGACY_PAGE -> {
                EcuLiveDataParser.fromLegacyFrame(data)
            }
            ecuFamily == EcuFamily.RUSEFI && data.size >= outputSize && outputSize > 0 -> {
                RusefiLiveDataParser.fromOutputChannels(data)
            }
            (ecuFamily == EcuFamily.MS2 || ecuFamily == EcuFamily.MEGASPEED) && data.size >= outputSize && outputSize > 0 -> {
                Ms2LiveDataParser.fromOutputChannels(data)
            }
            ecuFamily == EcuFamily.MS3 && data.size >= outputSize && outputSize > 0 -> {
                Ms3LiveDataParser.fromOutputChannels(data)
            }
            isModernData || isModernFrameBySize -> {
                parseOutputChannelsWithFallback(data)
            }
            else -> {
                EcuLiveDataParser.fromLegacyFrame(data)
            }
        }
        logLiveDataSample(data, liveData, isModernData || isModernFrameBySize)
        liveData
    }

    // ==================== Live Data Streaming ====================

    /**
     * Inicia stream contínuo de dados em tempo real
     */
    override fun startLiveDataStream(intervalMs: Long) {
        if (_isStreaming) {
            Logger.w(TAG, "Stream já está ativo, ignorando nova requisição")
            return
        }

        exclusiveAccessReason?.let { reason ->
            Logger.w(TAG, "Live data stream bloqueado: acesso exclusivo ativo ($reason)")
            return
        }

        if (firmwareInfo?.capabilities?.supportsLiveData == false) {
            Logger.w(TAG, "Live data não suportado para ${firmwareInfo?.family}")
            return
        }

        Logger.d(TAG, "Iniciando live data stream (intervalo: ${intervalMs}ms)")

        // Cancelar job anterior se existir
        streamJob?.cancel()
        _isStreaming = true
        liveDataStreamStopRequested = false
        lastLiveDataStreamStartedAtMs = MonotonicClock.nowMillis()
        consecutiveFaultyLiveDataSamples = 0
        pendingLiveDataRecoveryReason = null
        lastAcceptedMsSampleScore = Int.MAX_VALUE
        consecutiveDroppedMsSamples = 0

        streamJob = scope.launch {
            val intervalNs = intervalMs.coerceAtLeast(1L) * 1_000_000L
            var nextTickNs = MonotonicClock.nowNanos()
            var packetCount = 0
            var recoverableReadTimeouts = 0
            var restartReason: String? = null
            while (_isStreaming && connection.isConnected()) {
                try {
                    // Se uma operação crítica detém o canal, o stream cede a vez neste ciclo.
                    val sample = withEcuIoOrNull { readStreamSample() } ?: run {
                        delay(intervalMs)
                        continue
                    }
                    val liveData = sample.data ?: run {
                        delay(intervalMs)
                        continue
                    }
                    recoverableReadTimeouts = 0
                    onDataReceived(liveData)
                    packetCount++
                    connectionHealth.recordFrame()

                    consumePendingLiveDataRecoveryReason()?.let { reason ->
                        restartReason = reason
                        Logger.w(TAG, "Reiniciando stream após amostras inválidas: $reason")
                        ConnectionTrace.info("live_data", "recovering stream after $reason")
                        connectionHealth.recordStreamRecovery()
                        connection.clearInputBuffer()
                        break
                    }

                    // Log a cada 50 pacotes (~5 segundos com intervalo de 100ms)
                    if (packetCount % 50 == 0) {
                        Logger.d(TAG, "Stream ativo: $packetCount pacotes recebidos (RPM: ${liveData.rpm})")
                    }

                    nextTickNs += intervalNs
                    val remainingNs = nextTickNs - MonotonicClock.nowNanos()
                    if (remainingNs > 0L) {
                        delay(remainingNs / 1_000_000L)
                    } else {
                        // Se a leitura ficou mais lenta que o alvo, realinha o relógio sem acumular
                        // drift — mas sempre respeitando um gap mínimo, para nunca emitir comandos
                        // colados uns nos outros num transporte lento.
                        val gapMs = LIVE_STREAM_MIN_COMMAND_GAP_MS.coerceAtMost(intervalMs)
                        delay(gapMs)
                        nextTickNs = MonotonicClock.nowNanos()
                    }
                } catch (_: CancellationException) {
                    // Stream cancelado por troca de fluxo (pause/restart/disconnect).
                    // Isso não é erro de protocolo/transporte.
                    break
                } catch (e: Exception) {
                    val isLinkDesync = isLiveDataLinkDesync(e)
                    val isRecoverableLiveTimeout =
                        _isStreaming &&
                            connection.isConnected() &&
                            (isRecoverableLiveDataTimeout(e) || isLinkDesync)
                    if (isRecoverableLiveTimeout) {
                        recoverableReadTimeouts++
                        connectionHealth.recordRecoverable(isLinkDesync, e.message)
                        val kind = if (isLinkDesync) "recoverable_desync" else "recoverable_timeout"
                        ConnectionTrace.info(
                            "live_data",
                            "$kind attempt=$recoverableReadTimeouts message=${e.message ?: "unknown"}"
                        )
                        Logger.w(
                            TAG,
                            "Falha recuperável no stream ($kind ${recoverableReadTimeouts}/${LIVE_STREAM_RECOVERABLE_TIMEOUT_LIMIT}): ${e.message}"
                        )
                        connection.clearInputBuffer()

                        if (recoverableReadTimeouts < LIVE_STREAM_RECOVERABLE_TIMEOUT_LIMIT) {
                            delay(maxOf(intervalMs.coerceAtLeast(25L), liveDataRetryDelayMs(e)))
                            continue
                        }

                        Logger.e(
                            TAG,
                            "Falha no stream após $recoverableReadTimeouts falhas recuperáveis consecutivas"
                        )
                    }

                    if (_isStreaming) { // Only report error if still streaming
                        Logger.e(TAG, "Stream error: ${e.message}", e)
                        if (packetCount == 0) {
                            ConnectionTrace.error(
                                "live_data",
                                "stream_failed_before_first_packet message=${e.message ?: "unknown"}",
                                e
                            )
                        }
                        // Dessincronização persistente depois que o mesmo comando já tinha sido
                        // aceito neste stream = link ruidoso (bytes perdidos/corrompidos no BT/serial),
                        // não CRC calculado errado pelo app. Sem nenhum pacote válido, mantém a
                        // mensagem crua: aí 0x82 pode ser defeito real de framing e deve ser reportado.
                        val linkDesyncAfterHealthyStream = isLinkDesync && packetCount > 0
                        val streamErrorMessage = if (linkDesyncAfterHealthyStream) {
                            buildLinkDesyncStreamErrorMessage(recoverableReadTimeouts, e)
                        } else {
                            "Stream error: ${e.message}"
                        }
                        onError(streamErrorMessage)

                        if (!connection.isConnected()) {
                            Logger.w(TAG, "🔴 Conexão perdida detectada durante stream")
                            connectionHealth.recordLinkLossDuringStream()
                        } else if (
                            (linkDesyncAfterHealthyStream && !liveDataStreamStopRequested) ||
                                shouldDisconnectAfterStreamFailure(e)
                        ) {
                            Logger.w(
                                TAG,
                                "🔴 Stream falhou com socket ainda marcado como conectado; forçando disconnect"
                            )
                            connectionHealth.recordForcedDisconnect(e.message)
                            disconnect()
                        }
                    }
                    break
                }
            }
            Logger.d(TAG, "Stream finalizado (total: $packetCount pacotes)")
            _isStreaming = false
            if (streamJob === coroutineContext[Job]) {
                streamJob = null
            }
            if (restartReason != null && connection.isConnected()) {
                delay(150)
                startLiveDataStream(intervalMs)
            }
        }
    }

    // internal (não private) para permitir teste direto da classificação de erro, que decide
    // se o stream apenas repete o comando legacy ou escala para um caminho mais agressivo.
    internal fun isRecoverableLiveDataTimeout(error: Exception): Boolean {
        val message = error.message ?: return false
        if (message.startsWith("Timeout: no data received")) {
            return true
        }
        // Resposta truncada é o caso comum num link Bluetooth ruidoso e tem o mesmo tratamento
        // de um timeout parcial: limpar o buffer e repetir o comando legacy. Sem isso o erro
        // escalava para o fallback modern, que não é seguro por aqui (ver canAttemptModernLiveData).
        if (INCOMPLETE_LIVE_DATA_REGEX.containsMatchIn(message)) {
            return true
        }
        // response code 0x80 = SERIAL_RC_TIMEOUT: a ECU não conseguiu montar a resposta a
        // tempo (ocupada processando outro pedido). Os caminhos de write/burn já tratam 0x80
        // como "sem ACK explícito"/sucesso (ver EcuProtocol writeConfigPage/burnConfig);
        // o read de live data devia ter a mesma leniência em vez de escalar como erro de
        // protocolo (era a causa dos non-fatals repetidos "response code = 0x80" no Crashlytics).
        if (message.contains("response code = 0x80", ignoreCase = true)) {
            return true
        }
        // Frame modern vazio (length=0, "response code = null"): o link entregou o envelope mas a ECU/
        // adaptador não tinha payload - é o que sobra de uma rajada de timeouts num Bluetooth
        // instável. Mesmo tratamento do 0x80: limpar o buffer e repetir.
        if (message.contains(EMPTY_LIVE_DATA_RESPONSE, ignoreCase = true)) {
            return true
        }
        val match = PARTIAL_TIMEOUT_REGEX.find(message) ?: return false
        val received = match.groupValues.getOrNull(2)?.toIntOrNull() ?: return false
        return received >= 0
    }

    /**
     * response code 0x82 = SERIAL_RC_CRC_ERR: a ECU recebeu um frame cujo CRC não bate. O frame
     * que o app envia é sempre byte-a-byte o mesmo (e é aceito nos ciclos vizinhos), então isso
     * indica bytes perdidos/corrompidos no caminho ou restos de um frame anterior no buffer da
     * ECU - condição de link, recuperável esperando a ECU descartar o frame parcial.
     */
    internal fun isLiveDataLinkDesync(error: Exception): Boolean {
        val message = error.message ?: return false
        return message.contains(LIVE_DATA_CRC_ERR_RESPONSE, ignoreCase = true) ||
            message.contains(LIVE_DATA_UNEXPECTED_SIZE_MARKER, ignoreCase = true) ||
            (fullModernLiveFrameSeen && message.contains(LEGACY_ASCII_RESPONSE_MARKER, ignoreCase = true))
    }

    internal fun liveDataRetryDelayMs(error: Exception): Long =
        if (isLiveDataLinkDesync(error)) LIVE_DATA_DESYNC_RESYNC_DELAY_MS else 25L

    internal fun buildLinkDesyncStreamErrorMessage(attempts: Int, error: Exception): String =
        "Stream error: unstable communication with the ECU, corrupted data on the link " +
            "($LIVE_DATA_LINK_DESYNC_MARKER attempts=$attempts: ${error.message}); reconectando"

    private fun shouldDisconnectAfterStreamFailure(error: Exception): Boolean {
        if (!connection.isConnected() || liveDataStreamStopRequested) {
            return false
        }

        var current: Throwable? = error
        while (current != null) {
            val message = current.message.orEmpty()
            if (
                message.startsWith("Timeout:", ignoreCase = true) ||
                message.contains("Read timed out", ignoreCase = true) ||
                message.contains("Connection closed by remote", ignoreCase = true) ||
                message.contains("Connection reset", ignoreCase = true) ||
                message.contains("Broken pipe", ignoreCase = true)
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * Para stream de dados
     */
    override fun stopLiveDataStream() {
        Logger.d(TAG, "Parando live data stream...")
        liveDataStreamStopRequested = true
        _isStreaming = false
        pendingLiveDataRecoveryReason = null
        connection.abortPendingRead()
        streamJob?.cancel()
        streamJob = null
    }

    private suspend fun resolveEngineConstantsOrNull(): EngineConstants? {
        return cachedEngineConstants ?: run {
            try {
                readEngineConstants()
            } catch (e: Exception) {
                Logger.w(TAG, "NÇœo foi possÇðvel ler Engine Constants para detectar loadType: ${e.message}")
                null
            }
        }
    }

    override suspend fun readMapSelectionSupport(): MapSelectionSupport {
        if (firmwareInfo?.family != EcuFamily.SPEEDUINO) {
            return MapSelectionSupport()
        }
        if (activeIniDefinition == null) {
            return MapSelectionSupport()
        }

        val veMaps = mutableListOf(1)
        val ignitionMaps = mutableListOf(1)

        for (index in 2..4) {
            val veTableExists = findIniFieldByName("veTable$index") != null
            val veMode = readIniFieldNumericValue("fuel${index}Mode")
            if (veTableExists && (veMode ?: 0) > 0) {
                veMaps += index
            }

            val ignTableExists = findIniFieldByName("advTable$index") != null
            val ignMode = readIniFieldNumericValue("spark${index}Mode")
            if (ignTableExists && (ignMode ?: 0) > 0) {
                ignitionMaps += index
            }
        }

        return MapSelectionSupport(
            veMapIndices = veMaps.distinct().sorted(),
            ignitionMapIndices = ignitionMaps.distinct().sorted(),
        )
    }

    private suspend fun resolveVeLoadType(mapIndex: Int = 1): VeTable.LoadType {
        val engineConstants = resolveEngineConstantsOrNull()
        if (mapIndex > 1) {
            val algorithmBits = readIniFieldNumericValue("fuel${mapIndex}Algorithm")
            return TableDomainFacade.resolveVeLoadType(engineConstants, algorithmBits)
        }
        return TableDomainFacade.resolveVeLoadType(engineConstants)
    }

    private suspend fun resolveIgnitionLoadType(mapIndex: Int = 1): IgnitionTable.LoadType {
        val engineConstants = resolveEngineConstantsOrNull()
        if (mapIndex > 1) {
            val algorithmBits = readIniFieldNumericValue("spark${mapIndex}Algorithm")
            return TableDomainFacade.resolveIgnitionLoadType(engineConstants, algorithmBits)
        }
        return TableDomainFacade.resolveIgnitionLoadType(engineConstants)
    }

    private suspend fun resolveAfrLoadType(isLegacyFormat: Boolean): AfrTable.LoadType {
        return TableDomainFacade.resolveAfrLoadType(resolveEngineConstantsOrNull(), isLegacyFormat)
    }

    private suspend fun isMapLoad(): Boolean {
        return TableDomainFacade.isMapLoad(resolveEngineConstantsOrNull())
    }

    private fun findIniFieldByName(name: String) =
        activeIniDefinition?.fields?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    private suspend fun readIniFieldNumericValue(name: String): Int? {
        val field = findIniFieldByName(name) ?: return null
        val pageId = field.page ?: return null
        val offset = field.offset ?: return null
        val length = when (field.dataType.trim().uppercase()) {
            "U16", "S16" -> 2
            else -> 1
        }
        val data = readConfigChunk(pageId, offset, length)
        if (data.size < length) return null

        val rawValue = when (field.dataType.trim().uppercase()) {
            "U16", "S16" -> (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
            else -> data[0].toInt() and 0xFF
        }

        if (field.kind != IniFieldKind.BITS) {
            return rawValue
        }

        val bitRange = Regex("""\[(\d+):(\d+)]""")
            .find(field.rawDefinition)
            ?.groupValues
            ?.drop(1)
            ?.mapNotNull { it.toIntOrNull() }
            ?: return rawValue
        if (bitRange.size != 2) return rawValue

        val start = bitRange[0]
        val end = bitRange[1]
        if (start > end) return rawValue
        val width = (end - start + 1).coerceAtMost(31)
        val mask = (1 shl width) - 1
        return (rawValue ushr start) and mask
    }

    private fun resolveSpeeduinoTableMetadata(
        tableNames: List<String>,
        fallback: TableMetadata,
        displayName: String,
    ): TableMetadata {
        val field = tableNames.firstNotNullOfOrNull { findIniFieldByName(it) } ?: return fallback
        val shape = field.shape
        return TableDomainFacade.resolveSpeeduinoTableMetadata(
            fieldDataType = field.dataType,
            fieldPage = field.page,
            fieldOffset = field.offset,
            fieldRows = shape?.rows,
            fieldColumns = shape?.columns,
            fallback = fallback,
            displayName = displayName,
        )
    }

    private data class Ms2Alias(
        val pageId: Int,
        val offset: Int,
    )

    private fun resolveMs2Alias(pageNum: Int, offset: Int, length: Int): Ms2Alias? {
        val family = firmwareInfo?.family ?: return null
        if (offset != 0 || length != 288) {
            return null
        }
        return when (pageNum) {
            11 -> when (family) {
                EcuFamily.MS3 -> Ms2Alias(pageId = 0x0C, offset = 0)
                EcuFamily.MS2, EcuFamily.MEGASPEED -> Ms2Alias(pageId = 0x09, offset = 256)
                else -> null
            }
            14 -> when (family) {
                EcuFamily.MS3 -> Ms2Alias(pageId = 0x0D, offset = 0)
                EcuFamily.MS2, EcuFamily.MEGASPEED -> Ms2Alias(pageId = 0x0A, offset = 288)
                else -> null
            }
            else -> null
        }
    }

    private fun isModernTablePage(pageNum: Int, length: Int): Boolean {
        return length == 288 && pageNum in setOf(11, 14)
    }

    private suspend fun burnTableIfSupported(tableId: Int, family: EcuFamily) {
        runCatching {
            protocol.burnTable(tableId = tableId, family = family)
        }.onFailure { error ->
            val message = error.message.orEmpty()
            val notBurnable = message.contains("0x84") ||
                message.contains("RANGE_ERR", ignoreCase = true) ||
                message.contains("value out of range", ignoreCase = true) ||
                message.contains("Incomplete modern response", ignoreCase = true) ||
                message.contains("received 0 bytes", ignoreCase = true) ||
                message.contains("no response", ignoreCase = true)
            if (family == EcuFamily.MS3 && notBurnable) {
                // Não é "não suportado": a ECU não confirmou o burn. Segue (tolerado para MS3), mas
                // vira evento crítico para o usuário saber que essa tabela pode não estar na EEPROM.
                Logger.w(TAG, "Burn de tabela ${formatPageId(tableId)} não confirmado em MS3: $message")
                emitWriteIntegrity(
                    WriteIntegrityEvent(
                        WriteIntegrityKind.BURN_NOT_CONFIRMED, tableId, 0, 0,
                        "burn MS3 tabela ${formatPageId(tableId)}", 0L, null, message.take(120),
                    ),
                )
                return
            }
            throw error
        }
    }

    private suspend fun settleAfterConfigWrite() {
        delay(250)
        runCatching { connection.clearInputBuffer() }
    }

    private fun readU8(data: ByteArray, offset: Int): Int = data[offset].toInt() and 0xFF

    private fun readS8(data: ByteArray, offset: Int): Int = data[offset].toInt()

    private fun readU16(data: ByteArray, offset: Int): Int {
        val lsb = readU8(data, offset)
        val msb = readU8(data, offset + 1)
        return lsb or (msb shl 8)
    }

    private fun writeU8(data: ByteArray, offset: Int, value: Int) {
        data[offset] = value.coerceIn(0, 255).toByte()
    }

    private fun writeS8(data: ByteArray, offset: Int, value: Int) {
        data[offset] = value.coerceIn(-128, 127).toByte()
    }

    private fun writeU16(data: ByteArray, offset: Int, value: Int) {
        val clamped = value.coerceIn(0, 65535)
        data[offset] = (clamped and 0xFF).toByte()
        data[offset + 1] = ((clamped shr 8) and 0xFF).toByte()
    }

    /** Estas páginas usam o layout do Speeduino; gravar em MS/rusEFI escreveria em tabelas erradas. */
    /**
     * No Speeduino 201609 a página 1 é a tabela VE (as constantes do motor, calibração de TPS e pressão ficam na
     * página 2, que tem 64 bytes, e a trigger/serial secundária têm outro layout). Ler ou gravar esses campos pela
     * página 1 devolveria lixo e a gravação corromperia a VE. Do 202008 em diante o layout é o de página 1.
     */
    private fun requireModernPageLayout(operation: String) {
        if (firmwareInfo?.family == EcuFamily.SPEEDUINO && firmwareInfo?.era == FirmwareEra.LEGACY) {
            throw UnsupportedOperationException("$operation: Speeduino 201609 usa outro layout de páginas (necessário 202008 ou mais novo)")
        }
    }

    private fun requireDwellTableSupported(operation: String) {
        val era = firmwareInfo?.era
        if (era != null && !era.hasDwellTable()) {
            throw UnsupportedOperationException("$operation: a tabela de dwell existe a partir do Speeduino 202201 (firmware $era)")
        }
    }

    private fun requireSpeeduinoLayout(operation: String) {
        when (firmwareInfo?.family) {
            EcuFamily.MS2, EcuFamily.MEGASPEED, EcuFamily.MS3, EcuFamily.RUSEFI ->
                throw UnsupportedOperationException("$operation uses the Speeduino page layout and is not supported on ${firmwareInfo?.family}")
            else -> Unit
        }
    }

    private suspend fun ensureWritable(operation: String) {
        connectionHealth.recordWriteOperation(operation)
        if (readOnlySafeModeEnabled) {
            throw IllegalStateException(
                "Read-only safe mode enabled ($operation blocked). Disable manual firmware profile to write."
            )
        }
        val guard = writeGuard ?: return
        if (MonotonicClock.nowMillis() < writeGuardApprovedUntilMs) return
        if (!guard(operation)) throw WriteNotPermittedException(operation)
    }

    /**
     * Pausa stream aguardando o ciclo atual finalizar para evitar respostas pendentes.
     */
    override suspend fun pauseLiveDataStream(timeoutMs: Long) {
        if (!_isStreaming) {
            return
        }

        Logger.d(TAG, "Pausando live data stream...")
        liveDataStreamStopRequested = true
        _isStreaming = false
        connection.abortPendingRead()

        val job = streamJob
        if (job != null) {
            val finished = withTimeoutOrNull(timeoutMs) {
                job.join()
                true
            } ?: false

            if (!finished) {
                Logger.w(TAG, "Timeout aguardando stream, cancelando job")
                job.cancel()
                withTimeoutOrNull(500) {
                    job.join()
                }
            }
        }

        streamJob = null
        pendingLiveDataRecoveryReason = null
        // O abortPendingRead() acima interrompe só a leitura do app: a ECU continua mandando a
        // resposta do último pedido de live data (no MS2, 212 bytes do 'A' cru, ~20 ms a 115200 +
        // latência USB/BT). Limpar uma vez só, na hora, deixava esse resto chegar depois e virar o
        // começo da resposta do próximo comando - provável origem do `Config chunk read failed
        // ... unexpected response code=1` (0x01 = realtime data) nas telas WUE/marcha lenta do
        // MS2, que pausam o stream antes de ler (achado de campo 2026-11, MicroSquirt, v1.6.7).
        runCatching { connection.clearInputBuffer() }
        delay(STREAM_PAUSE_DRAIN_SETTLE_MS)
        runCatching { connection.clearInputBuffer() }
        liveDataStreamStopRequested = false
    }

    private fun shouldSkipLiveDataFallback(error: Exception): Boolean {
        if (liveDataStreamStopRequested) {
            return true
        }
        return error.message?.contains("Read aborted", ignoreCase = true) == true
    }

    // ==================== Data Parsing ====================

    private fun parseOutputChannelsWithFallback(data: ByteArray): EcuLiveData {
        val parsed = EcuLiveDataParser.fromOutputChannels(data)
        val score = liveDataOutOfRangeScore(parsed)
        if (score < 2 || data[0].toInt() != 0) {
            return parsed
        }

        val shifted = shiftOutputChannels(data)
        val shiftedParsed = EcuLiveDataParser.fromOutputChannels(shifted)
        val shiftedScore = liveDataOutOfRangeScore(shiftedParsed)

        return if (shiftedScore < score && shiftedScore <= 1) {
            Logger.w(TAG, "Live data parece desalinhado; aplicando shift de 1 byte (score $score -> $shiftedScore)")
            io.ecucore.connection.ConnectionTrace.info(
                "live_data",
                "shifted output channels by 1 byte (score=$score->$shiftedScore)"
            )
            shiftedParsed
        } else {
            parsed
        }
    }

    private fun shiftOutputChannels(data: ByteArray): ByteArray {
        val shifted = ByteArray(data.size)
        data.copyInto(shifted, 0, 1, data.size)
        shifted[shifted.lastIndex] = 0
        return shifted
    }

    private fun liveDataOutOfRangeScore(data: EcuLiveData): Int {
        var score = 0
        if (data.rpm < 0 || data.rpm > 20000) score++
        if (data.mapPressure >= 256 && data.mapPressure % 256 == 0) score += 2
        if (data.mapPressure > 500) score++
        if (data.tps < 0 || data.tps > 100) score++
        if (data.batteryVoltage < 6.0 || data.batteryVoltage > 20.0) score++
        if (data.coolantTemp < -40 || data.coolantTemp > 170) score++
        if (data.intakeTemp < -40 || data.intakeTemp > 170) score++
        return score
    }

    /** Amostra do stream: [data] `null` = frame descartado pelo filtro de plausibilidade. */
    private class StreamSample(val data: EcuLiveData?)

    /**
     * Leitura do stream, já sob o canal ([withEcuIoOrNull]). Descartar e limpar o buffer aqui
     * dentro garante que o `clearInputBuffer` não apague a resposta de outra operação.
     */
    private suspend fun readStreamSample(): StreamSample {
        val liveData = readLiveData()
        if (!shouldDropImplausibleMsSample(liveData)) {
            return StreamSample(liveData)
        }
        drainInputBufferQuietly()
        return StreamSample(null)
    }

    /**
     * Achado de campo 2026-11 (MicroSquirt "MS2Extra comms342hU", USB, v1.6.7): no meio de um
     * log estável (secl 293, ~900 rpm, CLT 44 °C) veio UM frame com secl=0, rpm=41175,
     * bateria=100 V, CLT=-3007 °C e avanço=-2997.7°, e o seguinte já estava normal. O live data
     * MS vem do 'A' cru (sem cabeçalho nem CRC): bytes sobrando de outra resposta no buffer
     * desalinham o frame e nada no protocolo acusa. Esse frame ia para dashboard e CSV.
     *
     * Só descarta o frame isolado: precisa de uma amostra anterior plausível (score <= 1) e
     * no máximo [MS_IMPLAUSIBLE_SAMPLE_MAX_CONSECUTIVE_DROPS] descartes seguidos. Um estado
     * implausível que persiste (bancada sem sensores, chicote solto) passa a ser mostrado,
     * para o problema real não ficar escondido.
     */
    private fun shouldDropImplausibleMsSample(liveData: EcuLiveData): Boolean {
        val family = firmwareInfo?.family
        if (family != EcuFamily.MS2 && family != EcuFamily.MEGASPEED && family != EcuFamily.MS3) {
            return false
        }
        var score = liveDataOutOfRangeScore(liveData)
        if (liveData.advance < -90 || liveData.advance > 90) score++
        val isolatedSpike = score >= MS_IMPLAUSIBLE_SAMPLE_MIN_SCORE &&
            lastAcceptedMsSampleScore <= 1 &&
            consecutiveDroppedMsSamples < MS_IMPLAUSIBLE_SAMPLE_MAX_CONSECUTIVE_DROPS
        if (isolatedSpike) {
            consecutiveDroppedMsSamples++
            Logger.w(TAG, "Frame MS implausível descartado (score=$score rpm=${liveData.rpm} clt=${liveData.coolantTemp})")
            ConnectionTrace.info(
                "live_data",
                "dropped implausible ms frame score=$score secl=${liveData.secl} rpm=${liveData.rpm} " +
                    "clt=${liveData.coolantTemp} batt=${liveData.batteryVoltage} adv=${liveData.advance}"
            )
            return true
        }
        consecutiveDroppedMsSamples = 0
        lastAcceptedMsSampleScore = score
        return false
    }

    private var lastFaultSampleAtMs = 0L

    private fun logLiveDataSample(data: ByteArray, liveData: EcuLiveData, isModern: Boolean) {
        if (!io.ecucore.connection.ConnectionTrace.enabled) {
            return
        }
        val now = MonotonicClock.nowMillis()
        val (shouldReport, score) = shouldReportLiveDataIssue(liveData)
        if (!shouldReport || isWithinLiveDataWarmupWindow(now)) {
            consecutiveFaultyLiveDataSamples = 0
            return
        }

        consecutiveFaultyLiveDataSamples += 1
        if (consecutiveFaultyLiveDataSamples < LIVE_DATA_FAULT_CONSECUTIVE_THRESHOLD) {
            return
        }

        maybeScheduleLiveDataRecovery(now, score)

        liveDataSampleCounter += 1
        if (liveDataSampleCounter % 25 != 0) {
            return
        }
        if (now - lastFaultSampleAtMs < LIVE_DATA_FAULT_REPORT_INTERVAL_MS) {
            return
        }
        lastFaultSampleAtMs = now

        val hex = data.joinToString(" ") { it.toHex02() }
        val message = buildLiveDataFaultMessage(
            data = data,
            liveData = liveData,
            isModern = isModern,
            score = score,
            hexPayload = hex,
            faultCount = consecutiveFaultyLiveDataSamples
        )
        io.ecucore.connection.ConnectionTrace.info("live_data", message)
    }

    private fun isWithinLiveDataWarmupWindow(now: Long): Boolean {
        val startedAt = lastLiveDataStreamStartedAtMs
        return startedAt <= 0L || now - startedAt < LIVE_DATA_STREAM_WARMUP_MS
    }

    private fun maybeScheduleLiveDataRecovery(now: Long, score: Int) {
        if (!_isStreaming || !connection.isConnected()) {
            return
        }
        if (pendingLiveDataRecoveryReason != null) {
            return
        }
        if (now - lastFaultRecoveryAtMs < LIVE_DATA_FAULT_RECOVERY_INTERVAL_MS) {
            return
        }
        lastFaultRecoveryAtMs = now
        pendingLiveDataRecoveryReason =
            "faulty_sample score=$score count=$consecutiveFaultyLiveDataSamples"
    }

    private fun consumePendingLiveDataRecoveryReason(): String? {
        val pending = pendingLiveDataRecoveryReason
        pendingLiveDataRecoveryReason = null
        return pending
    }

    private fun shouldReportLiveDataIssue(liveData: EcuLiveData): Pair<Boolean, Int> {
        val score = liveDataOutOfRangeScore(liveData)
        return Pair(score >= 3, score)
    }

    private fun buildLiveDataFaultMessage(
        data: ByteArray,
        liveData: EcuLiveData,
        isModern: Boolean,
        score: Int,
        hexPayload: String,
        faultCount: Int
    ): String {
        val batteryStr = formatDecimal(liveData.batteryVoltage, 1)
        return buildString {
            append("faulty sample score=$score")
            append(" count=$faultCount")
            append(" ${if (isModern) "modern" else "legacy"}")
            append(" len=${data.size}")
            append(" rpm=${liveData.rpm}")
            append(" map=${liveData.mapPressure}")
            append(" tps=${liveData.tps}")
            append(" batt=$batteryStr")
            append(" temp=${liveData.coolantTemp}/${liveData.intakeTemp}")
            append(" bytes=$hexPayload")
        }
    }
}
