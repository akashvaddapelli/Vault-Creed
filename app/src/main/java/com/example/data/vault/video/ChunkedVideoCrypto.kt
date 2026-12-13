package com.example.data.vault.video

import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.model.StorageError
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Chunked AES-256-GCM container format (v2) for streaming vault video encryption & random-access playback.
 *
 * Binary layout (all integers big-endian):
 * - Header (28 bytes):
 *   - 8 bytes: magic ("AHVIDV2\0")
 *   - 4 bytes: format version (2)
 *   - 4 bytes: plaintext chunk size in bytes (default 1 MiB)
 *   - 4 bytes: chunk count
 *   - 8 bytes: original plaintext length in bytes
 * - Chunks [0 .. chunkCount - 1]:
 *   - Each chunk is AES-256-GCM encrypted via [EncryptionService.encryptWithAad] using a fresh random 12-byte IV,
 *     16-byte authentication tag, and AAD binding (domain separator + chunkIndex + fileId).
 *   - Every non-final chunk has plaintext length `chunkSize` (encrypted length `chunkSize + 28`).
 *   - Final chunk has plaintext length `1 .. chunkSize` (encrypted length `plainLen + 28`).
 */
object ChunkedVideoCrypto {

    val MAGIC_BYTES = byteArrayOf(
        'A'.code.toByte(),
        'H'.code.toByte(),
        'V'.code.toByte(),
        'I'.code.toByte(),
        'D'.code.toByte(),
        'V'.code.toByte(),
        '2'.code.toByte(),
        0
    )

    const val FORMAT_VERSION_V2 = 2
    const val DEFAULT_CHUNK_SIZE_BYTES = 1024 * 1024 // 1 MiB
    const val MAX_ALLOWED_CHUNK_SIZE_BYTES = 16 * 1024 * 1024 // 16 MiB sanity limit
    const val HEADER_SIZE_BYTES = 28
    const val GCM_IV_SIZE_BYTES = 12
    const val GCM_TAG_SIZE_BYTES = 16
    const val CHUNK_CRYPTO_OVERHEAD_BYTES = GCM_IV_SIZE_BYTES + GCM_TAG_SIZE_BYTES

    data class ChunkedVideoHeader(
        val version: Int,
        val chunkSize: Int,
        val chunkCount: Int,
        val originalLength: Long
    ) {
        fun expectedPlaintextLength(chunkIndex: Int): Int {
            require(chunkIndex in 0 until chunkCount) {
                "Chunk index $chunkIndex out of bounds [0, $chunkCount)"
            }
            return if (chunkIndex < chunkCount - 1) {
                chunkSize
            } else {
                (originalLength - chunkIndex.toLong() * chunkSize.toLong()).toInt()
            }
        }

        fun chunkFileOffset(chunkIndex: Int): Long {
            require(chunkIndex in 0 until chunkCount) {
                "Chunk index $chunkIndex out of bounds [0, $chunkCount)"
            }
            return HEADER_SIZE_BYTES.toLong() +
                chunkIndex.toLong() * (chunkSize.toLong() + CHUNK_CRYPTO_OVERHEAD_BYTES.toLong())
        }

        fun expectedEncryptedChunkLength(chunkIndex: Int): Int {
            return expectedPlaintextLength(chunkIndex) + CHUNK_CRYPTO_OVERHEAD_BYTES
        }

        fun expectedTotalEncryptedFileLength(): Long {
            return HEADER_SIZE_BYTES.toLong() +
                originalLength +
                chunkCount.toLong() * CHUNK_CRYPTO_OVERHEAD_BYTES.toLong()
        }
    }

    data class ChunkedEncryptionResult(
        val header: ChunkedVideoHeader,
        val sha256Hex: String
    )

    fun isV2Magic(prefix: ByteArray): Boolean {
        if (prefix.size < MAGIC_BYTES.size) return false
        for (i in MAGIC_BYTES.indices) {
            if (prefix[i] != MAGIC_BYTES[i]) return false
        }
        return true
    }

