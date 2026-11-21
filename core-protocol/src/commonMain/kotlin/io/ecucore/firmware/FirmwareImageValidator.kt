package io.ecucore.firmware

sealed class FirmwareValidation {
    object Ok : FirmwareValidation()
    data class Invalid(val problem: Problem) : FirmwareValidation()

    enum class Problem {
        EMPTY,
        /** Começa antes do início da flash da placa (ex.: .hex de Teensy 4.1 num Mega). */
        OUTSIDE_FLASH_START,
        /** Não cabe na flash (ou invadiria o bootloader do Mega). */
        TOO_LARGE,
    }
}

object FirmwareImageValidator {
    fun validate(image: FirmwareImage, board: FirmwareBoard): FirmwareValidation {
        val problem = when {
            image.size == 0 -> FirmwareValidation.Problem.EMPTY
            image.baseAddress < board.flashStart -> FirmwareValidation.Problem.OUTSIDE_FLASH_START
            image.endAddressExclusive > board.flashStart + board.flashSize -> FirmwareValidation.Problem.TOO_LARGE
            else -> null
        }
        return problem?.let { FirmwareValidation.Invalid(it) } ?: FirmwareValidation.Ok
    }
}
