package io.ecucore.model.logging

/**
 * Categorias usadas para agrupar os canais de um log no seletor de canais.
 * A ordem do enum é a ordem de exibição.
 */
enum class LogChannelCategory {
    ENGINE,
    FUEL_MIXTURE,
    IGNITION,
    TEMPERATURES,
    IDLE,
    ACCEL_ENRICH,
    BOOST_VVT,
    ELECTRICAL,
    SENSORS,
    GPS_SPEED,
    STATUS,
    OTHER,
}

/**
 * Classificação de uma coluna de log.
 *
 * @param category grupo em que o canal aparece.
 * @param labelKey identificador canônico do canal conhecido (ex.: "rpm", "coolant"),
 *   que cada app traduz para um rótulo amigável; null quando o canal não é conhecido.
 * @param priority ordem dentro da categoria e para a seleção padrão (menor = antes).
 */
data class LogChannelInfo(
    val category: LogChannelCategory,
    val labelKey: String?,
    val priority: Int,
)

/**
 * Classifica colunas de log (nomes dos output channels do .ini, colunas do fallback
 * do exportador e de CSVs de outras ferramentas) em categorias e rótulos conhecidos.
 * Primeiro tenta um mapa exato; depois regras por padrão; o resto vai para OTHER.
 */
object LogChannelCatalog {

    private const val DEFAULT_PRIORITY = 100

    private data class Known(val category: LogChannelCategory, val labelKey: String, val priority: Int)

    private val exact: Map<String, Known> = buildMap {
        fun put(category: LogChannelCategory, labelKey: String, priority: Int, vararg names: String) {
            names.forEach { put(it.lowercase(), Known(category, labelKey, priority)) }
        }
        val e = LogChannelCategory.ENGINE
        put(e, "rpm", 0, "rpm", "RPMValue", "engine_rpm")
        put(e, "map", 1, "map", "map_kpa", "mapkpa", "map_bar", "map_psi", "map_inhg", "MAPValue")
        put(e, "tps", 3, "tps", "throttle", "candidate_throttle_angle_deg", "TPSValue")
        put(e, "pedal", 4, "candidate_accel_pedal_pos_pct", "throttlePedalPosition")
        put(e, "engine_load", 5, "fuelLoad", "ignLoad", "engineLoad")
        put(e, "rpm_dot", 6, "rpmDOT", "rpmAcceleration")
        put(e, "baro", 7, "baro", "baroPressure")
        put(e, "power", 8, "hp")
        put(e, "torque", 9, "torque")
        val f = LogChannelCategory.FUEL_MIXTURE
        put(f, "afr", 2, "afr", "o2", "airfuel", "air_fuel", "AFRValue")
        put(f, "afr_target", 3, "afrTarget", "targetAFR")
        put(f, "lambda", 4, "lambda", "lambdaValue")
        put(f, "lambda_target", 5, "lambdaTarget", "targetLambda")
        put(f, "afr2", 6, "afr2")
        put(f, "ego_correction", 7, "egoCorrection", "ego")
        put(f, "ve", 8, "VE1", "veCurr", "ve", "veValue")
        put(f, "ve2", 9, "VE2")
        put(f, "pulse_width", 10, "pulseWidth", "PW1", "inj_time_ms", "actualLastInjection")
        put(f, "duty_cycle", 11, "dutyCycle", "injectorDutyCycle")
        put(f, "gamma_enrich", 12, "gammaEnrich")
        put(f, "fuel_pressure", 13, "fuelPressure", "fuelPressure_kpa", "fuelPressure_bar", "lowFuelPressure")
        put(f, "flex", 14, "flex", "flexPercent")
        val i = LogChannelCategory.IGNITION
        put(i, "advance", 0, "advance", "advance_deg", "candidate_ignition_advance_deg")
        put(i, "dwell", 3, "dwell", "dwellActual")
        put(i, "knock_correction", 4, "knockCor")
        put(i, "knock_count", 5, "knockEventCount")
        val t = LogChannelCategory.TEMPERATURES
        put(t, "coolant", 0, "coolant", "coolant_c", "clt")
        put(t, "iat", 1, "iat", "iat_c", "intake")
        put(t, "oil_temp", 4, "oilTemp")
        put(t, "fuel_temp", 2, "fuelTemp")
        put(t, "warmup_enrich", 3, "warmupEnrich", "warmup")
        val idle = LogChannelCategory.IDLE
        put(idle, "idle_load", 0, "idleLoad", "iacStepperPos")
        put(idle, "idle_target", 1, "CLIdleTarget")
        put(idle, "idle_delta", 2, "CLIdleDelta")
        val a = LogChannelCategory.ACCEL_ENRICH
        put(a, "accel_enrich", 0, "accelEnrich", "TAEamount", "tpsAccelFuel")
        put(a, "tps_dot", 1, "TPSdot")
        put(a, "map_dot", 2, "MAPdot")
        put(a, "ase", 3, "ase", "ASECurr", "ase_enrich")
        val b = LogChannelCategory.BOOST_VVT
        put(b, "boost_target", 0, "boostTarget", "boostControlTarget")
        put(b, "boost_duty", 1, "boostDuty", "boostOutput")
        put(b, "vvt_angle", 2, "vvt1Angle", "vvtPositionB1I")
        put(b, "vvt_target", 3, "vvt1Target")
        val el = LogChannelCategory.ELECTRICAL
        put(el, "battery", 0, "batteryVoltage", "batt_v", "battery", "VBatt")
        val s = LogChannelCategory.SENSORS
        put(s, "oil_pressure", 0, "oilPressure", "oilPressure_kpa", "oilPressure_bar")
        put(s, "emap", 1, "emap")
        put(s, "g_long", 2, "g_long")
        put(s, "g_lat", 3, "g_lat")
        put(s, "g_horiz", 4, "g_horiz")
        put(s, "g_vert", 5, "g_vert")
        val g = LogChannelCategory.GPS_SPEED
        put(g, "speed", 0, "vss", "candidate_speed_kph", "speed", "vehicleSpeedKph")
        put(g, "gps_speed", 1, "gps_speed_kmh")
        put(g, "gear", 2, "gear", "candidate_gear", "detectedGear")
    }

