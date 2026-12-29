package io.ecucore.transport.sirius32

import io.ecucore.EcuLiveData
import io.ecucore.connection.IEcuConnection
import io.ecucore.ecu.FirmwareInfo
import io.ecucore.model.EcuCapabilities
import io.ecucore.model.EcuFamily
import io.ecucore.model.FirmwareEra
import io.ecucore.model.TableDefinitions
import io.ecucore.shared.Logger
import io.ecucore.shared.MonotonicClock
import io.ecucore.transport.ConnectionDiagnosticsSink
import io.ecucore.transport.DtcClearResult
import io.ecucore.transport.DtcCode
import io.ecucore.transport.DtcStatus
import io.ecucore.transport.EcuTransport
import io.ecucore.transport.NoopConnectionDiagnosticsSink
import io.ecucore.transport.Obd2DiagnosticsCapable
import io.ecucore.transport.Obd2InvestigationSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/** Operações avançadas da Sirius 32 (dialeto DDT). Implementado por [Sirius32DdtTransport]. */
interface Sirius32Diagnostics {
    suspend fun readIdentification(): Map<String, String>
    suspend fun readFaults(): List<Sirius32Fault>
    /** Limpa memória de falhas EOBD e não-EOBD (`14 00 00` e `14 FF 00`). */
    suspend fun clearFaults(): Boolean
    /** Lê e decodifica um trame (`21 <id>`): nome -> valor formatado. */
    suspend fun readFrame(id: Int): Map<String, String>
    suspend fun resetAdaptive(reset: Sirius32Actions.AdaptiveReset): Boolean
    suspend fun runSpecialFunction(function: Sirius32Actions.SpecialFunction): Boolean
    suspend fun stopSpecialFunctions(): Boolean
    suspend fun startActuator(actuator: Sirius32Actions.Actuator, cycles: Int): Boolean
    suspend fun stopActuator(actuator: Sirius32Actions.Actuator): Boolean
    /** Sequência SOMENTE LEITURA para validar o dialeto em um carro. Devolve o relatório em texto. */
    suspend fun runCompatibilityProbe(): String
}

/**
 * Transporte para a Siemens Sirius 32 no dialeto KWP2000 "Renault" (DDT2000):
 * `10 A0`, `21 <trame>`, `17 FF 00`, `14 <tipo> 00`, `11 <reset>`, `30 <atuador> ...`, `31 A0 xx`.
 *
 * Referência: perfil `SIRIUS32 - EMS3132 - Soft RE0_A30` (ver [Sirius32Ddt]). Nada disso
 * foi validado em carro ainda - por isso existe [runCompatibilityProbe].
 *
 * ELM327: endereço ECU 0x7A, cabeçalho `81 7A F1`, init 5-baud (ATSP4/ATSI) com fallback
 * para fast init (ATSP5/ATFI) - mesma receita do perfil ISO do [io.ecucore.transport.RenaultTransport].
 */
