package io.ecucore.sdlog

/**
 * Converte o CSV que a Speeduino grava no SD para o formato dos logs do app: coluna `timestamp_ms`
 * (o firmware grava `Time` em segundos) e nomes de canal iguais aos do live data.
 *
 * O arquivo é pré-alocado em 10 MB: se a central desligar sem fechar o log, o final tem lixo ou sobras
 * de um log antigo. A conversão para quando o tempo volta atrás ou depois de linhas inválidas seguidas.
 */
object SdCsvConverter {
    private const val MAX_CONSECUTIVE_INVALID = 3

    private val RENAMES = mapOf(
        "MAP" to "map_kpa", "IAT(C)" to "iat_c", "CLT(C)" to "coolant_c", "Battery V" to "batt_v",
        "AFR" to "afr", "EGO Correction" to "egoCorrection", "RPM" to "rpm",
        "Accel. Correction" to "accelEnrich", "Gamma Correction" to "gammaEnrich", "AFR Target" to "afrTarget",
        "TPSdot" to "TPSdot", "Advance Current" to "advance", "TPS" to "tps", "Boost Target" to "boostTarget",
        "Boost Duty" to "boostDuty", "Eth%" to "flex", "IAC Steps/Duty" to "idleLoad", "AFR2" to "afr2",
        "Baro" to "baro", "PW" to "pulseWidth", "Fuel Load" to "fuelLoad", "Dwell Requested" to "dwell",
        "Idle Target (RPM)" to "CLIdleTarget", "MAP DOT" to "MAPdot", "VVT1 Angle" to "vvt1Angle",
        "VVT1 Target" to "vvt1Target", "VE Current" to "veCurr", "ASE Correction" to "ase",
        "Vehicle Speed" to "vss", "Gear" to "gear", "Fuel Pressure" to "fuelPressure",
        "Oil Pressure" to "oilPressure", "Fuel Temp" to "fuelTemp", "EMAP" to "emap",
        "WUE Correction" to "warmupEnrich", "Dwell Actual" to "dwellActual", "Sync Loss #" to "syncLossCounter",
    )

    fun isSdLog(header: String): Boolean = header.startsWith("Time,secl,")

    /** Escreve o CSV convertido por [emit], uma linha por vez. Devolve quantas amostras saíram. */
    fun convert(lines: Sequence<String>, emit: (String) -> Unit): Int {
        val iterator = lines.iterator()
        require(iterator.hasNext()) { "Log do SD vazio" }
        val header = iterator.next().trim()
        require(isSdLog(header)) { "Não é um log do SD da Speeduino" }

        val names = header.split(',')
        // A coluna sem nome (índice reservado no firmware) é descartada.
        val kept = (1 until names.size).filter { names[it].isNotBlank() }
        emit((listOf("timestamp_ms") + kept.map { RENAMES[names[it]] ?: names[it] }).joinToString(","))

        var rows = 0
        var invalid = 0
        var lastMs = -1L
        while (iterator.hasNext() && invalid < MAX_CONSECUTIVE_INVALID) {
            val cells = iterator.next().trim().split(',')
            val timeMs = parseTimeMs(cells[0])
            if (cells.size != names.size || timeMs == null) {
                invalid++
                continue
            }
            if (timeMs < lastMs) break
            invalid = 0
            lastMs = timeMs
            emit((listOf(timeMs.toString()) + kept.map { cells[it] }).joinToString(","))
            rows++
        }
        return rows
    }

    /** `12.345` (segundos.milissegundos) para milissegundos. */
    private fun parseTimeMs(text: String): Long? {
        val dot = text.indexOf('.')
        if (dot <= 0 || text.length - dot - 1 != 3) return null
        val seconds = text.substring(0, dot).toLongOrNull() ?: return null
        val millis = text.substring(dot + 1).toLongOrNull() ?: return null
        return seconds * 1000 + millis
    }
}
