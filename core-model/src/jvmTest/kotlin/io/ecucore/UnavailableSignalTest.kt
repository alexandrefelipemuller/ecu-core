package io.ecucore

import io.ecucore.dashboard.resolveSignalSourceValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnavailableSignalTest {
    private val base = EcuLiveData(
        secl = 0, rpm = 750, coolantTemp = 90, intakeTemp = 58, mapPressure = 10, tps = 0,
        batteryVoltage = 13.2, advance = 2, o2 = 0, engineStatus = 1, sparkStatus = 1,
    )

    @Test
    fun unavailableChannelsHaveNoValue() {
        val live = base.copy(unavailableChannels = setOf("o2", "map", "tps"))
        for (f in listOf("lambda", "afr", "map", "tps")) assertNull(resolveSignalSourceValue(live, f), f)
        assertEquals(750.0, resolveSignalSourceValue(live, "rpm")!!.first)
    }

    @Test
    fun lambdaUsesAfrTimesTenScale() {
        assertEquals(1.0, resolveSignalSourceValue(base.copy(o2 = 147), "lambda")!!.first, 0.001)
        assertNull(resolveSignalSourceValue(base, "lambda"))
    }
}
