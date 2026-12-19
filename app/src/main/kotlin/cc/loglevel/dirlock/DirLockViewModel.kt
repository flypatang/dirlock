package cc.loglevel.dirlock

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cc.loglevel.dirlock.core.DirLocker
import cc.loglevel.dirlock.core.Status
import cc.loglevel.dirlock.saf.SafFileTree
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The status of one folder card. [Checking] until its own check completes. */
sealed interface FolderCheck {
    data object Checking : FolderCheck
    data class Ready(val status: Status) : FolderCheck
    data class Unavailable(val reason: String) : FolderCheck
}

data class FolderUi(val treeUri: Uri, val name: String, val check: FolderCheck)

data class HomeUiState(
    val folders: List<FolderUi> = emptyList(),
    val loaded: Boolean = false,
    val operation: OperationState = OperationState.Idle,
)

/**
 * Folder list and status. The folder list is the set of persisted SAF tree permissions; nothing else is stored.
 * Operations run in [OperationController], which outlives this ViewModel and is only delegated to here.
 */
class DirLockViewModel(application: Application) : AndroidViewModel(application) {

    private val folders = MutableStateFlow<List<FolderUi>>(emptyList())
    private val loaded = MutableStateFlow(false)

    val state: StateFlow<HomeUiState> = combine(folders, loaded, OperationController.state) { f, l, op ->
        HomeUiState(f, l, op)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    /** One-shot snackbar messages, already resolved to text. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var refreshJob: Job? = null

    init {
        // Refreshes never run during an operation: a start cancels the refresh, and the end of one refreshes.
        viewModelScope.launch {
            OperationController.state.collect { op ->
                when (op) {
                    is OperationState.Running -> refreshJob?.cancel()
                    is OperationState.Finished -> refresh()
                    OperationState.Idle -> Unit
                }
            }
        }
    }

    /** Lists the folders at once, then checks each one independently so a slow folder does not hold up the others. */
    fun refresh() {
        if (OperationController.state.value is OperationState.Running) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) { persistedFolders() }
            folders.value = entries.map { FolderUi(it.first, it.second, FolderCheck.Checking) }
            loaded.value = true
            coroutineScope {
                entries.forEach { (uri, _) -> launch { checkFolder(uri) } }
            }
        }
    }

    fun retry(treeUri: Uri) {
        if (OperationController.state.value is OperationState.Running) return
        folders.update { list -> list.map { if (it.treeUri == treeUri) it.copy(check = FolderCheck.Checking) else it } }
        viewModelScope.launch { checkFolder(treeUri) }
    }

    fun addFolder(treeUri: Uri) {
        val app = getApplication<Application>()
        val ok = runCatching {
            app.contentResolver.takePersistableUriPermission(treeUri, PERMISSION_FLAGS)
        }.isSuccess
        if (!ok) _messages.tryEmit(app.getString(R.string.error_add_folder))
        refresh()
    }

    fun removeFolder(treeUri: Uri) {
        val app = getApplication<Application>()
        val ok = runCatching {
            app.contentResolver.releasePersistableUriPermission(treeUri, PERMISSION_FLAGS)
        }.isSuccess
        if (!ok) _messages.tryEmit(app.getString(R.string.error_remove_folder))
        refresh()
    }

    /** Takes ownership of [password]: it is zeroed when the operation ends or is rejected. */
    fun lock(treeUri: Uri, folderName: String, password: CharArray) =
        OperationController.start(getApplication(), OpKind.LOCK, treeUri, folderName, password)

    fun unlock(treeUri: Uri, folderName: String, password: CharArray) =
        OperationController.start(getApplication(), OpKind.UNLOCK, treeUri, folderName, password)

    fun cancel() = OperationController.cancel()

    fun dismissResult() = OperationController.dismiss()

    /**
     * True the first time the user starts an operation while notifications are not granted. The prompt is asked
     * once; the operation starts whatever the answer.
     */
    fun claimNotificationPrompt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val app = getApplication<Application>()
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)) return false
        prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, true) }
        return true
    }

    private suspend fun checkFolder(treeUri: Uri) {
        val check = withContext(Dispatchers.IO) { statusOf(treeUri) }
        folders.update { list -> list.map { if (it.treeUri == treeUri) it.copy(check = check) else it } }
    }

    private fun statusOf(treeUri: Uri): FolderCheck = try {
        FolderCheck.Ready(DirLocker(SafFileTree(getApplication(), treeUri)).status())
    } catch (e: Exception) {
        FolderCheck.Unavailable(e.message ?: e.javaClass.simpleName)
    }

    /** Persisted folders with their display names, sorted. Names are resolved without checking the contents. */
    private fun persistedFolders(): List<Pair<Uri, String>> {
        val app = getApplication<Application>()
        return app.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri to displayName(it.uri) }
            .sortedBy { it.second.lowercase() }
    }

    /** The root document's display name, or the last segment of its document id. */
    private fun displayName(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .getOrDefault(treeUri.lastPathSegment.orEmpty())
        val queried = runCatching {
            getApplication<Application>().contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                arrayOf(Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: docId.trimEnd('/').substringAfterLast('/').substringAfterLast(':').ifBlank { docId }
    }

    private companion object {
        const val PERMISSION_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        const val PREFS = "dirlock"
        const val KEY_NOTIFICATION_ASKED = "notification_prompt_shown"
    }
}
