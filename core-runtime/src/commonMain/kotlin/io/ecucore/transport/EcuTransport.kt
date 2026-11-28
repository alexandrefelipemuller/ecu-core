package io.ecucore.transport

import io.ecucore.model.Ms3GenericSensorConfig
import io.ecucore.model.Ms3GenericSensorsSnapshot
import io.ecucore.EcuLiveData
import io.ecucore.definition.IniDefinition
import io.ecucore.ecu.FirmwareInfo
import io.ecucore.model.AfrTable
import io.ecucore.model.DwellTable
import io.ecucore.model.ClosedLoopCorrectionConfig
import io.ecucore.model.EcuCapabilities
import io.ecucore.model.EcuFamily
import io.ecucore.model.EcuPageDescriptor
import io.ecucore.model.EngineConstants
import io.ecucore.model.EngineProtectionConfig
import io.ecucore.model.IdleControlSettings
import io.ecucore.model.IgnitionTable
import io.ecucore.model.PinLayoutInfo
import io.ecucore.model.PressureCalibration
import io.ecucore.model.IniConfigView
import io.ecucore.model.MegaSpeedConfigView
import io.ecucore.model.MegaSpeedLogCapture
import io.ecucore.model.MegaSpeedLoggerKind
import io.ecucore.model.MegaSpeedIdleTestParams
import io.ecucore.model.MegaSpeedTestCommand
import io.ecucore.model.MegaSpeedTestParams
import io.ecucore.model.MegaSpeedTestStatus
import io.ecucore.model.RusefiInputOutputSnapshot
import io.ecucore.model.SecondarySerialConfig
import io.ecucore.model.TableDefinitions
import io.ecucore.model.TpsCalibration
import io.ecucore.model.TriggerSettings
import io.ecucore.model.VeTable
import io.ecucore.protocol.SerialCapability

interface EcuTransport {
    suspend fun connect()

    fun disconnect()

    fun isConnected(): Boolean

    fun isStreaming(): Boolean

    fun startLiveDataStream(intervalMs: Long = 100)

    fun stopLiveDataStream()

    /**
     * Pede ANTES de pausar o live stream as confirmações que a gravação pediria no meio do caminho
     * (aviso de uso/veículo em movimento e, com [kind], "mudança grande" na tabela). A aprovação é
     * reaproveitada pela gravação seguinte, que então não para esperando o usuário com a linha muda
     * (pontes Wi-Fi/serial e simuladores derrubam conexão ociosa; Bluetooth instável idem).
     * Recusa lança [io.ecucore.WriteNotPermittedException] / [io.ecucore.TableChangeRejectedException].
     * Padrão: nada a confirmar (transportes sem guardas, ex.: demo).
     */
    suspend fun preauthorizeWrite(
        operation: String,
        kind: io.ecucore.model.TableChangeKind? = null,
        values: List<List<Int>>? = null,
        mapIndex: Int = 1,
    ) {}

    suspend fun pauseLiveDataStream(timeoutMs: Long = 6000) {
        stopLiveDataStream()
    }

    suspend fun getFirmwareInfo(): String

    fun getFirmwareInfoCached(): FirmwareInfo?

    /** Descarta respostas atrasadas do canal (frame defasado). Default no-op. */
    suspend fun drainStaleResponses() {}

    /**
     * Declara uma operação crítica (reset de fábrica) como dona exclusiva da ECU: o live
     * stream não é reiniciado enquanto ativo. Sempre pareado com [endExclusiveAccess].
     */
    fun beginExclusiveAccess(reason: String) {}

    fun endExclusiveAccess() {}

    fun isExclusiveAccessActive(): Boolean = false

    /** Executa [block] segurando o canal do começo ao fim (sequência indivisível). */
    suspend fun <T> withEcuIoLock(block: suspend () -> T): T = block()

    fun getEcuFamily(): EcuFamily

    fun getEcuCapabilities(): EcuCapabilities?

