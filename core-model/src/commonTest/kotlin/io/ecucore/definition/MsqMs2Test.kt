package io.ecucore.definition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Regressões do relato MS2/Extra 3.4.4: eixo de RPM com valores absurdos e pages 8-12 vazias no MSQ. */
class MsqMs2Test {

    // Mesma estrutura do megasquirt2.ini: big-endian e pageIdentifier fora de ordem (04,05,0a,08,...).
    private val ini = """
        [MegaTune]
        signature = "MS2Extra comms342h2"

        [Constants]
        endianness = big
        nPages = 3
        pageSize = 64, 64, 64
        pageIdentifier = "${'$'}tsCanId\x04", "${'$'}tsCanId\x05", "${'$'}tsCanId\x0a"
        page = 1
        reqFuel = scalar, U08, 0, "ms", 0.1, 0.0, 0.0, 25.5, 1
        page = 2
        frpm_table1 = array, U16, 0, [4], "RPM", 1.0, 0.0, 0.0, 15000, 0
        page = 3
        advTable1 = array, S16, 0, [2], "deg", 0.1, 0.0, -10.0, 70.0, 1
    """.trimIndent()

    @Test
    fun bigEndianU16RoundTripsWithoutByteSwap() {
        val definition = IniParser.parse("megasquirt2.ini", ini)
        assertTrue(definition.bigEndian)

        // 1000 RPM = 0x03E8 em big-endian: bytes 03 E8 (lido como little-endian daria 59395).
        val page5 = ByteArray(64)
        listOf(1000, 1001, 2500, 6000).forEachIndexed { i, rpm ->
            page5[i * 2] = (rpm shr 8).toByte()
            page5[i * 2 + 1] = (rpm and 0xFF).toByte()
        }
        val decoded = PageFieldCodec.decodeAllPages(definition, mapOf(5 to page5))
        val rpmField = decoded.single().second.single { it.definition.name == "frpm_table1" }
        assertEquals(FieldValue.Table(4, 1, listOf(1000.0, 1001.0, 2500.0, 6000.0)), rpmField.value)

        // Escrita volta aos mesmos bytes (import de MSQ não pode inverter os bytes na ECU).
        val target = ByteArray(64)
        PageFieldCodec.encodeField(rpmField.definition, rpmField.value, target)
        assertEquals(page5.toList(), target.toList())
    }

    @Test
    fun bigEndianSigned16() {
        val definition = IniParser.parse("megasquirt2.ini", ini)
        val page10 = ByteArray(64)
        // -25 (0xFFE7) e 300 (0x012C) com escala 0.1 -> -2.5 e 30.0
        page10[0] = 0xFF.toByte(); page10[1] = 0xE7.toByte()
        page10[2] = 0x01; page10[3] = 0x2C
        val field = PageFieldCodec.decodeAllPages(definition, mapOf(10 to page10))
            .single().second.single { it.definition.name == "advTable1" }
        assertEquals(FieldValue.Table(2, 1, listOf(-2.5, 30.0)), field.value)
    }

    @Test
    fun pagesAreMatchedByEcuIdNotByIniIndex() {
        val definition = IniParser.parse("megasquirt2.ini", ini)
        // IDs reais 4, 5 e 10; antes só 4 e 5 casavam (com o índice errado) e o 10 saía vazio.
        val pages = mapOf(4 to ByteArray(64).also { it[0] = 105 }, 5 to ByteArray(64), 10 to ByteArray(64))
        val decoded = PageFieldCodec.decodeAllPages(definition, pages).toMap()

        assertEquals(listOf("reqFuel"), decoded.getValue(4).map { it.definition.name })
        assertEquals(listOf("frpm_table1"), decoded.getValue(5).map { it.definition.name })
        assertEquals(listOf("advTable1"), decoded.getValue(10).map { it.definition.name })
        assertEquals(FieldValue.Numeric(10.5), decoded.getValue(4).single().value)
    }

    @Test
    fun msqUsesIniPageNumbersAndRoundTripsToEcuIds() {
        val definition = IniParser.parse("megasquirt2.ini", ini)
        val page4 = ByteArray(64).also { it[0] = 105 }
        val page5 = ByteArray(64).also { it[0] = 0x03; it[1] = 0xE8.toByte() }
        val page10 = ByteArray(64).also { it[0] = 0xFF.toByte(); it[1] = 0xE7.toByte() }
        val pages = mapOf(4 to page4, 5 to page5, 10 to page10)

        val xml = MsqCodec.encode(
            definition.signature, "test", PageFieldCodec.decodeAllPagesForMsq(definition, pages),
        )
        // Numeração do TunerStudio: 1..3 (índice do .ini), nunca 4/5/10 (IDs da ECU).
        assertEquals(listOf(1, 2, 3), MsqCodec.decode(xml).pages.map { it.number })
        assertTrue(!xml.contains("59395"))
        assertTrue(xml.contains("1000.0"))

        val target = mapOf(4 to ByteArray(64), 5 to ByteArray(64), 10 to ByteArray(64))
        PageFieldCodec.applyMsqDocument(definition, MsqCodec.decode(xml), target)
        assertEquals(page4.toList(), target.getValue(4).toList())
        assertEquals(page5.toList(), target.getValue(5).toList())
        assertEquals(page10.toList(), target.getValue(10).toList())
    }
}
