package com.protonp.ot.io

import com.protonp.ot.core.ProtonpError
import com.protonp.ot.core.ProtonpLogger
import com.protonp.ot.core.ProtonpResult
import com.protonp.ot.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okio.HashingSource
import okio.blackholeSink
import okio.buffer
import okio.source
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Okio-backed streaming SHA-256 verifier.
 *
 * `HashingSource` computes the digest as bytes flow through, so a file can
 * be hashed in one pass. [hashingSink] hashes bytes as they are written, so
 * the receiver needs no extra pass after reconstruction.
 */
@Singleton
class Sha256VerifierImpl @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val logger: ProtonpLogger,
) : Sha256Verifier {

    override suspend fun hashSource(source: FileSource): ProtonpResult<String> =
        withContext(ioDispatcher) {
            runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                val tmp = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = source.read(tmp)
                    if (n < 0) break
                    digest.update(tmp, 0, n)
                }
                digest.digest().toHex()
            }.fold(
                onSuccess = { ProtonpResult.Success(it) },
                onFailure = {
                    logger.e(TAG, "hashSource failed", it)
                    ProtonpResult.Failure(ProtonpError.FileReadFailed(it.message ?: "hash"), it)
                },
            )
        }

    override suspend fun hashFile(file: File): ProtonpResult<String> =
        withContext(ioDispatcher) {
            runCatching {
                file.source().use { raw ->
                    HashingSource.sha256(raw).use { hashing ->
                        hashing.buffer().readAll(blackholeSink())
                        hashing.hash.hex()
                    }
                }
            }.fold(
                onSuccess = { ProtonpResult.Success(it) },
                onFailure = {
                    logger.e(TAG, "hashFile failed for ${file.name}", it)
                    ProtonpResult.Failure(ProtonpError.FileReadFailed(it.message ?: "hashFile"), it)
                },
            )
        }

    override fun hashingSink(delegate: FileSink): HashingFileSink =
        OkioHashingFileSink(delegate)

    override fun constantTimeEquals(expectedHex: String, actualHex: String): Boolean {
        if (expectedHex.length != actualHex.length) return false
        val a = expectedHex.lowercase().toByteArray(Charsets.US_ASCII)
        val b = actualHex.lowercase().toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(a, b)
    }

    /** Hashes every byte written through it; the digest is final after [close]. */
    private class OkioHashingFileSink(
        private val delegate: FileSink,
    ) : HashingFileSink {

        private val digest = MessageDigest.getInstance("SHA-256")
        private var closed = false
        private var hexDigest = ""

        override val uri get() = delegate.uri

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            digest.update(buffer, offset, length)
            delegate.write(buffer, offset, length)
        }

        override suspend fun flush() = delegate.flush()

        override fun digestHex(): String {
            check(closed) { "digestHex() called before close()" }
            return hexDigest
        }

        override fun close() {
            if (closed) return
            closed = true
            runCatching { delegate.close() }
            hexDigest = digest.digest().joinToString(separator = "") { "%02x".format(it) }
        }
    }

    private fun ByteArray.toHex(): String {
        val out = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        private const val TAG = "Sha256Verifier"
        private const val BUFFER_BYTES = 64 * 1024
    }
}
