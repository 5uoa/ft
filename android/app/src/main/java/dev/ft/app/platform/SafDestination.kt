package dev.ft.app.platform

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import dev.ft.app.core.Destination
import dev.ft.app.core.DestinationException
import dev.ft.app.core.ExistingFile
import java.io.File
import java.io.InputStream

/** 写入用户通过系统文件选择器授权的目录（SAF） */
class SafDestination(
    context: Context,
    private val treeUri: Uri,
    override val label: String,
) : Destination {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    override fun find(segments: List<String>): ExistingFile? {
        val parent = resolveParent(segments, create = false) ?: return null
        val file = parent.findFile(segments.last()) ?: return null
        if (!file.isFile) return null
        return ExistingFile(file.length()) {
            resolver.openInputStream(file.uri) ?: throw DestinationException("无法读取 ${segments.last()}")
        }
    }

    override fun save(segments: List<String>, source: File): String {
        val parent = resolveParent(segments, create = true)
            ?: throw DestinationException("无法创建目录")
        val name = segments.last()
        var file = parent.findFile(name)
        if (file != null && file.isDirectory) {
            throw DestinationException("目标位置已有同名目录: $name")
        }
        if (file == null) {
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
            file = parent.createFile(mime, name)
                ?: throw DestinationException("无法创建文件 $name")
        }
        val output = resolver.openOutputStream(file.uri, "wt")
            ?: throw DestinationException("无法写入 $name")
        output.use { target ->
            source.inputStream().use { input: InputStream ->
                input.copyTo(target, 256 * 1024)
            }
        }
        source.delete()
        return file.name ?: name
    }

    private fun resolveParent(segments: List<String>, create: Boolean): DocumentFile? {
        var dir = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: throw DestinationException("所选目录已不可用，请重新选择")
        for (segment in segments.dropLast(1)) {
            var next = dir.findFile(segment)
            if (next == null) {
                if (!create) return null
                next = dir.createDirectory(segment) ?: return null
            }
            if (!next.isDirectory) return null
            dir = next
        }
        return dir
    }
}
