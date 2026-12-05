package io.ecucore.firmware

/**
 * Linha de firmware que o usuário pode gravar: a Speeduino oficial (servidor speeduino.com) ou
 * forks que publicam binários como assets de releases do GitHub.
 */
sealed class FirmwareVariantSource {
    /** speeduino.com/fw — ver [SpeeduinoFirmwareCatalog]. */
    object SpeeduinoOfficial : FirmwareVariantSource()

    /**
     * Releases de github.com/[owner]/[repo]. [firmwareAssets] diz, por placa, qual asset da
     * release é o firmware (primeiro padrão que casar vence); [iniAsset] acha o .ini da versão.
     */
    data class GitHubReleases(
        val owner: String,
        val repo: String,
        val firmwareAssets: Map<FirmwareBoard, List<Regex>>,
        val iniAsset: Regex? = null,
    ) : FirmwareVariantSource() {
        val releasesApiUrl: String get() = "https://api.github.com/repos/$owner/$repo/releases?per_page=30"
        val webUrl: String get() = "https://github.com/$owner/$repo"
    }
}

data class FirmwareVariant(val id: String, val displayName: String, val source: FirmwareVariantSource) {
    val supportedBoards: Set<FirmwareBoard>
        get() = when (val s = source) {
            FirmwareVariantSource.SpeeduinoOfficial -> FirmwareBoard.entries.toSet()
            is FirmwareVariantSource.GitHubReleases -> s.firmwareAssets.keys
        }

    /** Nome do asset de firmware para [board] entre os [assetNames] de uma release; null se não houver. */
    fun firmwareAssetFor(board: FirmwareBoard, assetNames: List<String>): String? {
        val s = source as? FirmwareVariantSource.GitHubReleases ?: return null
        val patterns = s.firmwareAssets[board] ?: return null
        return patterns.firstNotNullOfOrNull { p -> assetNames.firstOrNull { p.matches(it) } }
    }

    fun iniAssetFor(assetNames: List<String>): String? {
        val s = source as? FirmwareVariantSource.GitHubReleases ?: return null
        val pattern = s.iniAsset ?: return null
        return assetNames.firstOrNull { pattern.matches(it) }
    }
}

object FirmwareVariants {
    private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    val SPEEDUINO = FirmwareVariant("speeduino", "Speeduino", FirmwareVariantSource.SpeeduinoOfficial)

    /** "A Super Lowcost Speeduino". Os .hex de ATmega328P (outro bootloader) ainda não são suportados. */
    val SLOWDUINO = FirmwareVariant(
        id = "slowduino",
        displayName = "Slowduino",
        source = FirmwareVariantSource.GitHubReleases(
            owner = "alexandrefelipemuller",
            repo = "Slowduino",
            firmwareAssets = mapOf(
                FirmwareBoard.ATMEGA2560 to listOf(rx("slowduino_main_atmega2560.*\\.hex"), rx(".*atmega2560.*\\.hex")),
            ),
            iniAsset = rx(".*\\.ini"),
        ),
    )

    /**
     * Speeduino "Fast Features Fork". Espera os binários anexados à release com os nomes dos
     * ambientes do PlatformIO (ex.: `megaatmega2560.hex`, `speeduino-teensy41.hex`).
     */
    val SPEEDUINO_MINUS = FirmwareVariant(
        id = "speeduino-minus",
        displayName = "Speeduino- (Fast Features)",
        source = FirmwareVariantSource.GitHubReleases(
            owner = "alexandrefelipemuller",
            repo = "speeduino-",
            firmwareAssets = mapOf(
                FirmwareBoard.ATMEGA2560 to listOf(rx(".*(mega|2560).*\\.hex"), rx("firmware\\.hex")),
                FirmwareBoard.TEENSY35 to listOf(rx(".*teensy35.*\\.hex")),
                FirmwareBoard.TEENSY36 to listOf(rx(".*teensy36.*\\.hex")),
                FirmwareBoard.TEENSY41 to listOf(rx(".*teensy41.*\\.hex")),
                FirmwareBoard.STM32F407 to listOf(rx(".*(stm32|f407).*\\.bin")),
            ),
            iniAsset = rx(".*\\.ini"),
        ),
    )

    val all: List<FirmwareVariant> = listOf(SPEEDUINO, SLOWDUINO, SPEEDUINO_MINUS)

    fun byId(id: String?): FirmwareVariant = all.firstOrNull { it.id == id } ?: SPEEDUINO
}
