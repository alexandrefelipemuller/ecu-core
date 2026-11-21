package io.ecucore.firmware

/**
 * Imagem binária contígua de firmware: [data] começa em [baseAddress] (endereço de byte).
 * Lacunas do .hex são preenchidas com 0xFF (valor de flash apagada).
 */
class FirmwareImage(val baseAddress: Long, val data: ByteArray) {
    val size: Int get() = data.size
    val endAddressExclusive: Long get() = baseAddress + data.size

    override fun equals(other: Any?): Boolean =
        other is FirmwareImage && other.baseAddress == baseAddress && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * baseAddress.hashCode() + data.contentHashCode()

    override fun toString(): String = "FirmwareImage(base=0x${baseAddress.toString(16)}, size=$size)"

    companion object {
        /** Arquivo .bin cru (STM32): os bytes vão tal qual em [baseAddress]. */
        fun fromBin(bytes: ByteArray, baseAddress: Long): FirmwareImage = FirmwareImage(baseAddress, bytes.copyOf())
    }
}

class FirmwareFormatException(message: String) : Exception(message)
