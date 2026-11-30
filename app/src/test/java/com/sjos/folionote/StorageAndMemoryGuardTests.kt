package com.sjos.folionote

import com.sjos.folionote.engine.document.BoundedZipEntryInputStream
import com.sjos.folionote.engine.document.readBoundedZipEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class StorageAndMemoryGuardTests {

    private fun zipWithEntry(payload: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(payload)
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    @Test
    fun entryUnderTheLimitIsReadExactly() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val zip = ZipInputStream(ByteArrayInputStream(zipWithEntry(payload)))
        zip.nextEntry
        assertArrayEquals(payload, readBoundedZipEntry(zip, maxBytes = 8192))
    }

    @Test
    fun entryExactlyAtTheLimitIsReadWithoutTruncationOrError() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        ZipInputStream(ByteArrayInputStream(zipWithEntry(payload))).use { zip ->
            zip.nextEntry
            assertArrayEquals(payload, readBoundedZipEntry(zip, maxBytes = payload.size.toLong()))
        }
    }

    @Test
    fun streamingLimitCountsSingleByteBulkAndSkippedReadsTogether() {
        val input = ByteArrayInputStream(ByteArray(100) { 42 })
        val bounded = BoundedZipEntryInputStream(input, maxBytes = 8)
        assertEquals(42, bounded.read())
        assertEquals(3, bounded.read(ByteArray(3)))
        assertEquals(2L, bounded.skip(2))
        assertEquals(2, bounded.read(ByteArray(16), 4, 10))
        assertEquals(0, bounded.read(ByteArray(0)))
        val error = assertThrows(IOException::class.java) { bounded.read() }
        assertTrue(error.message.orEmpty().contains("grande demais"))
        // Only one extra byte is probed, regardless of how much data follows the limit.
        assertEquals(91, input.available())
    }

    @Test
    fun bulkReadRejectsOneByteOverLimitInsteadOfReturningEof() {
        val bounded = BoundedZipEntryInputStream(ByteArrayInputStream(ByteArray(9)), maxBytes = 8)
        assertEquals(8, bounded.read(ByteArray(32)))
        assertThrows(IOException::class.java) { bounded.read(ByteArray(32)) }
    }

    @Test
    fun emptyEntryIsAllowedAtZeroLimitButNonemptyEntryIsNot() {
        val empty = BoundedZipEntryInputStream(ByteArrayInputStream(ByteArray(0)), maxBytes = 0)
        assertEquals(-1, empty.read())
        val nonempty = BoundedZipEntryInputStream(ByteArrayInputStream(byteArrayOf(1)), maxBytes = 0)
        assertThrows(IOException::class.java) { nonempty.read() }
    }

    @Test
    fun entryOverTheLimitFailsCleanlyInsteadOfExhaustingMemory() {
        val payload = ByteArray(64 * 1024) { 7 }
        val zip = ZipInputStream(ByteArrayInputStream(zipWithEntry(payload)))
        zip.nextEntry
        try {
            readBoundedZipEntry(zip, maxBytes = 16 * 1024)
            fail("esperado IOException para entrada acima do limite")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("grande demais"))
        }
    }
}
