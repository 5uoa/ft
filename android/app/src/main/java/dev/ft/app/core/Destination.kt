package dev.ft.app.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

data class ExistingFile(val size: Long, val open: () -> InputStream)

/** 接收端落地目标：Android 上可以是应用目录或用户选择的 SAF 目录 */
interface Destination {
    val label: String
    fun find(segments: List<String>): ExistingFile?
    fun save(segments: List<String>, source: File): String
}

class LocalDestination(
    private val root: File,
    override val label: String = root.absolutePath,
) : Destination {

    override fun find(segments: List<String>): ExistingFile? {
        val file = resolve(segments)
        if (!file.isFile) return null
        return ExistingFile(file.length()) { FileInputStream(file) }
    }

    override fun save(segments: List<String>, source: File): String {
        val target = resolve(segments)
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
        source.delete()
        return target.absolutePath
    }

    private fun resolve(segments: List<String>): File {
        var file = root
        for (segment in segments) {
            file = File(file, segment)
        }
        return file
    }
}

class DestinationException(message: String) : IOException(message)