    /**
     * Motivo pelo qual o handshake caiu para legacy depois de falhar no envelope moderno
     * (`legacy_ascii_reply`, `modern_timeout`, `modern_error`), ou `null` se não houve fallback.
     * Só o [io.ecucore.EcuClient] sabe; os demais transportes não têm esse conceito.
     */
    fun getHandshakeFallbackReason(): String? = null

    /**
     * Saúde da sessão (falhas recuperáveis, trocas de protocolo, retries de gravação, ...). Só o
     * [io.ecucore.EcuClient] mede isso; os demais transportes devolvem `null`.
     */
    fun getConnectionHealth(): io.ecucore.ConnectionHealthSnapshot? = null

    fun getTableDefinitions(): TableDefinitions?

    fun getEcuPageCatalog(): List<EcuPageDescriptor> = emptyList()

    fun getPinLayoutInfoCached(): PinLayoutInfo? = null

    fun getConnectionProfileTag(): String? = null

    fun getLegacyConfigBlockSizeOverride(): Int? = null

    fun cachePinLayoutInfo(info: PinLayoutInfo?) {}

    /**
     * Descarta o cache persistente de páginas de configuração desta ECU (se houver), forçando a
     * próxima leitura de página a ir na ECU em vez de servir bytes potencialmente desatualizados.
     * Deve ser chamado antes de um download completo explicitamente pedido pelo usuário
     * ("Sincronizar"), para não sobrescrever mudanças feitas na ECU por fora do app.
     */
    fun invalidateConfigPageCache() {}

    /**
     * Confere o cache persistente de páginas contra o CRC32 que a ECU informa ('d' no Speeduino,
     * 'k' no MS2/MegaSpeed). Página com CRC igual ao registrado tem a validade renovada; diferente
     * é descartada (outro tuner/aparelho mexeu na ECU). Com [adoptSessionReads], páginas lidas da
     * ECU nesta conexão e ainda sem CRC registrado passam a ter o CRC atual (chamar depois do sync).
     * ECU que não responde ao CRC mantém o comportamento antigo (só TTL).
     */
    suspend fun validateConfigPageCache(adoptSessionReads: Boolean = false): ConfigPageCacheValidation =
        ConfigPageCacheValidation.NONE

    fun isReadOnlySafeMode(): Boolean = false

    fun getConnectionInfo(): String = ""

    suspend fun getProductString(): String = ""

    fun clearManualFirmwareProfile() {}

    fun applyIniDefinition(definition: IniDefinition): Boolean = false

    fun setManualFirmwareProfile(signature: String, readOnly: Boolean = true) {}

    suspend fun getSerialCapability(): SerialCapability =
        SerialCapability(protocolVersion = 1, blockingFactor = 256, tableBlockingFactor = 256)

    suspend fun sendLegacyPassthrough(
        command: ByteArray,
        expectResponse: Boolean = false,
        responseSize: Int? = null,
    ): ByteArray = throw UnsupportedOperationException("Legacy passthrough not supported by this transport")

    suspend fun readFullPage(pageNum: Int, pageSize: Int, blockSize: Int): ByteArray =
        throw UnsupportedOperationException("Page read not supported by this transport")

    suspend fun readVeTable(mapIndex: Int = 1): VeTable =
        throw UnsupportedOperationException("VE table not supported by this transport")

    suspend fun readIgnitionTable(mapIndex: Int = 1): IgnitionTable =
        throw UnsupportedOperationException("Ignition table not supported by this transport")

    suspend fun readAfrTable(): AfrTable =
        throw UnsupportedOperationException("AFR table not supported by this transport")

    suspend fun readDwellTable(): DwellTable =
        throw UnsupportedOperationException("Dwell table not supported by this transport")

    suspend fun readEngineConstants(): EngineConstants =
        throw UnsupportedOperationException("Engine constants not supported by this transport")

    suspend fun readTriggerSettings(): TriggerSettings =
        throw UnsupportedOperationException("Trigger settings not supported by this transport")

    suspend fun readRusefiInputOutputSnapshot(): RusefiInputOutputSnapshot =
        throw UnsupportedOperationException("I/O snapshot not supported by this transport")

    suspend fun readMegaSpeedConfigView(view: MegaSpeedConfigView): IniConfigView =
        throw UnsupportedOperationException("MegaSpeed config view not supported by this transport")

