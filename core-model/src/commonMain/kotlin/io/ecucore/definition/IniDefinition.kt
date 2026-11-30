package io.ecucore.definition

enum class IniFieldKind {
    SCALAR,
    ARRAY,
    BITS,
    STRING,
    UNKNOWN,
}

data class IniShape(
    val rows: Int,
    val columns: Int = 1,
) {
    val isTable: Boolean get() = rows > 1 && columns > 1
    val totalSize: Int get() = rows * columns
}

data class IniPageDefinition(
    val index: Int,
    val identifierRaw: String? = null,
    val resolvedId: Int? = null,
    val size: Int? = null,
)

data class IniFieldDefinition(
    val name: String,
    val kind: IniFieldKind,
    val dataType: String,
    val offset: Int? = null,
    val shape: IniShape? = null,
    val units: String? = null,
    val scale: Double? = null,
    val translate: Double? = null,
    /** Escala/translate dinâmicos `{ expr }` (ex.: dependem de `algorithm`); null quando fixos. */
    val scaleExpr: String? = null,
    val translateExpr: String? = null,
    val digits: Int? = null,
    val bitLow: Int? = null,
    val bitHigh: Int? = null,
    val enumLabels: List<String>? = null,
    val section: String,
    val page: Int? = null,
    val rawDefinition: String,
    /** `endianness = big` do .ini (MS2/MS3): U16/S16/U32/S32 são lidos/gravados big-endian. */
    val bigEndian: Boolean = false,
)

data class IniTableDefinition(
    val name: String,
    val dataType: String,
    val offset: Int,
    val shape: IniShape,
    val units: String? = null,
    val scale: Double? = null,
    val translate: Double? = null,
    val section: String,
    val page: Int? = null,
    val rawDefinition: String,
)

data class IniOutputChannelDefinition(
    val name: String,
    val kind: IniFieldKind,
    val dataType: String,
    val offset: Int? = null,
    val shape: IniShape? = null,
    val units: String? = null,
    val scale: Double? = null,
    val translate: Double? = null,
    val rawDefinition: String,
)

data class IniDefinition(
    val sourceName: String,
    val signature: String,
    val family: String,
    val queryCommand: String? = null,
    val versionInfoCommand: String? = null,
    val nPages: Int? = null,
    val pageDefinitions: List<IniPageDefinition> = emptyList(),
    val ochBlockSize: Int? = null,
    val tableDefinitions: List<IniTableDefinition> = emptyList(),
    val outputChannels: List<IniOutputChannelDefinition> = emptyList(),
    val fields: List<IniFieldDefinition> = emptyList(),
    /** Variáveis de expressão `nome = { expr }` (ex.: fuelLoadRes), referenciáveis por escalas dinâmicas. */
    val expressionVariables: Map<String, String> = emptyMap(),
    /** `endianness = big` do .ini (MS2/MS3); Speeduino/rusEFI são little-endian. */
    val bigEndian: Boolean = false,
) {
    /**
     * `page = N` no .ini é o ÍNDICE (1-based) da página; os bytes baixados da ECU são
     * indexados pelo ID real (`pageIdentifier`, ex.: 0x0A na MS2). Sem identificador, vale o próprio N.
     */
    fun pageIdForIniPage(iniPage: Int): Int =
        pageDefinitions.getOrNull(iniPage - 1)?.resolvedId ?: iniPage

    /** Inverso de [pageIdForIniPage]: número `<page number>` do MSQ (TunerStudio) para um ID de página. */
    fun iniPageForPageId(pageId: Int): Int {
        val index = pageDefinitions.indexOfFirst { it.resolvedId == pageId }
        return if (index >= 0) index + 1 else pageId
    }
}

data class IniCatalogEntry(
    val id: String,
    val family: String,
    val board: String,
    val signaturePattern: String,
    val version: String,
    val url: String,
    val sha256: String,
    val priority: Int = 100,
    val bundled: Boolean = false,
    val minAppVersion: Int? = null,
    val localAssetPath: String? = null,
)
