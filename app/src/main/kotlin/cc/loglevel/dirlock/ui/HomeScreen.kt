package cc.loglevel.dirlock.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Card
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.loglevel.dirlock.DirLockViewModel
import cc.loglevel.dirlock.FolderCheck
import cc.loglevel.dirlock.FolderUi
import cc.loglevel.dirlock.OperationState
import cc.loglevel.dirlock.R
import cc.loglevel.dirlock.core.Status

private const val MIN_PASSWORD_LENGTH = 8

/** Android 13+ permission; the literal avoids an API 33 constant on minSdk 26. Only requested on API 33+. */
private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

private enum class FolderAction { LOCK, UNLOCK, LOCK_NEW, LOCK_WITHOUT_KEY, REMOVE, RETRY }

private class DialogRequest(val action: FolderAction, val folder: FolderUi)

@Composable
fun HomeScreen(viewModel: DirLockViewModel) {
    val uiState by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHost = remember { SnackbarHostState() }
    var request by remember { mutableStateOf<DialogRequest?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.addFolder(uri)
    }
    val notificationPrompt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // The operation starts at once, so its password is never held by UI state. The one-time permission prompt
    // only asks for notifications; its answer does not affect the operation.
    fun startOperation(action: () -> Unit) {
        action()
        if (viewModel.claimNotificationPrompt()) notificationPrompt.launch(POST_NOTIFICATIONS)
    }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbarHost.showSnackbar(it) }
    }

    // Keep the screen on only while an operation runs; the effect is re-keyed when that changes.
    val running = uiState.operation is OperationState.Running
    DisposableEffect(running) {
        val window = (context as? Activity)?.window
        if (running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            if (running) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { picker.launch(null) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.add_folder)) },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHost) },
    ) { padding ->
        if (uiState.folders.isEmpty()) {
            EmptyState(loaded = uiState.loaded, modifier = Modifier.fillMaxSize().padding(padding))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(uiState.folders, key = { it.treeUri.toString() }) { folder ->
                    FolderCard(folder) { action ->
                        if (action == FolderAction.RETRY) viewModel.retry(folder.treeUri)
                        else request = DialogRequest(action, folder)
                    }
                }
            }
        }
    }

    request?.let { req ->
        val folder = req.folder
        when (req.action) {
            FolderAction.LOCK -> PasswordDialog(
                title = stringResource(R.string.lock_title),
                message = stringResource(R.string.lock_message),
                warning = stringResource(R.string.lock_warning),
                confirmLabel = stringResource(R.string.action_lock),
                withConfirm = true,
                minLength = MIN_PASSWORD_LENGTH,
                onConfirm = { password ->
                    request = null
                    startOperation { viewModel.lock(folder.treeUri, folder.name, password) }
                },
                onDismiss = { request = null },
            )
            FolderAction.UNLOCK -> PasswordDialog(
                title = stringResource(R.string.unlock_title),
                message = stringResource(R.string.unlock_message),
                confirmLabel = stringResource(R.string.action_unlock),
                withConfirm = false,
                minLength = 1,
                onConfirm = { password ->
                    request = null
                    startOperation { viewModel.unlock(folder.treeUri, folder.name, password) }
                },
                onDismiss = { request = null },
            )
            FolderAction.LOCK_NEW -> PasswordDialog(
                title = stringResource(R.string.lock_new_title),
                message = stringResource(R.string.lock_new_message),
                confirmLabel = stringResource(R.string.action_lock_new),
                withConfirm = false,
                minLength = 1,
                onConfirm = { password ->
                    request = null
                    startOperation { viewModel.lock(folder.treeUri, folder.name, password) }
                },
                onDismiss = { request = null },
            )
            FolderAction.LOCK_WITHOUT_KEY -> ConfirmDialog(
                title = stringResource(R.string.lock_without_key_title),
                message = stringResource(R.string.lock_without_key_message),
                confirmLabel = stringResource(R.string.action_create_new_key),
                onConfirm = { request = DialogRequest(FolderAction.LOCK, folder) },
                onDismiss = { request = null },
            )
            FolderAction.REMOVE -> RemoveDialog(
                folderName = folder.name,
                onConfirm = {
                    request = null
                    viewModel.removeFolder(folder.treeUri)
                },
                onDismiss = { request = null },
            )
            FolderAction.RETRY -> Unit
        }
    }

    when (val op = uiState.operation) {
        is OperationState.Running -> ProgressDialog(op, onCancel = viewModel::cancel)
        is OperationState.Finished -> ResultDialog(op, onDismiss = viewModel::dismissResult)
        OperationState.Idle -> Unit
    }
}

@Composable
private fun EmptyState(loaded: Boolean, modifier: Modifier = Modifier) {
    if (!loaded) return
    Column(
        modifier = modifier.padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun FolderCard(folder: FolderUi, onAction: (FolderAction) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                folder.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            when (val check = folder.check) {
                FolderCheck.Checking -> Text(
                    stringResource(R.string.status_checking),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                is FolderCheck.Unavailable -> {
                    Text(
                        stringResource(R.string.status_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        check.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                is FolderCheck.Ready -> StatusLines(check.status)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onAction(FolderAction.REMOVE) }) {
                    Text(stringResource(R.string.action_remove))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (val check = folder.check) {
                        FolderCheck.Checking -> Unit
                        is FolderCheck.Unavailable -> FilledTonalButton(onClick = { onAction(FolderAction.RETRY) }) {
                            Text(stringResource(R.string.action_retry))
                        }
                        is FolderCheck.Ready -> FolderButtons(check.status, onAction)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusLines(status: Status) {
    val warning = !status.locked && status.encryptedFiles > 0
    val text = when {
        warning -> stringResource(
            R.string.status_missing_key,
            pluralStringResource(R.plurals.encrypted_file_count, status.encryptedFiles, status.encryptedFiles),
        )
        !status.locked -> stringResource(
            R.string.status_unlocked,
            pluralStringResource(R.plurals.file_count, status.plainFiles, status.plainFiles),
        )
        status.plainFiles == 0 -> stringResource(
            R.string.status_locked,
            pluralStringResource(R.plurals.encrypted_file_count, status.encryptedFiles, status.encryptedFiles),
        )
        else -> stringResource(
            R.string.status_locked_partial,
            pluralStringResource(R.plurals.encrypted_count, status.encryptedFiles, status.encryptedFiles),
            pluralStringResource(R.plurals.not_yet_encrypted_count, status.plainFiles, status.plainFiles),
        )
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (status.locked && status.plainFiles > 0) {
        Text(
            stringResource(R.string.status_interrupted_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FolderButtons(status: Status, onAction: (FolderAction) -> Unit) {
    when {
        !status.locked && status.encryptedFiles > 0 -> FilledTonalButton(
            onClick = { onAction(FolderAction.LOCK_WITHOUT_KEY) },
        ) {
            Text(stringResource(R.string.action_lock))
        }
        !status.locked -> FilledTonalButton(onClick = { onAction(FolderAction.LOCK) }) {
            Text(stringResource(R.string.action_lock))
        }
        else -> {
            FilledTonalButton(onClick = { onAction(FolderAction.UNLOCK) }) {
                Text(stringResource(R.string.action_unlock))
            }
            if (status.plainFiles > 0) {
                OutlinedButton(onClick = { onAction(FolderAction.LOCK_NEW) }) {
                    Text(stringResource(R.string.action_lock_new))
                }
            }
        }
    }
}
