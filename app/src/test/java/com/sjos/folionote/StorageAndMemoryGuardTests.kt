package com.sjos.folionote

import com.sjos.folionote.engine.document.readBoundedZipEntry
import org.junit.Assert.assertArrayEquals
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
