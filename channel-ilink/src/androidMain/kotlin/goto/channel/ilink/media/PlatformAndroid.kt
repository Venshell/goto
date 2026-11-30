package goto.channel.ilink.media

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Android actual：java.io / javax.crypto 实现。
 *
 * 与 jvmMain PlatformJvm.kt 的差异点：
 * - java.nio.file.Files 在 Android API 26+ 可用，但统一走 java.io.File（APK 体积/desugar 免虑）；
 * - 原子写 = temp file + fd.sync() + renameTo（POSIX rename 同卷原子；跨卷退化 copyTo）；
 * - java.time 在 API 26+ 原生可用（minSdk 26，无需 desugar）；
 * - AES/ECB/PKCS5Padding 与 MD5 均为 Android 平台 JCA 标配。
 */
internal actual object PlatformFiles {
    actual fun exists(path: String): Boolean = File(path).isFile

    actual fun mkdirs(path: String): Boolean {
        val f = File(path)
        return f.mkdirs() || f.isDirectory
    }

    actual fun writeBytesAtomic(path: String, bytes: ByteArray) {
        val target = File(path)
        target.parentFile?.let { it.mkdirs() || it.isDirectory }
        val tmp = File.createTempFile(".${target.name}-", ".tmp", target.parentFile)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                // 同卷 rename 失败（极端文件系统/跨卷），退化为覆盖写
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } finally {
            tmp.delete()
        }
    }

    actual fun readBytes(path: String): ByteArray = File(path).readBytes()

    actual fun delete(path: String): Boolean = File(path).delete()

    actual fun joinPath(base: String, vararg parts: String): String {
        var f = File(base)
        for (part in parts) f = File(f, part)
        return f.path
    }

    actual fun basename(path: String): String = File(path).name

    actual fun sizeOf(path: String): Long = File(path).length()
}

internal actual fun nowEpochMs(): Long = System.currentTimeMillis()

private val ISO_UTC: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

internal actual fun nowIsoUtc(): String = ISO_UTC.format(Instant.now())

/**
 * Android actual：javax.crypto AES/ECB/PKCS5Padding。
 * 语义与 jvmMain 一致：16 字节块上 PKCS5Padding 与 PKCS7 填充字节序列完全一致。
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

/** Android：ktor HttpResponse.bodyAsBytes（ktor-client-core android 变体）。 */
internal actual suspend fun HttpResponse.readRawBytes(): ByteArray = bodyAsBytes()
