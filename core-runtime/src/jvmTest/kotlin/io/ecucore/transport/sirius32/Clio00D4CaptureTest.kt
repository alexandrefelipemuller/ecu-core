package io.ecucore.transport.sirius32

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Confere na captura real o que `docs/renault-sirius32-00D4.md` afirma sobre a central. */
class Clio00D4CaptureTest {
    private val rows = assertNotNull(javaClass.getResource("/captures/clio_2005_sirius32_00D4.csv"))
        .readText().trim().lines().drop(1).map { it.split(",") }

    private fun frames(command: String) = rows.filter { it[1] == command }.map { Sirius32Ddt.parseBytes(it[2]) }
    private fun rpm(a2: List<Int>) = (a2[9] shl 8) or a2[10]

    @Test
    fun documentedLayoutMatchesTheCapture() {
        assertTrue(frames("2180").all { Sirius32Ddt.programCode(it) == "00D4" })
        val a2 = frames("21A2")
        assertTrue(a2.size > 200, "quadros A2: ${a2.size}")
        assertTrue(a2.all { it[11] == 0 && it[12] == 0 }, "MAP/borboleta do perfil EMS3132 vêm zerados")
        assertEquals(32, a2.filter { rpm(it) == 0 }.maxOf { it[22] })
        assertEquals(85, a2.maxOf { it[22] })
        // malha aberta/motor desligado: correção de mistura neutra
        assertTrue(frames("21A4").filter { it[12] == 0 && it[13] == 0 }.all { it[14] == 128 })
    }
}
