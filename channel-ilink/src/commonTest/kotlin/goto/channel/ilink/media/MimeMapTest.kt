package goto.channel.ilink.media

import kotlin.test.Test
import kotlin.test.assertEquals

class MimeMapTest {

    @Test
    fun `filename to mime - table alignment with media-mime-js`() {
        assertEquals("application/pdf", MimeMap.getMimeFromFilename("a.pdf"))
        assertEquals("application/msword", MimeMap.getMimeFromFilename("doc.DOC"))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            MimeMap.getMimeFromFilename("x.docx"),
        )
        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            MimeMap.getMimeFromFilename("x.xlsx"),
        )
        assertEquals(
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            MimeMap.getMimeFromFilename("x.pptx"),
        )
        assertEquals("text/plain", MimeMap.getMimeFromFilename("note.txt"))
        assertEquals("text/csv", MimeMap.getMimeFromFilename("data.csv"))
        assertEquals("application/zip", MimeMap.getMimeFromFilename("arc.zip"))
        assertEquals("application/x-tar", MimeMap.getMimeFromFilename("arc.tar"))
        assertEquals("application/gzip", MimeMap.getMimeFromFilename("arc.gz"))
        assertEquals("audio/mpeg", MimeMap.getMimeFromFilename("song.mp3"))
        assertEquals("audio/ogg", MimeMap.getMimeFromFilename("song.ogg"))
        assertEquals("audio/wav", MimeMap.getMimeFromFilename("song.wav"))
        assertEquals("video/mp4", MimeMap.getMimeFromFilename("clip.mp4"))
        assertEquals("video/quicktime", MimeMap.getMimeFromFilename("clip.mov"))
        assertEquals("video/webm", MimeMap.getMimeFromFilename("clip.webm"))
        assertEquals("video/x-matroska", MimeMap.getMimeFromFilename("clip.mkv"))
        assertEquals("video/x-msvideo", MimeMap.getMimeFromFilename("clip.avi"))
        assertEquals("image/png", MimeMap.getMimeFromFilename("pic.png"))
        assertEquals("image/jpeg", MimeMap.getMimeFromFilename("pic.jpg"))
        assertEquals("image/jpeg", MimeMap.getMimeFromFilename("pic.jpeg"))
        assertEquals("image/gif", MimeMap.getMimeFromFilename("pic.gif"))
        assertEquals("image/webp", MimeMap.getMimeFromFilename("pic.webp"))
        assertEquals("image/bmp", MimeMap.getMimeFromFilename("pic.bmp"))
    }

    @Test
    fun `unknown extension - octet-stream`() {
        assertEquals("application/octet-stream", MimeMap.getMimeFromFilename("file.bin"))
        assertEquals("application/octet-stream", MimeMap.getMimeFromFilename("noext"))
        assertEquals("application/octet-stream", MimeMap.getMimeFromFilename("x.unknownext"))
    }

    @Test
    fun `path components ignored`() {
        assertEquals("image/png", MimeMap.getMimeFromFilename("/a/b/c/全名.png"))
        assertEquals("image/png", MimeMap.getMimeFromFilename("C:\\dir\\photo.PNG"))
        // 点在开头（.gitignore）不算扩展名
        assertEquals("application/octet-stream", MimeMap.getMimeFromFilename(".gitignore"))
    }

    @Test
    fun `mime to extension`() {
        assertEquals(".jpg", MimeMap.getExtensionFromMime("image/jpeg"))
        assertEquals(".jpg", MimeMap.getExtensionFromMime("image/jpg"))
        assertEquals(".png", MimeMap.getExtensionFromMime("image/png"))
        assertEquals(".mp4", MimeMap.getExtensionFromMime("video/mp4"))
        assertEquals(".wav", MimeMap.getExtensionFromMime("audio/wav"))
        assertEquals(".txt", MimeMap.getExtensionFromMime("text/plain"))
        assertEquals(".pdf", MimeMap.getExtensionFromMime("application/pdf"))
        assertEquals(".bin", MimeMap.getExtensionFromMime("application/octet-stream"))
    }

    @Test
    fun `mime with parameters stripped`() {
        assertEquals(".png", MimeMap.getExtensionFromMime("image/png; charset=utf-8"))
        assertEquals(".txt", MimeMap.getExtensionFromMime("Text/Plain;boundary=xx"))
    }

    @Test
    fun `extension from content-type or url`() {
        assertEquals(".png", MimeMap.getExtensionFromContentTypeOrUrl("image/png", null))
        assertEquals(".jpg", MimeMap.getExtensionFromContentTypeOrUrl("image/jpeg", "https://cdn/x.png"))
        // content-type 未知 → 看 URL
        assertEquals(".mp4", MimeMap.getExtensionFromContentTypeOrUrl(null, "https://cdn.example.com/video/abc.mp4"))
        assertEquals(".bin", MimeMap.getExtensionFromContentTypeOrUrl(null, "https://cdn.example.com/video/abc.xyz"))
        // URL 末段无扩展名
        assertEquals(".bin", MimeMap.getExtensionFromContentTypeOrUrl(null, "https://cdn.example.com/download?param=1"))
        assertEquals(".pdf", MimeMap.getExtensionFromContentTypeOrUrl(null, "https://x/a.pdf?t=1#frag"))
        // URL 扩展名不在已知表 → .bin
        assertEquals(".bin", MimeMap.getExtensionFromContentTypeOrUrl(null, "https://x/file.asar"))
    }

    @Test
    fun `extensionOf - node path_extname parity`() {
        assertEquals(".png", MimeMap.extensionOf("a.png"))
        assertEquals(".png", MimeMap.extensionOf("b/c/a.png"))
        assertEquals(".gz", MimeMap.extensionOf("a.tar.gz")) // 最后一个点
        assertEquals("", MimeMap.extensionOf("noext"))
        assertEquals("", MimeMap.extensionOf(".hidden"))
        assertEquals(".txt", MimeMap.extensionOf("X.TXT"))
    }
}
