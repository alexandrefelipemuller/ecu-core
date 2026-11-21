package io.ecucore.firmware

enum class FlashMethod {
    /** Bootloader "wiring" do Arduino Mega (STK500v2 sobre serial). */
    STK500V2_SERIAL,
    /** STM32 em modo DFU (dfu-util). */
    DFU,
    /** Teensy HalfKay (teensy_loader_cli). */
    TEENSY,
}

enum class FirmwareFileFormat(val extension: String) { HEX("hex"), BIN("bin") }

/**
 * Placas que a Speeduino publica firmware oficial (mesmo conjunto do SpeedyLoader).
 *
 * [flashStart]/[flashSize] delimitam onde a imagem pode cair; para o Mega2560 o
 * tamanho já desconta os 8 KB do bootloader.
 */
enum class FirmwareBoard(
    val displayName: String,
    val method: FlashMethod,
    val fileFormat: FirmwareFileFormat,
    val flashStart: Long,
    val flashSize: Long,
) {
    ATMEGA2560("Arduino Mega 2560", FlashMethod.STK500V2_SERIAL, FirmwareFileFormat.HEX, 0x0L, 256L * 1024 - 8 * 1024),
    TEENSY35("Teensy 3.5", FlashMethod.TEENSY, FirmwareFileFormat.HEX, 0x0L, 512L * 1024),
    TEENSY36("Teensy 3.6", FlashMethod.TEENSY, FirmwareFileFormat.HEX, 0x0L, 1024L * 1024),
    TEENSY41("Teensy 4.1", FlashMethod.TEENSY, FirmwareFileFormat.HEX, 0x6000_0000L, 8L * 1024 * 1024),
    STM32F407("STM32F407", FlashMethod.DFU, FirmwareFileFormat.BIN, 0x0800_0000L, 1024L * 1024),
    ;

    /** Nome usado pelo teensy_loader_cli/teensy_post_compile (`-board=`). */
    val teensyCliName: String?
        get() = when (this) {
            TEENSY35 -> "TEENSY35"
            TEENSY36 -> "TEENSY36"
            TEENSY41 -> "TEENSY41"
            else -> null
        }
}
