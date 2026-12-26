package io.ecucore.transport

import io.ecucore.connection.IEcuConnection
import io.ecucore.transport.sirius32.Sirius32DdtTransport
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Caso de campo (dez/2026): Clio K4M "conectado" sem dados, sem descoberta e sem limpar DTC. */
class Obd2RenaultFieldTest {
    private class Hooks : Obd2FailureExplorationHooks {
        var asked = 0
        var result: Obd2ExplorationResult? = null
        override suspend fun askConsent(failureSummary: String): Boolean { asked++; return true }
        override fun onResult(result: Obd2ExplorationResult) { this.result = result }
    }

    private fun transport(conn: IEcuConnection, make: String?, hooks: Obd2FailureExplorationHooks? = null) = Obd2Transport(
        connection = conn, onDataReceived = {}, onConnectionStateChanged = {}, onError = {},
        enableFeatureOptimization = false, vehicleMakeHint = { make }, failureExplorationHooks = hooks,
    )

    private fun silentEcu(reply: String): (String) -> String? =
        { cmd -> if (cmd.startsWith("AT")) "OK\r\r>" else reply }

    @Test
    fun silentEcuFailsToConnectAndOffersExploration() = runTest {
        for (reply in listOf("UNABLE TO CONNECT\r\r>", "?\r\r>", "")) {
            val hooks = Hooks()
            val t = transport(ScriptedElmConnection(silentEcu(reply)), "Renault", hooks)
            assertFailsWith<Obd2PreflightFailedException>("reply=$reply") { t.connect() }
            assertFalse(t.isConnected())
            assertEquals(1, hooks.asked, "reply=$reply")
            assertTrue(hooks.result!!.entries.keys.containsAll(listOf("rn_slow_id", "rn_fast_id", "rn_can_id", "sp6")))
        }
    }

    @Test
    fun failureExplorationIsReadOnlyAndRenaultProbesAreBrandOnly() = runTest {
        val renault = ScriptedElmConnection(silentEcu("NO DATA\r\r>"))
        runCatching { transport(renault, "Renault", Hooks()).connect() }
        assertTrue("17FF00" in renault.commands)
        assertTrue(renault.commands.none { it.startsWith("14") || it == "04" || it.startsWith("11") || it.startsWith("3") })

        val ford = ScriptedElmConnection(silentEcu("NO DATA\r\r>"))
        runCatching { transport(ford, "Ford", Hooks()).connect() }
        assertFalse("2180" in ford.commands)
    }

    private fun ems312x(protocol: String = "A6"): (String) -> String? = { cmd ->
        val body = when (cmd) {
            "ATDPN" -> protocol
            "0100" -> "4100BE3E8010"
            "10C0" -> "50C0"
            "1902AF" -> "00B\r0:5902FF012011\r1:09210112" + "04AAAA"
            "14FFFFFF" -> "7F1478\r54"
            "04" -> "7F0422"
            else -> if (cmd.startsWith("AT")) "OK" else "NO DATA"
        }
        "$body\r\r>"
    }

    @Test
    fun ems312xReadsAndClearsOverUdsAndRestoresHeader() = runTest {
        val conn = ScriptedElmConnection(ems312x())
        val t = transport(conn, "Renault")
        t.connect()
        assertEquals(listOf("P0120"), t.readDtcCodes().map { it.code })
        assertEquals(listOf("P2101"), t.readPendingDtcCodes().map { it.code })
        assertTrue(t.clearDtcCodes())
        assertTrue(conn.commands.lastIndexOf("ATSH7DF") > conn.commands.lastIndexOf("14FFFFFF"))
        t.disconnect()
    }

    @Test
    fun udsIsNotSentToOtherBrandsNorOnKline() = runTest {
        for ((make, protocol) in listOf("Ford" to "A6", "Renault" to "A4")) {
            val conn = ScriptedElmConnection(ems312x(protocol))
            val t = transport(conn, make)
            t.connect()
            t.readDtcCodes()
            assertFalse(t.clearDtcCodes())
            assertTrue(conn.commands.none { it == "14FFFFFF" || it == "10C0" })
            t.disconnect()
        }
    }

    @Test
    fun silentDtcReadIsAnErrorButNoDataIsEmpty() = runTest {
        var reply = "NO DATA\r\r>"
        val conn = ScriptedElmConnection { if (it == "03") reply else ems312x("A4")(it) }
        val t = transport(conn, null)
        t.connect()
        assertTrue(t.readDtcCodes().isEmpty())
        reply = "UNABLE TO CONNECT\r\r>"
        assertFailsWith<IllegalStateException> { t.readDtcCodes() }
        t.disconnect()
    }

    @Test
    fun udsNegativeResponsesAreNotSuccess() {
        assertNull(parseUdsDtcResponse("7F1911\r\r>", DtcStatus.ACTIVE))
        assertFalse(isUdsClearAcknowledged("7F1422\r\r>"))
        assertTrue(isUdsClearAcknowledged("54\r\r>"))
    }

    @Test
    fun ddtGivesSlowInitTimeToFinish() = runTest {
        val inner = ScriptedElmConnection { if (it.startsWith("AT")) "OK\r\r>" else "NO DATA\r\r>" }
        val timeouts = mutableMapOf<String, Int>()
        val conn = object : IEcuConnection by inner {
            override fun readAvailable(maxBytes: Int, timeoutMs: Int?): ByteArray {
                timeouts.getOrPut(inner.commands.last()) { timeoutMs ?: 0 }
                return inner.readAvailable(maxBytes, timeoutMs)
            }
        }
        runCatching { Sirius32DdtTransport(conn, {}, {}, {}).connect() }
        assertTrue(timeouts.getValue("ATSI") > 4_000, "ATSI timeout=${timeouts["ATSI"]}")
    }
}
