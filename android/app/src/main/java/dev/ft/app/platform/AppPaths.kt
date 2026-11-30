package dev.ft.app.platform

import android.content.Context
import java.io.File

object AppPaths {
    /** 未完成的分片放在应用私有外部目录，支持断点续传 */
    fun incomingDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "incoming")

    /** 未选择保存目录时，接收完成的文件保存在这里 */
    fun receivedDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "received")
}
