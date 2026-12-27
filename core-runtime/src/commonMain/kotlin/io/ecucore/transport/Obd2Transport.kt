package io.ecucore.transport

import io.ecucore.shared.Logger
import io.ecucore.shared.MonotonicClock
import io.ecucore.transport.exploration.ElmProbeCodec
import io.ecucore.transport.exploration.ExplorationSession
import io.ecucore.transport.exploration.ProbeRequest
import io.ecucore.transport.exploration.ProbeStatus
import io.ecucore.transport.exploration.ReadService
import io.ecucore.transport.exploration.ReferenceQuantity
import io.ecucore.shared.formatDecimal
import io.ecucore.shared.toHex02
import io.ecucore.EcuLiveData
import io.ecucore.connection.ConnectionTrace
import io.ecucore.connection.IEcuConnection
import io.ecucore.ecu.FirmwareInfo
import io.ecucore.model.EcuCapabilities
import io.ecucore.model.EcuFamily
import io.ecucore.model.FirmwareEra
import io.ecucore.model.TableDefinitions
import io.ecucore.protocol.SerialCapability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import io.ecucore.transport.EcuTransport
import io.ecucore.transport.Obd2OptimizationFeature
import io.ecucore.transport.Obd2OptimizationStatus
import io.ecucore.transport.toMask
import io.ecucore.transport.Obd2OptimizationStatusBus
import io.ecucore.transport.Obd2PersistedProfile
import io.ecucore.transport.Obd2ProfileStore
import io.ecucore.transport.VehicleBrandHint
import io.ecucore.transport.classifyVehicleBrandHint
import io.ecucore.transport.featuresFromMask
import io.ecucore.transport.resolveObd2ProfileKey
import io.ecucore.transport.shouldPromoteToPsa

