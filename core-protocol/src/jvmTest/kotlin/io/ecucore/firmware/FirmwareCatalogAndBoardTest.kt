package io.ecucore.firmware

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirmwareCatalogAndBoardTest {

    @Test
    fun `detecta placas pela tabela do SpeedyLoader`() {
        fun d(vid: Int?, pid: Int?, bcd: Int? = null, serial: Boolean = true) =
            FirmwareBoardDetector.detect(UsbDeviceInfo(vid, pid, bcd, serial))

        assertEquals(BoardDetection.Detected(FirmwareBoard.ATMEGA2560), d(0x2341, 0x0042))
        assertEquals(BoardDetection.Detected(FirmwareBoard.ATMEGA2560), d(0x2341, 0x0010))
        assertEquals(BoardDetection.Detected(FirmwareBoard.ATMEGA2560), d(0x1A86, 0x7523))
        assertEquals(BoardDetection.Detected(FirmwareBoard.TEENSY41), d(0x16C0, 0x0483, 0x280))
        assertEquals(BoardDetection.Detected(FirmwareBoard.TEENSY35), d(0x16C0, 0x0483, 0x276))
        assertEquals(BoardDetection.Detected(FirmwareBoard.STM32F407), d(0x0483, 0xDF11, 0x2200, serial = false))
        assertEquals(
            BoardDetection.Unsupported(FirmwareBoard.STM32F407, BoardDetection.Reason.STM32_NOT_IN_DFU),
            d(0x0483, 0x5740),
        )
        assertTrue(d(0x16C0, 0x0483, 0x279) is BoardDetection.Unsupported)
        assertEquals(BoardDetection.Assumed(FirmwareBoard.ATMEGA2560), d(0x0403, 0x6001))
        assertEquals(BoardDetection.Assumed(FirmwareBoard.ATMEGA2560), d(null, null))
    }

    @Test
    fun `urls do catalogo`() {
        val c = SpeeduinoFirmwareCatalog
        assertEquals("https://speeduino.com/fw/bin/202501.4.hex", c.firmwareUrl("202501.4", FirmwareBoard.ATMEGA2560))
        assertEquals(
            "https://speeduino.com/fw/teensy41/202501.4-teensy41.hex",
            c.firmwareUrl("202501.4", FirmwareBoard.TEENSY41),
        )
        assertEquals(
            "https://speeduino.com/fw/stm32f407/202501.4-stm32f407.bin",
            c.firmwareUrl("202501.4", FirmwareBoard.STM32F407),
        )
        assertEquals("https://speeduino.com/fw/202501.4.ini", c.iniUrl("202501.4"))
        assertFailsWith<IllegalArgumentException> { c.firmwareUrl("../etc", FirmwareBoard.ATMEGA2560) }
        assertFalse(c.isCacheable("master"))
        assertTrue(c.isCacheable("202501.4"))
    }

    @Test
    fun `urls de base tune tentam o branch da versao e depois main`() {
        assertEquals(
            listOf(
                "https://github.com/speeduino/Tunes/raw/202501/Mazda/MX5%20NA%201.6.msq",
                "https://github.com/speeduino/Tunes/raw/main/Mazda/MX5%20NA%201.6.msq",
            ),
            SpeeduinoFirmwareCatalog.baseTuneUrls("202501.4", "Mazda", "MX5 NA 1.6.msq"),
        )
        assertEquals(
            listOf("https://github.com/speeduino/Tunes/raw/main/VW/a.msq"),
            SpeeduinoFirmwareCatalog.baseTuneUrls("master", "VW", "a.msq"),
        )
        assertFailsWith<IllegalArgumentException> { SpeeduinoFirmwareCatalog.baseTuneUrls(null, "..", "a.msq") }
    }

    @Test
    fun `lista de versoes ignora vazios e duplicatas`() {
        assertEquals(
            listOf("202501.4", "202402", "master"),
            SpeeduinoFirmwareCatalog.parseVersions("202501.4\r\n202402\n\n  master \n202402\n"),
        )
    }

    @Test
    fun `validacao de imagem contra a placa`() {
        val mega = FirmwareBoard.ATMEGA2560
        assertEquals(FirmwareValidation.Ok, FirmwareImageValidator.validate(FirmwareImage(0, ByteArray(1000)), mega))
        assertEquals(
            FirmwareValidation.Invalid(FirmwareValidation.Problem.TOO_LARGE),
            FirmwareImageValidator.validate(FirmwareImage(0, ByteArray(250 * 1024)), mega),
        )
        assertEquals(
            FirmwareValidation.Invalid(FirmwareValidation.Problem.OUTSIDE_FLASH_START),
            FirmwareImageValidator.validate(FirmwareImage(0, ByteArray(10)), FirmwareBoard.TEENSY41),
        )
        assertEquals(
            FirmwareValidation.Invalid(FirmwareValidation.Problem.EMPTY),
            FirmwareImageValidator.validate(FirmwareImage(0, ByteArray(0)), mega),
        )
    }
}
