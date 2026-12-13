package io.ecucore

import kotlin.test.Test
import kotlin.test.assertEquals

class MsStreamSampleGuardTest {

    private val bad = MsStreamSampleGuard.MIN_SCORE

    @Test
    fun `estado persistente e retentado periodicamente`() {
        val guard = MsStreamSampleGuard()

        val dropped = (0 until 2 * MsStreamSampleGuard.RETRY_PERIOD).filter { guard.shouldDrop(bad) }

        assertEquals(listOf(0, 1, 50, 51), dropped)
    }

    @Test
    fun `amostra plausivel e reset reiniciam a contagem`() {
        val guard = MsStreamSampleGuard()
        repeat(5) { guard.shouldDrop(bad) }

        assertEquals(false, guard.shouldDrop(0))
        assertEquals(true, guard.shouldDrop(bad))
        repeat(5) { guard.shouldDrop(bad) }
        guard.reset()
        assertEquals(true, guard.shouldDrop(bad))
    }
}
