package io.ecucore.model.logging

/**
 * Conjuntos de canais prontos para um diagnóstico, por labelKey do [LogChannelCatalog].
 * Cada app traduz o nome do preset.
 */
enum class LogChannelPreset(val labelKeys: List<String>) {
    MIXTURE(listOf("rpm", "map", "afr", "afr_target", "lambda", "lambda_target", "ego_correction", "ve")),
    IGNITION(listOf("rpm", "map", "advance", "knock_correction", "knock_count", "dwell")),
    IDLE(listOf("rpm", "idle_target", "idle_load", "coolant", "advance")),
    WARMUP(listOf("rpm", "coolant", "iat", "warmup_enrich", "ase", "pulse_width")),
    ACCELERATION(listOf("rpm", "tps", "tps_dot", "map_dot", "accel_enrich", "afr")),
    ;

    /** Colunas do log que correspondem ao preset, uma por labelKey, na ordem do preset. */
    fun resolve(columns: List<String>): List<String> {
        val byKey = LinkedHashMap<String, String>()
        columns.forEach { column ->
            val key = LogChannelCatalog.classify(column).labelKey
            if (key != null && key !in byKey) byKey[key] = column
        }
        return labelKeys.mapNotNull { byKey[it] }
    }
}
