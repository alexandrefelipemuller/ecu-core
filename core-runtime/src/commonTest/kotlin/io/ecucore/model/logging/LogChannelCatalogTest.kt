package io.ecucore.model.logging

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogChannelCatalogTest {

    @Test
    fun canaisConhecidosTemCategoriaERotulo() {
        val cases = mapOf(
            "rpm" to (LogChannelCategory.ENGINE to "rpm"),
            "map_kpa" to (LogChannelCategory.ENGINE to "map"),
            "afr" to (LogChannelCategory.FUEL_MIXTURE to "afr"),
            "advance" to (LogChannelCategory.IGNITION to "advance"),
            "coolant_c" to (LogChannelCategory.TEMPERATURES to "coolant"),
            "batteryVoltage" to (LogChannelCategory.ELECTRICAL to "battery"),
            "gps_speed_kmh" to (LogChannelCategory.GPS_SPEED to "gps_speed"),
        )
        cases.forEach { (name, expected) ->
            val info = LogChannelCatalog.classify(name)
            assertEquals(expected.first, info.category, name)
            assertEquals(expected.second, info.labelKey, name)
        }
    }

    @Test
    fun ignoraDecoracaoDeUnidadeECaixa() {
        assertEquals("coolant", LogChannelCatalog.classify("COOLANT [°F]").labelKey)
        assertEquals("coolant", LogChannelCatalog.baseName("coolant [°F]"))
    }

    @Test
    fun canaisDesconhecidosCaemPorPadrao() {
        assertEquals(LogChannelCategory.IDLE, LogChannelCatalog.classify("idleEntryRpm").category)
        assertEquals(LogChannelCategory.STATUS, LogChannelCatalog.classify("status3").category)
        assertEquals(LogChannelCategory.BOOST_VVT, LogChannelCatalog.classify("vvt2Duty").category)
        assertEquals(LogChannelCategory.SENSORS, LogChannelCatalog.classify("auxin_gauge3").category)
        val unknown = LogChannelCatalog.classify("xyzzy")
        assertEquals(LogChannelCategory.OTHER, unknown.category)
        assertNull(unknown.labelKey)
    }

    @Test
    fun poucosCanaisDoIni202501FicamEmOutros() {
        val others = speeduino202501Channels.filter {
            LogChannelCatalog.classify(it).category == LogChannelCategory.OTHER
        }
        assertTrue(others.size <= speeduino202501Channels.size / 10, "Em OTHER: $others")
    }

    private val speeduino202501Channels = (
        "accelEnrich advance advance1 advance2 afr afr2 afrTarget airConCompressor airConStatus airCorrection " +
            "ase ASECurr auxin_gauge0 auxin_gauge15 baro baroCorrection batCorrection batteryVoltage boostCutFuel " +
            "boostDuty boostTarget CLIdleDelta CLIdleTarget coolant coolantRaw crank dutyCycle dwell dwellActual " +
            "egoCorrection emap engine engineProtectStatus errors fanDuty fanStatus flex flexFuelCor fuelLoad " +
            "fuelPressure fuelTemp fuelTempCor gammaEnrich gear hardLimitOn iat iatRaw idleControlOn idleLoad " +
            "ignLoad inj1Status knockActive knockCor lambda lambdaTarget launchHard launchSoft map MAPdot " +
            "MAPxRPM nitrousOn oilPressure outputsStatus0 pulseWidth pulseWidth2 rpm rpmDOT running secl " +
            "softlimitOn status1 status5 sync syncLossCounter TPSdot tps tpsADC VE1 VE2 veCurr vss vvt1Angle " +
            "vvt1Target warmupEnrich wmiPW"
        ).split(" ")
}
