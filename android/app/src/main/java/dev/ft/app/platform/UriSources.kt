package dev.ft.app.platform

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dev.ft.app.core.ReadSource
import java.io.IOException
import java.io.InputStream

/** 通过 SAF content:// URI 读取文件 */
class UriSource(
    context: Context,
    private val uri: Uri,
    override val wire: String,
    override val sizeHint: Long,
) : ReadSource {
    private val resolver = context.applicationContext.contentResolver

    override fun open(): InputStream =
        resolver.openInputStream(uri) ?: throw IOException("无法读取 $wire")
}

object UriSources {

    /** 多选文件 */
    fun fromDocuments(context: Context, uris: List<Uri>): List<ReadSource> {
        val out = mutableListOf<ReadSource>()
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(context, uri)
            val name = doc?.name ?: uri.lastPathSegment ?: "file"
            val size = doc?.length() ?: 0L
            out.add(UriSource(context, uri, name, size))
        }
        return out
    }

    /** 选择一个目录，递归展开其中的文件，保留目录名作为顶层路径 */
    fun fromTree(context: Context, treeUri: Uri): List<ReadSource> {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("无法访问所选目录")
        val base = root.name ?: "files"
        val out = mutableListOf<ReadSource>()
        walk(context, root, base, out)
        return out
    }

    fun treeName(context: Context, treeUri: Uri): String =
        DocumentFile.fromTreeUri(context, treeUri)?.name ?: "已选择目录"

    private fun walk(
        context: Context,
        dir: DocumentFile,
        prefix: String,
        out: MutableList<ReadSource>,
    ) {
        val children = try {
            dir.listFiles()
        } catch (e: Exception) {
            throw IOException("无法读取目录 ${dir.name}: ${e.message}")
        }
        for (child in children) {
            val name = child.name ?: continue
            if (name.endsWith(".ftpart")) continue
            val wire = "$prefix/$name"
            if (child.isDirectory) {
                walk(context, child, wire, out)
            } else if (child.isFile) {
                out.add(UriSource(context, child.uri, wire, child.length()))
            }
        }
    }
}
