package dev.ft.app.core

enum class Stage { Queued, Hashing, Transferring, Verifying }

sealed class Outcome {
    data object Sent : Outcome()
    data object Received : Outcome()
    data object Skipped : Outcome()
    data class Failed(val message: String) : Outcome()
    data object Cancelled : Outcome()
}

sealed class Event {
    data class Queued(val id: Long, val name: String, val size: Long) : Event()
    data class StageChanged(val id: Long, val stage: Stage) : Event()
    data class Progress(val id: Long, val done: Long, val total: Long) : Event()
    data class Finished(val id: Long, val outcome: Outcome) : Event()
    data class Listening(val addr: String) : Event()
    data class Log(val message: String) : Event()
    data class SessionEnd(val error: String?) : Event()
}

data class TransferRow(
    val id: Long,
    val name: String,
    val size: Long,
    val total: Long = size,
    val done: Long = 0,
    val stage: Stage = Stage.Queued,
    val outcome: Outcome? = null,
)

fun List<TransferRow>.counts(): Counts {
    var ok = 0
    var skipped = 0
    var failed = 0
    var cancelled = 0
    for (row in this) {
        when (row.outcome) {
            is Outcome.Sent, is Outcome.Received -> ok++
            is Outcome.Skipped -> skipped++
            is Outcome.Failed -> failed++
            is Outcome.Cancelled -> cancelled++
            null -> Unit
        }
    }
    return Counts(ok, skipped, failed, cancelled)
}

data class Counts(val ok: Int, val skipped: Int, val failed: Int, val cancelled: Int)