    private data class Rule(val category: LogChannelCategory, val matches: (String) -> Boolean)

    private val rules: List<Rule> = listOf(
        Rule(LogChannelCategory.STATUS) {
            it.startsWith("status") || it.endsWith("bits") || it.startsWith("outputsstatus") ||
                it.startsWith("engineprotect") || it.startsWith("aircon") || it.startsWith("test") ||
                it.endsWith("res") || it.endsWith("resmax") || it.endsWith("max") || it.endsWith("min") ||
                it in setOf("engine", "sync", "halfsync", "syncstatus", "running", "crank", "error", "errors",
                    "errornum", "secl", "seconds", "time", "freeram", "loopspersecond", "burnpending",
                    "sd_status", "ioerror", "canisavailable", "cycletime", "revolutiontime", "synclosscounter",
                    "hellenboardid", "deviceuid", "calibrationmode", "maxlockedduration", "maxtriggerreentrant",
                    "schedulingusedcount") ||
                isDiagnosticCounter(it)
        },
        Rule(LogChannelCategory.GPS_SPEED) {
            it.startsWith("gps") || it.contains("speed") || it.startsWith("vss") || it.contains("gear") ||
                it.startsWith("tcu") || it.startsWith("tcratio") || it.startsWith("torqueconverter") ||
                it.contains("distance") || it in setOf("latitude", "longitude")
        },
        Rule(LogChannelCategory.IDLE) { it.contains("idle") || it.startsWith("iac") },
        Rule(LogChannelCategory.BOOST_VVT) {
            it.contains("boost") || it.startsWith("vvt") || it.contains("wmi") || it.contains("wastegate")
        },
        Rule(LogChannelCategory.IGNITION) {
            it.contains("advance") || it.contains("dwell") || it.contains("knock") || it.contains("spark") ||
                it.startsWith("ign") || it.startsWith("coil") || it.contains("timing") || it.contains("ignition")
        },
        Rule(LogChannelCategory.ACCEL_ENRICH) {
            it.contains("accel") || it.endsWith("dot") || it.contains("acc") || it.startsWith("ase")
        },
        Rule(LogChannelCategory.TEMPERATURES) {
            it.contains("temp") || it.contains("coolant") || it.contains("clt") || it.startsWith("iat") ||
                it.contains("warmup") || it.endsWith("_c") || it.startsWith("egt")
        },
        Rule(LogChannelCategory.FUEL_MIXTURE) {
            it.contains("afr") || it.contains("lambda") || it.contains("ego") || it.startsWith("ve") ||
                it.startsWith("pulsewidth") || it.startsWith("pw") || it.startsWith("inj") ||
                it.startsWith("fuel") || it.contains("flex") || it.contains("correction") || it.endsWith("cor") ||
                it.contains("enrich") || it.contains("staging") || it.contains("nitrous") || it.contains("stoich") ||
                it.startsWith("stft") || it.contains("wallfuel") || it.contains("injector") ||
                it.startsWith("running_") || it.startsWith("crankingfuel") || it.contains("injection") ||
                it.contains("fuel")
        },
        Rule(LogChannelCategory.ELECTRICAL) {
            it.startsWith("bat") || it.contains("volt") || it.contains("vbat") || it.contains("vref") ||
                it.startsWith("alternator") || it == "rawbattery"
        },
        Rule(LogChannelCategory.SENSORS) {
            it.contains("pressure") || it.startsWith("auxin") || it.endsWith("raw") || it.endsWith("adc") ||
                it.contains("emap") || it.contains("fan") || it.startsWith("raw") || it.startsWith("wb") ||
                it.contains("maf") || it.startsWith("gyro") || it.startsWith("issvalue")
        },
        Rule(LogChannelCategory.ENGINE) {
            it.contains("rpm") || it.startsWith("map") || it.contains("map") || it.contains("tps") || it.contains("load") ||
                it.contains("throttle") || it.startsWith("etb") || it.contains("torque") || it == "hp" ||
                it == "engineruntime"
        },
    )

    private val diagnosticPrefixes = listOf(
        "canre", "canread", "canwrite", "sd_", "fastadc", "slowadc", "trg", "smartchip", "unused", "isenabled", "mc33810", "starter",
        "hwevent", "transition", "triggerignored", "camresync", "recenterror", "lasterror",
    )

    /** Contadores, códigos de erro e estados internos de firmware (rusEFI e outros). */
    private fun isDiagnosticCounter(name: String): Boolean =
        diagnosticPrefixes.any { name.startsWith(it) } ||
            name.contains("counter") || name.contains("crc") || name.contains("overflow") ||
            name.endsWith("code") || name.endsWith("state") || name.endsWith("count")

    /**
     * Remove a decoração de unidade (" [°F]") que o visualizador acrescenta ao nome.
     */
    fun baseName(columnName: String): String = columnName.substringBefore(" [").trim()

    fun classify(columnName: String): LogChannelInfo {
        val normalized = baseName(columnName).lowercase()
        exact[normalized]?.let { return LogChannelInfo(it.category, it.labelKey, it.priority) }
        val category = rules.firstOrNull { it.matches(normalized) }?.category ?: LogChannelCategory.OTHER
        return LogChannelInfo(category, labelKey = null, priority = DEFAULT_PRIORITY)
    }
}
