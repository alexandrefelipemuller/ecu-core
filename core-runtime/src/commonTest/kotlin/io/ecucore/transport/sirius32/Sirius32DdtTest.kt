package io.ecucore.transport.sirius32

import io.ecucore.EcuLiveData
import io.ecucore.transport.DtcClearResult
import io.ecucore.transport.DtcStatus
import io.ecucore.transport.ScriptedElmConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Sirius32DdtTest {
    private fun hex(vararg b: Int) = b.joinToString(" ") { hex2(it) } + " \r\r>"

    @Test
    fun dataTablesLoad() {
        assertEquals(19, Sirius32Ddt.frames.size)
        assertEquals(45, Sirius32Ddt.faults.size)
        val live = Sirius32Ddt.frames.getValue(0xA2)
        for (name in listOf(
            "Régime moteur copie trame 3", "Température d eau copie trame 3", "Température d air copie trame 3",
            "Pression collecteur admission copie trame 3", "Position papillon copie trame 3",
            "Tension batterie copie trame 3", "Tension de la sonde à oxygène amont copie trame 3",
        )) assertNotNull(live.items.firstOrNull { it.name == name }, name)
        assertNotNull(Sirius32Ddt.frames.getValue(0xA4).items.firstOrNull { it.name == "Avance à l allumage copie trame 5" })
    }

    @Test
    fun decodesScaledAndBitItems() {
        val f = Sirius32Ddt.frames.getValue(0xA2)
        // 61 A2 + 30 bytes: RPM (byte 10, 16 bits) = 0x0320 = 800; água (byte 16) = 0x80 -> 40 °C
        val bytes = MutableList(32) { 0 }
        bytes[0] = 0x61; bytes[1] = 0xA2
        bytes[9] = 0x03; bytes[10] = 0x20
        bytes[15] = 0x80
        bytes[17] = 0x80 // byte 18 = bateria: 128*0.032+8 = 12,096 V
        assertEquals(800.0, f.items.first { it.name == "Régime moteur copie trame 3" }.value(bytes))
        assertEquals(40.0, f.items.first { it.name == "Température d eau copie trame 3" }.value(bytes))
        assertEquals(12.096, f.items.first { it.name == "Tension batterie copie trame 3" }.value(bytes)!!, 0.001)
    }

    @Test
    fun shortFrameYieldsNull() {
        val item = Sirius32Ddt.frames.getValue(0xA2).items.first { it.name == "Régime moteur copie trame 3" }
        assertEquals(null, item.raw(listOf(0x61, 0xA2, 0x00)))
    }

    @Test
    fun evaluatesFaultsFromStatusBits() {
        val a0 = Sirius32Ddt.frames.getValue(0xA0)
        val bytes = MutableList(40) { 0 }
        bytes[0] = 0x61; bytes[1] = 0xA0
        // liga todos os bits "présente"/"mémorisée" do sensor de pressão do coletor
        val fault = Sirius32Ddt.faults.first { it.frenchName == "Capteur pression collecteur" }
        for ((name, _) in fault.conditions) {
            val item = a0.items.firstOrNull { it.name == name } ?: continue
            if (!name.lowercase().let { "présente" in it || "mémorisée" in it }) continue
            val start = (item.firstByte - 1) * 8 + item.bitOffset
            bytes[start / 8] = bytes[start / 8] or (0x80 shr (start % 8))
        }
        val faults = Sirius32Ddt.evaluateFaults(mapOf(0xA0 to bytes))
        val map = faults.firstOrNull { it.name.contains("MAP") }
        assertNotNull(map, "falha do MAP deveria ser detectada: $faults")
        assertTrue(map.present || map.stored)
        // nenhum outro sensor deve aparecer
        assertTrue(faults.all { it.name.contains("MAP") || it.present || it.stored })
    }

    @Test
    fun noBitsMeansNoFaults() {
        val bytes = MutableList(40) { 0 }.also { it[0] = 0x61; it[1] = 0xA0 }
        assertTrue(Sirius32Ddt.evaluateFaults(mapOf(0xA0 to bytes)).isEmpty())
    }

    @Test
    fun actionRequestsMatchProfile() {
        assertEquals("11FF", Sirius32Actions.adaptiveResetRequest(Sirius32Actions.AdaptiveReset.ALL))
        assertEquals("31A0A3", Sirius32Actions.specialFunctionRequest(Sirius32Actions.SpecialFunction.CLEAR_SAVED_MEMORY))
        assertEquals("30A0000A", Sirius32Actions.outputStartRequest(Sirius32Actions.Actuator.FAN_HIGH, 10))
        assertEquals("30A01100", Sirius32Actions.outputStopRequest(Sirius32Actions.Actuator.FAN_HIGH))
    }

    private fun ddtEcu(): (String) -> String? = { cmd ->
        when (cmd) {
            "2180" -> hex(0x61, 0x80, 1, 2, 3, 4, 5, 6, 7, 0x19, 0x30, 0x30, 0x31, 0, 0, 0, 0, 0xE0, 0xA3, 0x00, 0, 0, 0, 0, 0)
            "10A0" -> hex(0x50, 0xA0)
            "140000", "14FF00" -> hex(0x54, 0x00, 0x00)
            "11FF" -> hex(0x51, 0xFF)
            "30A0000A" -> hex(0x70, 0xA0, 0x01)
            "30A01100" -> hex(0x70, 0xA0, 0x02)
            "21A0", "21A1", "21AC", "21AD", "21AF" -> hex(0x61, cmd.substring(2).toInt(16), *IntArray(30))
            else -> if (cmd.startsWith("AT")) "OK\r\r>" else "NO DATA\r\r>"
        }
    }

    @Test
    fun connectsReadsFaultsAndRunsActions() = runTest {
        val conn = ScriptedElmConnection(ddtEcu())
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        assertTrue(t.isConnected())
        assertTrue(conn.commands.contains("ATSH817AF1"))
        assertTrue(conn.commands.indexOf("2180") > conn.commands.indexOf("ATSI"))

        assertEquals("A300", t.readIdentification()["Versão do software"])
        assertTrue(t.readFaults().isEmpty())
        assertTrue(t.readDtcCodes().isEmpty())
        assertTrue(t.clearFaults())
        assertTrue(t.resetAdaptive(Sirius32Actions.AdaptiveReset.ALL))
        assertTrue(t.startActuator(Sirius32Actions.Actuator.FAN_HIGH, 10))
        assertTrue(t.stopActuator(Sirius32Actions.Actuator.FAN_HIGH))
    }

    @Test
    fun connectFailsWhenEcuDoesNotAnswerIdentification() = runTest {
        val conn = ScriptedElmConnection { if (it.startsWith("AT")) "OK\r\r>" else "NO DATA\r\r>" }
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        assertTrue(runCatching { t.connect() }.isFailure)
        assertFalse(t.isConnected())
    }

    @Test
    fun negativeResponseIsNotSuccess() = runTest {
        val base = ddtEcu()
        val conn = ScriptedElmConnection { if (it == "11FF") hex(0x7F, 0x11, 0x22) else base(it) }
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        assertFalse(t.resetAdaptive(Sirius32Actions.AdaptiveReset.ALL))
    }

    @Test
    fun probeIsReadOnly() = runTest {
        val conn = ScriptedElmConnection(ddtEcu())
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        conn.commands.clear()
        val report = t.runCompatibilityProbe()
        assertTrue(report.contains("2180"))
        // nada de reset (11), apagar falhas (14), atuadores (30-32) no teste
        assertTrue(conn.commands.none { it.startsWith("11") || it.startsWith("14") || it.startsWith("3") && !it.startsWith("3E") })
    }

    private fun ident(program: Int) = IntArray(26).also {
        it[0] = 0x61; it[1] = 0x80; it[7] = 0x19; it[17] = program; it[18] = 0xA3
    }

    private suspend fun clearWith(program: Int, replies: Map<String, String>): Pair<Sirius32DdtTransport, DtcClearResult> {
        val base = ddtEcu()
        val conn = ScriptedElmConnection { if (it == "2180") hex(*ident(program)) else replies[it] ?: base(it) }
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        return t to t.clearDtcCodesDetailed()
    }

    @Test
    fun clearResultReflectsWhatTheEcuConfirmed() = runTest {
        val no = hex(0x7F, 0x14, 0x22)
        assertEquals(DtcClearResult.CLEARED, clearWith(0xE0, emptyMap()).second)
        assertEquals(DtcClearResult.PARTIAL, clearWith(0xE0, mapOf("14FF00" to no)).second)
        assertEquals(DtcClearResult.REFUSED, clearWith(0xE0, mapOf("140000" to no, "14FF00" to no)).second)
        assertEquals(DtcClearResult.NO_RESPONSE, clearWith(0xE0, mapOf("140000" to "", "14FF00" to "")).second)
        // EMS3134 só define 14 FF 00: a recusa do outro comando não é limpeza parcial.
        assertEquals(DtcClearResult.CLEARED, clearWith(0xEA, mapOf("140000" to no)).second)
        assertEquals(DtcClearResult.CLEARED, clearWith(0xE0, mapOf("140000" to "7F 14 78\r54 00 00\r\r>")).second)
    }

    @Test
    fun refusedClearReopensSessionOnce() = runTest {
        var tries = 0
        val base = ddtEcu()
        val conn = ScriptedElmConnection {
            when (it) {
                "2180" -> hex(*ident(0xE0))
                "140000" -> if (tries++ == 0) hex(0x7F, 0x14, 0x80) else hex(0x54, 0, 0)
                else -> base(it)
            }
        }
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        assertEquals(DtcClearResult.CLEARED, t.clearDtcCodesDetailed())
        assertEquals(2, conn.commands.count { it == "10A0" })
    }

    @Test
    fun warnsOnlyWhenFaultLayoutIsNotEms3132() = runTest {
        assertFalse(clearWith(0xE0, emptyMap()).first.isDtcProfileUnverified())
        val (t, _) = clearWith(0xEA, emptyMap())
        assertTrue(t.isDtcProfileUnverified())
        assertEquals("00EA", t.dtcSupportInfo()["program"])
        assertEquals("A300", t.dtcSupportInfo()["version"])
    }

    @Test
    fun presentAndStoredFaultsAreDistinguished() {
        fun fault(present: Boolean) = Sirius32Fault(1, "TPS", present, stored = true, milOn = false, symptoms = emptyList())
        val faults = listOf(fault(true), fault(false))
        assertEquals(listOf(DtcStatus.PRESENT), Sirius32Ddt.faultsToDtcCodes(faults, DtcStatus.ACTIVE).map { it.status })
        assertEquals(listOf(DtcStatus.STORED), Sirius32Ddt.faultsToDtcCodes(faults, DtcStatus.PENDING).map { it.status })
    }

    /** 5NR (programa 0024) como no Clio de campo: recusa a limpeza fora da sessão 10 C0 ou com init lento. */
    private fun marelli(needsFastInit: Boolean, frames: Map<String, String> = emptyMap()): ScriptedElmConnection {
        var session = ""
        var fast = false
        var cleared = false
        return ScriptedElmConnection { cmd ->
            frames[cmd] ?: when (cmd) {
                "ATSI" -> { fast = false; "OK\r\r>" }
                "ATFI" -> { fast = true; "OK\r\r>" }
                "2180" -> hex(*ident(0x24))
                "10A0", "10C0" -> { session = cmd; hex(0x50, cmd.substring(2).toInt(16)) }
                "17FF00" -> if (cleared) hex(0x57, 0) else hex(0x57, 2, 0x10, 0x7E, 0x65, 0x10, 0x6C, 0x41)
                "14FF00" -> if (session == "10C0" && (fast || !needsFastInit)) {
                    cleared = true
                    hex(0x54, 0xFF, 0)
                } else hex(0x7F, 0x14, 0x22)
                else -> if (cmd.startsWith("AT")) "OK\r\r>" else "NO DATA\r\r>"
            }
        }
    }

    @Test
    fun marelli5nrReadsEcuDtcListAndClearsIt() = runTest {
        for (needsFast in listOf(false, true)) {
            val conn = marelli(needsFast)
            val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
            t.connect()
            val present = t.readDtcCodes().single()
            assertEquals("P107E", present.code)
            assertEquals("Aprendizado da borboleta (TBI) (no batente máximo)", present.description)
            assertEquals(DtcStatus.PRESENT, present.status)
            assertEquals("P106C" to DtcStatus.STORED, t.readPendingDtcCodes().single().let { it.code to it.status })
            assertFalse(t.isDtcProfileUnverified())
            assertEquals(DtcClearResult.CLEARED, t.clearDtcCodesDetailed())
            assertTrue(t.readDtcCodes().isEmpty() && t.readPendingDtcCodes().isEmpty())
            assertFalse("140000" in conn.commands)
            assertEquals(needsFast, "ATFI" in conn.commands)
        }
    }

    @Test
    fun marelli5nrBlocksSiriusActuatorsAndFailsLoudlyWithoutDtcAnswer() = runTest {
        val conn = marelli(false, mapOf("17FF00" to "NO DATA\r\r>"))
        val t = Sirius32DdtTransport(conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        t.connect()
        assertTrue(runCatching { t.readDtcCodes() }.isFailure)
        assertTrue(runCatching { t.startActuator(Sirius32Actions.Actuator.FAN_HIGH, 1) }.isFailure)
        assertTrue(runCatching { t.resetAdaptive(Sirius32Actions.AdaptiveReset.ALL) }.isFailure)
        assertTrue(conn.commands.none { it.startsWith("30") || it.startsWith("11") || it.startsWith("31") })
    }

    @Test
    fun parsesRealDtcListFrom5nrFamilyCapture() {
        val list = assertNotNull(Marelli5nrDdt.parseDtcList("57060638FE0120610120630220610220620120E3", withNames = false))
        assertEquals(listOf("P0638", "P0120", "P0120", "P0220", "P0220", "P0120"), list.map { it.code })
        assertTrue(list.all { it.status == DtcStatus.PRESENT })
        assertEquals(null, Marelli5nrDdt.parseDtcList("57060638FE", withNames = false))
    }

    /** Quadros reais do Clio 2005 (programa 00D4): MAP e borboleta vêm sempre zerados no 61 A2. */
    @Test
    fun program00D4LiveDataUsesOnlyWhatTheFrameCarries() = runTest {
        suspend fun sampleOf(a2: String, a9: String = "NO DATA"): EcuLiveData {
            val base = ddtEcu()
            val conn = ScriptedElmConnection {
                when (it) {
                    "2180" -> "6180820053915204303031820040024600D450000203E2FF0000\r\r>"
                    "21A2" -> "$a2\r\r>"
                    "21A9" -> "$a9\r\r>"
                    "21A4" -> "61A4C00800D688000000000002F88B03AD3C9600000000000000\r\r>"
                    else -> base(it)
                }
            }
            val got = CompletableDeferred<EcuLiveData>()
            val t = Sirius32DdtTransport(conn, onDataReceived = { got.complete(it) }, onConnectionStateChanged = {}, onError = {})
            return withContext(Dispatchers.Default) {
                t.connect()
                t.startLiveDataStream(50)
                withTimeout(20_000) { got.await() }.also { t.stopLiveDataStream() }
            }
        }
        // motor desligado: a sonda em fim de escala (0xFF) não é tensão medida
        val keyOn = sampleOf("61A2F0081608D8000000000000FF32BE9E8A8002F0242020")
        assertEquals(0, keyOn.rpm)
        assertEquals(null, keyOn.o2UpstreamVolts)
        assertEquals(0.488, keyOn.o2DownstreamVolts!!, 0.001)
        val live = sampleOf("61A2F008D688D8000002F000000B2FD09EA58B02F0322222")
        assertEquals(752, live.rpm)
        assertEquals(90, live.coolantTemp)
        assertEquals(0.107, live.o2UpstreamVolts!!, 0.001)
        assertEquals(setOf("o2", "map"), live.unavailableChannels)
        // borboleta estimada (byte 23): fechada = 0, acelerada registrada (0x55) = 25%
        assertEquals(0, keyOn.tps)
        assertEquals(1, live.tps)
        assertEquals(25, sampleOf("61A280089688D80000032F0000492FD09EAA8902F0295554").tps)
        // MAP estimado pela 21 A9 (byte 6 = 0x42 -> 34,7 kPa)
        val withA9 = sampleOf("61A2F008D688D8000002F000000B2FD09EA58B02F0322222", "61A9000000420000000000000000000000000000000000")
        assertEquals(35, withA9.mapPressure)
        assertEquals(setOf("o2"), withA9.unavailableChannels)
        // com o byte de MAP preenchido, o MAP do próprio quadro é usado
        assertEquals(setOf("o2"), sampleOf("61A2F008D688D8000002F040000B2FD09EA58B02F0322222").unavailableChannels)
    }

    @Test
    fun guessedMapIsDroppedWhenItContradictsEngineOff() {
        val map = MapPlausibility()
        map.offer(rpm = 750, kpa = 35.0)
        assertEquals(35.0, map.kpa)
        map.offer(rpm = 750, kpa = 10.3) // impossível
        assertEquals(null, map.kpa)
        map.offer(rpm = 0, kpa = 98.0)
        assertEquals(98.0, map.kpa)
        map.offer(rpm = 0, kpa = 35.0) // motor desligado sem pressão atmosférica: não é o MAP
        map.offer(rpm = 750, kpa = 35.0)
        assertEquals(null, map.kpa)
        map.reset()
        map.offer(rpm = 750, kpa = 35.0)
        assertEquals(35.0, map.kpa)
    }

    @Test
    fun decodesMarelli5nrLiveData() {
        val a0 = MutableList(26) { 0 }.also {
            it[0] = 0x61; it[1] = 0xA0; it[7] = 0x0D; it[8] = 0x48; it[9] = 138; it[11] = 130; it[12] = 65; it[16] = 64
        }
        val live = assertNotNull(Marelli5nrDdt.liveData(a0))
        assertEquals(listOf(850, 90, 25, 100), listOf(live.rpm, live.coolantTemp, live.intakeTemp, live.mapPressure))
    }
}
