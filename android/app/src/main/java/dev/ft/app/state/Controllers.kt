package dev.ft.app.state

import android.content.Context
import dev.ft.app.core.CHUNK_SIZE
import dev.ft.app.core.Destination
import dev.ft.app.core.Event
import dev.ft.app.core.Outcome
import dev.ft.app.core.ReadSource
import dev.ft.app.core.Receiver
import dev.ft.app.core.Sender
import dev.ft.app.core.TransferRow
import dev.ft.app.core.messageOf
import dev.ft.app.platform.AppPaths
import dev.ft.app.service.TransferService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SendUiState(
    val running: Boolean = false,
    val hasSession: Boolean = false,
    val rows: List<TransferRow> = emptyList(),
    val hint: String? = null,
    val error: String? = null,
)

data class RecvUiState(
    val running: Boolean = false,
    val hasSession: Boolean = false,
    val rows: List<TransferRow> = emptyList(),
    val listeningAddr: String? = null,
    val saveLabel: String = "",
    val hint: String? = null,
    val error: String? = null,
)

/** 发送任务：进程级单例，界面重建后仍能继续观察进度 */
object SendController {
    private val _state = MutableStateFlow(SendUiState())
    val state: StateFlow<SendUiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var sender: Sender? = null
    private var appContext: Context? = null

    fun isRunning(): Boolean = _state.value.running

    fun start(context: Context, sources: List<ReadSource>, address: String, jobs: Int) {
        if (_state.value.running) return
        if (sources.isEmpty()) {
            _state.update { it.copy(hint = "请先选择要发送的文件或目录") }
            return
        }
        val parsed = parseAddress(address)
        if (parsed == null) {
            _state.update { it.copy(hint = "地址格式应为 host:port，例如 192.168.1.10:9000") }
            return
        }
        appContext = context.applicationContext
        _state.value = SendUiState(running = true, hasSession = true)
        runCatching { TransferService.start(context) }

        val engine = Sender(sources, parsed.first, parsed.second, jobs) { event -> onEvent(event) }
        sender = engine
        job = scope.launch {
            try {
                engine.run()
            } catch (e: Throwable) {
                if (e !is CancellationException) onEvent(Event.SessionEnd(messageOf(e)))
            }
        }
    }

    fun cancel() {
        sender?.cancel()
    }

    fun clear() {
        if (!_state.value.running) {
            _state.value = SendUiState()
        }
    }

    private fun onEvent(event: Event) {
        if (event is Event.SessionEnd) {
            _state.update { it.copy(running = false, error = event.error) }
            sender = null
            job = null
            appContext?.let { TransferService.stopIfIdle(it) }
            return
        }
        _state.update { state -> reduce(state, event) }
    }

    private fun reduce(state: SendUiState, event: Event): SendUiState = when (event) {
        is Event.Queued -> state.copy(rows = state.rows + TransferRow(event.id, event.name, event.size))
        is Event.StageChanged -> state.withRow(event.id) { it.copy(stage = event.stage) }
        is Event.Progress -> state.withRow(event.id) { it.copy(done = event.done, total = event.total) }
        is Event.Finished -> state.withRow(event.id) { row ->
            if (event.outcome is Outcome.Sent) row.copy(outcome = event.outcome, done = row.total)
            else row.copy(outcome = event.outcome)
        }

        is Event.Listening, is Event.Log, is Event.SessionEnd -> state
    }
}

/** 接收任务：同样为进程级单例，配合前台服务在后台保持监听 */
object RecvController {
    private val _state = MutableStateFlow(RecvUiState())
    val state: StateFlow<RecvUiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var receiver: Receiver? = null
    private var appContext: Context? = null

    fun isRunning(): Boolean = _state.value.running

    fun start(context: Context, address: String, destination: Destination) {
        if (_state.value.running) return
        val parsed = parseAddress(address)
        if (parsed == null) {
            _state.update { it.copy(hint = "监听地址格式应为 host:port，例如 0.0.0.0:9000") }
            return
        }
        appContext = context.applicationContext
        _state.value = RecvUiState(
            running = true,
            hasSession = true,
            saveLabel = destination.label,
        )
        runCatching { TransferService.start(context) }

        val engine = Receiver(
            bindHost = parsed.first,
            port = parsed.second,
            destination = destination,
            tempRoot = AppPaths.incomingDir(context),
            emit = { event -> onEvent(event) },
        )
        receiver = engine
        job = scope.launch {
            try {
                engine.run()
            } catch (e: Throwable) {
                if (e !is CancellationException) onEvent(Event.SessionEnd(messageOf(e)))
            }
        }
    }

    fun cancel() {
        receiver?.cancel()
    }

    fun clear() {
        if (!_state.value.running) {
            _state.value = RecvUiState()
        }
    }

    private fun onEvent(event: Event) {
        if (event is Event.SessionEnd) {
            _state.update { it.copy(running = false, error = event.error) }
            receiver = null
            job = null
            appContext?.let { TransferService.stopIfIdle(it) }
            return
        }
        _state.update { state -> reduce(state, event) }
    }

    private fun reduce(state: RecvUiState, event: Event): RecvUiState = when (event) {
        is Event.Listening -> state.copy(listeningAddr = event.addr)
        is Event.Queued -> state.copy(rows = state.rows + TransferRow(event.id, event.name, event.size))
        is Event.StageChanged -> state.withRow(event.id) { it.copy(stage = event.stage) }
        is Event.Progress -> state.withRow(event.id) { it.copy(done = event.done, total = event.total) }
        is Event.Finished -> state.withRow(event.id) { row ->
            if (event.outcome is Outcome.Received) row.copy(outcome = event.outcome, done = row.total)
            else row.copy(outcome = event.outcome)
        }

        is Event.Log -> state
        is Event.SessionEnd -> state
    }
}

internal fun parseAddress(input: String): Pair<String, Int>? {
    val text = input.trim()
    val index = text.lastIndexOf(':')
    if (index <= 0 || index == text.length - 1) return null
    val host = text.substring(0, index).trim().removeSurrounding("[", "]")
    val port = text.substring(index + 1).trim().toIntOrNull() ?: return null
    if (host.isBlank() || port !in 1..65535) return null
    return host to port
}

private fun SendUiState.withRow(id: Long, transform: (TransferRow) -> TransferRow): SendUiState =
    copy(rows = rows.map { if (it.id == id) transform(it) else it })

private fun RecvUiState.withRow(id: Long, transform: (TransferRow) -> TransferRow): RecvUiState =
    copy(rows = rows.map { if (it.id == id) transform(it) else it })

@Suppress("unused")
private const val DEFAULT_CHUNK = CHUNK_SIZE
