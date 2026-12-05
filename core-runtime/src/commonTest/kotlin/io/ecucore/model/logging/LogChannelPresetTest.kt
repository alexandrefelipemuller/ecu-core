package io.ecucore.model.logging

import kotlin.test.Test
import kotlin.test.assertEquals

class LogChannelPresetTest {

    @Test
    fun resolveUmaColunaPorChaveNaOrdemDoPreset() {
        val columns = listOf("afr", "RPMValue", "rpm", "map", "egoCorrection", "coolant")
        assertEquals(listOf("RPMValue", "map", "afr", "egoCorrection"), LogChannelPreset.MIXTURE.resolve(columns))
    }

    @Test
    fun presetSemCanaisNoLogFicaVazio() {
        assertEquals(emptyList(), LogChannelPreset.IGNITION.resolve(listOf("coolant", "iat")))
    }
}