class Sirius32DdtTransport(
    private val connection: IEcuConnection,
    private val onDataReceived: (EcuLiveData) -> Unit,
    private val onConnectionStateChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val investigationRecorder: Obd2InvestigationSink? = null,
    private val diagnosticsSink: ConnectionDiagnosticsSink = NoopConnectionDiagnosticsSink,
    private val ecuAddress: String = "7A",
) : EcuTransport, Obd2DiagnosticsCapable, Sirius32Diagnostics {
    companion object {
        private const val TAG = "Sirius32DdtTransport"
        private const val COMMAND_TIMEOUT_MS = 1500L
        private const val BUS_INIT_TIMEOUT_MS = 9000L
        /** Só o endereço a 5 baud leva 2 s; qualquer byte enviado antes do fim aborta o init. */
        private const val KLINE_INIT_TIMEOUT_MS = 6000L
        private const val CYCLE_MIN_MS = 250L
        /** Leituras seguidas sem resposta antes do primeiro aviso (uma perda isolada é normal na K-line). */
        private const val FAILURES_BEFORE_ERROR = 3
        private const val PROGRAM_CLIO_00D4 = "00D4"
        private const val D4_THROTTLE_INDEX = 22
        private const val D4_THROTTLE_CLOSED_RAW = 32
        private const val A9_EVERY_CYCLES = 3
        private const val A9_MAX_MISSES = 3
        private const val O2_SATURATED_RAW = 0xFFL
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val ioMutex = Mutex()
    private var streamJob: Job? = null
    @Volatile private var streaming = false
    @Volatile private var connected = false
    @Volatile private var cachedFirmwareInfo: FirmwareInfo? = null
    private var lastSample: EcuLiveData? = null
    @Volatile private var programCode: String? = null
    /** A última lista de falhas veio pronta da central (`17 FF 00`), sem depender do layout de bits. */
    @Volatile private var dtcListFromEcu = false
    private val isMarelli: Boolean get() = Marelli5nrDdt.matches(programCode)
    private val isSiriusVerified: Boolean get() = Sirius32Ddt.isFaultLayoutVerified(programCode)
    private var initMode = "slow"
    private var a9Cycle = 0
    private var a9Misses = 0
    private val a9Map = MapPlausibility()
    @Volatile private var supportInfo: Map<String, String> = emptyMap()

    // ---- Conexão ------------------------------------------------------------------

    override suspend fun connect() {
        try {
            if (!connection.isConnected()) connection.connect()
            investigationRecorder?.startSession(
                transport = "sirius32_ddt",
                metadataExtras = mapOf("connection" to connection.getConnectionInfo().trim().ifBlank { "unknown" }),
            )
            ioMutex.withLock {
                var ok = false
                for (mode in listOf("slow", "fast")) {
                    initElmLocked(mode)
                    // 21 80 (identificação) é a sonda: só uma ECU no dialeto certo responde 61 80.
                    val id = sendLocked("2180", BUS_INIT_TIMEOUT_MS)
                    val idBytes = Sirius32Ddt.trameBytes(0x80, id)
                    if (idBytes != null) {
                        programCode = Sirius32Ddt.programCode(idBytes)
                        supportInfo = buildMap {
                            put("program", programCode ?: "-")
                            if (idBytes.size >= 20) put("version", hex2(idBytes[18]) + hex2(idBytes[19]))
                            if (idBytes.size >= 8) put("diag", hex2(idBytes[7]))
                        }
                        ok = true
                        initMode = mode
                        break
                    }
                    investigationRecorder?.info("connect", "init=$mode sem resposta 61 80: ${id.take(80)}")
                }
                if (!ok) throw IllegalStateException("Sirius 32 (DDT): a central não respondeu a 21 80")
                // Sessão é opcional: algumas versões respondem 21 sem 10 A0.
                openSessionLocked()
            }
            a9Cycle = 0
            a9Misses = 0
            a9Map.reset()
            cachedFirmwareInfo = FirmwareInfo(
                signature = when {
                    isMarelli -> "Magneti Marelli 5NR KWP2000/DDT"
                    isSiriusVerified -> "Siemens Sirius 32 (EMS3132) KWP2000/DDT"
                    else -> "Siemens Sirius 32 (programa ${programCode ?: "-"}) KWP2000/DDT"
                },
                productString = if (isMarelli) "MARELLI_5NR" else "SIRIUS32",
                era = FirmwareEra.LEGACY,
                family = EcuFamily.UNKNOWN,
                capabilities = EcuCapabilities(
                    supportsModernProtocol = false, supportsLegacyProtocol = false,
                    supportsPageRead = false, supportsPageWrite = false, supportsBurn = false,
                    supportsLiveData = true,
                ),
            )
            connected = true
            onConnectionStateChanged(true)
            diagnosticsSink.log("sirius32_ddt", "connect", "21 80 ok")
        } catch (t: Throwable) {
            investigationRecorder?.info("connect_failure", "reason=${t.message ?: t::class.simpleName}")
            connected = false
            cachedFirmwareInfo = null
            runCatching { connection.disconnect() }
            throw t
        }
    }

    private suspend fun initElmLocked(mode: String) {
        val common = listOf(
            "ATWS", "ATE0", "ATL0", "ATH0", "ATS0",
            "ATSH81${ecuAddress}F1", "ATWM81${ecuAddress}F13E", "ATSW96", "ATIB10", "ATAT0", "ATSTFF",
        )
        val proto = if (mode == "slow") listOf("ATSP4", "ATIIA$ecuAddress", "ATSI") else listOf("ATSP5", "ATFI")
        (common + proto + listOf("ATAT1")).forEach {
            sendLocked(it, if (it == "ATSI" || it == "ATFI") KLINE_INIT_TIMEOUT_MS else COMMAND_TIMEOUT_MS)
        }
    }

    /** Tenta as sessões do perfil; aceita a primeira que responder `50 xx`. */
    private suspend fun openSessionLocked() {
        // Fora da EMS3132 os perfis usam 10 C0; a sessão de estudos (10 A0) pode recusar a limpeza.
        val sessions = listOf(Sirius32Actions.Session.STUDIES, Sirius32Actions.Session.AFTER_SALES)
        for (s in if (isSiriusVerified) sessions else sessions.reversed()) {
            val r = sendLocked("10${hex2(s.code)}")
            if (positive(r, 0x50)) {
                investigationRecorder?.info("session", "sessão ${s.label} (${hex2(s.code)}) aberta")
                return
            }
        }
        investigationRecorder?.info("session", "nenhuma sessão 10 xx aceita; seguindo sem sessão")
    }

    override fun disconnect() {
        stopLiveDataStream()
        connected = false
        cachedFirmwareInfo = null
        runCatching { connection.disconnect() }
        onConnectionStateChanged(false)
        investigationRecorder?.closeSession(summary = mapOf("transport" to "sirius32_ddt"))
    }

    override fun isConnected(): Boolean = connected && connection.isConnected()
    override fun isStreaming(): Boolean = streaming

    // ---- Live data ---------------------------------------------------------------

    override fun startLiveDataStream(intervalMs: Long) {
        if (streaming) return
        streaming = true
        streamJob = scope.launch {
            var failures = 0
            while (isActive && streaming && isConnected()) {
                val ok = runCatching { pollLiveOnce() }.onFailure {
                    Logger.d(TAG, "poll falhou: ${it.message}")
                    if (++failures % 5 == FAILURES_BEFORE_ERROR) onError(it.message ?: "Sirius 32: falha ao ler dados ao vivo")
                }.isSuccess
                if (ok) failures = 0
                delay(intervalMs.coerceAtLeast(CYCLE_MIN_MS))
            }
        }
    }

    override fun stopLiveDataStream() {
        streaming = false
        streamJob?.cancel()
        streamJob = null
    }

    override suspend fun pauseLiveDataStream(timeoutMs: Long) {
        stopLiveDataStream()
        ioMutex.withLock { runCatching { connection.clearInputBuffer() } }
    }

    private suspend fun pollLiveOnce() {
        if (isMarelli) {
            val a0 = ioMutex.withLock { Sirius32Ddt.trameBytes(0xA0, sendLocked("21A0")) }
            val sample = a0?.let(Marelli5nrDdt::liveData) ?: throw IllegalStateException("5NR: sem resposta 61 A0")
            lastSample = sample
            onDataReceived(sample)
            return
        }
        val (a2, a4) = ioMutex.withLock {
            val first = Sirius32Ddt.trameBytes(0xA2, sendLocked("21A2"))
                ?: throw IllegalStateException("Sirius 32: sem resposta 61 A2")
            first to Sirius32Ddt.trameBytes(0xA4, sendLocked("21A4"))
        }
        val f2 = Sirius32Ddt.frames.getValue(0xA2)
        val f4 = Sirius32Ddt.frames.getValue(0xA4)
        fun v(f: DdtFrame, bytes: List<Int>?, name: String): Double? =
            bytes?.let { b -> f.items.firstOrNull { it.name == name }?.value(b) }

        val rpm = v(f2, a2, "Régime moteur copie trame 3")?.roundToInt() ?: 0
        val coolant = v(f2, a2, "Température d eau copie trame 3")?.roundToInt() ?: 0
        val air = v(f2, a2, "Température d air copie trame 3")?.roundToInt() ?: 0
        // Programas fora da EMS3132 (ex.: 00D4, Clio 2005) deixam estes bytes sempre em zero.
        // MAP cru 0 não existe nem com o motor desligado: o canal não é informado neste trame.
        fun rawA2(name: String): Long? = f2.items.firstOrNull { it.name == name }?.raw(a2)
        val mapMissing = (rawA2("Pression collecteur admission copie trame 3") ?: 0L) == 0L
        val tpsMissing = mapMissing && !isSiriusVerified &&
            (rawA2("Position papillon copie trame 3") ?: 0L) == 0L
        val a9Kpa = if (mapMissing && !isSiriusVerified) readMapFromA9(rpm) else null
        val mapKpa = a9Kpa ?: ((v(f2, a2, "Pression collecteur admission copie trame 3") ?: 1000.0) / 10.0)
        val throttleDeg = v(f2, a2, "Position papillon copie trame 3") ?: 0.0
        // HIPÓTESE (docs/renault-sirius32-00D4.md): borboleta no byte 23, 32 = fechada, 0,4°/bit como na EMS3132.
        val guessedTpsDeg = a2.getOrNull(D4_THROTTLE_INDEX)
            ?.takeIf { tpsMissing && programCode == PROGRAM_CLIO_00D4 }
            ?.let { (it - D4_THROTTLE_CLOSED_RAW).coerceAtLeast(0) * 0.4 }
        val battery = v(f2, a2, "Tension batterie copie trame 3") ?: 0.0
        // 0xFF = fim de escala do conversor (visto com o motor desligado), não é tensão da sonda.
        fun probeVolts(name: String): Double? =
            v(f2, a2, name)?.takeIf { rawA2(name) != O2_SATURATED_RAW }?.div(1000.0)
        val o2Up = probeVolts("Tension de la sonde à oxygène amont copie trame 3")
        val o2Down = probeVolts("Tension de la sonde à oxygène aval copie trame 3")
        val advance = v(f4, a4, "Avance à l allumage copie trame 5")?.roundToInt() ?: 0
        val injMs = v(f4, a4, "Temps d injection copie trame 5")

        val sample = EcuLiveData(
            secl = 0,
            rpm = rpm.coerceIn(0, 12000),
            coolantTemp = coolant,
            intakeTemp = air,
            mapPressure = mapKpa.roundToInt().coerceIn(0, 255),
            // Ângulo do potenciômetro (0,4°/bit) -> % assumindo curso útil de ~84°.
            tps = ((guessedTpsDeg ?: throttleDeg) * 100.0 / 84.0).roundToInt().coerceIn(0, 100),
            batteryVoltage = battery,
            advance = advance,
            // Sonda comum (narrowband) só indica rica/pobre: não há lambda para mostrar.
            o2 = 0,
            engineStatus = if (rpm > 0) 0x01 else 0x00,
            sparkStatus = if (rpm > 0) 0x01 else 0x00,
            candidateInjectionDurationMs = injMs,
            o2UpstreamVolts = o2Up,
            o2DownstreamVolts = o2Down,
            unavailableChannels = buildSet {
                add("o2")
                if (mapMissing && a9Kpa == null) add("map")
                if (tpsMissing && guessedTpsDeg == null) add("tps")
            },
        )
        lastSample = sample
        onDataReceived(sample)
    }

    /**
     * MAP pela `21 A9` (somente leitura) quando o `61 A2` não o informa. A posição do byte vem do
     * perfil EMS3132 e é HIPÓTESE nas outras centrais: [MapPlausibility] descarta o que não for pressão. As respostas
     * cruas ficam no log de investigação e servem para mapear a central.
     */
    private suspend fun readMapFromA9(rpm: Int): Double? {
        if (a9Misses < A9_MAX_MISSES && a9Cycle++ % A9_EVERY_CYCLES == 0) {
            val item = Sirius32Ddt.frames.getValue(0xA9).items.first { it.name == "Pression collecteur absolue mesurée" }
            val bytes = ioMutex.withLock { Sirius32Ddt.trameBytes(0xA9, sendLocked("21A9")) }
            val raw = bytes?.let(item::raw)
            if (raw == null || raw == 0L) a9Misses++ else {
                a9Misses = 0
                a9Map.offer(rpm, item.value(bytes)!! / 10.0)
            }
        }
        return a9Map.kpa.takeIf { a9Misses < A9_MAX_MISSES }
    }

    // ---- Diagnóstico ----------------------------------------------------------------

    override suspend fun readIdentification(): Map<String, String> = ioMutex.withLock {
        val bytes = Sirius32Ddt.trameBytes(0x80, sendLocked("2180"))
            ?: throw IllegalStateException("Sirius 32: sem resposta à identificação (21 80)")
        Sirius32Ddt.identification(bytes)
    }

    /** Os trames e comandos `11`/`30`/`31` abaixo são da EMS3132: noutra central fariam outra coisa. */
    private fun requireSirius() = check(isSiriusVerified) {
        "Esta central (programa ${programCode ?: "-"}) não é a Sirius 32 EMS3132; a função foi bloqueada por segurança."
    }

    override suspend fun readFaults(): List<Sirius32Fault> {
        check(!isMarelli) { "Esta central é uma Magneti Marelli 5NR. Use a tela Códigos de falha." }
        return readBitFaults()
    }

    /** Falhas da `17 FF 00`; null = usar o layout de bits da Sirius 32. */
    private suspend fun readEcuDtcList(): List<DtcCode>? {
        if (isSiriusVerified) return null
        val response = ioMutex.withLock { sendLocked("17FF00") }
        supportInfo = supportInfo + ("dtc_list" to response.replace(Regex("[\\s>]+"), " ").trim().take(120))
        val list = compactLines(response).firstNotNullOfOrNull { Marelli5nrDdt.parseDtcList(it, withNames = isMarelli) }
        dtcListFromEcu = list != null
        check(list != null || !isMarelli) { "5NR: a central não respondeu à leitura de falhas (17 FF 00)" }
        return list
    }

    private suspend fun readDtcs(status: DtcStatus): List<DtcCode> {
        val shown = if (status == DtcStatus.ACTIVE) DtcStatus.PRESENT else DtcStatus.STORED
        return readEcuDtcList()?.filter { it.status == shown } ?: Sirius32Ddt.faultsToDtcCodes(readBitFaults(), status)
    }

    private suspend fun readBitFaults(): List<Sirius32Fault> = ioMutex.withLock {
        val frames = HashMap<Int, List<Int>>()
        for (id in Sirius32Ddt.FAULT_FRAME_IDS) {
            val r = sendLocked("21${hex2(id)}")
            Sirius32Ddt.trameBytes(id, r)?.let { frames[id] = it }
        }
        supportInfo = supportInfo + frames.map { (id, b) -> "f${hex2(id)}" to b.joinToString("") { hex2(it) } }
        if (frames.isEmpty()) {
            throw IllegalStateException("Sirius 32: nenhum trame de falhas respondeu (21 A0/A1/AC/AD/AF)")
        }
        Sirius32Ddt.evaluateFaults(frames)
    }

    override suspend fun readFrame(id: Int): Map<String, String> = ioMutex.withLock {
        check(!isMarelli) { "Os trames desta tela são da Sirius 32; esta central é uma Magneti Marelli 5NR." }
        val frame = Sirius32Ddt.frames[id] ?: throw IllegalArgumentException("Trame desconhecido: ${hex2(id)}")
        val bytes = Sirius32Ddt.trameBytes(id, sendLocked("21${hex2(id)}"))
            ?: throw IllegalStateException("Sirius 32: sem resposta ao trame 21 ${hex2(id)}")
        Sirius32Ddt.decodeFrame(frame, bytes)
    }

    override suspend fun clearFaults(): Boolean =
        clearDtcCodesDetailed().let { it == DtcClearResult.CLEARED || it == DtcClearResult.PARTIAL }

    override suspend fun clearDtcCodesDetailed(): DtcClearResult = ioMutex.withLock {
        // EOBD e fora do EOBD são memórias separadas no perfil (tipo 0x00 / 0xFF).
        val commands = if (isMarelli) listOf("14FF00") else listOf("140000", "14FF00")
        if (!isSiriusVerified) openSessionLocked()
        val responses = commands.associateWith { command ->
            val first = sendLocked(command)
            if (isClearAcknowledged(first) || !isNegative(first)) first else {
                // A sessão pode ter expirado sem leituras em andamento: reabre e tenta mais uma vez.
                openSessionLocked()
                sendLocked(command)
            }
        }.toMutableMap()
        if (isMarelli && initMode == "slow" && responses.values.none(::isClearAcknowledged)) {
            // O perfil da 5NR usa fast init: encerra a comunicação, reinicia assim e tenta de novo.
            sendLocked("82")
            initElmLocked("fast")
            if (Sirius32Ddt.trameBytes(0x80, sendLocked("2180", BUS_INIT_TIMEOUT_MS)) != null) {
                initMode = "fast"
                openSessionLocked()
                responses["14FF00"] = sendLocked("14FF00")
            } else {
                initElmLocked("slow")
                sendLocked("2180", BUS_INIT_TIMEOUT_MS)
                openSessionLocked()
            }
        }
        supportInfo = supportInfo + responses.map { (c, r) -> "clear_$c" to r.replace(Regex("[\\s>]+"), " ").trim().take(60) }
        val confirmed = responses.filterValues(::isClearAcknowledged).keys
        val required = Sirius32Ddt.requiredClearCommands(programCode)
        when {
            confirmed.isEmpty() ->
                if (responses.values.any(::isNegative)) DtcClearResult.REFUSED else DtcClearResult.NO_RESPONSE
            required == null || confirmed.containsAll(required) -> DtcClearResult.CLEARED
            else -> DtcClearResult.PARTIAL
        }
    }

    private fun compactLines(response: String): List<String> =
        response.uppercase().replace(">", "").split('\r', '\n').map { line -> line.filterNot { it.isWhitespace() } }

    /** Aceita um `7F 14 78` (resposta pendente) antes do `54`. */
    private fun isClearAcknowledged(response: String): Boolean = compactLines(response).any { it.startsWith("54") }
    private fun isNegative(response: String): Boolean = compactLines(response).any { it.startsWith("7F14") }

    override suspend fun resetAdaptive(reset: Sirius32Actions.AdaptiveReset): Boolean = ioMutex.withLock {
        requireSirius()
        positive(sendLocked(Sirius32Actions.adaptiveResetRequest(reset)), 0x51)
    }

    override suspend fun runSpecialFunction(function: Sirius32Actions.SpecialFunction): Boolean = ioMutex.withLock {
        requireSirius()
        positive(sendLocked(Sirius32Actions.specialFunctionRequest(function)), 0x71)
    }

    override suspend fun stopSpecialFunctions(): Boolean = ioMutex.withLock {
        positive(sendLocked(Sirius32Actions.stopFunctionsRequest()), 0x72)
    }

    override suspend fun startActuator(actuator: Sirius32Actions.Actuator, cycles: Int): Boolean = ioMutex.withLock {
        requireSirius()
        positive(sendLocked(Sirius32Actions.outputStartRequest(actuator, cycles)), 0x70)
    }

    override suspend fun stopActuator(actuator: Sirius32Actions.Actuator): Boolean = ioMutex.withLock {
        positive(sendLocked(Sirius32Actions.outputStopRequest(actuator)), 0x70)
    }

    // Obd2DiagnosticsCapable (tela de códigos existente)
    override fun isDiagnosticsAvailable(): Boolean = isConnected()
    override suspend fun readDtcCodes(): List<DtcCode> = readDtcs(DtcStatus.ACTIVE)
    override suspend fun readPendingDtcCodes(): List<DtcCode> = readDtcs(DtcStatus.PENDING)
    override suspend fun clearDtcCodes(): Boolean = clearFaults()
    override fun isDtcProfileUnverified(): Boolean = !isSiriusVerified && !dtcListFromEcu && !isMarelli
    override fun dtcSupportInfo(): Map<String, String> = supportInfo

    // ---- Teste de compatibilidade (somente leitura) ------------------------------------

    override suspend fun runCompatibilityProbe(): String = ioMutex.withLock {
        val report = StringBuilder()
        fun line(label: String, response: String) {
            report.append(label.padEnd(10)).append(" -> ").append(response.replace('\r', ' ').replace('\n', ' ').trim()).append('\n')
        }
        report.append("=== Teste de compatibilidade Sirius 32 (somente leitura) ===\n")
        for (cmd in listOf("ATI", "ATDP", "ATDPN", "ATRV", "10A0", "2180", "17FF00")) line(cmd, sendLocked(cmd))
        val ids = Sirius32Ddt.frames.keys.filter { it != 0x80 }.sorted()
        for (id in ids) {
            val cmd = "21${hex2(id)}"
            val r = sendLocked(cmd)
            line(cmd, r)
        }
        for (cmd in listOf("0100", "0105", "010C", "0111")) line(cmd, sendLocked(cmd))
        report.append("=== fim ===\n")
        val text = report.toString()
        investigationRecorder?.info("compat_probe", text.take(4000))
        text
    }

    override suspend fun getFirmwareInfo(): String = cachedFirmwareInfo?.signature ?: "Siemens Sirius 32 (EMS3132) KWP2000/DDT"
    override fun getFirmwareInfoCached(): FirmwareInfo? = cachedFirmwareInfo
    override fun getEcuFamily(): EcuFamily = cachedFirmwareInfo?.family ?: EcuFamily.UNKNOWN
    override fun getEcuCapabilities(): EcuCapabilities? = cachedFirmwareInfo?.capabilities
    override fun getTableDefinitions(): TableDefinitions? = null

    // ---- E/S -----------------------------------------------------------------------------

    /** Resposta positiva = contém `<sid> ` (ex.: 0x54). Respostas `7F xx yy` nunca contam. */
    private fun positive(response: String, sid: Int): Boolean {
        val bytes = Sirius32Ddt.parseBytes(response)
        return bytes.firstOrNull() == sid
    }

    private suspend fun sendLocked(command: String, timeoutMs: Long = COMMAND_TIMEOUT_MS): String {
        val startedAt = MonotonicClock.nowMillis()
        return runCatching {
            connection.clearInputBuffer()
            connection.send("$command\r".encodeToByteArray())
            val deadline = startedAt + timeoutMs
            val builder = StringBuilder()
            while (MonotonicClock.nowMillis() < deadline) {
                val remaining = (deadline - MonotonicClock.nowMillis()).coerceAtLeast(1L)
                val chunk = runCatching { connection.readAvailable(maxBytes = 0, timeoutMs = remaining.toInt()) }.getOrNull()
                if (chunk == null || chunk.isEmpty()) break
                builder.append(chunk.decodeToString())
                if (builder.contains(">")) break
            }
            builder.toString().replace('\u0000', ' ').trim()
        }.onSuccess { response ->
            investigationRecorder?.recordCommand(
                transport = "sirius32_ddt", command = command, response = response,
                timeoutMs = timeoutMs, elapsedMs = MonotonicClock.nowMillis() - startedAt,
            )
        }.onFailure { e ->
            Logger.d(TAG, "comando falhou cmd=$command err=${e.message}")
            investigationRecorder?.info("command_failure", "cmd=$command reason=${e.message ?: e::class.simpleName}")
        }.getOrThrow()
    }
}
