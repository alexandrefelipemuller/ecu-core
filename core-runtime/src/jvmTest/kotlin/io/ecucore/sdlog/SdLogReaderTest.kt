package io.ecucore.sdlog

import io.ecucore.connection.IEcuConnection
import io.ecucore.protocol.EcuProtocol
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** Imita o tratamento dos comandos SD em `comms.cpp`, inclusive a soma de setores a cada pedido. */
private class FakeSdFirmware(private val card: ByteArray, private val files: List<Int>) : IEcuConnection {
    private var output = ByteArray(0)
    private var chunk = 0
    private var start = 0L
    private var sectors = 0L
    private var completed = 0L
    var corruptBlockOnce: Int? = null

    override fun send(data: ByteArray) {
        val payload = data.copyOfRange(2, data.size - 4)
        val write = payload[0] == 'w'.code.toByte()
        val page = payload[2].toInt()
        val arg1 = u16(payload, 3)
        val arg2 = u16(payload, 5)
        val reply: ByteArray = when {
            write && arg2 == 0x0002 -> { chunk = u16(payload, 7); ByteArray(0) }
            write && arg2 == 0x0008 -> {
                start = (0..3).fold(0L) { acc, i -> acc or ((payload[7 + i].toLong() and 0xFF) shl (8 * i)) }
                sectors = (0..3).fold(0L) { acc, i -> (acc shl 8) or (payload[11 + i].toLong() and 0xFF) }
                completed = 0
                ByteArray(0)
            }
            page == 0x14 -> readBlock(arg1)
            arg2 == 0x0202 -> directory()
            else -> error("comando inesperado")
        }
        val body = byteArrayOf(0) + reply
        val crc = CRC32().apply { update(body) }.value
        val frame = byteArrayOf((body.size shr 8).toByte(), body.size.toByte()) + body +
            ByteArray(4) { (crc shr (8 * (3 - it))).toByte() }
        if (page == 0x14 && corruptBlockOnce == arg1) {
            corruptBlockOnce = null
            frame[10] = (frame[10] + 1).toByte()
        }
        output = frame
    }

    private fun readBlock(block: Int): ByteArray {
        val count = minOf(4L, sectors - completed).coerceAtLeast(0)
        completed += count
        if (count == 0L) return ByteArray(0)
        val from = ((start + block * 4) * 512).toInt()
        return byteArrayOf((block shr 8).toByte(), block.toByte()) + card.copyOfRange(from, from + count.toInt() * 512)
    }

    private fun directory(): ByteArray {
        val page = files.drop(chunk * 16).take(16)
        val data = ByteArray(page.size * 32 + 2)
        page.forEachIndexed { i, size ->
            val name = "SPD_" + (chunk * 16 + i + 1).toString().padStart(4, '0') + "csv"
            name.encodeToByteArray().copyInto(data, i * 32)
            data[i * 32 + 28] = size.toByte()
            data[i * 32 + 29] = (size shr 8).toByte()
        }
        return data
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    override fun readAvailable(maxBytes: Int, timeoutMs: Int?): ByteArray {
        val n = minOf(maxBytes, output.size)
        return output.copyOfRange(0, n).also { output = output.copyOfRange(n, output.size) }
    }

    override fun receive(size: Int): ByteArray = readAvailable(size, null)
    override fun clearInputBuffer() { output = ByteArray(0) }
    override suspend fun connect() = Unit
    override fun disconnect() = Unit
    override fun isConnected() = true
    override fun getConnectionInfo() = "fake"
    override fun setOnConnectionStateChanged(callback: (Boolean) -> Unit) = Unit
    override fun setOnError(callback: (String) -> Unit) = Unit
}

class SdLogReaderTest {
    private val card = ByteArray(64 * 512) { (it * 31 + it / 512).toByte() }
    private val entry = SdLogEntry("SPD_0001.csv", startSector = 8, sizeBytes = 10_000, created = null)

    private fun download(firmware: FakeSdFirmware, offset: Long = 0): ByteArray = runBlocking {
        var result = ByteArray(0)
        val reader = SdLogReader(EcuProtocol(firmware), firmware::clearInputBuffer, retryDelayMs = 1)
        reader.download(entry, offset) { data, _ -> result += data }
        result
    }

    private val expected = card.copyOfRange(8 * 512, 8 * 512 + 10_000)

    @Test
    fun `downloads the exact file`() {
        assertContentEquals(expected, download(FakeSdFirmware(card, emptyList())))
    }

    @Test
    fun `a corrupted block does not lose the end of the file`() {
        val firmware = FakeSdFirmware(card, emptyList()).apply { corruptBlockOnce = 2 }
        assertContentEquals(expected, download(firmware))
    }

    @Test
    fun `resumes from an offset`() {
        assertContentEquals(expected.copyOfRange(4096, 10_000), download(FakeSdFirmware(card, emptyList()), 4096))
    }

    @Test
    fun `lists more than one directory chunk`() = runBlocking {
        val firmware = FakeSdFirmware(card, List(20) { 100 + it })
        val files = SdLogReader(EcuProtocol(firmware), firmware::clearInputBuffer).list()
        assertEquals(20, files.size)
        assertEquals("SPD_0020.csv", files.last().name)
        assertEquals(119L, files.last().sizeBytes)
    }
}
