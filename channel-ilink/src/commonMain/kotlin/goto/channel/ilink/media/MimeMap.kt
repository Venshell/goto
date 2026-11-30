package goto.channel.ilink.media

/**
 * 扩展名 ↔ mime 表（对齐 media/mime.js；goto 内置同表）。
 * 未知扩展名 → `application/octet-stream`；未知 mime → `.bin`。
 */
object MimeMap {

    /** 扩展名（含点、小写）→ mime。 */
    private val EXTENSION_TO_MIME: Map<String, String> = mapOf(
        ".pdf" to "application/pdf",
        ".doc" to "application/msword",
        ".docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        ".xls" to "application/vnd.ms-excel",
        ".xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        ".ppt" to "application/vnd.ms-powerpoint",
        ".pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        ".txt" to "text/plain",
        ".csv" to "text/csv",
        ".zip" to "application/zip",
        ".tar" to "application/x-tar",
        ".gz" to "application/gzip",
        ".mp3" to "audio/mpeg",
        ".ogg" to "audio/ogg",
        ".wav" to "audio/wav",
        ".mp4" to "video/mp4",
        ".mov" to "video/quicktime",
        ".webm" to "video/webm",
        ".mkv" to "video/x-matroska",
        ".avi" to "video/x-msvideo",
        ".png" to "image/png",
        ".jpg" to "image/jpeg",
        ".jpeg" to "image/jpeg",
        ".gif" to "image/gif",
        ".webp" to "image/webp",
        ".bmp" to "image/bmp",
    )

    /** mime（小写，无参数）→ 扩展名（含点）。 */
    private val MIME_TO_EXTENSION: Map<String, String> = mapOf(
        "image/jpeg" to ".jpg",
        "image/jpg" to ".jpg",
        "image/png" to ".png",
        "image/gif" to ".gif",
        "image/webp" to ".webp",
        "image/bmp" to ".bmp",
        "video/mp4" to ".mp4",
        "video/quicktime" to ".mov",
        "video/webm" to ".webm",
        "video/x-matroska" to ".mkv",
        "video/x-msvideo" to ".avi",
        "audio/mpeg" to ".mp3",
        "audio/ogg" to ".ogg",
        "audio/wav" to ".wav",
        "application/pdf" to ".pdf",
        "application/zip" to ".zip",
        "application/x-tar" to ".tar",
        "application/gzip" to ".gz",
        "text/plain" to ".txt",
        "text/csv" to ".csv",
    )

    const val DEFAULT_MIME: String = "application/octet-stream"
    const val DEFAULT_EXTENSION: String = ".bin"

    /** 已知扩展名集合（用于 URL 路径末段校验）。 */
    val knownExtensions: Set<String> = EXTENSION_TO_MIME.keys

    /** 文件名 → mime（media.js `getMimeFromFilename`）。 */
    fun getMimeFromFilename(filename: String): String =
        EXTENSION_TO_MIME[extensionOf(filename)] ?: DEFAULT_MIME

    /** mime → 扩展名（media.js `getExtensionFromMime`，剥除 `; parameters` 后小写比对）。 */
    fun getExtensionFromMime(mimeType: String): String =
        MIME_TO_EXTENSION[mimeType.substringBefore(';').trim().lowercase()] ?: DEFAULT_EXTENSION

    /** Content-Type 头或 URL 路径推断扩展名（media.js `getExtensionFromContentTypeOrUrl`）。 */
    fun getExtensionFromContentTypeOrUrl(contentType: String?, url: String?): String {
        if (!contentType.isNullOrBlank()) {
            val ext = getExtensionFromMime(contentType)
            if (ext != DEFAULT_EXTENSION) return ext
        }
        if (!url.isNullOrBlank()) {
            val path = url.substringAfter("://", missingDelimiterValue = "").let { p ->
                // 截掉 query/fragment，再取路径末段
                p.substringBefore('?').substringBefore('#').substringAfterLast('/')
            }
            val ext = extensionOf(path)
            if (ext in knownExtensions) return ext
        }
        return DEFAULT_EXTENSION
    }

    /** 取最后一段扩展名（含点、小写）；对齐 node path.extname（只取最后一个点后缀）。 */
    fun extensionOf(filename: String): String {
        val name = filename.substringAfterLast('/').substringAfterLast('\\')
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return "" // 无点或点在开头（如 ".gitignore" → ""，与 node 一致）
        val ext = name.substring(dot).lowercase()
        // 对齐 node：basename 为纯点（".."）时返回空串
        if (name == "..") return ""
        return ext
    }
}