class Obd2Transport(
    private val connection: IEcuConnection,
    private val onDataReceived: (EcuLiveData) -> Unit,
    private val onConnectionStateChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val profileStore: Obd2ProfileStore? = null,
    private val allowNonStandardPreflight: Boolean = false,
    private val enableFeatureOptimization: Boolean = true,
    private val investigationRecorder: Obd2InvestigationSink? = null,
    private val diagnosticsSink: ConnectionDiagnosticsSink = NoopConnectionDiagnosticsSink,
    /**
     * Marca do veículo escolhida pelo usuário (ex.: "Ford"), lida no início do preflight.
     * Só reordena a varredura de protocolos (tenta primeiro o mais provável pra marca);
     * nunca remove nenhum protocolo da varredura.
     */
    private val vehicleMakeHint: () -> String? = { null },
    /** Ano-modelo escolhido pelo usuário; restringe a promoção J1850 a carros ≤ 2008. */
    private val vehicleYearHint: () -> Int? = { null },
    /** Exploração pós-falha (opt-in do usuário). null = desativada (ex.: delegates PSA/Renault). */
    private val failureExplorationHooks: Obd2FailureExplorationHooks? = null,
) : EcuTransport, Obd2DiagnosticsCapable {

    companion object {
        private const val TAG = "Obd2Transport"
        private const val ELM327_PROMPT = '>'
        private const val SAFE_POLL_INTERVAL_MS = 200L
        private const val MEDIUM_POLL_INTERVAL_CYCLES = 2L
        private const val SLOW_POLL_INTERVAL_CYCLES = 6L
        private const val STALE_STREAM_THRESHOLD_MS = 6_000L
        private const val PERF_LOG_WINDOW_CYCLES = 20L
        private const val DEFAULT_BATTERY_VOLTAGE = 12.0
        private val OBD2_CAPABILITIES = EcuCapabilities(
            supportsModernProtocol = false,
            supportsLegacyProtocol = false,
            supportsPageRead = false,
            supportsPageWrite = false,
            supportsBurn = false,
            supportsLiveData = true,
        )
        private val BASE_INIT_COMMANDS = listOf("ATZ", "ATL0", "ATH0")
        private const val FIRMWARE_SIGNATURE = "OBD2 ELM327"
        private const val OBD2_PRECHECK_PID = "0100"
        private const val J1850_LAST_MODEL_YEAR = 2008
        private const val RENAULT_UDS_TIMEOUT_MS = 3_000L
        private const val FAILURE_EXPLORATION_BUDGET_MS = 90_000L
        // Auto por último: a busca do ELM é a mais lenta e cobre o que os fixos não pegarem.
        private val FAILURE_EXPLORATION_PROTOCOLS = listOf("6", "8", "7", "9", "1", "2", "3", "4", "5", "0")
        private val DISCOVERY_BASE_PIDS = listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0)
        private val BITMAP_QUERY_PIDS = setOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0, 0xE0)
        private val CORE_PIDS = setOf(0x0C, 0x05, 0x0B, 0x0F, 0x11, 0x0E, 0x42)
        private val WIDEBAND_O2_PIDS = (0x34..0x3B).toList()
        private val EQUIVALENCE_RATIO_PIDS = setOf(0x44)
        private val NARROWBAND_O2_PIDS = (0x14..0x1B).toList()
        private const val PID_DISABLE_FAILURE_THRESHOLD = 8
        private val INVESTIGATION_DISCOVERY_COMMANDS = listOf(
            "ATI",
            "AT@1",
            "ATDP",
            "ATDPN",
            "0100",
            "0120",
            "0140",
            "0160",
            "0180",
            "01A0",
            "0900",
            "0902",
            "03",
            "07",
            "0A",
        )
        private val INVESTIGATION_MIXTURE_PIDS = listOf(
            "0103",
            "0106",
            "0107",
            "0108",
            "0109",
            "0114",
            "0115",
            "0134",
            "0135",
            "0144",
        )
        private val INVESTIGATION_LIVE_DATA_PIDS = listOf(
            "0104",
            "0105",
            "010B",
            "010C",
            "010D",
            "010E",
            "010F",
            "0110",
            "0111",
            "012F",
            "0142",
        )
        private val INVESTIGATION_PROTOCOL_SWEEP = listOf("0", "6", "8", "3", "4", "5")
    }

    private data class ProfileFlags(
        val disableEcho: Boolean,
        val disableSpaces: Boolean,
        val fixedProtocol: Boolean,
        val priorityScheduler: Boolean,
        val fastTimeout: Boolean,
        val multiPidExperimental: Boolean,
        val pidTimeoutMs: Long,
        val preflightTimeoutMs: Long,
        val readLoopDelayMs: Long,
        val pollIntervalMs: Long,
    )

    private data class PreflightFailure(
        val reason: String,
        val compactResponse: String
    )

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val ioMutex = Mutex()
    private var streamJob: Job? = null
    private var optimizationJob: Job? = null
    private var streaming = false
    private var pollCycleCount = 0L
    private val seenChannels = mutableSetOf<String>()
    private var connectedAtMs = 0L
    private var firmwareInfo: FirmwareInfo? = null
    private var currentFeatures: Set<Obd2OptimizationFeature> = emptySet()
    private var currentFlags: ProfileFlags = flagsForFeatures(currentFeatures)
    private var supportedMode1Pids: Set<Int> = CORE_PIDS
    private var preferredO2PidHex: String? = null
    // Evita que probePreferredO2Pid() re-tente os mesmos 3 candidatos (0144/0134/0114) em todo
    // ciclo de poll para sempre quando nenhum é suportado (ex.: veículos sem O2/AFR exposto) -
    // sem isso, essa sonda nunca desiste e fica gerando tráfego/contenção de ioMutex sem fim.
    private var o2ProbeExhausted: Boolean = false
    private var profileKey: String? = null
    private var lastDataFingerprint: String = ""
    private var lastDataChangeAtMs: Long = 0L
    private var perfWindowStartAtMs: Long = 0L
    private var perfWindowBusyMs: Long = 0L
    private var perfWindowTimeouts: Int = 0
    private var perfWindowReads: Int = 0
    private var detectedVin: String? = null
    private var detectedCalibrationId: String? = null
    private var vehicleBrandHint: VehicleBrandHint = VehicleBrandHint.UNKNOWN
    private var preflightBypassReason: String? = null
    private var discoveredMode1Bitmap: Boolean = false
    private var observedMode09Unsupported: Boolean = false
    private var detectedAdapterProtocol: String? = null
    private var detectedAdapterProtocolCode: String? = null
    private var psaLikeKwpFastProfile: Boolean = false
    private val pidFailureStreak = mutableMapOf<String, Int>()
    private var currentLiveData = EcuLiveData(
        secl = 0,
        rpm = 0,
        coolantTemp = 0,
        intakeTemp = 0,
        mapPressure = 100,
        tps = 0,
        batteryVoltage = DEFAULT_BATTERY_VOLTAGE,
        advance = 0,
        o2 = 0,
        engineStatus = 0,
        sparkStatus = 0,
    )

    override suspend fun connect() = withContext(Dispatchers.Default) {
        try {
            if (!connection.isConnected()) {
                connection.connect()
            }
            investigationRecorder?.startSession(
                transport = "obd2",
                metadataExtras = mapOf(
                    "connection" to connection.getConnectionInfo().trim().ifBlank { "unknown" },
                    "preflight_bypass" to allowNonStandardPreflight.toString(),
                    "campaign" to "exploratory"
                )
            )
            ensureElmInitialized()
            runObd2PreflightChecks()
            supportedMode1Pids = discoverSupportedMode1Pids()
            preferredO2PidHex = selectPreferredO2PidHex(supportedMode1Pids)
            detectedVin = readVin()?.takeIf { it.length >= 11 }
            detectedCalibrationId = readCalibrationId()?.takeIf { it.length >= 4 }
            vehicleBrandHint = classifyVehicleBrandHint(
                vin = detectedVin,
                calibrationId = detectedCalibrationId,
            )
            profileKey = resolveObd2ProfileKey(
                connectionInfo = connection.getConnectionInfo(),
                vin = detectedVin,
                calibrationId = detectedCalibrationId,
            )
            loadPersistedProfile()
            firmwareInfo = FirmwareInfo(
                signature = FIRMWARE_SIGNATURE,
                productString = "ELM327",
                era = FirmwareEra.MODERN_2025,
                family = EcuFamily.UNKNOWN,
                capabilities = OBD2_CAPABILITIES,
            )
            val promoteToPsa = shouldPromoteToPsa()
            connectedAtMs = MonotonicClock.nowMillis()
            pollCycleCount = 0L
            seenChannels.clear()
            lastDataFingerprint = ""
            lastDataChangeAtMs = connectedAtMs
            perfWindowStartAtMs = connectedAtMs
            perfWindowBusyMs = 0L
            perfWindowTimeouts = 0
            perfWindowReads = 0
            onConnectionStateChanged(true)
            investigationRecorder?.updateMetadata(
                "supported_mode1_pids",
                supportedMode1Pids.map { "0x${it.toHex02()}" }
            )
            investigationRecorder?.updateMetadata("preferred_o2_pid", preferredO2PidHex ?: "")
            investigationRecorder?.updateMetadata("adapter_protocol", detectedAdapterProtocol ?: "")
            investigationRecorder?.updateMetadata("adapter_protocol_code", detectedAdapterProtocolCode ?: "")
            investigationRecorder?.updateMetadata("promotion_candidate", if (promoteToPsa) "psa" else "")
            if (promoteToPsa) {
                diagnosticsSink.log(
                    "elm327",
                    "probe",
                    "promotion candidate=psa protocol=${detectedAdapterProtocol ?: "-"} code=${detectedAdapterProtocolCode ?: "-"} skip_generic_background_jobs=true"
                )
                Obd2OptimizationStatusBus.clear()
            } else {
                launchInvestigationCampaign()
                if (enableFeatureOptimization) {
                    startFeatureOptimization()
                } else {
                    Obd2OptimizationStatusBus.clear()
                }
            }
        } catch (e: Exception) {
            investigationRecorder?.info(
                "connect_failure",
                "reason=${e.message ?: e::class.simpleName}"
            )
            if (e is Obd2PreflightFailedException) {
                runFailureExplorationIfAllowed(e.message.orEmpty())
            }
            safeDisconnect()
            throw e
        }
    }

    override fun disconnect() {
        streaming = false
        streamJob?.cancel()
        streamJob = null
        optimizationJob?.cancel()
        optimizationJob = null
        Obd2OptimizationStatusBus.clear()
        safeDisconnect()
    }

    override fun isConnected(): Boolean = connection.isConnected()

    override fun isStreaming(): Boolean = streaming

    override fun startLiveDataStream(intervalMs: Long) {
        if (streaming) return
        streaming = true
        streamJob = scope.launch {
            while (isActive && streaming && connection.isConnected()) {
                val cycleStartedAt = MonotonicClock.nowMillis()
                try {
                    pollCycle()
                } catch (_: CancellationException) {
                    break
                } catch (e: Exception) {
                    logError("poll cycle failed: ${e.message}", e, notifyUser = false)
                    if (!connection.isConnected()) {
                        safeDisconnect()
                        break
                    }
                }
                val elapsed = (MonotonicClock.nowMillis() - cycleStartedAt).coerceAtLeast(0L)
                val sleepMs = (currentFlags.pollIntervalMs - elapsed).coerceAtLeast(0L)
                if (sleepMs > 0) delay(sleepMs)
            }
            streaming = false
        }
    }

    override fun stopLiveDataStream() {
        streaming = false
        streamJob?.cancel()
        streamJob = null
    }

    override suspend fun pauseLiveDataStream(timeoutMs: Long) {
        streaming = false
        val job = streamJob
        streamJob = null
        if (job != null) {
            job.cancelAndJoin()
        }
        runCatching { connection.clearInputBuffer() }
    }

    override suspend fun getFirmwareInfo(): String = firmwareInfo?.signature ?: FIRMWARE_SIGNATURE

    override fun getFirmwareInfoCached(): FirmwareInfo? = firmwareInfo

    override fun getEcuFamily(): EcuFamily = firmwareInfo?.family ?: EcuFamily.UNKNOWN

    override fun getEcuCapabilities(): EcuCapabilities = OBD2_CAPABILITIES

    fun getVehicleBrandHint(): VehicleBrandHint = vehicleBrandHint

    fun getDetectedVin(): String? = detectedVin

    fun shouldPromoteToPsa(): Boolean {
        if (vehicleBrandHint == VehicleBrandHint.PSA || psaLikeKwpFastProfile) {
            return true
        }
        return hasWeakIdentitySignal()
    }

    /**
     * Sinal marca-agnóstico de que a ECU respondeu ao handshake ELM327 mas não expôs
     * identidade OBD2 utilizável (sem VIN, sem calibration ID, bitmap Mode 01 vazio/mínimo).
     * Usado por [PromotingObd2Transport] para decidir se vale a pena tentar sondar fluxos
     * proprietários (PSA, Renault) mesmo sem um [VehicleBrandHint] explícito - ver
     * discussão sobre o Clio 1.0 16V (IAW 5NR) não caindo no fluxo Renault.
     */
    fun hasWeakIdentitySignal(): Boolean {
        // Sem VIN e sem calibration ID (ambos ausentes, nao so um) + Mode 01 nao
        // devolveu nada aproveitavel (bitmap vazio/nao descoberto, ou so o
        // fallback generico CORE_PIDS) ja e evidencia suficiente por si so de
        // que a ECU nao fala SAE J1979 "de verdade". Antes disso exigia um
        // terceiro sinal (motivo de bypass especifico ou 7F0911 exato em Mode 09)
        // que nao bate com respostas negativas comuns como "7F 09 12" (visto no
        // Clio 1.0 16v IAW 5NR real) - deixava passar batido justo o caso que
        // esse sinal deveria pegar.
        val noIdentity = detectedVin.isNullOrBlank() && detectedCalibrationId.isNullOrBlank()
        val weakGenericProfile = !discoveredMode1Bitmap ||
            supportedMode1Pids.isEmpty() ||
            (supportedMode1Pids == CORE_PIDS && preferredO2PidHex == null)
        return noIdentity && weakGenericProfile
    }

    override fun getTableDefinitions(): TableDefinitions? = null

    override suspend fun getSerialCapability(): SerialCapability =
        SerialCapability(protocolVersion = 1, blockingFactor = 64, tableBlockingFactor = 64)

    private suspend fun ensureElmInitialized() {
        ioMutex.withLock {
            runCatching { connection.clearInputBuffer() }
            for (command in BASE_INIT_COMMANDS) {
                initializeCommand(command, required = command != "ATZ")
            }
            applyOptimizationConfigLocked(emptySet())
            currentFeatures = emptySet()
            currentFlags = flagsForFeatures(currentFeatures)
            supportedMode1Pids = CORE_PIDS
            preferredO2PidHex = null
            o2ProbeExhausted = false
            pidFailureStreak.clear()
            profileKey = null
            detectedVin = null
            detectedCalibrationId = null
            vehicleBrandHint = VehicleBrandHint.UNKNOWN
            preflightBypassReason = null
            discoveredMode1Bitmap = false
            observedMode09Unsupported = false
            detectedAdapterProtocol = null
            detectedAdapterProtocolCode = null
            psaLikeKwpFastProfile = false
            pidFailureStreak.clear()
        }
    }

    private suspend fun initializeCommand(
        command: String,
        required: Boolean = true,
        onResponse: (String) -> Unit = {},
    ) {
        var success = false
        repeat(2) { attempt ->
            val response = runCatching { sendCommand(command, timeoutMs = if (command == "ATZ") 1800 else 1200) }
                .onSuccess(onResponse)
                .onFailure { error ->
                    logError(
                        "init command failed cmd=$command attempt=${attempt + 1}: ${error.message}",
                        error,
                        notifyUser = false
                    )
                }
                .getOrNull()
            if (response != null && isSuccessfulInitResponse(command, response)) {
                success = true
                return
            }
            runCatching { connection.clearInputBuffer() }
            delay(if (command == "ATZ") 600 else 120)
        }
        if (!success) {
            logInfo("init command proceeding without OK cmd=$command required=$required")
            investigationRecorder?.info(
                "init_tolerated",
                "cmd=$command required=$required"
            )
            if (required) {
                runCatching { connection.clearInputBuffer() }
            }
        }
    }

    private fun isSuccessfulInitResponse(command: String, response: String): Boolean {
        val normalized = response.uppercase()
        if ("OK" in normalized) return true
        if (command == "ATZ" && normalized.isNotBlank()) return true
        return false
    }

    private suspend fun pollCycle() {
        pollCycleCount++
        var rpm: Int? = null
        var coolant: Int? = null
        var map: Int? = null
        var intake: Int? = null
        var throttle: Int? = null
        var advance: Int? = null
        var battery: Double? = null
        var o2AfrX10: Int? = null
        var loadPct: Int? = null
        var speedKph: Int? = null
        var stftPct: Double? = null
        var ltftPct: Double? = null
        var o2UpVolts: Double? = null
        var o2DownVolts: Double? = null

        if (currentFlags.multiPidExperimental && canUseExperimentalBatch()) {
            val batch = readPidBatchExperimental()
            rpm = batch["010C"]?.let { bytes -> (((bytes[0] shl 8) or bytes[1]).toDouble() / 4.0).roundToInt() }
            coolant = batch["0105"]?.let { bytes -> bytes[0] - 40 }
            map = batch["010B"]?.let { bytes -> bytes[0] }
            intake = batch["010F"]?.let { bytes -> bytes[0] - 40 }
            throttle = batch["0111"]?.let { bytes -> ((bytes[0] * 100.0) / 255.0).roundToInt() }
            advance = batch["010E"]?.let { bytes -> decodeTimingAdvanceDegrees(bytes[0]) }
            battery = batch["0142"]?.let { bytes ->
                (((bytes[0] shl 8) or bytes[1]).toDouble() / 1000.0)
            }
        }

        if (shouldPoll("010C", 1L)) {
            rpm = rpm ?: readPidAdaptiveIntValue("010C") { bytes ->
                (((bytes[0] shl 8) or bytes[1]).toDouble() / 4.0).roundToInt()
            }
        }
        if (shouldPoll("0105", MEDIUM_POLL_INTERVAL_CYCLES)) {
            coolant = coolant ?: readPidAdaptiveIntValue("0105") { bytes -> bytes[0] - 40 }
        }
        if (shouldPoll("010B", 1L)) {
            map = map ?: readPidAdaptiveIntValue("010B") { bytes -> bytes[0] }
        }
        if (shouldPoll("010F", MEDIUM_POLL_INTERVAL_CYCLES)) {
            intake = intake ?: readPidAdaptiveIntValue("010F") { bytes -> bytes[0] - 40 }
        }
        if (shouldPoll("0111", 1L)) {
            throttle = throttle ?: readPidAdaptiveIntValue("0111") { bytes -> ((bytes[0] * 100.0) / 255.0).roundToInt() }
        }
        if (shouldPoll("010E", MEDIUM_POLL_INTERVAL_CYCLES)) {
            advance = advance ?: readPidAdaptiveIntValue("010E") { bytes -> decodeTimingAdvanceDegrees(bytes[0]) }
        }

        if (shouldPoll("0142", SLOW_POLL_INTERVAL_CYCLES)) {
            battery = battery ?: readPidAdaptiveDoubleValue("0142") { bytes ->
                (((bytes[0] shl 8) or bytes[1]).toDouble() / 1000.0)
            }
        }

        if (shouldPoll("0104", MEDIUM_POLL_INTERVAL_CYCLES)) {
            loadPct = readPidAdaptiveIntValue("0104") { bytes -> ((bytes[0] * 100.0) / 255.0).roundToInt() }
        }
        if (shouldPoll("010D", MEDIUM_POLL_INTERVAL_CYCLES)) {
            speedKph = readPidAdaptiveIntValue("010D") { bytes -> bytes[0] }
        }
        if (shouldPoll("0110", SLOW_POLL_INTERVAL_CYCLES)) {
            readPidAdaptiveDoubleValue("0110") { bytes ->
                (((bytes[0] shl 8) or bytes[1]).toDouble() / 100.0)
            }
        }
        if (shouldPoll("012F", SLOW_POLL_INTERVAL_CYCLES)) {
            readPidAdaptiveIntValue("012F") { bytes -> ((bytes[0] * 100.0) / 255.0).roundToInt() }
        }
        if (shouldPoll("0106", SLOW_POLL_INTERVAL_CYCLES)) {
            stftPct = readPidAdaptiveDoubleValue("0106") { bytes -> (bytes[0] - 128) * 100.0 / 128.0 }
            ltftPct = readPidAdaptiveDoubleValue("0107") { bytes -> (bytes[0] - 128) * 100.0 / 128.0 }
            readPidAdaptiveDoubleValue("0108") { bytes -> (bytes[0] - 128) * 100.0 / 128.0 }
            readPidAdaptiveDoubleValue("0109") { bytes -> (bytes[0] - 128) * 100.0 / 128.0 }
        }

        if (!o2ProbeExhausted &&
            preferredO2PidHex == null &&
            supportedMode1Pids.none { it in WIDEBAND_O2_PIDS || it in NARROWBAND_O2_PIDS }
        ) {
            probePreferredO2Pid()
        }

        preferredO2PidHex?.let { command ->
            if (shouldPoll(command, SLOW_POLL_INTERVAL_CYCLES)) {
                o2AfrX10 = readO2AfrX10(command)
            }
        }

        // Tensão das sondas O2 (PID 0x14/0x15 = A/200 V). O PID preferido de O2 já é lido
        // acima para o AFR estimado, então não repetimos a mesma leitura.
        if (preferredO2PidHex != "0114" && shouldPoll("0114", SLOW_POLL_INTERVAL_CYCLES)) {
            o2UpVolts = readPidAdaptiveDoubleValue("0114") { bytes -> bytes[0] / 200.0 }
        }
        if (shouldPoll("0115", SLOW_POLL_INTERVAL_CYCLES)) {
            o2DownVolts = readPidAdaptiveDoubleValue("0115") { bytes -> bytes[0] / 200.0 }
        }

        rpm = rpm ?: readPidAdaptiveIntValue("010C") { bytes ->
            (((bytes[0] shl 8) or bytes[1]).toDouble() / 4.0).roundToInt()
        }
        coolant = coolant ?: readPidAdaptiveIntValue("0105") { bytes -> bytes[0] - 40 }
        map = map ?: readPidAdaptiveIntValue("010B") { bytes -> bytes[0] }
        intake = intake ?: readPidAdaptiveIntValue("010F") { bytes -> bytes[0] - 40 }
        throttle = throttle ?: readPidAdaptiveIntValue("0111") { bytes -> ((bytes[0] * 100.0) / 255.0).roundToInt() }
        advance = advance ?: readPidAdaptiveIntValue("010E") { bytes -> decodeTimingAdvanceDegrees(bytes[0]) }

        battery?.let { seenChannels += "battery" }
        advance?.let { seenChannels += "advance" }
        (o2AfrX10 ?: o2UpVolts)?.let { seenChannels += "o2" }
        // Só declara "indisponível" depois de dar tempo a todos os PIDs lentos (SLOW_POLL)
        // de serem tentados pelo menos uma vez.
        val unavailable = if (pollCycleCount > SLOW_POLL_INTERVAL_CYCLES * 2) {
            setOf("battery", "advance", "o2") - seenChannels
        } else {
            emptySet()
        }

        val updated = currentLiveData.copy(
            secl = ((MonotonicClock.nowMillis() - connectedAtMs) / 1000L).toInt(),
            rpm = rpm ?: currentLiveData.rpm,
            coolantTemp = coolant ?: currentLiveData.coolantTemp,
            intakeTemp = intake ?: currentLiveData.intakeTemp,
            mapPressure = (map ?: currentLiveData.mapPressure).coerceIn(0, 255),
            tps = throttle ?: currentLiveData.tps,
            batteryVoltage = battery ?: currentLiveData.batteryVoltage,
            advance = advance ?: currentLiveData.advance,
            o2 = o2AfrX10 ?: currentLiveData.o2,
            engineStatus = if ((rpm ?: currentLiveData.rpm) > 0) 0x01 else 0x00,
            sparkStatus = if ((rpm ?: currentLiveData.rpm) > 0) 0x01 else 0x00,
            engineLoadPct = loadPct ?: currentLiveData.engineLoadPct,
            candidateSpeedKph = speedKph ?: currentLiveData.candidateSpeedKph,
            shortFuelTrimPct = stftPct ?: currentLiveData.shortFuelTrimPct,
            longFuelTrimPct = ltftPct ?: currentLiveData.longFuelTrimPct,
            o2UpstreamVolts = o2UpVolts ?: currentLiveData.o2UpstreamVolts,
            o2DownstreamVolts = o2DownVolts ?: currentLiveData.o2DownstreamVolts,
            unavailableChannels = unavailable,
        )
        currentLiveData = updated
        onDataReceived(updated)
        investigationRecorder?.recordSample(
            source = "obd2_poll",
            sample = updated,
            extras = mapOf(
                "poll_cycle" to pollCycleCount.toString(),
                "preferred_o2_pid" to (preferredO2PidHex ?: "")
            )
        )
        checkAndHandleStaleStream(updated)
        maybeLogPollPerformance()
    }

    private suspend fun readPidBatchExperimental(): Map<String, List<Int>> {
        return runCatching {
            val command = "010C0105010B010F0111010E0142"
            val response = ioMutex.withLock { sendCommand(command, timeoutMs = currentFlags.pidTimeoutMs) }
            parsePidMap(response, mapOf("0C" to 2, "05" to 1, "0B" to 1, "0F" to 1, "11" to 1, "0E" to 1, "42" to 2))
                .mapKeys { (pid, _) -> "01$pid" }
        }.getOrElse {
            emptyMap()
        }
    }

    private data class PreflightProfile(
        val label: String,
        val elmProtocol: String,
        val setupCommands: List<String>,
        val timeoutMs: Long,
    )

    /**
     * Varredura de protocolos OBD2 do preflight.
     *
     * Segregação anti-regressão: [legacyPreflightProfiles] é exatamente a varredura que
     * já conectava os carros suportados (mesma ordem, comandos e timeouts) e roda sempre
     * primeiro. Os protocolos que nunca eram testados (J1850 PWM/VPW, ISO 9141, CAN 29
     * bits e 250k — Focus 2006 falhou assim em 2026-10-04) só entram DEPOIS dela, então um
     * carro que já conectava acha a ECU no mesmo perfil de antes.
     *
     * Única exceção, o mais estreita possível: Ford/GM/Chrysler com ano-modelo conhecido
     * ≤ 2008 (era J1850; CAN é obrigatório a partir de 2008) testam J1850 logo após o
     * "default". Ano desconhecido, outras marcas ou ≥ 2009 → ordem antiga intacta.
     */
    private fun buildPreflightProfiles(): List<PreflightProfile> {
        val base = currentFlags.preflightTimeoutMs
        val legacy = legacyPreflightProfiles(base)
        val extended = extendedPreflightProfiles(base)
        val preferred = preferredExtendedProtocolsFor(vehicleMakeHint(), vehicleYearHint())
        val promoted = preferred.mapNotNull { sp -> extended.firstOrNull { it.elmProtocol == sp } }
        return legacy.take(1) + promoted + legacy.drop(1) + (extended - promoted.toSet())
    }

    private fun legacyPreflightProfiles(base: Long): List<PreflightProfile> {
        fun p(label: String, sp: String, cmds: List<String>) = PreflightProfile(label, sp, cmds, base)
        return listOf(
            p("default", "", emptyList()),
            p("fallback_kwp_5baud", "4", listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP4", "ATSI", "ATAT1", "ATST20")),
            p("fallback_kwp_5baud_96", "4", listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP4", "ATSI", "ATAT1", "ATST96")),
            p("fallback_kwp_fast", "5", listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP5", "ATFI", "ATAT1", "ATST20")),
            p("fallback_kwp_fast_96", "5", listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP5", "ATFI", "ATAT1", "ATST96")),
            p("fallback_can11_500", "6", listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP6", "ATAT1", "ATST20")),
            p(
                "fallback_can11_500_7df", "6",
                listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP6", "ATSH7DF", "ATAT1", "ATST20")
            ),
        )
    }

    /**
     * Protocolos fora da varredura antiga. Timeouts próprios: init 5-baud (ISO 9141/KWP
     * slow) leva ~2,5-3s só pra acordar a ECU, então o base de 1,8s expirava antes da
     * resposta. Sem ATFI (clones respondem "?"); ATD limpa o ATSH7DF do perfil anterior.
     */
    private fun extendedPreflightProfiles(base: Long): List<PreflightProfile> {
        fun p(label: String, sp: String, timeoutMs: Long, vararg extra: String) = PreflightProfile(
            label, sp,
            listOf("ATD", "ATE0", "ATS0", "ATL0", "ATH0", "ATSP$sp", *extra, "ATAT1", "ATST96"),
            maxOf(base, timeoutMs),
        )
        return listOf(
            // ATSP0 com tempo pra busca automática terminar: em todas as sessões do Focus o
            // 0100 do "default" expirou em 1,8s com ZERO bytes — a busca do ELM (SP1→SP9)
            // leva 5-10s e nunca chegava a responder nem "UNABLE TO CONNECT".
            p("ext_auto_long", "0", 12_000L),
            p("ext_j1850_pwm", "1", 3_000L),
            p("ext_j1850_vpw", "2", 3_000L),
            p("ext_iso9141", "3", 5_000L),
            p("ext_kwp_5baud_slow", "4", 5_000L),
            p("ext_can29_500", "7", 2_000L),
            p("ext_can11_250", "8", 2_000L),
            p("ext_can29_250", "9", 2_000L),
        )
    }

    private fun preferredExtendedProtocolsFor(make: String?, year: Int?): List<String> {
        if (year == null || year > J1850_LAST_MODEL_YEAR) return emptyList()
        val normalized = make?.trim()?.lowercase().orEmpty()
        return when {
            normalized.startsWith("ford") -> listOf("1")
            normalized.startsWith("chevrolet") || normalized == "gm" -> listOf("2")
            normalized in setOf("jeep", "dodge", "chrysler", "ram") -> listOf("2")
            else -> emptyList()
        }
    }

    private suspend fun runObd2PreflightChecks() {
        val profiles = buildPreflightProfiles()
        val attemptSummaries = mutableListOf<String>()
        var lastFailure: PreflightFailure? = null

        ioMutex.withLock {
            for (profile in profiles) {
                val label = profile.label
                var lateResponse: String? = null
                for (command in profile.setupCommands) {
                    initializeCommand(command) { response ->
                        if (lateResponse == null &&
                            parsePidBytes(command = OBD2_PRECHECK_PID, response = response, dataLength = 4) != null
                        ) {
                            lateResponse = response
                        }
                    }
                    if (lateResponse != null) break
                }
                // A resposta do 0100 do perfil anterior chegou atrasada e veio "colada" na
                // resposta de um comando de setup (busca automática do ELM leva 5-10s;
                // trace 2026-08-22: "4100BE3EA811\r\r>OK" lido como resposta do ATS0 e
                // descartado, e o ATSP4 seguinte derrubava o barramento). A ECU respondeu:
                // aceita e para a varredura aqui, antes de trocar o protocolo.
                if (lateResponse != null) {
                    diagnosticsSink.log(
                        "elm327",
                        "probe",
                        "preflight pid=0100 ok late_response before_profile=$label response=${compactElmResponse(lateResponse!!) ?: "-"}"
                    )
                    return
                }

                val response = runCatching {
                    sendCommand(OBD2_PRECHECK_PID, timeoutMs = profile.timeoutMs)
                }.getOrElse { error ->
                    val message = (error.message ?: error::class.simpleName ?: "unknown").take(80)
                    val failure = PreflightFailure(reason = "IO_EXCEPTION", compactResponse = message)
                    attemptSummaries += "$label:IO_EXCEPTION"
                    lastFailure = failure
                    diagnosticsSink.log(
                        "elm327",
                        "probe",
                        "preflight pid=0100 failed profile=$label reason=${failure.reason} response=${failure.compactResponse}"
                    )
                    continue
                }

                val hasPidSupportResponse =
                    parsePidBytes(command = OBD2_PRECHECK_PID, response = response, dataLength = 4) != null
                if (hasPidSupportResponse) {
                    val suffix = if (label == "default") "" else " profile=$label"
                    diagnosticsSink.log("elm327", "probe", "preflight pid=0100 ok$suffix")
                    return
                }

                val failure = classifyPreflightFailure(response)
                attemptSummaries += "$label:${failure.reason}"
                lastFailure = failure
                diagnosticsSink.log(
                    "elm327",
                    "probe",
                    "preflight pid=0100 failed profile=$label reason=${failure.reason} response=${failure.compactResponse}"
                )
                if (shouldPromoteDirectlyToPsaLocked(label, failure)) {
                    return
                }
            }
        }

        if (runChryslerKwp5baudPreflight()) {
            diagnosticsSink.log(
                "elm327",
                "probe",
                "preflight chrysler kwp5baud ok"
            )
            return
        }

        val fallbackSummary = attemptSummaries.joinToString(" -> ")
        val reason = lastFailure?.reason ?: "INVALID_RESPONSE"
        val compactResponse = lastFailure?.compactResponse ?: "no useful response"

        if (allowNonStandardPreflight && shouldBypassPreflightFailure(reason)) {
            preflightBypassReason = reason
            diagnosticsSink.log(
                "elm327",
                "probe",
                "preflight pid=0100 bypassed reason=$reason response=$compactResponse"
            )
            return
        }

        throw Obd2PreflightFailedException(
            "ELM327 adapter connected, but no valid OBD2 communication (PID 0100: $reason). " +
                "Response: $compactResponse. Profiles tested: $fallbackSummary"
        )
    }

    private suspend fun shouldPromoteDirectlyToPsaLocked(
        profileLabel: String,
        failure: PreflightFailure,
    ): Boolean {
        val profileLooksKwpFast = profileLabel.startsWith("fallback_kwp_fast")
        val failureLooksPsaLike = failure.reason == "SERVICE_NOT_SUPPORTED_7F0111" ||
            failure.reason == "NO DATA"
        if (!profileLooksKwpFast || !failureLooksPsaLike) {
            return false
        }

        captureAdapterProtocolHintsLocked()
        val protocol = detectedAdapterProtocol.orEmpty().uppercase()
        val protocolCode = detectedAdapterProtocolCode.orEmpty().uppercase()
        val adapterLooksKwpFast = protocol.contains("KWP FAST") ||
            protocol.contains("ISO 14230-4") ||
            protocolCode.contains("A5")
        if (!adapterLooksKwpFast) {
            return false
        }

        psaLikeKwpFastProfile = true
        preflightBypassReason = failure.reason
        diagnosticsSink.log(
            "elm327",
            "probe",
            "preflight psa candidate profile=$profileLabel reason=${failure.reason} protocol=${detectedAdapterProtocol ?: "-"} code=${detectedAdapterProtocolCode ?: "-"}"
        )
        return true
    }

    private suspend fun captureAdapterProtocolHintsLocked() {
        if (!detectedAdapterProtocol.isNullOrBlank() && !detectedAdapterProtocolCode.isNullOrBlank()) {
            return
        }
        detectedAdapterProtocol = detectedAdapterProtocol ?: runCatching {
            compactElmResponse(sendCommand("ATDP", timeoutMs = currentFlags.pidTimeoutMs + 400L))
        }.getOrNull()
        detectedAdapterProtocolCode = detectedAdapterProtocolCode ?: runCatching {
            compactElmResponse(sendCommand("ATDPN", timeoutMs = currentFlags.pidTimeoutMs + 400L))
        }.getOrNull()
    }

    private suspend fun runChryslerKwp5baudPreflight(): Boolean {
        val attempts = listOf(
            "chrysler_kwp5baud_96" to listOf(
                "ATD", "ATE0", "ATS0", "ATL0", "ATH0",
                "ATSP4", "ATIB96", "ATIIA13", "ATSW05", "ATWM221201",
                "ATAT1", "ATAL", "ATST96"
            ),
            "chrysler_kwp5baud_20" to listOf(
                "ATD", "ATE0", "ATS0", "ATL0", "ATH0",
                "ATSP4", "ATIB96", "ATIIA13", "ATSW05", "ATWM221201",
                "ATAT1", "ATAL", "ATST20"
            ),
            "chrysler_kwp5baud_fast" to listOf(
                "ATD", "ATE0", "ATS0", "ATL0", "ATH0",
                "ATSP5", "ATIB10", "ATIIA13", "ATSW05", "ATWM221201",
                "ATAT1", "ATAL", "ATST96"
            )
        )

        fun looksPositive(response: String): Boolean {
            // Só vale resposta positiva de verdade. Antes, qualquer texto fora de uma lista de
            // erros contava ("UNABLE TO CONNECT", "?", vazio): o app dizia "conectado" sem
            // nenhuma ECU respondendo e a exploração pós-falha nunca era oferecida.
            // Os comandos rodam com ATS0, então a comparação ignora espaços.
            val compact = response.uppercase().filterNot { it.isWhitespace() }
            return listOf("4902", "4900", "621201").any { it in compact }
        }

        ioMutex.withLock {
            for ((label, setupCommands) in attempts) {
                for (command in setupCommands) {
                    initializeCommand(command)
                }

                for (probe in listOf("221201", "0902")) {
                    val response = runCatching {
                        sendCommand(probe, timeoutMs = currentFlags.preflightTimeoutMs + 600L)
                    }.getOrElse { error ->
                        diagnosticsSink.log(
                            "elm327",
                            "probe",
                            "preflight chrysler failed profile=$label probe=$probe error=${error.message ?: error::class.simpleName}"
                        )
                        continue
                    }

                    if (looksPositive(response)) {
                        diagnosticsSink.log(
                            "elm327",
                            "probe",
                            "preflight chrysler ok profile=$label probe=$probe"
                        )
                        return true
                    }

                    val compact = response
                        .replace("\r", " ")
                        .replace("\n", " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(80)
                        .ifBlank { "no useful response" }
                    diagnosticsSink.log(
                        "elm327",
                        "probe",
                        "preflight chrysler failed profile=$label probe=$probe response=$compact"
                    )
                }
            }
        }

        return false
    }

    private fun shouldBypassPreflightFailure(reason: String): Boolean {
        return reason == "SERVICE_NOT_SUPPORTED_7F0111" ||
            reason == "SEARCHING_WITHOUT_DATA" ||
            reason == "NO DATA"
    }

    private fun classifyPreflightFailure(response: String): PreflightFailure {
        val normalized = response.uppercase()
        val compactResponse = compactElmResponse(response) ?: "no useful response"
        val compactUpper = compactResponse.uppercase()

        val reason = when {
            Regex("\\b7F\\s*01\\s*11\\b").containsMatchIn(compactUpper) -> "SERVICE_NOT_SUPPORTED_7F0111"
            "NO DATA" in normalized -> "NO DATA"
            "UNABLE TO CONNECT" in normalized -> "UNABLE TO CONNECT"
            "BUS INIT" in normalized -> "BUS INIT"
            "CAN ERROR" in normalized -> "CAN ERROR"
            "ERROR" in normalized -> "ERROR"
            "SEARCHING" in normalized -> "SEARCHING_WITHOUT_DATA"
            else -> "INVALID_RESPONSE"
        }

        return PreflightFailure(reason = reason, compactResponse = compactResponse)
    }

    private suspend fun discoverSupportedMode1Pids(): Set<Int> {
        val discovered = mutableSetOf<Int>()

        for (base in DISCOVERY_BASE_PIDS) {
            val command = "01${base.toHex02()}"
            val block = runCatching {
                val response = ioMutex.withLock { sendCommand(command, timeoutMs = currentFlags.preflightTimeoutMs) }
                parsePidBytes(command = command, response = response, dataLength = 4)
            }.getOrNull() ?: break

            val raw = ((block[0] and 0xFF) shl 24) or
                ((block[1] and 0xFF) shl 16) or
                ((block[2] and 0xFF) shl 8) or
                (block[3] and 0xFF)

            for (bit in 0 until 32) {
                if ((raw and (1 shl (31 - bit))) != 0) {
                    discovered.add(base + bit + 1)
                }
            }
            if ((raw and 0x1) == 0) {
                break
            }
        }

        if (discovered.isEmpty()) {
            discoveredMode1Bitmap = false
            return CORE_PIDS
        }
        discoveredMode1Bitmap = true
        return (discovered + CORE_PIDS).toSet()
    }

    private fun selectPreferredO2PidHex(supportedPids: Set<Int>): String? {
        val wideband = WIDEBAND_O2_PIDS.firstOrNull { it in supportedPids }
        if (wideband != null) {
            return "01${wideband.toHex02()}"
        }
        val equivalenceRatio = EQUIVALENCE_RATIO_PIDS.firstOrNull { it in supportedPids }
        if (equivalenceRatio != null) {
            return "01${equivalenceRatio.toHex02()}"
        }
        val narrowband = NARROWBAND_O2_PIDS.firstOrNull { it in supportedPids }
        return narrowband?.let { "01${it.toHex02()}" }
    }

    private suspend fun readVin(): String? {
        val response = runCatching {
            ioMutex.withLock { sendCommand("0902", timeoutMs = currentFlags.preflightTimeoutMs + 1200L) }
        }.getOrNull() ?: return null
        val normalized = response.uppercase()
        if (Regex("\\b7F\\s*09\\s*11\\b").containsMatchIn(normalized)) {
            observedMode09Unsupported = true
        }

        val chars = Regex("[0-9A-F]{2}")
            .findAll(normalized)
            .mapNotNull { token ->
                val byte = token.value.toInt(16)
                val ch = byte.toChar()
                if (ch in '0'..'9' || ch in 'A'..'Z') ch else null
            }
            .joinToString("")

        return Regex("[A-HJ-NPR-Z0-9]{11,17}")
            .find(chars)
            ?.value
    }

    private suspend fun readCalibrationId(): String? {
        val response = runCatching {
            ioMutex.withLock { sendCommand("0904", timeoutMs = currentFlags.preflightTimeoutMs + 1200L) }
        }.getOrNull() ?: return null
        val normalized = response.uppercase()
        if (Regex("\\b7F\\s*09\\s*11\\b").containsMatchIn(normalized) || normalized.contains("CAN ERROR")) {
            observedMode09Unsupported = true
        }

        val chars = Regex("[0-9A-F]{2}")
            .findAll(normalized)
            .mapNotNull { token ->
                val byte = token.value.toInt(16)
                val ch = byte.toChar()
                if (ch in '0'..'9' || ch in 'A'..'Z') ch else null
            }
            .joinToString("")

        return chars
            .trim()
            .takeIf { it.length >= 4 }
            ?.take(32)
    }

    private suspend fun loadPersistedProfile() {
        val key = profileKey ?: return
        val persisted = profileStore?.load(key) ?: return
        val resolvedFeatures = featuresFromMask(persisted.mask)
        if (resolvedFeatures.isEmpty()) return

        runCatching {
            ioMutex.withLock {
                applyOptimizationConfigLocked(resolvedFeatures)
                currentFeatures = resolvedFeatures
                currentFlags = flagsForFeatures(resolvedFeatures)
            }
        }.onSuccess {
            if (persisted.supportedPids.isNotEmpty()) {
                supportedMode1Pids = supportedMode1Pids + persisted.supportedPids
            }
            if (persisted.preferredO2Pid != null) {
                preferredO2PidHex = "01${persisted.preferredO2Pid.toHex02()}"
            }
            logInfo("loaded persisted OBD2 profile key=$key mask=${persisted.mask}")
        }
    }

    private fun persistCurrentProfile() {
        val key = profileKey ?: return
        profileStore?.save(
            key,
            Obd2PersistedProfile(
                mask = currentFeatures.toMask(),
                supportedPids = supportedMode1Pids,
                preferredO2Pid = preferredO2PidHex?.removePrefix("01")?.toIntOrNull(16)
            )
        )
    }

    private suspend fun readPidValue(command: String, parser: (List<Int>) -> Int): Int? {
        return runCatching {
            val response = ioMutex.withLock { sendCommand(command, timeoutMs = currentFlags.pidTimeoutMs) }
            val bytes = parsePidBytes(command, response) ?: return null
            val value = parser(bytes)
            logInfo("parsed pid=$command value=$value")
            value
        }.onFailure { error ->
            logError("pid read failed pid=$command: ${error.message}", error, notifyUser = false)
        }.getOrNull()
    }

    private suspend fun readPidDoubleValue(command: String, parser: (List<Int>) -> Double): Double? {
        return runCatching {
            val response = ioMutex.withLock { sendCommand(command, timeoutMs = currentFlags.pidTimeoutMs) }
            val bytes = parsePidBytes(command, response) ?: return null
            val value = parser(bytes)
            logInfo("parsed pid=$command value=$value")
            value
        }.onFailure { error ->
            logError("pid read failed pid=$command: ${error.message}", error, notifyUser = false)
        }.getOrNull()
    }

    private suspend fun readPidAdaptiveIntValue(command: String, parser: (List<Int>) -> Int): Int? {
        if (!isPidSupported(command)) return null
        val value = readPidValue(command, parser)
        updatePidFailureStreak(command, value != null)
        return value
    }

    private suspend fun readPidAdaptiveDoubleValue(command: String, parser: (List<Int>) -> Double): Double? {
        if (!isPidSupported(command)) return null
        val value = readPidDoubleValue(command, parser)
        updatePidFailureStreak(command, value != null)
        return value
    }

    private fun learnSupportedPidIfPositive(command: String, response: String) {
        val pid = command.removePrefix("01").toIntOrNull(16) ?: return
        if (pid in BITMAP_QUERY_PIDS) return
        if (pid in supportedMode1Pids) return

        if (parsePidBytes(command, response) == null) return

        supportedMode1Pids = supportedMode1Pids + pid
        preferredO2PidHex = selectPreferredO2PidHex(supportedMode1Pids)
        persistCurrentProfile()
        investigationRecorder?.updateMetadata(
            "supported_mode1_pids",
            supportedMode1Pids.map { "0x${it.toHex02()}" }
        )
        investigationRecorder?.updateMetadata("preferred_o2_pid", preferredO2PidHex ?: "")
        diagnosticsSink.log(
            "elm327",
            "learned_support",
            "command=$command pid=0x${pid.toHex02()}"
        )
        logInfo("learned supported pid=$command from positive response")
    }

    private suspend fun readO2AfrX10(command: String): Int? {
        return when {
            command.removePrefix("01").toIntOrNull(16) in EQUIVALENCE_RATIO_PIDS -> {
                readPidAdaptiveIntValue(command) { bytes ->
                    if (bytes.size < 2) return@readPidAdaptiveIntValue currentLiveData.o2
                    val lambda = ((bytes[0] shl 8) or bytes[1]).toDouble() / 32768.0
                    (lambda * 14.7 * 10.0).roundToInt().coerceIn(80, 220)
                }
            }

            command.removePrefix("01").toIntOrNull(16) in WIDEBAND_O2_PIDS -> {
                readPidAdaptiveIntValue(command) { bytes ->
                    if (bytes.size < 4) return@readPidAdaptiveIntValue currentLiveData.o2
                    val lambda = ((bytes[0] shl 8) or bytes[1]).toDouble() / 32768.0
                    (lambda * 14.7 * 10.0).roundToInt().coerceIn(80, 220)
                }
            }

            command.removePrefix("01").toIntOrNull(16) in NARROWBAND_O2_PIDS -> {
                readPidAdaptiveIntValue(command) { bytes ->
                    if (bytes.size < 2) return@readPidAdaptiveIntValue currentLiveData.o2
                    val voltage = bytes[0] * 0.005
                    val afr = (14.7 + ((voltage - 0.45) * 6.0)).coerceIn(10.0, 19.9)
                    (afr * 10.0).roundToInt()
                }
            }

            else -> null
        }
    }

    private suspend fun probePreferredO2Pid(): String? {
        if (supportedMode1Pids.any { it in WIDEBAND_O2_PIDS || it in NARROWBAND_O2_PIDS }) {
            preferredO2PidHex = selectPreferredO2PidHex(supportedMode1Pids)
            return preferredO2PidHex
        }

        val probeCommands = listOf("0144", "0134", "0114")
        for (command in probeCommands) {
            val value = readPidValue(command) { bytes ->
                when {
                    command.removePrefix("01").toIntOrNull(16) in EQUIVALENCE_RATIO_PIDS -> {
                        if (bytes.size < 2) return@readPidValue currentLiveData.o2
                        val lambda = ((bytes[0] shl 8) or bytes[1]).toDouble() / 32768.0
                        (lambda * 14.7 * 10.0).roundToInt().coerceIn(80, 220)
                    }

                    command.removePrefix("01").toIntOrNull(16) in WIDEBAND_O2_PIDS -> {
                        if (bytes.size < 4) return@readPidValue currentLiveData.o2
                        val lambda = ((bytes[0] shl 8) or bytes[1]).toDouble() / 32768.0
                        (lambda * 14.7 * 10.0).roundToInt().coerceIn(80, 220)
                    }

                    command.removePrefix("01").toIntOrNull(16) in NARROWBAND_O2_PIDS -> {
                        if (bytes.size < 2) return@readPidValue currentLiveData.o2
                        val voltage = bytes[0] * 0.005
                        val afr = (14.7 + ((voltage - 0.45) * 6.0)).coerceIn(10.0, 19.9)
                        (afr * 10.0).roundToInt()
                    }

                    else -> currentLiveData.o2
                }
            }
            if (value != null) {
                return preferredO2PidHex ?: command
            }
        }
        o2ProbeExhausted = true
        return preferredO2PidHex
    }

    private fun shouldPoll(command: String, baseEveryCycles: Long): Boolean {
        if (!isPidSupported(command)) return false
        val failureStreak = pidFailureStreak[command] ?: 0
        val multiplier = when {
            failureStreak >= 6 -> 4L
            failureStreak >= 3 -> 2L
            else -> 1L
        }
        val effectiveEveryCycles = (baseEveryCycles * multiplier).coerceAtLeast(1L)
        return pollCycleCount % effectiveEveryCycles == 0L
    }

    private fun isPidSupported(command: String): Boolean {
        val pid = command.removePrefix("01").toIntOrNull(16) ?: return true
        return pid in supportedMode1Pids
    }

    private fun canUseExperimentalBatch(): Boolean {
        val required = listOf("010C", "0105", "010B", "010F", "0111", "010E", "0142")
        return required.all { isPidSupported(it) }
    }

    private fun updatePidFailureStreak(command: String, success: Boolean) {
        if (success) {
            pidFailureStreak.remove(command)
        } else {
            val streak = (pidFailureStreak[command] ?: 0) + 1
            pidFailureStreak[command] = streak
            maybeDisableUnstablePid(command, streak)
        }
    }

    private fun maybeDisableUnstablePid(command: String, streak: Int) {
        if (streak < PID_DISABLE_FAILURE_THRESHOLD) return
        val pid = command.removePrefix("01").toIntOrNull(16) ?: return
        // CORE_PIDS (RPM, coolant, MAP, TPS, ...) são a base que praticamente todo ECU OBD2
        // suporta - uma sequência de timeouts nelas é sinal de link lento/contenção transitória
        // (ex.: sweep de protocolo/campanha de investigação disputando o ioMutex, ou um perfil de
        // timeout agressivo sendo testado em runFeatureHealthCheck), não de "PID não suportado".
        // Desabilitar permanentemente aqui já travou o live data (RPM nunca mais lido na sessão)
        // sem nenhum caminho de reabilitação até reconectar - nunca desabilitar essas.
        if (pid in CORE_PIDS) return
        if (pid !in supportedMode1Pids) return

        supportedMode1Pids = supportedMode1Pids - pid
        pidFailureStreak.remove(command)

        val preferredPid = preferredO2PidHex?.removePrefix("01")?.toIntOrNull(16)
        if (preferredPid == pid) {
            preferredO2PidHex = selectPreferredO2PidHex(supportedMode1Pids)
        }

        diagnosticsSink.log(
            "elm327",
            "adaptive_support",
            "pid_disabled command=$command streak=$streak"
        )
    }

    private suspend fun sendCommand(command: String, timeoutMs: Long): String {
        val startedAt = MonotonicClock.nowMillis()
        val payload = "$command\r".encodeToByteArray()
        logInfo("command sent: $command")
        ConnectionTrace.tx("elm327", payload)
        diagnosticsSink.log("elm327", "tx", command)
        connection.send(payload)
        if (command == "ATZ") {
            delay(1000)
        }
        val response = readResponse(timeoutMs)
        perfWindowBusyMs += (MonotonicClock.nowMillis() - startedAt).coerceAtLeast(0L)
        perfWindowReads += 1
        if (response.isBlank() || response.uppercase().contains("NO DATA")) {
            perfWindowTimeouts += 1
        }
        if (command.startsWith("01")) {
            learnSupportedPidIfPositive(command, response)
        }
        logInfo("response received: ${response.replace("\r", "\\r").replace("\n", "\\n")}")
        diagnosticsSink.log("elm327", "rx", response.take(160))
        investigationRecorder?.recordCommand(
            transport = "elm327",
            command = command,
            response = response,
            timeoutMs = timeoutMs,
            elapsedMs = MonotonicClock.nowMillis() - startedAt,
            extra = mapOf(
                "profile_key" to (profileKey ?: ""),
                "supported" to isPidSupported(command).toString()
            )
        )
        return response
    }

    suspend fun sendRawElmCommand(command: String, timeoutMs: Long = 1200L): String {
        return ioMutex.withLock { sendCommand(command, timeoutMs = timeoutMs) }
    }

    override suspend fun readDtcCodes(): List<DtcCode> {
        val response = runCatching {
            ioMutex.withLock { sendCommand("03", timeoutMs = currentFlags.preflightTimeoutMs + 1200L) }
        }.getOrElse { if (it is CancellationException) throw it else "" }
        val standard = parseDtcResponse(response, DtcStatus.ACTIVE)
        val renault = readRenaultUdsDtcs(DtcStatus.ACTIVE)
        // "Sem resposta" não pode aparecer como "sem falhas". NO DATA continua valendo como
        // lista vazia: é o que o K4M real responde ao modo 03 sem falhas.
        if (renault == null && isEcuSilent(response)) {
            throw IllegalStateException("a central não respondeu à leitura de falhas (${compactElmResponse(response) ?: "sem resposta"})")
        }
        return (standard + renault.orEmpty()).distinctBy { it.code }
    }

    override suspend fun readPendingDtcCodes(): List<DtcCode> {
        val response = runCatching {
            ioMutex.withLock { sendCommand("07", timeoutMs = currentFlags.preflightTimeoutMs + 1200L) }
        }.getOrNull() ?: return emptyList()
        return (parseDtcResponse(response, DtcStatus.PENDING) + readRenaultUdsDtcs(DtcStatus.PENDING).orEmpty())
            .distinctBy { it.code }
    }

    override suspend fun clearDtcCodes(): Boolean =
        clearDtcCodesDetailed().let { it == DtcClearResult.CLEARED || it == DtcClearResult.PARTIAL }

    override suspend fun clearDtcCodesDetailed(): DtcClearResult {
        val response = runCatching {
            ioMutex.withLock { sendCommand("04", timeoutMs = currentFlags.preflightTimeoutMs + 1200L) }
        }.getOrElse { if (it is CancellationException) throw it else "" }
        // Modo 04 só cobre as falhas de emissões; as do fabricante saem pelo 14 FF FF FF.
        val renaultCleared = withRenaultUdsSession { isUdsClearAcknowledged(sendCommand("14FFFFFF", RENAULT_UDS_TIMEOUT_MS)) }
        return when {
            // 14 FF FF FF apaga todos os grupos, inclusive os de emissões.
            renaultCleared == true -> DtcClearResult.CLEARED
            isDtcClearAcknowledged(response) ->
                if (renaultCleared == false) DtcClearResult.PARTIAL else DtcClearResult.CLEARED
            renaultCleared == null && isEcuSilent(response) -> DtcClearResult.NO_RESPONSE
            else -> DtcClearResult.REFUSED
        }
    }

    private fun isEcuSilent(response: String): Boolean {
        val normalized = response.uppercase()
        return normalized.replace(">", "").isBlank() || "UNABLE TO CONNECT" in normalized || "ERROR" in normalized
    }

    private suspend fun readRenaultUdsDtcs(status: DtcStatus): List<DtcCode>? =
        withRenaultUdsSession { parseUdsDtcResponse(sendCommand("1902AF", RENAULT_UDS_TIMEOUT_MS), status) }

    /**
     * Sessão de diagnóstico Renault via UDS (perfil DDT2000 `EMS312X`: CAN 500k, 7E0/7E8,
     * sessão `10 C0`). Ainda não validado em carro. Devolve null fora de Renault em CAN
     * 11-bit/500k ou quando a central não aceita a sessão. O header funcional é restaurado no fim.
     */
    private suspend fun <T> withRenaultUdsSession(block: suspend () -> T?): T? {
        if (!isRenaultVehicle()) return null
        return ioMutex.withLock {
            try {
                if (!sendCommand("ATDPN", 1_200L).replace(">", "").trim().endsWith("6")) return@withLock null
                try {
                    sendCommand("ATSH7E0", 1_200L)
                    val session = sendCommand("10C0", RENAULT_UDS_TIMEOUT_MS).uppercase().filterNot { it.isWhitespace() }
                    if ("50C0" in session) block() else null
                } finally {
                    withContext(NonCancellable) {
                        runCatching { sendCommand("1081", 1_200L) }
                        runCatching { sendCommand("ATSH7DF", 1_200L) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnosticsSink.log("elm327", "renault_uds", "failed=${e.message ?: e::class.simpleName}")
                null
            }
        }
    }

    private fun isRenaultVehicle(): Boolean =
        vehicleBrandHint == VehicleBrandHint.RENAULT || vehicleMakeHint()?.trim().equals("renault", ignoreCase = true)

    private suspend fun readResponse(timeoutMs: Long): String {
        val deadline = MonotonicClock.nowMillis() + timeoutMs
        val builder = StringBuilder()

        while (MonotonicClock.nowMillis() < deadline) {
            // Bound each read to what's actually left of this command's timeout budget.
            // connection.receive(0) used to always block up to the connection-wide
            // timeout (15s by default) regardless of this loop's own deadline, which
            // froze the whole polling loop for up to 15s whenever a single command
            // went unanswered. readAvailable() honors the per-call timeout instead.
            val remainingMs = (deadline - MonotonicClock.nowMillis()).coerceAtLeast(1L)
            val chunk = runCatching {
                connection.readAvailable(maxBytes = 0, timeoutMs = remainingMs.toInt())
            }.getOrNull()
            if (chunk == null || chunk.isEmpty()) {
                break
            }
            val text = chunk.decodeToString()
            builder.append(text)
            if (builder.contains(ELM327_PROMPT)) {
                break
            }
        }

        if (!builder.contains(ELM327_PROMPT)) {
            // Timed out without a full reply. If bytes arrive later, they must not
            // bleed into the next command's response (this caused garbled/concatenated
            // responses observed in the field, e.g. "..8216483E >61FF1" fragments).
            runCatching { connection.clearInputBuffer() }
        }

        return builder.toString()
            .replace('\u0000', ' ')
            .trim()
    }

    private fun parsePidBytes(command: String, response: String): List<Int>? {
        val dataLength = when (command) {
            "0100" -> 4
            "010C" -> 2
            "0110" -> 2
            "0142" -> 2
            "0144" -> 2
            "0134", "0135", "0136", "0137", "0138", "0139", "013A", "013B" -> 4
            "0114", "0115", "0116", "0117", "0118", "0119", "011A", "011B" -> 2
            "0104", "0105", "0106", "0107", "0108", "0109", "010B", "010D", "010F", "0111", "010E", "012F" -> 1
            else -> 0
        }
        return parsePidBytes(command = command, response = response, dataLength = dataLength)
    }

    private fun parsePidBytes(command: String, response: String, dataLength: Int): List<Int>? {
        val expectedPid = command.removePrefix("01").uppercase()
        val bytes = Regex("[0-9A-F]{2}")
            .findAll(response.uppercase())
            .map { it.value.toInt(16) }
            .toList()

        val headerIndex = bytes.windowed(2, 1).indexOfFirst { it[0] == 0x41 && it[1] == expectedPid.toInt(16) }
        if (headerIndex < 0) {
            return null
        }

        val dataStart = headerIndex + 2
        if (dataStart + dataLength > bytes.size) {
            return null
        }
        return bytes.subList(dataStart, dataStart + dataLength)
    }

    private fun parsePidMap(response: String, expectedLengths: Map<String, Int>): Map<String, List<Int>> {
        val bytes = Regex("[0-9A-F]{2}")
            .findAll(response.uppercase())
            .map { it.value.toInt(16) }
            .toList()
        if (bytes.isEmpty()) return emptyMap()

        val result = mutableMapOf<String, List<Int>>()
        var index = 0
        while (index < bytes.size - 1) {
            if (bytes[index] != 0x41) {
                index++
                continue
            }
            val pidHex = bytes[index + 1].toHex02()
            val dataLength = expectedLengths[pidHex]
            if (dataLength == null) {
                index += 2
                continue
            }
            val dataStart = index + 2
            val dataEnd = dataStart + dataLength
            if (dataEnd <= bytes.size) {
                result[pidHex] = bytes.subList(dataStart, dataEnd)
                index = dataEnd
            } else {
                break
            }
        }
        return result
    }

    private fun safeDisconnect() {
        investigationRecorder?.closeSession(
            summary = mapOf(
                "profile_key" to (profileKey ?: ""),
                "supported_pids" to supportedMode1Pids.size.toString(),
                "preferred_o2_pid" to (preferredO2PidHex ?: "")
            )
        )
        runCatching { connection.disconnect() }
        optimizationJob?.cancel()
        optimizationJob = null
        Obd2OptimizationStatusBus.clear()
        firmwareInfo = null
        connectedAtMs = 0L
        pollCycleCount = 0L
        currentFeatures = emptySet()
        currentFlags = flagsForFeatures(currentFeatures)
        supportedMode1Pids = CORE_PIDS
        preferredO2PidHex = null
        o2ProbeExhausted = false
        profileKey = null
        detectedAdapterProtocol = null
        detectedAdapterProtocolCode = null
        psaLikeKwpFastProfile = false
        pidFailureStreak.clear()
    }

    private suspend fun runFailureExplorationIfAllowed(failureSummary: String) {
        val hooks = failureExplorationHooks ?: return
        if (!connection.isConnected()) return
        val accepted = runCatching { hooks.askConsent(failureSummary) }.getOrDefault(false)
        diagnosticsSink.log("elm327", "explore", "consent=$accepted")
        if (!accepted || !connection.isConnected()) return

        val startedAt = MonotonicClock.nowMillis()
        val entries = linkedMapOf<String, String>()
        val responding = mutableListOf<String>()
        fun budgetLeft() = MonotonicClock.nowMillis() - startedAt < FAILURE_EXPLORATION_BUDGET_MS

        suspend fun probe(key: String, command: String, timeoutMs: Long): String {
            val response = runCatching { sendCommand(command, timeoutMs) }
                .getOrElse { "ERR:${it.message ?: it::class.simpleName}" }
            entries[key] = compactElmResponse(response) ?: "<no response>"
            diagnosticsSink.log("elm327", "explore", "$key cmd=$command rsp=${entries[key]}")
            return response
        }

        runCatching {
            ioMutex.withLock {
                runCatching { connection.clearInputBuffer() }
                if (isRenaultVehicle()) {
                    // Só leitura, no endereço físico da injeção: a varredura abaixo usa só o 0100
                    // funcional, que não diz nada sobre centrais que só falam o dialeto Renault.
                    // Antes da varredura para não ser cortado pelo limite de tempo; o ATD dela
                    // desfaz esta configuração.
                    val kline = listOf("ATD", "ATE0", "ATL0", "ATH1", "ATSH817AF1", "ATSTFF")
                    for ((key, init) in listOf(
                        "rn_slow" to listOf("ATSP4", "ATIIA7A", "ATSI"),
                        "rn_fast" to listOf("ATSP5", "ATFI"),
                    )) {
                        (kline + init.dropLast(1)).forEach { runCatching { sendCommand(it, 1_200L) } }
                        probe("${key}_init", init.last(), 6_000L)
                        probe("${key}_id", "2180", 6_000L)
                        probe("${key}_dtc", "17FF00", 3_000L)
                    }
                    listOf("ATD", "ATE0", "ATL0", "ATH1", "ATSP6", "ATSH7E0").forEach { runCatching { sendCommand(it, 1_200L) } }
                    probe("rn_can_id", "2180", 3_000L)
                    probe("rn_can_dtc", "1902AF", 3_000L)
                }
                // Headers ligados de propósito: o endereço da ECU que responde (7E8, 48 6B...)
                // identifica protocolo/fabricante melhor que o payload.
                for (setup in listOf("ATD", "ATE0", "ATS1", "ATL0", "ATH1", "ATAT1", "ATST FF")) {
                    runCatching { sendCommand(setup.replace(" ", ""), 1_200L) }
                }
                probe("adapter", "ATI", 1_200L)
                probe("adapter_desc", "AT@1", 1_200L)
                probe("vbat", "ATRV", 1_200L)
                probe("sti", "STI", 1_200L)

                for (sp in FAILURE_EXPLORATION_PROTOCOLS) {
                    if (!budgetLeft() || !connection.isConnected()) {
                        entries["truncated"] = "at=sp$sp"
                        break
                    }
                    runCatching { sendCommand("ATSP$sp", 1_200L) }
                    val timeout = if (sp == "0") 12_000L else 6_000L
                    val response = probe("sp$sp", OBD2_PRECHECK_PID, timeout)
                    if (parsePidBytes(OBD2_PRECHECK_PID, response, dataLength = 4) != null) {
                        responding += sp
                        if (responding.size == 1) {
                            probe("sp${sp}_dpn", "ATDPN", 1_200L)
                            probe("sp${sp}_mode09", "0900", 3_000L)
                            probe("sp${sp}_mil", "0101", 3_000L)
                        }
                    }
                }
            }
        }.onFailure { error ->
            entries["aborted"] = (error.message ?: error::class.simpleName ?: "unknown").take(80)
        }

        val result = Obd2ExplorationResult(
            entries = entries,
            respondingProtocols = responding,
            elapsedMs = MonotonicClock.nowMillis() - startedAt,
            failureSummary = failureSummary,
        )
        diagnosticsSink.log(
            "elm327",
            "explore",
            "done responding=${responding.joinToString(",").ifBlank { "-" }} elapsedMs=${result.elapsedMs}"
        )
        runCatching { hooks.onResult(result) }
        runExplorationIfAllowed(hooks, result)
    }

    private suspend fun runExplorationIfAllowed(
        hooks: Obd2FailureExplorationHooks,
        result: Obd2ExplorationResult,
    ) {
        if (!connection.isConnected()) return
        val request = try {
            hooks.prepareExploration(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnosticsSink.log("elm327", "explore", "prepare_failed=${e.message ?: e::class.simpleName}")
            null
        } ?: return
        if (!connection.isConnected()) return

        val record = ioMutex.withLock {
            runCatching { connection.clearInputBuffer() }
            // Parte do primeiro protocolo que respondeu na varredura (se algum respondeu).
            result.respondingProtocols.firstOrNull()?.let { sp ->
                runCatching { sendCommand("ATSP$sp", 1_200L) }
            }
            ExplorationSession(
                planner = request.planner,
                send = { command, timeoutMs -> sendCommand(command, timeoutMs) },
                isConnected = { connection.isConnected() },
                isEngineRunning = { readEngineRunningForExploration() },
                budget = request.budget,
            ).run(request.context.copy(respondingProtocols = result.respondingProtocols))
        }
        diagnosticsSink.log(
            "elm327",
            "explore",
            "done stop=${record.stopReason} rounds=${record.rounds.size} tokens=${record.totalUsage.total} detail=${record.stopDetail ?: "-"}"
        )
        runCatching { hooks.onExplorationResult(record) }
    }

    /** true = RPM > 0 (aborta exploração); null = indeterminado (sem resposta ao 010C). */
    private suspend fun readEngineRunningForExploration(): Boolean? {
        val request = ProbeRequest(ReadService.OBD_MODE_01, "0C")
        val response = runCatching { sendCommand("010C", 2_000L) }.getOrNull() ?: return null
        val decoded = ElmProbeCodec.decode(request, response)
        if (decoded.status != ProbeStatus.POSITIVE) return null
        return ReferenceQuantity.RPM.decodeMode01(decoded.data)?.let { it > 0.0 }
    }

    private fun compactElmResponse(response: String): String? {
        return response
            .replace("\r", " ")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(80)
            .ifBlank { null }
    }

    private fun launchInvestigationCampaign() {
        if (investigationRecorder == null) return
        scope.launch {
            runCatching {
                investigationRecorder.updateMetadata("investigation_mode", "exploratory")
                investigationRecorder.info("campaign", "starting obd2 exploratory sweep")

                runExplorationBatch(
                    label = "discovery",
                    commands = INVESTIGATION_DISCOVERY_COMMANDS,
                    timeoutMs = currentFlags.pidTimeoutMs + 400L,
                )
                runProtocolExplorationSweep()
                runExplorationBatch(
                    label = "live_data",
                    commands = INVESTIGATION_LIVE_DATA_PIDS,
                    timeoutMs = currentFlags.pidTimeoutMs + 300L,
                )
                runExplorationBatch(
                    label = "mixture",
                    commands = INVESTIGATION_MIXTURE_PIDS,
                    timeoutMs = currentFlags.pidTimeoutMs + 300L,
                )

                investigationRecorder.info("campaign", "finished obd2 exploratory sweep")
                ioMutex.withLock {
                    runCatching { applyOptimizationConfigLocked(currentFeatures) }
                }
            }.onFailure { error ->
                investigationRecorder.info(
                    "campaign",
                    "aborted reason=${error.message ?: error::class.simpleName}"
                )
            }
        }
    }

    private suspend fun runExplorationBatch(
        label: String,
        commands: List<String>,
        timeoutMs: Long,
    ) {
        investigationRecorder?.info("campaign", "batch=$label commands=${commands.joinToString(" ")}")
        commands.forEach { command ->
            runCatching {
                sendRawElmCommand(command, timeoutMs = timeoutMs)
            }.onFailure { error ->
                investigationRecorder?.info(
                    "campaign",
                    "batch=$label cmd=$command failed reason=${error.message ?: error::class.simpleName}"
                )
            }
        }
    }

    private suspend fun runProtocolExplorationSweep() {
        investigationRecorder?.info(
            "campaign",
            "batch=protocol_sweep candidates=${INVESTIGATION_PROTOCOL_SWEEP.joinToString(",")}"
        )
        INVESTIGATION_PROTOCOL_SWEEP.forEach { protocol ->
            runCatching {
                sendRawElmCommand("ATSP$protocol", timeoutMs = currentFlags.pidTimeoutMs + 400L)
                sendRawElmCommand("ATDP", timeoutMs = currentFlags.pidTimeoutMs + 400L)
                sendRawElmCommand("0100", timeoutMs = currentFlags.pidTimeoutMs + 400L)
                sendRawElmCommand("0902", timeoutMs = currentFlags.pidTimeoutMs + 400L)
            }.onFailure { error ->
                investigationRecorder?.info(
                    "campaign",
                    "batch=protocol_sweep protocol=$protocol failed reason=${error.message ?: error::class.simpleName}"
                )
            }
        }
    }

    private fun startFeatureOptimization() {
        optimizationJob?.cancel()
        optimizationJob = scope.launch {
            val orderedFeatures = Obd2OptimizationFeature.entries
            val totalCount = orderedFeatures.size
            val enabledFeatures = currentFeatures.toMutableSet()
            var testedCount = enabledFeatures.size

            publishOptimizationStatus(
                appliedMask = enabledFeatures.toMask(),
                testedCount = testedCount,
                totalCount = totalCount,
                currentFeature = null,
                message = "OBD2 connected with the universal profile. Starting per-feature optimizations…",
                testing = true
            )
            delay(600)

            for (feature in orderedFeatures) {
                if (feature in enabledFeatures) {
                    continue
                }
                val accepted = tryEnableFeature(
                    feature = feature,
                    stableFeatures = enabledFeatures,
                    testedCount = testedCount,
                    totalCount = totalCount,
                )
                testedCount++

                if (!accepted) {
                    publishOptimizationStatus(
                        appliedMask = enabledFeatures.toMask(),
                        testedCount = testedCount,
                        totalCount = totalCount,
                        currentFeature = feature,
                        message = "Feature ${feature.displayName} unstable. Keeping the previous configuration.",
                        testing = false,
                        fallbackOccurred = true
                    )
                    delay(700)
                }
            }

            currentFeatures = enabledFeatures.toSet()
            currentFlags = flagsForFeatures(currentFeatures)
            val finalMask = currentFeatures.toMask()
            persistCurrentProfile()
            publishOptimizationStatus(
                appliedMask = finalMask,
                testedCount = testedCount,
                totalCount = totalCount,
                currentFeature = null,
                message = "OBD2 optimization finished. Applied mask: $finalMask (0x${finalMask.toString(16).uppercase()}).",
                testing = false
            )
            delay(1200)
            Obd2OptimizationStatusBus.clear()
        }
    }

    private suspend fun tryEnableFeature(
        feature: Obd2OptimizationFeature,
        stableFeatures: MutableSet<Obd2OptimizationFeature>,
        testedCount: Int,
        totalCount: Int
    ): Boolean {
        val candidate = stableFeatures + feature
        publishOptimizationStatus(
            appliedMask = stableFeatures.toMask(),
            testedCount = testedCount,
            totalCount = totalCount,
            currentFeature = feature,
            message = "Testando recurso ${feature.displayName}…",
            testing = true
        )

        val applied = ioMutex.withLock {
            runCatching {
                applyOptimizationConfigLocked(candidate)
                currentFeatures = candidate
                currentFlags = flagsForFeatures(candidate)
            }.isSuccess
        }
        if (!applied) {
            restoreFeatures(stableFeatures)
            return false
        }

        val stable = runFeatureHealthCheck(feature)
        if (stable) {
            stableFeatures.add(feature)
            publishOptimizationStatus(
                appliedMask = stableFeatures.toMask(),
                testedCount = testedCount + 1,
                totalCount = totalCount,
                currentFeature = feature,
                message = "Recurso ${feature.displayName} habilitado.",
                testing = false
            )
            delay(300)
            return true
        }

        restoreFeatures(stableFeatures)
        return false
    }

    private suspend fun restoreFeatures(features: Set<Obd2OptimizationFeature>) {
        ioMutex.withLock {
            runCatching {
                applyOptimizationConfigLocked(features)
                currentFeatures = features
                currentFlags = flagsForFeatures(features)
            }
        }
    }

    private suspend fun runFeatureHealthCheck(feature: Obd2OptimizationFeature): Boolean {
        var successCount = 0
        repeat(3) {
            if (!connection.isConnected()) return false
            val rpm = readPidAdaptiveIntValue("010C") { bytes ->
                (((bytes[0] shl 8) or bytes[1]).toDouble() / 4.0).roundToInt()
            }
            val coolant = readPidAdaptiveIntValue("0105") { bytes -> bytes[0] - 40 }
            if (rpm != null || coolant != null) {
                successCount++
            }
        }
        val minimumSuccess = if (feature == Obd2OptimizationFeature.MULTI_PID_EXPERIMENTAL) 2 else 3
        return successCount >= minimumSuccess
    }

    private suspend fun applyOptimizationConfigLocked(features: Set<Obd2OptimizationFeature>) {
        val flags = flagsForFeatures(features)

        if (flags.disableEcho) {
            initializeCommand("ATE0")
        } else {
            initializeCommand("ATE1")
        }

        if (flags.disableSpaces) {
            initializeCommand("ATS0")
        } else {
            initializeCommand("ATS1")
        }

        initializeCommand("ATL0")
        initializeCommand("ATH0")

        if (flags.fixedProtocol) {
            initializeCommand("ATSP6")
        } else {
            initializeCommand("ATSP0")
        }

        if (flags.priorityScheduler) {
            initializeCommand("ATAT2")
        } else {
            initializeCommand("ATAT1")
        }

        if (flags.fastTimeout) {
            initializeCommand(
                if (Obd2OptimizationFeature.MULTI_PID_EXPERIMENTAL in features) {
                    "ATST05"
                } else {
                    "ATST0A"
                }
            )
        } else {
            initializeCommand("ATST20")
        }
    }

    private fun flagsForFeatures(features: Set<Obd2OptimizationFeature>): ProfileFlags {
        val fastTimeout = Obd2OptimizationFeature.FAST_TIMEOUT in features
        val tightReadLoop = Obd2OptimizationFeature.TIGHT_READ_LOOP in features
        val multiPid = Obd2OptimizationFeature.MULTI_PID_EXPERIMENTAL in features
        val fastPoll = Obd2OptimizationFeature.FAST_POLL_INTERVAL in features

        val pidTimeoutMs = when {
            tightReadLoop -> 420L
            fastTimeout -> 600L
            else -> 900L
        }
        val preflightTimeoutMs = when {
            tightReadLoop -> 900L
            fastTimeout -> 1200L
            else -> 1800L
        }
        val readLoopDelayMs = when {
            tightReadLoop && fastPoll -> 5L
            tightReadLoop -> 8L
            else -> 25L
        }
        val pollIntervalMs = when {
            multiPid && fastPoll -> 100L
            fastPoll -> 140L
            else -> SAFE_POLL_INTERVAL_MS
        }

        return ProfileFlags(
            disableEcho = true,
            disableSpaces = Obd2OptimizationFeature.DISABLE_SPACES in features,
            fixedProtocol = Obd2OptimizationFeature.FIXED_PROTOCOL in features,
            priorityScheduler = Obd2OptimizationFeature.PRIORITY_SCHEDULER in features,
            fastTimeout = fastTimeout,
            multiPidExperimental = multiPid,
            pidTimeoutMs = pidTimeoutMs,
            preflightTimeoutMs = preflightTimeoutMs,
            readLoopDelayMs = readLoopDelayMs,
            pollIntervalMs = pollIntervalMs,
        )
    }

    private suspend fun checkAndHandleStaleStream(updated: EcuLiveData) {
        val fingerprint = "${updated.rpm}|${updated.mapPressure}|${updated.tps}|${updated.coolantTemp}|${updated.intakeTemp}|${updated.batteryVoltage}"
        val now = MonotonicClock.nowMillis()
        if (fingerprint != lastDataFingerprint) {
            lastDataFingerprint = fingerprint
            lastDataChangeAtMs = now
            return
        }

        val staleForMs = now - lastDataChangeAtMs
        if (staleForMs < STALE_STREAM_THRESHOLD_MS) return

        diagnosticsSink.log(
            "elm327",
            "stale",
            "stream stale_for_ms=$staleForMs forcing quick rpm/map refresh"
        )
        val rpmProbe = readPidAdaptiveIntValue("010C") { bytes ->
            (((bytes[0] shl 8) or bytes[1]).toDouble() / 4.0).roundToInt()
        }
        val mapProbe = readPidAdaptiveIntValue("010B") { bytes -> bytes[0] }
        if (rpmProbe != null || mapProbe != null) {
            lastDataChangeAtMs = now
        }
    }

    private fun maybeLogPollPerformance() {
        if (pollCycleCount == 0L || pollCycleCount % PERF_LOG_WINDOW_CYCLES != 0L) return
        val now = MonotonicClock.nowMillis()
        val elapsed = (now - perfWindowStartAtMs).coerceAtLeast(1L)
        val hz = (PERF_LOG_WINDOW_CYCLES.toDouble() * 1000.0) / elapsed.toDouble()
        val busy = perfWindowBusyMs.toDouble() / elapsed.toDouble()
        val timeoutRate = if (perfWindowReads > 0) perfWindowTimeouts.toDouble() / perfWindowReads.toDouble() else 0.0
        diagnosticsSink.log(
            "elm327",
            "perf",
            "cycles=$PERF_LOG_WINDOW_CYCLES hz=${formatDecimal(hz, 2)} busy=${formatDecimal(busy, 2)} timeout_rate=${formatDecimal(timeoutRate, 2)} reads=$perfWindowReads"
        )
        perfWindowStartAtMs = now
        perfWindowBusyMs = 0L
        perfWindowTimeouts = 0
        perfWindowReads = 0
    }

    private fun publishOptimizationStatus(
        appliedMask: Int,
        testedCount: Int,
        totalCount: Int,
        currentFeature: Obd2OptimizationFeature?,
        message: String,
        testing: Boolean,
        fallbackOccurred: Boolean = false
    ) {
        Obd2OptimizationStatusBus.publish(
            Obd2OptimizationStatus(
                appliedMask = appliedMask,
                testedCount = testedCount,
                totalCount = totalCount,
                currentFeature = currentFeature,
                message = message,
                testing = testing,
                fallbackOccurred = fallbackOccurred
            )
        )
    }

    private fun logInfo(message: String) {
        Logger.d(TAG, message)
        ConnectionTrace.info("elm327", message)
    }

    private fun logError(message: String, error: Throwable? = null, notifyUser: Boolean = true) {
        Logger.e(TAG, message, error)
        ConnectionTrace.error("elm327", message, error)
        diagnosticsSink.logError("elm327", "obd2", message, error)
        if (notifyUser) {
            onError("OBD2: $message")
        }
    }

    private fun StringBuilder.contains(ch: Char): Boolean = indexOf(ch.toString()) >= 0
}

/** Preflight esgotou todos os perfis sem resposta OBD2 válida (carro não conectou). */
class Obd2PreflightFailedException(message: String) : IllegalStateException(message)
