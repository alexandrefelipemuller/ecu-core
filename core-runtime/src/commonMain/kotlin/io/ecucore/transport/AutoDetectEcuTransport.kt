package io.ecucore.transport

import io.ecucore.model.Ms3GenericSensorConfig
import io.ecucore.model.Ms3GenericSensorsSnapshot
import io.ecucore.definition.IniDefinition
import io.ecucore.ecu.FirmwareInfo
import io.ecucore.model.AfrTable
import io.ecucore.model.DwellTable
import io.ecucore.model.EcuCapabilities
import io.ecucore.model.EcuFamily
import io.ecucore.model.EcuPageDescriptor
import io.ecucore.model.EngineConstants
import io.ecucore.model.EngineProtectionConfig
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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.ecucore.transport.EcuTransport

/**
 * Tenta protocolo padrão (Speeduino/Mega/rusEFI) e faz fallback para OBD2.
 */
class AutoDetectEcuTransport(
    private val primaryTransport: EcuTransport,
    private val obd2FallbackTransport: EcuTransport,
    private val diagnosticsSink: ConnectionDiagnosticsSink = NoopConnectionDiagnosticsSink,
) : EcuTransport, Obd2DiagnosticsCapable {
    private val connectMutex = Mutex()
    private var activeTransport: EcuTransport? = null

    /** Transporte escolhido na conexão (primário ou fallback), ou null se desconectado. */
    fun activeTransportOrNull(): EcuTransport? = activeTransport

    override suspend fun connect() {
        connectMutex.withLock {
            val current = activeTransport
            if (current?.isConnected() == true) {
                return
            }

            val primaryError = runCatching {
                primaryTransport.connect()
                activeTransport = primaryTransport
                diagnosticsSink.log("autodetect", "protocol", "selected=primary")
            }.exceptionOrNull()

            if (primaryError == null) {
                return
            }
            if (primaryError is CancellationException) {
                throw primaryError
            }

            runCatching { primaryTransport.disconnect() }

            val fallbackError = runCatching {
                obd2FallbackTransport.connect()
                activeTransport = obd2FallbackTransport
                diagnosticsSink.log("autodetect", "protocol", "selected=obd2_fallback")
            }.exceptionOrNull()

            if (fallbackError == null) {
                return
            }
            if (fallbackError is CancellationException) {
                throw fallbackError
            }

            activeTransport = null
            runCatching { obd2FallbackTransport.disconnect() }

            val primaryMessage = primaryError.message ?: primaryError::class.simpleName
            val fallbackMessage = fallbackError.message ?: fallbackError::class.simpleName
            throw IllegalStateException(
                "Standard protocol and OBD2 fallback both failed. " +
                    "Standard: $primaryMessage | OBD2: $fallbackMessage",
                fallbackError
            )
        }
    }

    override fun disconnect() {
        runCatching { primaryTransport.disconnect() }
        runCatching { obd2FallbackTransport.disconnect() }
        activeTransport = null
    }

    override fun isConnected(): Boolean {
        return activeTransport?.isConnected() == true
    }

    private fun selected(): EcuTransport = activeTransport ?: primaryTransport

    override fun isStreaming(): Boolean = selected().isStreaming()

    override fun startLiveDataStream(intervalMs: Long) = selected().startLiveDataStream(intervalMs)

    override fun stopLiveDataStream() = selected().stopLiveDataStream()

    override suspend fun pauseLiveDataStream(timeoutMs: Long) = selected().pauseLiveDataStream(timeoutMs)

    override suspend fun getFirmwareInfo(): String = selected().getFirmwareInfo()

    override fun getFirmwareInfoCached(): FirmwareInfo? = selected().getFirmwareInfoCached()

    override fun getEcuFamily(): EcuFamily = selected().getEcuFamily()

    override fun getEcuCapabilities(): EcuCapabilities? = selected().getEcuCapabilities()
    override fun getHandshakeFallbackReason(): String? = selected().getHandshakeFallbackReason()
    override fun getConnectionHealth(): io.ecucore.ConnectionHealthSnapshot? = selected().getConnectionHealth()

    override fun getTableDefinitions(): TableDefinitions? = selected().getTableDefinitions()

    override fun getEcuPageCatalog(): List<EcuPageDescriptor> = selected().getEcuPageCatalog()

    override fun getPinLayoutInfoCached(): PinLayoutInfo? = selected().getPinLayoutInfoCached()

    override fun getConnectionProfileTag(): String? = selected().getConnectionProfileTag()

    override fun getLegacyConfigBlockSizeOverride(): Int? = selected().getLegacyConfigBlockSizeOverride()

    override fun cachePinLayoutInfo(info: PinLayoutInfo?) = selected().cachePinLayoutInfo(info)

    override fun invalidateConfigPageCache() = selected().invalidateConfigPageCache()

    override suspend fun validateConfigPageCache(adoptSessionReads: Boolean) =
        selected().validateConfigPageCache(adoptSessionReads)

    override fun isReadOnlySafeMode(): Boolean = selected().isReadOnlySafeMode()

    override fun applyIniDefinition(definition: IniDefinition): Boolean = selected().applyIniDefinition(definition)

    override fun setManualFirmwareProfile(signature: String, readOnly: Boolean) {
        primaryTransport.setManualFirmwareProfile(signature, readOnly)
        obd2FallbackTransport.setManualFirmwareProfile(signature, readOnly)
    }

    override suspend fun getSerialCapability(): SerialCapability = selected().getSerialCapability()

    override suspend fun sendLegacyPassthrough(
        command: ByteArray,
        expectResponse: Boolean,
        responseSize: Int?,
    ): ByteArray = selected().sendLegacyPassthrough(command, expectResponse, responseSize)

    override suspend fun readFullPage(pageNum: Int, pageSize: Int, blockSize: Int): ByteArray =
        selected().readFullPage(pageNum, pageSize, blockSize)

    override suspend fun readVeTable(mapIndex: Int): VeTable = selected().readVeTable(mapIndex)

    override suspend fun readIgnitionTable(mapIndex: Int): IgnitionTable = selected().readIgnitionTable(mapIndex)

    override suspend fun readAfrTable(): AfrTable = selected().readAfrTable()

    override suspend fun readDwellTable(): DwellTable = selected().readDwellTable()

    override suspend fun readEngineConstants(): EngineConstants = selected().readEngineConstants()

    override suspend fun readTriggerSettings(): TriggerSettings = selected().readTriggerSettings()

    override suspend fun captureMegaSpeedLog(kind: MegaSpeedLoggerKind, timeoutMs: Long): MegaSpeedLogCapture =
        selected().captureMegaSpeedLog(kind, timeoutMs)

    override suspend fun readMegaSpeedTestStatus(): MegaSpeedTestStatus =
        selected().readMegaSpeedTestStatus()

    override suspend fun readMegaSpeedTestParams(): MegaSpeedTestParams =
        selected().readMegaSpeedTestParams()

    override suspend fun writeMegaSpeedTestParams(params: MegaSpeedTestParams) =
        selected().writeMegaSpeedTestParams(params)

    override suspend fun readMegaSpeedIdleTestParams() = selected().readMegaSpeedIdleTestParams()

    override suspend fun writeMegaSpeedIdleTestParams(params: MegaSpeedIdleTestParams, pwm: Boolean) =
        selected().writeMegaSpeedIdleTestParams(params, pwm)

    override suspend fun executeMegaSpeedTestCommand(command: MegaSpeedTestCommand) =
        selected().executeMegaSpeedTestCommand(command)

    override suspend fun emergencyStopMegaSpeedTest(): Int =
        selected().emergencyStopMegaSpeedTest()

    override suspend fun readMegaSpeedConfigView(view: MegaSpeedConfigView): IniConfigView =
        selected().readMegaSpeedConfigView(view)

    override suspend fun readMegaSpeedFieldValues(fields: List<String>): Map<String, Double> =
        selected().readMegaSpeedFieldValues(fields)

    override suspend fun readIniCurve(name: String): List<Double> =
        selected().readIniCurve(name)

    override suspend fun writeIniCurve(name: String, values: List<Double>) =
        selected().writeIniCurve(name, values)

    override suspend fun writeMegaSpeedConfigField(field: String, value: Double) =
        selected().writeMegaSpeedConfigField(field, value)

    override suspend fun readAntiTheftLocked(): Boolean = selected().readAntiTheftLocked()

    override suspend fun lockAntiTheft(): Int = selected().lockAntiTheft()

    override suspend fun unlockAntiTheft(originalRaw: Int?) = selected().unlockAntiTheft(originalRaw)

    override suspend fun readRusefiInputOutputSnapshot(): RusefiInputOutputSnapshot =
        selected().readRusefiInputOutputSnapshot()

    override suspend fun readEngineProtectionConfig(): EngineProtectionConfig =
        selected().readEngineProtectionConfig()

    override suspend fun readIdleControlSettings() = selected().readIdleControlSettings()

    override suspend fun writeIdleControlSettings(
        settings: io.ecucore.model.IdleControlSettings,
        burn: Boolean,
    ) = selected().writeIdleControlSettings(settings, burn)

    override suspend fun readClosedLoopCorrectionConfig() = selected().readClosedLoopCorrectionConfig()

    override suspend fun writeClosedLoopCorrectionConfig(
        config: io.ecucore.model.ClosedLoopCorrectionConfig,
        burn: Boolean,
    ) = selected().writeClosedLoopCorrectionConfig(config, burn)

    override suspend fun readMapSelectionSupport() = selected().readMapSelectionSupport()

    override suspend fun readPressureCalibration(): PressureCalibration = selected().readPressureCalibration()

    override suspend fun writePressureCalibration(calibration: PressureCalibration, burn: Boolean) =
        selected().writePressureCalibration(calibration, burn)

    override suspend fun readTpsCalibration(): TpsCalibration = selected().readTpsCalibration()

    override suspend fun writeTpsCalibration(calibration: TpsCalibration, burn: Boolean) =
        selected().writeTpsCalibration(calibration, burn)

    override suspend fun readMs3GenericSensors(): Ms3GenericSensorsSnapshot = selected().readMs3GenericSensors()

    override suspend fun writeMs3GenericSensor(config: Ms3GenericSensorConfig, burn: Boolean) =
        selected().writeMs3GenericSensor(config, burn)

    override suspend fun readSecondarySerialConfig(): SecondarySerialConfig =
        selected().readSecondarySerialConfig()

    override suspend fun writeSecondarySerialConfig(config: SecondarySerialConfig, burn: Boolean) =
        selected().writeSecondarySerialConfig(config, burn)

    override suspend fun writeEngineProtectionConfig(config: EngineProtectionConfig, burn: Boolean) =
        selected().writeEngineProtectionConfig(config, burn)

    override suspend fun writeTriggerSettings(settings: TriggerSettings, burn: Boolean) =
        selected().writeTriggerSettings(settings, burn)

    override suspend fun writeRawPage(pageNum: Int, data: ByteArray) = selected().writeRawPage(pageNum, data)

    override suspend fun writeRawPageWithoutBurn(pageNum: Int, data: ByteArray) =
        selected().writeRawPageWithoutBurn(pageNum, data)

    override suspend fun writeRawPageChunkedWithoutBurn(pageNum: Int, data: ByteArray, chunkSize: Int, startOffset: Int) =
        selected().writeRawPageChunkedWithoutBurn(pageNum, data, chunkSize, startOffset)

    override suspend fun burnConfigs() = selected().burnConfigs()

    override suspend fun burnLastWrittenLegacyPage() = selected().burnLastWrittenLegacyPage()

    override suspend fun writeVeTable(veTable: VeTable, mapIndex: Int) =
        selected().writeVeTable(veTable, mapIndex)

    override suspend fun writeIgnitionTable(ignitionTable: IgnitionTable, mapIndex: Int) =
        selected().writeIgnitionTable(ignitionTable, mapIndex)

    override suspend fun writeAfrTable(afrTable: AfrTable) = selected().writeAfrTable(afrTable)

    override suspend fun writeDwellTable(dwellTable: DwellTable) = selected().writeDwellTable(dwellTable)

    override suspend fun writeEngineConstants(engineConstants: EngineConstants) =
        selected().writeEngineConstants(engineConstants)

    override suspend fun readDtcCodes(): List<DtcCode> =
        (selected() as? Obd2DiagnosticsCapable)?.readDtcCodes() ?: emptyList()

    override suspend fun readPendingDtcCodes(): List<DtcCode> =
        (selected() as? Obd2DiagnosticsCapable)?.readPendingDtcCodes() ?: emptyList()

    override suspend fun clearDtcCodes(): Boolean =
        (selected() as? Obd2DiagnosticsCapable)?.clearDtcCodes() ?: false

    override suspend fun clearDtcCodesDetailed(): DtcClearResult =
        (selected() as? Obd2DiagnosticsCapable)?.clearDtcCodesDetailed() ?: DtcClearResult.REFUSED

    override fun isDtcProfileUnverified(): Boolean =
        (selected() as? Obd2DiagnosticsCapable)?.isDtcProfileUnverified() ?: false

    override fun dtcSupportInfo(): Map<String, String> =
        (selected() as? Obd2DiagnosticsCapable)?.dtcSupportInfo().orEmpty()

    override fun isDiagnosticsAvailable(): Boolean =
        (selected() as? Obd2DiagnosticsCapable)?.isDiagnosticsAvailable() ?: false
}

/** Desce por cadeias de [AutoDetectEcuTransport] até o transporte realmente em uso. */
fun EcuTransport.resolveActive(): EcuTransport {
    var current: EcuTransport = this
    while (current is AutoDetectEcuTransport) {
        current = current.activeTransportOrNull() ?: return current
    }
    return current
}
