package io.ecucore.firmware

/**
 * Endereços do repositório oficial de firmware da Speeduino (os mesmos do SpeedyLoader).
 * Só monta URLs e interpreta respostas; o download fica com a plataforma.
 */
object SpeeduinoFirmwareCatalog {
    const val VERSIONS_URL = "https://speeduino.com/fw/versions"
    private const val FW_BASE = "https://speeduino.com/fw"

    /** Resposta de [VERSIONS_URL]: uma versão por linha, mais recente primeiro. */
    fun parseVersions(text: String): List<String> =
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    fun firmwareUrl(version: String, board: FirmwareBoard): String {
        val v = requireVersion(version)
        return when (board) {
            FirmwareBoard.ATMEGA2560 -> "$FW_BASE/bin/$v.hex"
            FirmwareBoard.TEENSY35 -> "$FW_BASE/teensy35/$v-teensy35.hex"
            FirmwareBoard.TEENSY36 -> "$FW_BASE/teensy36/$v-teensy36.hex"
            FirmwareBoard.TEENSY41 -> "$FW_BASE/teensy41/$v-teensy41.hex"
            FirmwareBoard.STM32F407 -> "$FW_BASE/stm32f407/$v-stm32f407.bin"
        }
    }

    fun iniUrl(version: String): String = "$FW_BASE/${requireVersion(version)}.ini"

    fun releaseNotesUrl(version: String): String =
        "https://api.github.com/repos/noisymime/speeduino/releases/tags/${requireVersion(version)}"

    /** Índice dos base tunes oficiais (JSON: provider, make, type, displayName, filename, description, board). */
    const val BASE_TUNE_INDEX_URL = "https://github.com/speeduino/Tunes/raw/main/index.json"

    /**
     * URLs candidatas de um base tune, na ordem a tentar: primeiro o branch da versão principal
     * do firmware (ex.: "202501.4" → "202501"), depois `main` — mesma regra do SpeedyLoader.
     */
    fun baseTuneUrls(firmwareVersion: String?, make: String, filename: String): List<String> {
        val path = "${encodePathSegment(make)}/${encodePathSegment(filename)}"
        val major = firmwareVersion?.substringBefore('.')?.takeIf { v -> v.isNotBlank() && v.all { it.isDigit() } }
        return listOfNotNull(
            major?.let { "https://github.com/speeduino/Tunes/raw/$it/$path" },
            "https://github.com/speeduino/Tunes/raw/main/$path",
        )
    }

    private fun encodePathSegment(segment: String): String {
        require(segment.isNotBlank() && segment != "." && segment != "..") { "Segmento inválido: '$segment'" }
        return segment.encodeToByteArray().joinToString("") { byte ->
            val c = (byte.toInt() and 0xFF).toChar()
            if (c.isLetterOrDigit() && c.code < 128 || c in "-._~") c.toString()
            else "%" + (byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
        }
    }

    /**
     * Builds de "master" mudam sem trocar o nome; não podem ser reaproveitadas do cache
     * (o SpeedyLoader sempre baixa de novo).
     */
    fun isCacheable(version: String): Boolean = !version.contains("master", ignoreCase = true)

    /** Evita que uma linha estranha da lista vire path traversal/URL inválida. */
    private fun requireVersion(version: String): String {
        require(version.isNotBlank() && version.all { it.isLetterOrDigit() || it in "._-" }) {
            "Versão de firmware inválida: '$version'"
        }
        return version
    }
}
