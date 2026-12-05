package io.ecucore.firmware

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FirmwareVariantTest {

    /** Assets reais da release "betatest" do Slowduino. */
    private val slowduinoAssets = listOf(
        "firmware.bin",
        "slowduino_202402.ini",
        "slowduino_hc08.s19",
        "slowduino_main_atmega2560_speeduinoV04.hex",
        "slowduino_main_atmega328p.hex",
        "slowduino_tiny_atmega328p.hex",
    )

    @Test
    fun `slowduino escolhe o hex do 2560 e nunca o do 328p`() {
        val v = FirmwareVariants.SLOWDUINO
        assertEquals("slowduino_main_atmega2560_speeduinoV04.hex", v.firmwareAssetFor(FirmwareBoard.ATMEGA2560, slowduinoAssets))
        assertEquals(
            null,
            v.firmwareAssetFor(FirmwareBoard.ATMEGA2560, listOf("slowduino_main_atmega328p.hex", "slowduino_tiny_atmega328p.hex")),
        )
        assertEquals("slowduino_202402.ini", v.iniAssetFor(slowduinoAssets))
        assertEquals(setOf(FirmwareBoard.ATMEGA2560), v.supportedBoards)
        assertNull(v.firmwareAssetFor(FirmwareBoard.TEENSY41, slowduinoAssets))
    }

    @Test
    fun `speeduino minus por placa`() {
        val v = FirmwareVariants.SPEEDUINO_MINUS
        val assets = listOf("speeduino.ini", "megaatmega2560.hex", "teensy41.hex", "black_F407VE-stm32f407.bin")
        assertEquals("megaatmega2560.hex", v.firmwareAssetFor(FirmwareBoard.ATMEGA2560, assets))
        assertEquals("teensy41.hex", v.firmwareAssetFor(FirmwareBoard.TEENSY41, assets))
        assertEquals("black_F407VE-stm32f407.bin", v.firmwareAssetFor(FirmwareBoard.STM32F407, assets))
        // Release só com o .ini (como o workflow atual do fork publica): não há firmware para gravar.
        assertNull(v.firmwareAssetFor(FirmwareBoard.ATMEGA2560, listOf("speeduino.ini")))
    }

    @Test
    fun `oficial nao usa assets e byId cai na oficial`() {
        assertNull(FirmwareVariants.SPEEDUINO.firmwareAssetFor(FirmwareBoard.ATMEGA2560, slowduinoAssets))
        assertEquals(FirmwareVariants.SPEEDUINO, FirmwareVariants.byId("inexistente"))
        assertEquals(FirmwareVariants.SLOWDUINO, FirmwareVariants.byId("slowduino"))
    }
}