    /** Valores atuais (unidade do usuário) de campos de [MegaSpeedWritableFields], lidos da ECU. */
    suspend fun readMegaSpeedFieldValues(fields: List<String>): Map<String, Double> =
        throw UnsupportedOperationException("MegaSpeed field read not supported by this transport")

    /** Grava um campo de [MegaSpeedWritableFields] (só os bytes alterados), confere por releitura e dá burn. */
    suspend fun writeMegaSpeedConfigField(field: String, value: Double): Unit =
        throw UnsupportedOperationException("MegaSpeed field write not supported by this transport")

    /** Partida travada pelo antifurto ([io.ecucore.model.EcuAntiTheft]): MegaSpeed e Speeduino. */
    suspend fun readAntiTheftLocked(): Boolean =
        throw UnsupportedOperationException("Anti-theft not supported by this transport")

    /**
     * Curva 1D do .ini (família MS2) na unidade do .ini; `tempTable` sempre em °F
     * (use [io.ecucore.model.IniTemperature] para °C). Só nomes de [io.ecucore.model.Ms2WritableFields.curves].
     */
    suspend fun readIniCurve(name: String): List<Double> =
        throw UnsupportedOperationException("INI curve read not supported by this transport")

    /** Grava a curva 1D (só a faixa de bytes alterada), confere por releitura e dá burn da página. */
    suspend fun writeIniCurve(name: String, values: List<Double>): Unit =
        throw UnsupportedOperationException("INI curve write not supported by this transport")

    /** Trava a partida (motor parado), confere e dá burn; devolve o valor original do desafogador. */
    suspend fun lockAntiTheft(): Int =
        throw UnsupportedOperationException("Anti-theft not supported by this transport")

    /** Destrava com [originalRaw] ou, se nulo, com o original guardado na própria trava. */
    suspend fun unlockAntiTheft(originalRaw: Int? = null): Unit =
        throw UnsupportedOperationException("Anti-theft not supported by this transport")

    suspend fun readMegaSpeedTestStatus(): MegaSpeedTestStatus =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    suspend fun readMegaSpeedTestParams(): MegaSpeedTestParams =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    suspend fun writeMegaSpeedTestParams(params: MegaSpeedTestParams): Unit =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    suspend fun readMegaSpeedIdleTestParams(): MegaSpeedIdleTestParams =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    /** Grava posição/homing do teste da lenta em RAM (sem burn). [pwm] limita a posição a 0..100 %. */
    suspend fun writeMegaSpeedIdleTestParams(params: MegaSpeedIdleTestParams, pwm: Boolean = false): Unit =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    suspend fun executeMegaSpeedTestCommand(command: MegaSpeedTestCommand): Unit =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    /** Desliga tudo e sai do modo de teste, best effort. Devolve quantos comandos falharam. */
    suspend fun emergencyStopMegaSpeedTest(): Int =
        throw UnsupportedOperationException("MegaSpeed output test not supported by this transport")

    /**
     * Captura um logger de dente/gatilho/composto da MegaSpeed: arma, espera a ECU sinalizar buffer
     * completo (status3 & 0x02) e lê. Lança [IllegalStateException] se não completar em [timeoutMs].
     */
    suspend fun captureMegaSpeedLog(kind: MegaSpeedLoggerKind, timeoutMs: Long = 10_000L): MegaSpeedLogCapture =
        throw UnsupportedOperationException("MegaSpeed logger not supported by this transport")

    suspend fun readEngineProtectionConfig(): EngineProtectionConfig =
        throw UnsupportedOperationException("Engine protection not supported by this transport")

    suspend fun readIdleControlSettings(): IdleControlSettings =
        throw UnsupportedOperationException("Idle control not supported by this transport")

