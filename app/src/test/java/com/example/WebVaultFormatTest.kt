package com.example

import com.example.data.webvault.WebVaultBase64
import com.example.data.webvault.WebVaultFormat
import com.example.data.webvault.WebVaultIndex
import com.example.data.webvault.WebVaultIndexEntry
import com.example.data.webvault.WebVaultIndexMerge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WebVaultFormatTest {

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length" }
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `website hello and empty AHF1 vectors decrypt exactly`() {
        val fileKey = WebVaultBase64.decode("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=")
        assertEquals(32, fileKey.size)

        val helloEncrypted = hexToBytes(
            "41484631001000006465666768696a6b45418ca57d07279bf512370eecd9e204" +
                "93ee818cc3e810768209d03baf8651617702bcc3"
        )
        val helloOut = ByteArrayOutputStream()
        val helloLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(helloEncrypted),
            output = helloOut,
            fileKey = fileKey
        )
        assertEquals(20L, helloLen)
        assertEquals("Hello Android Helper", helloOut.toString(Charsets.UTF_8.name()))

        val emptyEncrypted = hexToBytes(
            "41484631001000006465666768696a6b358fa390faa8ec2f76de265bc80e823d"
        )
        val emptyOut = ByteArrayOutputStream()
        val emptyLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(emptyEncrypted),
            output = emptyOut,
            fileKey = fileKey
        )
        assertEquals(0L, emptyLen)
        assertEquals(0, emptyOut.toByteArray().size)
    }

    @Test
    fun `website meta unwrap vector succeeds and wrong passphrase fails cleanly`() {
        val metaJson = """
            {
              "v": 1,
              "kdf": {
                "alg": "PBKDF2-SHA256",
                "iter": 600000,
                "salt": "yMnKy8zNzs/Q0dLT1NXW1w=="
              },
              "wrap": {
                "iv": "BwgJCgsMDQ4PEBES",
                "ct": "UcG9aviVLrioOuyU87XCtj61teu138YJKvv79ALAVXM1JHzikojOY37C7iZZELAw"
              },
              "rkdf": {
                "alg": "PBKDF2-SHA256",
                "iter": 200000,
                "salt": "yMnKy8zNzs/Q0dLT1NXW1w=="
              },
              "rwrap": {
                "iv": "BwgJCgsMDQ4PEBES",
                "ct": "UcG9aviVLrioOuyU87XCtj61teu138YJKvv79ALAVXM1JHzikojOY37C7iZZELAw"
              },
              "created": "2026-01-01T00:00:00.000Z"
            }
        """.trimIndent()

        val masterKey = WebVaultFormat.unwrapMasterKeyWithPassphrase(metaJson, "test-pass")
        assertEquals(
            "32333435363738393a3b3c3d3e3f404142434445464748494a4b4c4d4e4f5051",
            bytesToHex(masterKey)
        )

        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.unwrapMasterKeyWithPassphrase(metaJson, "wrong-pass")
        }
    }

    @Test
    fun `recovery code wrap normalizes O I L dashes and uses iter and salt from JSON`() {
        // Custom non-default iteration counts (not 600000/200000) to prove JSON values are respected
        val (meta, expectedMasterKey) = WebVaultFormat.createMeta(
            passphrase = "custom-pass-phrase",
            recoveryCode = "AB01-CD1E-FG12",
            passphraseIterations = 1200,
            recoveryIterations = 900,
            createdIso = "2026-02-02T12:34:56.000Z"
        )
        val serialized = WebVaultFormat.encodeMeta(meta)

        val unwrappedFromPass = WebVaultFormat.unwrapMasterKeyWithPassphrase(serialized, "custom-pass-phrase")
        assertArrayEquals(expectedMasterKey, unwrappedFromPass)

        // User types lowercase with O, I, L that normalize to 0, 1, 1 and no dashes or extra spaces
        val unwrappedFromRecovery = WebVaultFormat.unwrapMasterKeyWithRecoveryCode(
            serialized,
            "abo1 cdie fg12"
        )
        assertArrayEquals(expectedMasterKey, unwrappedFromRecovery)

        // Wrong recovery code fails cleanly
        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.unwrapMasterKeyWithRecoveryCode(serialized, "ZZZZ-ZZZZ-ZZZZ")
        }
    }

    @Test
    fun `website indexBinHex vector decodes to exact expected file entry`() {
        val masterKey = hexToBytes("32333435363738393a3b3c3d3e3f404142434445464748494a4b4c4d4e4f5051")
        val indexBin = hexToBytes(
            "414849311415161718191a1b1c1d1e1fef37dc664246461fcd90d64c89df71d8" +
                "0430cdcd40d6f9ea6a5d7a50ae764d3abed3b508dba13b4dedcb15e92871e78e" +
                "db75a29bceaab6e3a467e20e537ab85375c6d0785aadf5ac37eab075667dc978" +
                "883399fb7a95f46bb1474e1fd5770096c8ba83b1818864e4128a68de2388a676" +
                "364e8f0dae6106527848e40200e42945a59b9b04603d56e6f8d62a9f9842226e" +
                "961eb5a948f8f32c1411d879c0eca685f23f90195a65418a10a2d7561f09e681" +
                "f0d2d05799f84b94dc99"
        )

        val decoded = WebVaultFormat.decodeIndex(indexBin, masterKey)
        assertEquals(1, decoded.v)
        assertEquals(1, decoded.files.size)
        val entry = decoded.files.single()
        assertEquals("drive123", entry.id)
        assertEquals("hello.txt", entry.name)
        assertEquals("text/plain", entry.type)
        assertEquals(20L, entry.size)
        assertEquals(32, entry.decodeFileKey().size)
    }

    @Test
    fun `2_5 MiB multi-chunk streaming round trip and exact chunk-boundary round trip succeed`() {
        val fileKey = WebVaultFormat.generateRandomKey()
        val random = SecureRandom()

        // 2.5 MiB = 2 * 1 MiB + 0.5 MiB = 3 chunks
        val twoPointFiveMiB = (2.5 * 1024 * 1024).toInt()
        val plain = ByteArray(twoPointFiveMiB).also { random.nextBytes(it) }

        val encryptedOut = ByteArrayOutputStream()
        val stats = WebVaultFormat.encryptFileStream(
            input = ByteArrayInputStream(plain),
            output = encryptedOut,
            fileKey = fileKey
        )
        assertEquals(3L, stats.chunkCount)
        assertEquals(twoPointFiveMiB.toLong(), stats.plaintextBytes)
        assertEquals(16L + twoPointFiveMiB + (3L * 16L), stats.encryptedBytes)

        val encryptedBytes = encryptedOut.toByteArray()
        val decryptedOut = ByteArrayOutputStream()
        val decryptedLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(encryptedBytes),
            output = decryptedOut,
            fileKey = fileKey
        )
        assertEquals(twoPointFiveMiB.toLong(), decryptedLen)
        assertArrayEquals(plain, decryptedOut.toByteArray())

        // Exact 2 MiB boundary = 2 full chunks (no extra trailing empty chunk)
        val exactTwoMiB = 2 * WebVaultFormat.DEFAULT_CHUNK_SIZE_BYTES
        val exactPlain = ByteArray(exactTwoMiB).also { random.nextBytes(it) }
        val exactEncOut = ByteArrayOutputStream()
        val exactStats = WebVaultFormat.encryptFileStream(
            input = ByteArrayInputStream(exactPlain),
            output = exactEncOut,
            fileKey = fileKey
        )
        assertEquals(2L, exactStats.chunkCount)
        val exactDecOut = ByteArrayOutputStream()
        val exactDecLen = WebVaultFormat.decryptFileStream(
            input = ByteArrayInputStream(exactEncOut.toByteArray()),
            output = exactDecOut,
            fileKey = fileKey
        )
        assertEquals(exactTwoMiB.toLong(), exactDecLen)
        assertArrayEquals(exactPlain, exactDecOut.toByteArray())
    }

    @Test
    fun `swapping chunks cutting off last chunk and flipping one byte all fail cleanly`() {
        val fileKey = WebVaultFormat.generateRandomKey()
        val plain = ByteArray((2.5 * 1024 * 1024).toInt()).also { SecureRandom().nextBytes(it) }
        val encOut = ByteArrayOutputStream()
        WebVaultFormat.encryptFileStream(ByteArrayInputStream(plain), encOut, fileKey)
        val encrypted = encOut.toByteArray()

        val headerLen = WebVaultFormat.FILE_HEADER_SIZE_BYTES
        val fullEncChunkLen = WebVaultFormat.DEFAULT_CHUNK_SIZE_BYTES + WebVaultFormat.GCM_TAG_SIZE_BYTES

        // 1. Swap chunk 0 and chunk 1
        val swapped = encrypted.copyOf()
        val chunk0Start = headerLen
        val chunk1Start = headerLen + fullEncChunkLen
        val tmp = swapped.copyOfRange(chunk0Start, chunk0Start + fullEncChunkLen)
        System.arraycopy(swapped, chunk1Start, swapped, chunk0Start, fullEncChunkLen)
        System.arraycopy(tmp, 0, swapped, chunk1Start, fullEncChunkLen)
        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.decryptFileStream(ByteArrayInputStream(swapped), ByteArrayOutputStream(), fileKey)
        }

        // 2. Cut off the last chunk (chunk 2) so stream ends right after chunk 1:
        //    must fail because chunk 1 AAD had final=0 whereas truncation checks final=1
        val truncated = encrypted.copyOfRange(0, headerLen + 2 * fullEncChunkLen)
        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.decryptFileStream(ByteArrayInputStream(truncated), ByteArrayOutputStream(), fileKey)
        }

        // 3. Flip one byte in header -> fails AAD / header validation
        val flippedHeader = encrypted.copyOf()
        flippedHeader[10] = (flippedHeader[10].toInt() xor 0x01).toByte()
        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.decryptFileStream(ByteArrayInputStream(flippedHeader), ByteArrayOutputStream(), fileKey)
        }

        // 4. Flip one byte in chunk payload/tag -> fails GCM authentication
        val flippedBody = encrypted.copyOf()
        val midPos = encrypted.size / 2
        flippedBody[midPos] = (flippedBody[midPos].toInt() xor 0x80).toByte()
        assertThrows(GeneralSecurityException::class.java) {
            WebVaultFormat.decryptFileStream(ByteArrayInputStream(flippedBody), ByteArrayOutputStream(), fileKey)
        }
    }

    @Test
    fun `index encode decode round trip preserves unknown fields uses fresh IV and merge keeps existing entries`() {
        val masterKey = WebVaultFormat.generateRandomKey()
        val rawIndexJson = """
            {
              "v": 1,
              "vaultNote": "keep-top-level-unknown",
              "revision": 42,
              "files": [
                {
                  "id": "file-1",
                  "name": "doc.pdf",
                  "type": "application/pdf",
                  "size": 1234,
                  "added": "2026-01-10T10:00:00.000Z",
                  "k": "${WebVaultBase64.encode(WebVaultFormat.generateRandomKey())}",
                  "tags": ["tax", "2026"],
                  "pinned": true
                }
              ]
            }
        """.trimIndent()

        val parsed = WebVaultFormat.decodeIndexJson(rawIndexJson)
        val encodedA = WebVaultFormat.encodeIndex(parsed, masterKey)
        val encodedB = WebVaultFormat.encodeIndex(parsed, masterKey)

        // Fresh random 12-byte IV on every write (bytes 4..15 after "AHI1")
        val ivA = encodedA.copyOfRange(4, 16)
        val ivB = encodedB.copyOfRange(4, 16)
        assertFalse(ivA.contentEquals(ivB))

        val decoded = WebVaultFormat.decodeIndex(encodedA, masterKey)
        assertEquals(parsed, decoded)

        // Re-encoding preserves unknown fields both at top level and on entries
        val reserializedJson = WebVaultFormat.encodeIndexJson(decoded)
        assertTrue(reserializedJson.contains("\"vaultNote\":\"keep-top-level-unknown\""))
        assertTrue(reserializedJson.contains("\"revision\":42"))
        assertTrue(reserializedJson.contains("\"pinned\":true"))
        assertTrue(reserializedJson.contains("\"tax\""))

        // Merge adds new entries without dropping existing entries (and handles id updates)
        val newEntry = WebVaultIndexEntry(
            id = "file-2",
            name = "photo.jpg",
            type = "image/jpeg",
            size = 9876L,
            added = "2026-01-11T12:00:00.000Z",
            keyB64 = WebVaultBase64.encode(WebVaultFormat.generateRandomKey())
        )
        val mergedBin = WebVaultIndexMerge.mergeIntoEncryptedIndex(
            existingIndexBin = encodedA,
            masterKey = masterKey,
            entriesToAdd = listOf(newEntry)
        )
        val merged: WebVaultIndex = WebVaultFormat.decodeIndex(mergedBin, masterKey)
        assertEquals(listOf("file-1", "file-2"), merged.files.map { it.id })
        assertTrue(WebVaultFormat.encodeIndexJson(merged).contains("\"vaultNote\":\"keep-top-level-unknown\""))
        assertTrue(merged.files.first { it.id == "file-1" }.unknownFieldsJson.contains("\"pinned\":true"))
    }
}
