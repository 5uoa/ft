package dev.ft.app.core

import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** 待发送文件；Android 上由 content:// URI 实现，测试中用本地文件 */
interface ReadSource {
    val wire: String
    val sizeHint: Long
    fun open(): InputStream
}

class FileSource(
    private val file: File,
    override val wire: String = file.name,
) : ReadSource {
    override val sizeHint: Long get() = file.length()
    override fun open(): InputStream = FileInputStream(file)
}

/** 仅用于 JVM 单元测试/桌面验证：把一组本地文件展开为发送源 */
fun collectFileSources(files: List<File>): List<ReadSource> =
    files.map { FileSource(it) }