    suspend fun writeIdleControlSettings(settings: IdleControlSettings, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("Idle control write not supported by this transport")

    suspend fun readClosedLoopCorrectionConfig(): ClosedLoopCorrectionConfig =
        throw UnsupportedOperationException("Closed-loop correction not supported by this transport")

    suspend fun writeClosedLoopCorrectionConfig(
        config: ClosedLoopCorrectionConfig,
        burn: Boolean = true,
    ): Unit = throw UnsupportedOperationException("Closed-loop correction write not supported by this transport")

    suspend fun readMapSelectionSupport(): MapSelectionSupport =
        throw UnsupportedOperationException("Map selection support not supported by this transport")

    suspend fun readPressureCalibration(): PressureCalibration =
        throw UnsupportedOperationException("Pressure calibration not supported by this transport")

    suspend fun writePressureCalibration(calibration: PressureCalibration, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("Pressure calibration write not supported by this transport")

    suspend fun readTpsCalibration(): TpsCalibration =
        throw UnsupportedOperationException("TPS calibration not supported by this transport")

    suspend fun writeTpsCalibration(calibration: TpsCalibration, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("TPS calibration write not supported by this transport")

    suspend fun readMs3GenericSensors(): Ms3GenericSensorsSnapshot =
        throw UnsupportedOperationException("MS3 generic sensors not supported by this transport")

    suspend fun writeMs3GenericSensor(config: Ms3GenericSensorConfig, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("MS3 generic sensor write not supported by this transport")

    suspend fun readSecondarySerialConfig(): SecondarySerialConfig =
        throw UnsupportedOperationException("Secondary serial config not supported by this transport")

    suspend fun writeSecondarySerialConfig(config: SecondarySerialConfig, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("Secondary serial config write not supported by this transport")

    suspend fun writeEngineProtectionConfig(config: EngineProtectionConfig, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("Engine protection write not supported by this transport")

    suspend fun writeTriggerSettings(settings: TriggerSettings, burn: Boolean = true): Unit =
        throw UnsupportedOperationException("Trigger settings write not supported by this transport")

    suspend fun writeRawPage(pageNum: Int, data: ByteArray): Unit =
        throw UnsupportedOperationException("Raw page write not supported by this transport")

    suspend fun writeRawPageWithoutBurn(pageNum: Int, data: ByteArray): Unit =
        throw UnsupportedOperationException("Raw page write not supported by this transport")

    suspend fun writeRawPageChunkedWithoutBurn(
        pageNum: Int,
        data: ByteArray,
        chunkSize: Int = 64,
        startOffset: Int = 0,
    ): Unit = throw UnsupportedOperationException("Chunked raw page write not supported by this transport")

    suspend fun burnConfigs(): Unit =
        throw UnsupportedOperationException("Burn not supported by this transport")

    suspend fun burnLastWrittenLegacyPage(): Unit =
        burnConfigs()

    suspend fun writeVeTable(veTable: VeTable, mapIndex: Int = 1): Unit =
        throw UnsupportedOperationException("VE table write not supported by this transport")

    suspend fun writeIgnitionTable(ignitionTable: IgnitionTable, mapIndex: Int = 1): Unit =
        throw UnsupportedOperationException("Ignition table write not supported by this transport")

    suspend fun writeAfrTable(afrTable: AfrTable): Unit =
        throw UnsupportedOperationException("AFR table write not supported by this transport")

    suspend fun writeDwellTable(dwellTable: DwellTable): Unit =
        throw UnsupportedOperationException("Dwell table write not supported by this transport")

    suspend fun writeEngineConstants(engineConstants: EngineConstants): Unit =
        throw UnsupportedOperationException("Engine constants write not supported by this transport")
}

/** Resultado de [EcuTransport.validateConfigPageCache]. */
data class ConfigPageCacheValidation(
    /** CRC igual ao registrado: cache mantido e renovado. */
    val confirmed: List<Int> = emptyList(),
    /** CRC diferente (ou sem CRC registrado de sessão anterior): cache descartado. */
    val invalidated: List<Int> = emptyList(),
    /** Lidas nesta conexão: CRC atual registrado. */
    val adopted: List<Int> = emptyList(),
    /** ECU não informou CRC: cache mantido só pelo TTL. */
    val unverified: List<Int> = emptyList(),
) {
    companion object {
        val NONE = ConfigPageCacheValidation()
    }
}
