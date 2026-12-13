package com.example.ui.vault.video

import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.vault.video.ChunkedVideoCrypto
import com.example.security.SessionManager
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Custom Media3 [DataSource] enabling Zero-Disk-Trace chunk-based streaming playback of encrypted vault videos.
 *
 * Streaming Architecture & Security Strategy:
 * 1. Detects format v2 (`AHVIDV2`) vs legacy v1 encrypted payloads cleanly.
 * 2. For v2 files, opens a random-access reader on disk and decrypts ONLY the chunk(s) required for the
 *    requested [DataSpec.position] (supporting seeking without loading the full video into memory).
 * 3. Keeps strictly at most 2 decrypted chunks in an in-memory LRU cache (`MAX_CACHED_CHUNKS = 2`).
 * 4. Evicts and zeroes the oldest decrypted chunk buffer BEFORE decrypting a new chunk.
 * 5. Zeroes all chunk buffers immediately on [close], player release, or vault lock.
 * 6. Preserves backward-compatible v1 playback for existing single-blob encrypted videos.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SecureVaultDataSource(
    private val itemId: String,
    private val storageService: StorageService,
    private val encryptionService: EncryptionService,
    private val isAuthorized: () -> Boolean = { true },
    private val onCloseCallback: ((SecureVaultDataSource) -> Unit)? = null
) : DataSource {

    companion object {
        const val MAX_CACHED_CHUNKS = 2
    }

    private val stateLock = Any()
    private val transferListeners = CopyOnWriteArrayList<TransferListener>()

    private var uri: Uri? = null
    private var lastOpenedDataSpec: DataSpec? = null
    private var bytesRemaining: Long = 0L
    private var readPosition: Long = 0L
    private var isOpened = false
    private var forceWiped = false

    // v2 chunked streaming state
    private var v2Header: ChunkedVideoCrypto.ChunkedVideoHeader? = null
    private var v2Raf: RandomAccessFile? = null
    private var v2FullBytesFallback: ByteArray? = null
    private val chunkCache = LinkedHashMap<Int, ByteArray>(4, 0.75f, true)
    private var peakCachedChunks = 0

    // v1 legacy single-buffer fallback state
    private var v1DecryptedBuffer: ByteArray? = null

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners.addIfAbsent(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        synchronized(stateLock) {
            if (forceWiped || !isAuthorized()) {
                wipeAndCloseLocked(markWiped = false)
                throw IOException("Vault session locked or player released")
            }
            if (isOpened) {
                closeUnlockedDataLocked()
            }
        }

        uri = dataSpec.uri
        transferListeners.forEach { it.onTransferInitializing(this, dataSpec, false) }

        var openedHeader: ChunkedVideoCrypto.ChunkedVideoHeader? = null
        var openedRaf: RandomAccessFile? = null
        var openedV2Fallback: ByteArray? = null
        var openedV1Buffer: ByteArray? = null

        try {
            if (storageService is StorageServiceImpl) {
                val file = runBlocking {
                    storageService.resolvePayloadFileForRead(itemId).getOrElse {
                        throw IOException("Failed to resolve encrypted payload for $itemId: ${it.message}", it)
                    }
                }
                val raf = RandomAccessFile(file, "r")
                try {
                    val fileLen = file.length()
                    val prefixLen = fileLen.coerceAtMost(ChunkedVideoCrypto.HEADER_SIZE_BYTES.toLong()).toInt()
                    val prefix = ByteArray(prefixLen)
                    if (prefixLen > 0) {
                        raf.seek(0L)
                        raf.readFully(prefix)
                    }
                    if (ChunkedVideoCrypto.isV2Magic(prefix)) {
                        openedHeader = ChunkedVideoCrypto.parseHeader(prefix, actualFileLength = fileLen)
                        openedRaf = raf
                    } else {
                        raf.close()
                        val fullV1 = runBlocking {
                            storageService.readEncryptedPayload(itemId).getOrElse {
                                throw IOException("Failed to read encrypted payload for $itemId: ${it.message}", it)
                            }
                        }
                        openedV1Buffer = runBlocking {
                            encryptionService.decrypt(fullV1).getOrElse {
                                throw IOException("Decryption failed for video $itemId: ${it.message}", it)
                            }
                        }
                    }
                } catch (e: Exception) {
                    runCatching { raf.close() }
                    openedV1Buffer?.fill(0)
                    throw e
                }
            } else {
                val fullPayload = runBlocking {
                    storageService.readEncryptedPayload(itemId).getOrElse {
                        throw IOException("Failed to read encrypted payload for $itemId: ${it.message}", it)
                    }
                }
                if (ChunkedVideoCrypto.isV2Magic(fullPayload)) {
                    openedHeader = ChunkedVideoCrypto.parseHeader(
                        fullPayload,
                        actualFileLength = fullPayload.size.toLong()
                    )
                    openedV2Fallback = fullPayload
                } else {
                    openedV1Buffer = runBlocking {
                        encryptionService.decrypt(fullPayload).getOrElse {
                            throw IOException("Decryption failed for video $itemId: ${it.message}", it)
                        }
                    }
                }
            }

            val totalLength = openedHeader?.originalLength ?: openedV1Buffer!!.size.toLong()
            if (dataSpec.position < 0L || dataSpec.position > totalLength) {
                runCatching { openedRaf?.close() }
                openedV1Buffer?.fill(0)
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }

            synchronized(stateLock) {
                if (forceWiped || !isAuthorized()) {
                    runCatching { openedRaf?.close() }
                    openedV1Buffer?.fill(0)
                    throw IOException("Vault session locked or player released")
                }

                v2Header = openedHeader
                v2Raf = openedRaf
                v2FullBytesFallback = openedV2Fallback
                v1DecryptedBuffer = openedV1Buffer
                readPosition = dataSpec.position
                bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                    dataSpec.length.coerceAtMost(totalLength - readPosition)
                } else {
                    totalLength - readPosition
                }
                isOpened = true
                lastOpenedDataSpec = dataSpec
            }

            transferListeners.forEach { it.onTransferStart(this, dataSpec, false) }
            return bytesRemaining
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed opening encrypted video stream for $itemId", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        val currentSpec: DataSpec?
        val bytesToReturn: Int
        synchronized(stateLock) {
            if (!isOpened || forceWiped || !isAuthorized()) {
                wipeAndCloseLocked(markWiped = false)
                throw IOException("SecureVaultDataSource is closed or vault session is locked")
            }
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            currentSpec = lastOpenedDataSpec

            val v1Buf = v1DecryptedBuffer
            if (v1Buf != null) {
                bytesToReturn = length.toLong().coerceAtMost(bytesRemaining).toInt()
                System.arraycopy(v1Buf, readPosition.toInt(), buffer, offset, bytesToReturn)
                readPosition += bytesToReturn
                bytesRemaining -= bytesToReturn
            } else {
                val header = v2Header ?: throw IOException("Video v2 header not initialized")
                val chunkIndex = (readPosition / header.chunkSize.toLong()).toInt()
                val offsetInChunk = (readPosition % header.chunkSize.toLong()).toInt()

                val chunkBytes = getOrDecryptChunkLocked(header, chunkIndex)
                val availableInChunk = chunkBytes.size - offsetInChunk
                if (availableInChunk <= 0) {
                    throw IOException("Chunk $chunkIndex offset $offsetInChunk exceeds chunk length ${chunkBytes.size}")
                }
                bytesToReturn = minOf(
                    length.toLong(),
                    bytesRemaining,
                    availableInChunk.toLong()
                ).toInt()

                System.arraycopy(chunkBytes, offsetInChunk, buffer, offset, bytesToReturn)
                readPosition += bytesToReturn
                bytesRemaining -= bytesToReturn
            }
        }

        if (currentSpec != null && bytesToReturn > 0) {
            transferListeners.forEach { it.onBytesTransferred(this, currentSpec, false, bytesToReturn) }
        }
        return bytesToReturn
    }

    private fun getOrDecryptChunkLocked(
        header: ChunkedVideoCrypto.ChunkedVideoHeader,
        chunkIndex: Int
    ): ByteArray {
        chunkCache[chunkIndex]?.let { return it }

        // Strictly evict and zero oldest chunk BEFORE decrypting/allocating the incoming chunk
        while (chunkCache.size >= MAX_CACHED_CHUNKS) {
            val eldestKey = chunkCache.entries.first().key
            val evicted = chunkCache.remove(eldestKey)
            evicted?.fill(0)
        }

        val raf = v2Raf
        val fallbackBytes = v2FullBytesFallback
        val decrypted = runBlocking {
            if (raf != null) {
                ChunkedVideoCrypto.readAndDecryptChunk(
                    raf = raf,
                    header = header,
                    fileId = itemId,
                    chunkIndex = chunkIndex,
                    encryptionService = encryptionService
                )
            } else if (fallbackBytes != null) {
                ChunkedVideoCrypto.decryptChunkFromBytes(
                    fullV2Bytes = fallbackBytes,
                    header = header,
                    fileId = itemId,
                    chunkIndex = chunkIndex,
                    encryptionService = encryptionService
                )
            } else {
                Result.failure(IOException("No backing payload source for chunk $chunkIndex"))
            }
        }.getOrElse { err ->
            throw IOException("Failed decrypting video chunk $chunkIndex for $itemId: ${err.message}", err)
        }

        if (forceWiped || !isAuthorized()) {
            decrypted.fill(0)
            wipeAndCloseLocked(markWiped = false)
            throw IOException("Vault session locked during chunk decryption")
        }

        while (chunkCache.size >= MAX_CACHED_CHUNKS) {
            val eldestKey = chunkCache.entries.first().key
            val evicted = chunkCache.remove(eldestKey)
            evicted?.fill(0)
        }

        chunkCache[chunkIndex] = decrypted
        if (chunkCache.size > peakCachedChunks) {
            peakCachedChunks = chunkCache.size
        }
        return decrypted
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val specToNotify: DataSpec?
        synchronized(stateLock) {
            specToNotify = if (isOpened) lastOpenedDataSpec else null
            closeUnlockedDataLocked()
        }
        if (specToNotify != null) {
            transferListeners.forEach { it.onTransferEnd(this, specToNotify, false) }
        }
        onCloseCallback?.invoke(this)
    }

    fun wipeAndClose() {
        val specToNotify: DataSpec?
        synchronized(stateLock) {
            specToNotify = if (isOpened) lastOpenedDataSpec else null
            wipeAndCloseLocked(markWiped = true)
        }
        if (specToNotify != null) {
            transferListeners.forEach { it.onTransferEnd(this, specToNotify, false) }
        }
        onCloseCallback?.invoke(this)
    }

    private fun wipeAndCloseLocked(markWiped: Boolean) {
        if (markWiped) {
            forceWiped = true
        }
        closeUnlockedDataLocked()
    }

    private fun closeUnlockedDataLocked() {
        isOpened = false
        lastOpenedDataSpec = null
        readPosition = 0L
        bytesRemaining = 0L

        chunkCache.values.forEach { it.fill(0) }
        chunkCache.clear()

        v1DecryptedBuffer?.fill(0)
        v1DecryptedBuffer = null

        runCatching { v2Raf?.close() }
        v2Raf = null
        v2Header = null
        v2FullBytesFallback = null
    }

    @VisibleForTesting
    internal fun cachedChunkCountForTesting(): Int = synchronized(stateLock) { chunkCache.size }

    @VisibleForTesting
    internal fun cachedChunkIndicesForTesting(): Set<Int> = synchronized(stateLock) { chunkCache.keys.toSet() }

    @VisibleForTesting
    internal fun peakCachedChunksForTesting(): Int = synchronized(stateLock) { peakCachedChunks }
}

