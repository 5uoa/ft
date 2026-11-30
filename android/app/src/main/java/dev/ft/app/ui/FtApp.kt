package dev.ft.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ft.app.core.Destination
import dev.ft.app.core.LocalDestination
import dev.ft.app.core.Outcome
import dev.ft.app.core.ReadSource
import dev.ft.app.core.Stage
import dev.ft.app.core.TransferRow
import dev.ft.app.core.counts
import dev.ft.app.core.human
import dev.ft.app.core.localIpv4Addrs
import dev.ft.app.platform.AppPaths
import dev.ft.app.platform.SafDestination
import dev.ft.app.platform.UriSources
import dev.ft.app.state.RecvController
import dev.ft.app.state.RecvUiState
import dev.ft.app.state.SendController
import dev.ft.app.state.SendUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val TAB_SEND = 0

@Composable
fun FtApp(context: Context) {
    val sendState by SendController.state.collectAsStateWithLifecycle()
    val recvState by RecvController.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(TAB_SEND) }
    val scope = rememberCoroutineScope()

    var selected by remember { mutableStateOf<List<ReadSource>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var pickError by remember { mutableStateOf<String?>(null) }
    var sendAddr by rememberSaveable { mutableStateOf("192.168.1.10:9000") }
    var jobs by rememberSaveable { mutableIntStateOf(4) }
    var recvAddr by rememberSaveable { mutableStateOf("0.0.0.0:9000") }
    var saveDest by remember { mutableStateOf<Destination?>(null) }

    val receivedDir = remember(context) { AppPaths.receivedDir(context) }
    val defaultDest = remember(receivedDir) {
        LocalDestination(receivedDir, "应用目录：${receivedDir.absolutePath}")
    }
    val destination = saveDest ?: defaultDest

    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val filesPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
            for (uri in uris) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            loading = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { UriSources.fromDocuments(context, uris) }
                }
                loading = false
                result.onSuccess { list ->
                    selected = (selected + list).distinctBy { "${it.wire}|${it.sizeHint}" }
                    pickError = null
                }.onFailure { pickError = "读取文件失败：${it.message}" }
            }
        }

    val sendDirPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            loading = true
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { UriSources.fromTree(context, uri) }
                }
                loading = false
                result.onSuccess { list ->
                    if (list.isEmpty()) {
                        pickError = "所选目录中没有可发送的文件"
                    } else {
                        selected = (selected + list).distinctBy { "${it.wire}|${it.sizeHint}" }
                        pickError = null
                    }
                }.onFailure { pickError = "读取目录失败：${it.message}" }
            }
        }

    val saveDirPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            val name = runCatching { UriSources.treeName(context, uri) }.getOrDefault("已选择目录")
            saveDest = SafDestination(context, uri, name)
        }

    Column(Modifier.fillMaxSize().background(Bg)) {
        Header()
        TabRow(
            selectedTabIndex = tab,
            containerColor = CardBg,
            contentColor = Ink,
            divider = { HorizontalDivider(color = Border) },
        ) {
            Tab(
                selected = tab == TAB_SEND,
                onClick = { tab = TAB_SEND },
                text = { Text("发送") },
            )
            Tab(
                selected = tab != TAB_SEND,
                onClick = { tab = 1 },
                text = { Text("接收") },
            )
        }

        if (tab == TAB_SEND) {
            SendPage(
                state = sendState,
                selected = selected,
                loading = loading,
                pickError = pickError,
                address = sendAddr,
                jobs = jobs,
                onAddressChange = { sendAddr = it },
                onJobsChange = { jobs = it },
                onPickFiles = { filesPicker.launch(arrayOf("*/*")) },
                onPickDir = { sendDirPicker.launch(null) },
                onRemove = { index -> selected = selected.filterIndexed { i, _ -> i != index } },
                onClear = {
                    SendController.clear()
                    selected = emptyList()
                    pickError = null
                },
                onStart = {
                    requestNotifications()
                    SendController.start(context, selected, sendAddr, jobs)
                },
                onStop = { SendController.cancel() },
            )
        } else {
            RecvPage(
                state = recvState,
                address = recvAddr,
                destination = destination,
                onAddressChange = { recvAddr = it },
                onPickDest = { saveDirPicker.launch(null) },
                onStart = {
                    requestNotifications()
                    RecvController.start(context, recvAddr, destination)
                },
                onStop = { RecvController.cancel() },
                onClear = { RecvController.clear() },
            )
        }
    }
}

