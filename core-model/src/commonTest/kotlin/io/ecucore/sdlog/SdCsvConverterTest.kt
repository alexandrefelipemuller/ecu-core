package io.ecucore.sdlog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SdCsvConverterTest {
    private val header = "Time,secl,RPM,MAP,,CLT(C)"

    private fun convert(vararg rows: String): List<String> {
        val out = mutableListOf<String>()
        SdCsvConverter.convert(sequenceOf(header, *rows), out::add)
        return out
    }

    @Test
    fun `renames columns drops the unnamed one and converts time`() {
        assertEquals(
            listOf("timestamp_ms,secl,rpm,map_kpa,coolant_c", "100,1,900,35,80", "12005,13,950,36,81"),
            convert("0.100,1,900,35,0,80", "12.005,13,950,36,0,81"),
        )
    }

    @Test
    fun `stops when time goes backwards`() {
        assertEquals(2, convert("5.000,1,900,35,0,80", "1.000,1,800,30,0,70").size)
    }

    @Test
    fun `skips a broken line and stops on a garbage tail`() {
        val out = convert("1.000,1,900,35,0,80", "1.1", "2.000,2,900,35,0,80", "x", "y", "z", "3.000,3,900,35,0,80")
        assertEquals(3, out.size)
    }

    @Test
    fun `rejects other csv files`() {
        assertFailsWith<IllegalArgumentException> { SdCsvConverter.convert(sequenceOf("timestamp_ms,rpm")) {} }
    }
}
