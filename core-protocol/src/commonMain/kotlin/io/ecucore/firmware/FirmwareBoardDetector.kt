package io.ecucore.firmware

/** O que se sabe de um dispositivo USB/serial. Campos nulos = desconhecido. */
data class UsbDeviceInfo(
    val vendorId: Int?,
    val productId: Int?,
    val bcdDevice: Int? = null,
    /** Dispositivo enumerado como porta serial (CDC/VCP). */
    val isSerialPort: Boolean = true,
)

sealed class BoardDetection {
    /** Placa identificada com segurança. */
    data class Detected(val board: FirmwareBoard) : BoardDetection()

    /** Sem identificação clara; [assumed] é o palpite (o SpeedyLoader assume Mega). */
    data class Assumed(val assumed: FirmwareBoard) : BoardDetection()

    /** Placa reconhecida mas que não pode ser gravada no estado atual. */
    data class Unsupported(val board: FirmwareBoard, val reason: Reason) : BoardDetection()

    enum class Reason {
        /** STM32F407 em modo serial: precisa ser colocado em modo DFU (BOOT0). */
        STM32_NOT_IN_DFU,
        /** Teensy de versão não suportada pela Speeduino (LC, 3.0, 3.2, 4.0). */
        TEENSY_MODEL_UNSUPPORTED,
    }
}

/** Mesma tabela de VID/PID do SpeedyLoader (renderer.js: refreshSerialPorts). */
object FirmwareBoardDetector {
    const val VID_ARDUINO = 0x2341
    const val VID_WCH_CH340 = 0x1A86
    const val VID_PJRC = 0x16C0
    const val VID_STM = 0x0483
    const val PID_STM_VCP = 0x5740
    const val BCD_STM_DFU = 0x2200

    private val ARDUINO_MEGA_PIDS = setOf(0x0010, 0x0042)

    fun detect(device: UsbDeviceInfo): BoardDetection {
        val vid = device.vendorId
        return when {
            vid == VID_ARDUINO && device.productId in ARDUINO_MEGA_PIDS ->
                BoardDetection.Detected(FirmwareBoard.ATMEGA2560)
            vid == VID_WCH_CH340 -> BoardDetection.Detected(FirmwareBoard.ATMEGA2560)
            vid == VID_PJRC -> detectTeensy(device.bcdDevice)
            vid == VID_STM && device.bcdDevice == BCD_STM_DFU && !device.isSerialPort ->
                BoardDetection.Detected(FirmwareBoard.STM32F407)
            vid == VID_STM && device.productId == PID_STM_VCP ->
                BoardDetection.Unsupported(FirmwareBoard.STM32F407, BoardDetection.Reason.STM32_NOT_IN_DFU)
            else -> BoardDetection.Assumed(FirmwareBoard.ATMEGA2560)
        }
    }

    /** Modelo do Teensy pelo bcdDevice (0x276=3.5, 0x277=3.6, 0x280=4.1). */
    private fun detectTeensy(bcd: Int?): BoardDetection = when (bcd) {
        0x276 -> BoardDetection.Detected(FirmwareBoard.TEENSY35)
        0x277 -> BoardDetection.Detected(FirmwareBoard.TEENSY36)
        0x280 -> BoardDetection.Detected(FirmwareBoard.TEENSY41)
        else -> BoardDetection.Unsupported(FirmwareBoard.TEENSY35, BoardDetection.Reason.TEENSY_MODEL_UNSUPPORTED)
    }
}
