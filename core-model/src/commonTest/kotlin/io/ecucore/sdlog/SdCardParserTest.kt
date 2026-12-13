package io.ecucore.sdlog

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SdCardParserTest {
    @Test
    fun `status with no files wraps back to zero`() {
        val data = ByteArray(16)
        data[0] = 0x4F
        data[2] = 2
        data[8] = 0xFF.toByte()
        data[9] = 0xFF.toByte()
        val status = SdCardParser.parseStatus(data)
        assertEquals(0, status.fileCount)
        assertEquals(512, status.sectorSize)
        assertEquals(true, status.present && status.ready && status.logging)
    }

    @Test
    fun `directory entry`() {
        val data = ByteArray(34)
        "SPD_0007csv".encodeToByteArray().copyInto(data)
        val date = ((2026 - 1980) shl 9) or (12 shl 5) or 10
        val time = (14 shl 11) or (32 shl 5)
        data[14] = time.toByte(); data[15] = (time shr 8).toByte()
        data[16] = date.toByte(); data[17] = (date shr 8).toByte()
        data[18] = 0x78; data[19] = 0x56; data[20] = 0x34; data[21] = 0x12
        data[28] = 0x80.toByte(); data[29] = 0x96.toByte(); data[30] = 0x98.toByte()
        val entry = SdCardParser.parseDirectory(data).single()
        assertEquals("SPD_0007.csv", entry.name)
        assertEquals(0x12345678L, entry.startSector)
        assertEquals(10_000_000L, entry.sizeBytes)
        assertEquals(SdTimestamp(2026, 12, 10, 14, 32), entry.created)
    }

    @Test
    fun `unset clock gives no date`() {
        val data = ByteArray(34)
        assertNull(SdCardParser.parseDirectory(data).single().created)
    }
}
