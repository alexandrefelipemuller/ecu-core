package io.ecucore.transport.sirius32

/**
 * Filtro para um MAP de posição ainda não confirmada em carro (HIPÓTESE): mostra o valor enquanto ele
 * for fisicamente possível e o descarta de vez se contradisser o motor desligado, quando o MAP tem de
 * marcar a pressão atmosférica.
 */
internal class MapPlausibility {
    private var rejected = false
    private var last: Double? = null

    val kpa: Double? get() = last.takeUnless { rejected }

    fun reset() {
        rejected = false
        last = null
    }

    fun offer(rpm: Int, kpa: Double) {
        last = kpa.takeIf { it in POSSIBLE_KPA }
        if (rpm == 0 && kpa !in ATMOSPHERIC_KPA) rejected = true
    }

    private companion object {
        val POSSIBLE_KPA = 15.0..108.0
        val ATMOSPHERIC_KPA = 65.0..108.0
    }
}
