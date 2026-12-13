package io.ecucore

/**
 * Decide o que fazer com cada amostra do stream MS, que vem do 'A' cru (sem cabeçalho nem CRC):
 * bytes sobrando no buffer desalinham o frame e nada no protocolo acusa. Quem recebe `true`
 * descarta a amostra e esvazia o buffer, o que ressincroniza o link.
 *
 * - Achado de campo 2026-11 (MicroSquirt "MS2Extra comms342hU", USB): um frame isolado com
 *   rpm=41175 e CLT=-3007 °C entre frames normais.
 * - Achado de campo 2026-12 (mesmo aparelho): desalinhamento que persiste, inclusive sem nenhum
 *   frame bom anterior no stream. Por isso o descarte não depende de histórico.
 *
 * Depois de [MAX_DROPS] descartes seguidos a amostra passa a ser mostrada: um estado implausível
 * real (bancada sem sensores, chicote solto) não pode ficar escondido. Enquanto ele durar, uma
 * nova rodada de ressincronização é tentada a cada [RETRY_PERIOD] amostras.
 */
internal class MsStreamSampleGuard {
    private var implausibleStreak = 0

    fun reset() {
        implausibleStreak = 0
    }

    /** [score] = número de campos fora da faixa fisicamente possível. */
    fun shouldDrop(score: Int): Boolean {
        if (score < MIN_SCORE) {
            implausibleStreak = 0
            return false
        }
        val positionInPeriod = implausibleStreak % RETRY_PERIOD
        implausibleStreak++
        return positionInPeriod < MAX_DROPS
    }

    companion object {
        const val MIN_SCORE = 3
        const val MAX_DROPS = 2
        const val RETRY_PERIOD = 50
    }
}