@Composable
private fun Header() {
    Column(Modifier.fillMaxWidth().background(CardBg)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("ft 文件传输", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text(
                    "TCP 直连 · 断点续传 · SHA-256 校验",
                    fontSize = 11.sp,
                    color = Muted,
                )
            }
            Text("协议 v1", fontSize = 11.sp, color = Muted)
        }
        HorizontalDivider(color = Border)
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = CardBg,
        border = BorderStroke(1.dp, Border),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun SendPage(
    state: SendUiState,
    selected: List<ReadSource>,
    loading: Boolean,
    pickError: String?,
    address: String,
    jobs: Int,
    onAddressChange: (String) -> Unit,
    onJobsChange: (Int) -> Unit,
    onPickFiles: () -> Unit,
    onPickDir: () -> Unit,
    onRemove: (Int) -> Unit,
    onClear: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Panel {
            OutlinedTextField(
                value = address,
                onValueChange = onAddressChange,
                label = { Text("接收地址") },
                placeholder = { Text("192.168.1.10:9000") },
                singleLine = true,
                enabled = !state.running,
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("并发连接", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = jobs.toFloat(),
                    onValueChange = { onJobsChange(it.roundToInt()) },
                    valueRange = 1f..16f,
                    steps = 14,
                    enabled = !state.running,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text("$jobs", fontSize = 13.sp, color = Ink, modifier = Modifier.width(20.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onStart,
                    enabled = !state.running && selected.isNotEmpty() && !loading,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                ) {
                    Text("开始发送")
                }
                OutlinedButton(
                    onClick = onStop,
                    enabled = state.running,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Danger),
                ) {
                    Text("停止")
                }
            }
        }

        Panel {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = onPickFiles, enabled = !state.running) {
                    Text("选择文件")
                }
                OutlinedButton(onClick = onPickDir, enabled = !state.running) {
                    Text("选择目录")
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onClear,
                    enabled = !state.running && (selected.isNotEmpty() || state.hasSession),
                ) {
                    Text("清空")
                }
            }

            when {
                loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        color = Primary,
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("正在读取所选内容…", style = MaterialTheme.typography.bodySmall)
                }

                selected.isEmpty() -> Text(
                    "尚未选择文件，可多选文件或选择整个目录",
                    style = MaterialTheme.typography.bodySmall,
                )

                else -> {
                    val total = selected.sumOf { it.sizeHint.coerceAtLeast(0) }
                    Text(
                        "已选 ${selected.size} 个文件，共 ${human(total)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    selected.take(5).forEachIndexed { index, source ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                source.wire,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                human(source.sizeHint.coerceAtLeast(0)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (!state.running) {
                                TextButton(
                                    onClick = { onRemove(index) },
                                    contentPadding = PaddingValues(horizontal = 6.dp),
                                ) {
                                    Text("移除", fontSize = 11.sp, color = Danger)
                                }
                            }
                        }
                    }
                    if (selected.size > 5) {
                        Text("另有 ${selected.size - 5} 个文件…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            pickError?.let { Text(it, color = Danger, fontSize = 11.sp) }
            state.hint?.let { Text(it, color = Warn, fontSize = 11.sp) }
        }

        TransferPanel(
            rows = state.rows,
            running = state.running,
            error = state.error,
            hasSession = state.hasSession,
            sending = true,
        )
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun RecvPage(
    state: RecvUiState,
    address: String,
    destination: Destination,
    onAddressChange: (String) -> Unit,
    onPickDest: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val port = address.substringAfterLast(':', "9000").toIntOrNull() ?: 9000
    val addrs = remember(state.running, state.listeningAddr) { localIpv4Addrs() }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Panel {
            OutlinedTextField(
                value = address,
                onValueChange = onAddressChange,
                label = { Text("监听地址") },
                singleLine = true,
                enabled = !state.running,
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            if (address.trim().startsWith("127.")) {
                Text("当前仅监听回环地址，其他设备无法连接", color = Warn, fontSize = 11.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("保存位置", style = MaterialTheme.typography.bodySmall)
                    Text(
                        destination.label,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(onClick = onPickDest, enabled = !state.running) {
                    Text("选择目录")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onStart,
                    enabled = !state.running,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary),
                ) {
                    Text("开始接收")
                }
                OutlinedButton(
                    onClick = onStop,
                    enabled = state.running,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Danger),
                ) {
                    Text("停止监听")
                }
            }
            Text(
                "暂不支持 zstd 压缩传输；如发送端使用 -c，请先关闭压缩。",
                color = Warn,
                fontSize = 11.sp,
            )
            state.hint?.let { Text(it, color = Warn, fontSize = 11.sp) }
        }

        if (addrs.isNotEmpty()) {
            Panel {
                Text("本机地址", style = MaterialTheme.typography.titleMedium)
                Text(
                    "同一网络或虚拟局域网（Tailscale / ZeroTier）中的设备可连接：",
                    style = MaterialTheme.typography.bodySmall,
                )
                addrs.forEach { item ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                val text = "${item.ip}:$port"
                                clipboard.setText(AnnotatedString(text))
                                Toast.makeText(context, "已复制 $text", Toast.LENGTH_SHORT).show()
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${item.ip}:$port",
                            fontSize = 13.sp,
                            color = Primary,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(item.label, fontSize = 11.sp, color = Muted)
                        Spacer(Modifier.weight(1f))
                        Text("复制", fontSize = 11.sp, color = Muted)
                    }
                }
            }
        }

        if (!state.running && state.hasSession) {
            TextButton(onClick = onClear) { Text("清空记录") }
        }

        TransferPanel(
            rows = state.rows,
            running = state.running,
            error = state.error,
            hasSession = state.hasSession,
            sending = false,
        )
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun TransferPanel(
    rows: List<TransferRow>,
    running: Boolean,
    error: String?,
    hasSession: Boolean,
    sending: Boolean,
) {
    val counts = rows.counts()
    val status: Pair<String, Color>? = when {
        running -> (if (sending) "发送中…" else "监听中，等待连接…") to Muted
        error == "已取消" -> "已取消" to Warn
        error != null -> "错误：$error" to Danger
        hasSession -> {
            val text = buildString {
                append("完成：成功 ${counts.ok}，跳过 ${counts.skipped}，失败 ${counts.failed}")
                if (counts.cancelled > 0) append("，取消 ${counts.cancelled}")
            }
            text to if (counts.failed > 0) Danger else OkColor
        }

        else -> null
    }

    if (status != null || rows.isNotEmpty()) {
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (sending) "发送明细" else "接收明细", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                if (rows.isNotEmpty()) {
                    Text("${rows.size} 个文件", style = MaterialTheme.typography.bodySmall)
                }
            }
            status?.let { Text(it.first, color = it.second, fontSize = 12.sp) }
            if (rows.isEmpty()) {
                Text("暂无传输记录", style = MaterialTheme.typography.bodySmall)
            } else {
                rows.forEach { RowItem(it, sending) }
            }
        }
    }
}

@Composable
private fun RowItem(row: TransferRow, sending: Boolean) {
    val (label, color) = statusOf(row, sending)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.width(50.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(color.copy(alpha = 0.12f))
                .padding(vertical = 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, fontSize = 11.sp, color = color, maxLines = 1)
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.name,
                    fontSize = 13.sp,
                    color = Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                Text(sizeText(row), fontSize = 11.sp, color = Muted)
            }
            Spacer(Modifier.height(3.dp))
            val fraction = if (row.total > 0) {
                (row.done.toFloat() / row.total).coerceIn(0f, 1f)
            } else {
                0f
            }
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(4.dp),
                color = if (row.outcome is Outcome.Failed) Danger else Primary,
                trackColor = PrimarySoft,
            )
            (row.outcome as? Outcome.Failed)?.let {
                Text(it.message, fontSize = 11.sp, color = Danger, maxLines = 2)
            }
        }
    }
}

private fun sizeText(row: TransferRow): String = when {
    row.total > 0 -> "${human(row.done)} / ${human(row.total)}"
    row.done > 0 -> human(row.done)
    else -> human(row.size)
}

private fun statusOf(row: TransferRow, sending: Boolean): Pair<String, Color> =
    when (val outcome = row.outcome) {
        Outcome.Sent -> "已发送" to OkColor
        Outcome.Received -> "已接收" to OkColor
        Outcome.Skipped -> "已跳过" to Accent
        Outcome.Cancelled -> "已取消" to Warn
        is Outcome.Failed -> "失败" to Danger
        null -> when (row.stage) {
            Stage.Queued -> "等待" to Muted
            Stage.Hashing -> "校验中" to Accent
            Stage.Transferring -> (if (sending) "发送中" else "接收中") to Primary
            Stage.Verifying -> "校验中" to Accent
        }
    }
