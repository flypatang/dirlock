package cc.loglevel.dirlock

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import cc.loglevel.dirlock.core.CorruptFileException
import cc.loglevel.dirlock.core.DirLocker
import cc.loglevel.dirlock.core.Failure
import cc.loglevel.dirlock.core.KeyFileCorruptException
import cc.loglevel.dirlock.core.NotLockedException
import cc.loglevel.dirlock.core.Progress
import cc.loglevel.dirlock.core.UnsupportedStorageException
import cc.loglevel.dirlock.core.WrongPasswordException
import cc.loglevel.dirlock.saf.SafFileTree
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class OpKind { LOCK, UNLOCK }

sealed interface Outcome {
    data class Completed(val processed: Int, val failures: List<Failure>, val cancelled: Boolean) : Outcome

    /** [detail] is the exception's message, shown as-is under the summary. */
    data class Failed(@param:StringRes val message: Int, val detail: String?) : Outcome
}

sealed interface OperationState {
    data object Idle : OperationState
    data class Running(
        val kind: OpKind,
        val folderName: String,
        val progress: Progress?,
        val cancelling: Boolean,
    ) : OperationState

    data class Finished(val kind: OpKind, val folderName: String, val outcome: Outcome) : OperationState
}

/**
 * The single app-wide operation. It lives in the process, not in a ViewModel, so a lock or unlock keeps running
 * while the activity is gone. [OperationService] keeps the process alive in the background and shows progress.
 * Work is stopped only by the cancel request or by process death; a later run of the same action resumes it.
 */
object OperationController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<OperationState>(OperationState.Idle)
    val state: StateFlow<OperationState> = _state.asStateFlow()

    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var lastProgressNanos = 0L

    /**
     * Starts an operation unless one is already running. Takes ownership of [password]: it is zeroed when the
     * operation ends or the start is rejected. The service is started after the state is set, so it sees the
     * operation; if the service cannot start, the operation still runs.
     */
    fun start(context: Context, kind: OpKind, treeUri: Uri, folderName: String, password: CharArray) {
        val running = OperationState.Running(kind, folderName, progress = null, cancelling = false)
        if (!_state.compareAndSet(OperationState.Idle, running)) {
            password.fill('\u0000')
            return
        }
        cancelRequested.set(false)
        lastProgressNanos = 0L
        val app = context.applicationContext
        scope.launch {
            // The state must always leave Running, so cancellation is treated like any other failure.
            var outcome: Outcome = Outcome.Failed(R.string.error_unexpected, null)
            try {
                val locker = DirLocker(SafFileTree(app, treeUri))
                val result = when (kind) {
                    OpKind.LOCK -> locker.lock(password, isCancelled = cancelRequested::get, onProgress = ::onProgress)
                    OpKind.UNLOCK -> locker.unlock(password, isCancelled = cancelRequested::get, onProgress = ::onProgress)
                }
                outcome = Outcome.Completed(result.filesProcessed, result.failures, result.cancelled)
            } catch (e: Throwable) {
                outcome = Outcome.Failed(messageFor(e), e.message)
            } finally {
                password.fill('\u0000')
                _state.value = OperationState.Finished(kind, folderName, outcome)
            }
        }
        OperationService.start(app)
    }

    fun cancel() {
        cancelRequested.set(true)
        _state.update { s -> if (s is OperationState.Running) s.copy(cancelling = true) else s }
    }

    fun dismiss() {
        _state.update { s -> if (s is OperationState.Finished) OperationState.Idle else s }
    }

    /** Called on the IO thread. Drops updates closer than 100 ms apart. */
    private fun onProgress(progress: Progress) {
        val now = System.nanoTime()
        if (now - lastProgressNanos < PROGRESS_INTERVAL_NANOS) return
        lastProgressNanos = now
        _state.update { s -> if (s is OperationState.Running) s.copy(progress = progress) else s }
    }

    @StringRes
    private fun messageFor(e: Throwable): Int = when (e) {
        is WrongPasswordException -> R.string.error_wrong_password
        is UnsupportedStorageException -> R.string.error_unsupported_storage
        is NotLockedException -> R.string.error_not_locked
        is CorruptFileException, is KeyFileCorruptException -> R.string.error_corrupt
        is IOException -> R.string.error_io
        else -> R.string.error_unexpected
    }

    private const val PROGRESS_INTERVAL_NANOS = 100_000_000L
}
