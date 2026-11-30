package io.ecucore

import io.ecucore.model.AfrTable
import io.ecucore.model.IgnitionTable
import io.ecucore.model.VeTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Relato 1.7.1 (USB/CH340): gravar tabelas "uma atrás da outra" (toques seguidos, tela nova abrindo
 * enquanto a anterior ainda grava) intercalava frames no mesmo cabo - leituras truncadas
 * ("expected 252 bytes, received 194") e `M` sem resposta. Cada gravação precisa ser uma operação
 * lógica única no canal (write + read-back + burn), e a segunda espera a primeira.
 */
class EcuClientConcurrentWriteTest {

    private fun ve(value: Int) = VeTable(
        rpmBins = (1..16).map { it * 500 },
        loadBins = (1..16).map { it * 10 },
        values = List(16) { List(16) { value } },
    )

    private fun ign(value: Int) = IgnitionTable(
        rpmBins = (1..16).map { it * 500 },
        loadBins = (1..16).map { it * 10 },
        values = List(16) { List(16) { value } },
    )

    private fun afr(value: Int) = AfrTable(
        rpmBins = (1..16).map { it * 500 },
        loadBins = (1..16).map { it * 10 },
        values = List(16) { List(16) { value } },
    )

    @Test
    fun `gravacoes simultaneas de tabelas nao intercalam frames no canal`() = runBlocking {
        val ecu = ClientFakeEcu(ClientFakeEcu.Kind.SPEEDUINO_2025)
        val client = EcuClient(connection = ecu, onDataReceived = {}, onConnectionStateChanged = {}, onError = {})
        client.connect()
        ecu.writes.clear()

        // Dispatchers.Default = threads de verdade: sem exclusão mútua as três brigam pela ECU falsa.
        val jobs = listOf(
            async(Dispatchers.Default) { client.writeVeTable(ve(55), 1) },
            async(Dispatchers.Default) { client.writeIgnitionTable(ign(20), 1) },
            async(Dispatchers.Default) { client.writeAfrTable(afr(147)) },
        )
        jobs.awaitAll() // qualquer falha de leitura/gravação propaga aqui

        // Cada página recebeu seus bytes, sem lixo de outra operação.
        val ids = ecu.writes.map { it.id }
        assertEquals(setOf(2, 3, 5), ids.toSet())
        // Sem intercalação: os ids de uma mesma operação ficam contíguos (no máximo 3 grupos).
        val groups = ids.fold(emptyList<Int>()) { acc, id -> if (acc.lastOrNull() == id) acc else acc + id }
        assertEquals(3, groups.size, "gravações intercaladas no canal: $ids")
        assertTrue(ecu.mem(2).copyOfRange(0, 256).all { (it.toInt() and 0xFF) == 55 })
        assertTrue(ecu.mem(3).copyOfRange(0, 256).all { (it.toInt() and 0xFF) == 60 }) // 20° + 40
        assertTrue(ecu.mem(5).copyOfRange(0, 256).all { (it.toInt() and 0xFF) == 147 })
    }
}