    fun isV2File(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < HEADER_SIZE_BYTES) return false
        return try {
            val prefix = ByteArray(MAGIC_BYTES.size)
            FileInputStream(file).use { input ->
                var readTotal = 0
                while (readTotal < prefix.size) {
                    val n = input.read(prefix, readTotal, prefix.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                readTotal == MAGIC_BYTES.size && isV2Magic(prefix)
            }
        } catch (_: Exception) {
            false
        }
    }

    fun encodeHeader(header: ChunkedVideoHeader): ByteArray {
        return ByteBuffer.allocate(HEADER_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC_BYTES)
            .putInt(header.version)
            .putInt(header.chunkSize)
            .putInt(header.chunkCount)
            .putLong(header.originalLength)
            .array()
    }

    fun parseHeader(headerBytes: ByteArray, actualFileLength: Long? = null): ChunkedVideoHeader {
        if (headerBytes.size < HEADER_SIZE_BYTES || !isV2Magic(headerBytes)) {
            throw IOException("Invalid or missing v2 video header")
        }
        val buf = ByteBuffer.wrap(headerBytes, MAGIC_BYTES.size, HEADER_SIZE_BYTES - MAGIC_BYTES.size)
            .order(ByteOrder.BIG_ENDIAN)
        val version = buf.int
        val chunkSize = buf.int
        val chunkCount = buf.int
        val originalLength = buf.long

        if (version != FORMAT_VERSION_V2) {
            throw IOException("Unsupported chunked video format version: $version")
        }
        if (chunkSize !in 1..MAX_ALLOWED_CHUNK_SIZE_BYTES) {
            throw IOException("Invalid chunk size in v2 header: $chunkSize")
        }
        if (originalLength < 0L || chunkCount < 0) {
            throw IOException("Invalid length/chunkCount in v2 header: length=$originalLength, chunks=$chunkCount")
        }
        val expectedChunkCount = if (originalLength == 0L) {
            0L
        } else {
            (originalLength + chunkSize.toLong() - 1L) / chunkSize.toLong()
        }
        if (chunkCount.toLong() != expectedChunkCount) {
            throw IOException(
                "Corrupt v2 header: chunkCount=$chunkCount does not match expected=$expectedChunkCount for length=$originalLength"
            )
        }

        val header = ChunkedVideoHeader(
            version = version,
            chunkSize = chunkSize,
            chunkCount = chunkCount,
            originalLength = originalLength
        )

        if (actualFileLength != null && actualFileLength != header.expectedTotalEncryptedFileLength()) {
            throw IOException(
                "Truncated or modified v2 video file: actual=$actualFileLength, expected=${header.expectedTotalEncryptedFileLength()}"
            )
        }
        return header
    }

    fun readHeaderFromFile(file: File): ChunkedVideoHeader {
        if (!file.exists() || !file.isFile) {
            throw IOException("Encrypted video file not found: ${file.name}")
        }
        val headerBytes = ByteArray(HEADER_SIZE_BYTES)
        FileInputStream(file).use { input ->
            var readTotal = 0
            while (readTotal < HEADER_SIZE_BYTES) {
                val n = input.read(headerBytes, readTotal, HEADER_SIZE_BYTES - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            if (readTotal < HEADER_SIZE_BYTES) {
                throw IOException("File too short for v2 video header")
            }
        }
        return parseHeader(headerBytes, actualFileLength = file.length())
    }

    fun buildChunkAad(fileId: String, chunkIndex: Int): ByteArray {
        val fileIdBytes = fileId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(MAGIC_BYTES.size + 4 + 4 + fileIdBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC_BYTES)
            .putInt(chunkIndex)
            .putInt(fileIdBytes.size)
            .put(fileIdBytes)
            .array()
    }

    /**
     * Encrypts [inputStream] chunk-by-chunk into [outputFile] using format v2,
     * keeping at most one plaintext chunk buffer and one ciphertext chunk buffer in memory.
     */
    suspend fun encryptStreamToFile(
        inputStream: InputStream,
        outputFile: File,
        fileId: String,
        encryptionService: EncryptionService,
        chunkSize: Int = DEFAULT_CHUNK_SIZE_BYTES
    ): Result<ChunkedEncryptionResult> {
        require(chunkSize in 1..MAX_ALLOWED_CHUNK_SIZE_BYTES) { "Invalid chunkSize: $chunkSize" }
        val chunkBuffer = ByteArray(chunkSize)
        val digest = MessageDigest.getInstance("SHA-256")
        var chunkIndex = 0
        var totalPlaintextLength = 0L

        return try {
            outputFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            RandomAccessFile(outputFile, "rw").use { raf ->
                raf.setLength(0L)
                // Reserve space for header; written atomically once total length & chunk count are known
                raf.write(ByteArray(HEADER_SIZE_BYTES))

                while (true) {
                    var bytesInChunk = 0
                    while (bytesInChunk < chunkSize) {
                        val read = inputStream.read(chunkBuffer, bytesInChunk, chunkSize - bytesInChunk)
                        if (read == -1) break
                        bytesInChunk += read
                    }
                    if (bytesInChunk == 0) break

                    digest.update(chunkBuffer, 0, bytesInChunk)

                    val plainSlice = if (bytesInChunk == chunkBuffer.size) {
                        chunkBuffer
                    } else {
                        chunkBuffer.copyOf(bytesInChunk)
                    }

                    val aad = buildChunkAad(fileId, chunkIndex)
                    val encResult = try {
                        encryptionService.encryptWithAad(plainSlice, aad)
                    } finally {
                        if (plainSlice !== chunkBuffer) {
                            plainSlice.fill(0)
                        }
                        chunkBuffer.fill(0, 0, bytesInChunk)
                    }

                    val encryptedChunk = encResult.getOrElse { err ->
                        throw IOException("Chunk $chunkIndex encryption failed: ${err.message}", err)
                    }

                    try {
                        val expectedEncSize = bytesInChunk + CHUNK_CRYPTO_OVERHEAD_BYTES
                        if (encryptedChunk.size != expectedEncSize) {
                            throw IOException(
                                "Encrypted chunk $chunkIndex size mismatch: got ${encryptedChunk.size}, expected $expectedEncSize"
                            )
                        }
                        raf.write(encryptedChunk)
                    } finally {
                        encryptedChunk.fill(0)
                    }

                    chunkIndex++
                    totalPlaintextLength += bytesInChunk
                }

                val header = ChunkedVideoHeader(
                    version = FORMAT_VERSION_V2,
                    chunkSize = chunkSize,
                    chunkCount = chunkIndex,
                    originalLength = totalPlaintextLength
                )
                raf.seek(0L)
                raf.write(encodeHeader(header))

                val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
                Result.success(ChunkedEncryptionResult(header = header, sha256Hex = sha256Hex))
            }
        } catch (e: Exception) {
            runCatching { outputFile.delete() }
            Result.failure(StorageError.CorruptedData("Streaming video encryption failed: ${e.message}", e))
        } finally {
            chunkBuffer.fill(0)
        }
    }

    /**
     * Fallback streaming encryption into memory only when [com.example.data.storage.contract.StorageService]
     * is an in-memory test double rather than [com.example.data.storage.impl.StorageServiceImpl].
     */
    suspend fun encryptStreamToByteArray(
        inputStream: InputStream,
        fileId: String,
        encryptionService: EncryptionService,
        chunkSize: Int = DEFAULT_CHUNK_SIZE_BYTES
    ): Result<Pair<ByteArray, ChunkedEncryptionResult>> {
        val tempFile = File.createTempFile("chunk_vid_mem_", ".tmp")
        return try {
            val res = encryptStreamToFile(inputStream, tempFile, fileId, encryptionService, chunkSize)
                .getOrElse { return Result.failure(it) }
            Result.success(tempFile.readBytes() to res)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    suspend fun readAndDecryptChunk(
        raf: RandomAccessFile,
        header: ChunkedVideoHeader,
        fileId: String,
        chunkIndex: Int,
        encryptionService: EncryptionService
    ): Result<ByteArray> {
        if (chunkIndex !in 0 until header.chunkCount) {
            return Result.failure(
                StorageError.CorruptedData("Requested chunk $chunkIndex out of bounds [0, ${header.chunkCount})")
            )
        }
        val expectedPlainLen = header.expectedPlaintextLength(chunkIndex)
        val expectedEncLen = header.expectedEncryptedChunkLength(chunkIndex)
        val offset = header.chunkFileOffset(chunkIndex)

        val encBuffer = ByteArray(expectedEncLen)
        return try {
            synchronized(raf) {
                raf.seek(offset)
                raf.readFully(encBuffer)
            }
            val aad = buildChunkAad(fileId, chunkIndex)
            val decrypted = encryptionService.decryptWithAad(encBuffer, aad).getOrElse { err ->
                return Result.failure(
                    StorageError.CorruptedData("Chunk $chunkIndex authentication/decryption failed", err)
                )
            }
            if (decrypted.size != expectedPlainLen) {
                decrypted.fill(0)
                return Result.failure(
                    StorageError.CorruptedData(
                        "Chunk $chunkIndex plaintext length mismatch: got ${decrypted.size}, expected $expectedPlainLen"
                    )
                )
            }
            Result.success(decrypted)
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("Failed reading encrypted chunk $chunkIndex", e))
        } finally {
            encBuffer.fill(0)
        }
    }

    suspend fun decryptChunkFromBytes(
        fullV2Bytes: ByteArray,
        header: ChunkedVideoHeader,
        fileId: String,
        chunkIndex: Int,
        encryptionService: EncryptionService
    ): Result<ByteArray> {
        if (chunkIndex !in 0 until header.chunkCount) {
            return Result.failure(
                StorageError.CorruptedData("Requested chunk $chunkIndex out of bounds [0, ${header.chunkCount})")
            )
        }
        val offsetLong = header.chunkFileOffset(chunkIndex)
        val expectedPlainLen = header.expectedPlaintextLength(chunkIndex)
        val expectedEncLen = header.expectedEncryptedChunkLength(chunkIndex)
        if (offsetLong + expectedEncLen > fullV2Bytes.size.toLong()) {
            return Result.failure(StorageError.CorruptedData("Chunk $chunkIndex truncated"))
        }
        val offset = offsetLong.toInt()
        val encBuffer = fullV2Bytes.copyOfRange(offset, offset + expectedEncLen)
        return try {
            val aad = buildChunkAad(fileId, chunkIndex)
            val decrypted = encryptionService.decryptWithAad(encBuffer, aad).getOrElse { err ->
                return Result.failure(
                    StorageError.CorruptedData("Chunk $chunkIndex authentication/decryption failed", err)
                )
            }
            if (decrypted.size != expectedPlainLen) {
                decrypted.fill(0)
                return Result.failure(
                    StorageError.CorruptedData(
                        "Chunk $chunkIndex plaintext length mismatch: got ${decrypted.size}, expected $expectedPlainLen"
                    )
                )
            }
            Result.success(decrypted)
        } finally {
            encBuffer.fill(0)
        }
    }

    /**
     * Verifies every chunk of a v2 file and computes the SHA-256 hex digest of the plaintext
     * in a streaming pass (at most 1 decrypted chunk in RAM).
     */
    suspend fun verifyAndHashV2File(
        file: File,
        fileId: String,
        encryptionService: EncryptionService,
        algorithm: String = "SHA-256"
    ): Result<String> {
        return try {
            val header = readHeaderFromFile(file)
            val digest = MessageDigest.getInstance(algorithm)
            RandomAccessFile(file, "r").use { raf ->
                for (chunkIndex in 0 until header.chunkCount) {
                    val plainChunk = readAndDecryptChunk(
                        raf = raf,
                        header = header,
                        fileId = fileId,
                        chunkIndex = chunkIndex,
                        encryptionService = encryptionService
                    ).getOrElse { return Result.failure(it) }
                    try {
                        digest.update(plainChunk)
                    } finally {
                        plainChunk.fill(0)
                    }
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            Result.success(hex)
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("V2 file verification failed for $fileId", e))
        }
    }

    /**
     * Streams decrypted plaintext chunks from a v2 file directly to [outputStream],
     * keeping at most one chunk in memory at a time.
     */
    suspend fun decryptV2FileToStream(
        file: File,
        fileId: String,
        outputStream: OutputStream,
        encryptionService: EncryptionService
    ): Result<Unit> {
        return try {
            val header = readHeaderFromFile(file)
            RandomAccessFile(file, "r").use { raf ->
                for (chunkIndex in 0 until header.chunkCount) {
                    val plainChunk = readAndDecryptChunk(
                        raf = raf,
                        header = header,
                        fileId = fileId,
                        chunkIndex = chunkIndex,
                        encryptionService = encryptionService
                    ).getOrElse { return Result.failure(it) }
                    try {
                        outputStream.write(plainChunk)
                    } finally {
                        plainChunk.fill(0)
                    }
                }
            }
            outputStream.flush()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("Streaming v2 decryption failed for $fileId", e))
        }
    }

    suspend fun decryptV2BytesToByteArray(
        fullV2Bytes: ByteArray,
        fileId: String,
        encryptionService: EncryptionService
    ): Result<ByteArray> {
        return try {
            val header = parseHeader(fullV2Bytes, actualFileLength = fullV2Bytes.size.toLong())
            val baos = ByteArrayOutputStream(header.originalLength.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            for (chunkIndex in 0 until header.chunkCount) {
                val plainChunk = decryptChunkFromBytes(
                    fullV2Bytes = fullV2Bytes,
                    header = header,
                    fileId = fileId,
                    chunkIndex = chunkIndex,
                    encryptionService = encryptionService
                ).getOrElse { return Result.failure(it) }
                try {
                    baos.write(plainChunk)
                } finally {
                    plainChunk.fill(0)
                }
            }
            Result.success(baos.toByteArray())
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("V2 byte decryption failed for $fileId", e))
        }
    }
}
