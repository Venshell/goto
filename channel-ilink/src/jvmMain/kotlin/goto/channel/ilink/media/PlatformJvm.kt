package goto.channel.ilink.media

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists

/** JVM actual：java.nio 实现（atomic write = temp file + ATOMIC_MOVE）。 */
internal actual object PlatformFiles {
    actual fun exists(path: String): Boolean = Files.isRegularFile(Path.of(path))

    actual fun mkdirs(path: String): Boolean = Path.of(path).let { Files.createDirectories(it) != null }

    actual fun writeBytesAtomic(path: String, bytes: ByteArray) {
        val target = Path.of(path)
        Files.createDirectories(target.parent)
        val tmp = createTempFile(directory = target.parent, prefix = ".${target.fileName}-", suffix = ".tmp")
        try {
            Files.write(
                tmp,
                bytes,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.SYNC,
            )
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.deleteIfExists()
        }
    }

    actual fun readBytes(path: String): ByteArray = Files.readAllBytes(Path.of(path))

    actual fun delete(path: String): Boolean = Files.deleteIfExists(Path.of(path))

    actual fun joinPath(base: String, vararg parts: String): String {
        var p = Path.of(base)
        for (part in parts) p = p.resolve(part)
        return p.toString()
    }

    actual fun basename(path: String): String = Path.of(path).fileName?.toString() ?: ""

    actual fun sizeOf(path: String): Long = Files.size(Path.of(path))
}

internal actual fun nowEpochMs(): Long = System.currentTimeMillis()

private val ISO_UTC: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

internal actual fun nowIsoUtc(): String = ISO_UTC.format(Instant.now())

/**
 * JVM actual：javax.crypto AES/ECB/PKCS5Padding。
 * 16 字节块上 PKCS5Padding 与 PKCS7 填充字节序列完全一致（块长 ≤255 的 PKCS7 在 16 块下即 PKCS5 语义）。
 */
actual object AesEcb {
    private const val TRANSFORMATION = "AES/ECB/PKCS5Padding"

    actual fun encrypt(plaintext: ByteArray, key: ByteArray): ByteArray {
        requireKey(key)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(plaintext)
    }

    actual fun decrypt(ciphertext: ByteArray, key: ByteArray): ByteArray {
        requireKey(key)
        if (ciphertext.isEmpty() || ciphertext.size % 16 != 0) {
            throw AesKeyException("ciphertext must be non-empty multiple of 16 bytes, got ${ciphertext.size}")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return try {
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            throw AesKeyException("decrypt failed (wrong key or corrupt ciphertext): ${e.message}", e)
        }
    }

    private fun requireKey(key: ByteArray) {
        if (key.size != 16) throw AesKeyException("AES-128 key must be 16 bytes, got ${key.size}")
    }
}

actual fun md5Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("MD5").digest(bytes)
    return AesKeyCodec.bytesToHex(digest)
}

/** JVM：ktor HttpResponse.bodyAsBytes。 */
internal actual suspend fun HttpResponse.readRawBytes(): ByteArray = bodyAsBytes()