/**
 * Factory for creating [SecureVaultDataSource] instances in Media3 ExoPlayer.
 * Tracks active data sources so releasing the player or locking the vault wipes all decrypted
 * chunk buffers immediately across active loader threads.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SecureVaultDataSourceFactory(
    private val itemId: String,
    private val storageService: StorageService,
    private val encryptionService: EncryptionService,
    private val sessionManager: SessionManager? = null
) : DataSource.Factory {

    private val closed = AtomicBoolean(false)
    private val activeDataSources = Collections.synchronizedSet(mutableSetOf<SecureVaultDataSource>())

    private val authCheck: () -> Boolean = {
        !closed.get() && (sessionManager == null ||
            (sessionManager.isApplicationSessionActive.value && sessionManager.isVaultSessionActive.value))
    }

    override fun createDataSource(): DataSource {
        val ds = SecureVaultDataSource(
            itemId = itemId,
            storageService = storageService,
            encryptionService = encryptionService,
            isAuthorized = authCheck,
            onCloseCallback = { activeDataSources.remove(it) }
        )
        if (closed.get()) {
            ds.wipeAndClose()
        } else {
            activeDataSources.add(ds)
        }
        return ds
    }

    fun releaseAndWipeAll() {
        closed.set(true)
        val snapshot = synchronized(activeDataSources) {
            activeDataSources.toList().also { activeDataSources.clear() }
        }
        snapshot.forEach { it.wipeAndClose() }
    }
}
