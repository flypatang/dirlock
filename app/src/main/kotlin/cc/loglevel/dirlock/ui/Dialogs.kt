package cc.loglevel.dirlock.ui

import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cc.loglevel.dirlock.OpKind
import cc.loglevel.dirlock.OperationState
import cc.loglevel.dirlock.Outcome
import cc.loglevel.dirlock.R
import cc.loglevel.dirlock.core.Failure

/**
 * Password entry. The typed text lives in ordinary Strings (Compose text state), so it cannot be zeroed; the
 * CharArray handed to [onConfirm] is the copy that core clears. The strings are dropped when the dialog closes.
 * Not saveable: a password is never written to saved instance state.
 */
@Composable
fun PasswordDialog(
    title: String,
    message: String,
    confirmLabel: String,
    withConfirm: Boolean,
    minLength: Int,
    onConfirm: (CharArray) -> Unit,
    onDismiss: () -> Unit,
    warning: String? = null,
) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }

    val length = password.codePointCount(0, password.length)
    val tooShort = minLength > 1 && length in 1 until minLength
    val mismatch = withConfirm && confirm.isNotEmpty() && confirm != password
    val valid = length >= minLength && (!withConfirm || confirm == password)
    val visualTransformation: VisualTransformation =
        if (visible) VisualTransformation.None else PasswordVisualTransformation()
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.Password)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            // Autofill would offer to save the password to the keyring: opt the dialog's fields out.
            val view = LocalView.current
            SideEffect { view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS }
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(message)
                if (warning != null) {
                    Text(warning, color = MaterialTheme.colorScheme.error)
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.password_label)) },
                    singleLine = true,
                    visualTransformation = visualTransformation,
                    keyboardOptions = keyboard,
                    supportingText = {
                        if (tooShort) Text(pluralStringResource(R.plurals.password_min_length, minLength, minLength))
                    },
                    trailingIcon = {
                        TextButton(onClick = { visible = !visible }) {
                            Text(stringResource(if (visible) R.string.action_hide else R.string.action_show))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (withConfirm) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it },
                        label = { Text(stringResource(R.string.confirm_password_label)) },
                        singleLine = true,
                        visualTransformation = visualTransformation,
                        keyboardOptions = keyboard,
                        isError = mismatch,
                        supportingText = {
                            if (mismatch) Text(stringResource(R.string.password_mismatch))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    val chars = password.toCharArray()
                    password = ""
                    confirm = ""
                    onConfirm(chars)
                },
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
fun RemoveDialog(folderName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.remove_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(folderName, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.remove_message))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.action_remove)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

/** Non-dismissible while running: back and outside taps are ignored; only Cancel is offered. */
@Composable
fun ProgressDialog(running: OperationState.Running, onCancel: () -> Unit) {
    val progress = running.progress
    val fraction = if (progress != null && progress.bytesTotal > 0L) {
        (progress.bytesDone.toFloat() / progress.bytesTotal.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = {
            Text(stringResource(if (running.kind == OpKind.LOCK) R.string.op_lock else R.string.op_unlock))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(running.folderName, style = MaterialTheme.typography.titleSmall)
                if (progress != null) {
                    Text(
                        stringResource(
                            R.string.progress_files,
                            progress.filesDone.toString(),
                            pluralStringResource(R.plurals.file_count, progress.filesTotal, progress.filesTotal),
                        ),
                    )
                }
                if (fraction != null) {
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                progress?.currentName?.let {
                    Text(
                        stringResource(R.string.progress_current, it),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(stringResource(R.string.progress_background), style = MaterialTheme.typography.bodySmall)
                if (running.cancelling) {
                    Text(stringResource(R.string.progress_cancelling))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel, enabled = !running.cancelling) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun ResultDialog(finished: OperationState.Finished, onDismiss: () -> Unit) {
    val isLock = finished.kind == OpKind.LOCK
    val processed = (finished.outcome as? Outcome.Completed)?.processed ?: 0
    val processedText = pluralStringResource(
        if (isLock) R.plurals.encrypted_summary else R.plurals.decrypted_summary,
        processed,
        processed,
    )
    val detail = (finished.outcome as? Outcome.Failed)?.detail
    val (title, body, failures) = when (val outcome = finished.outcome) {
        is Outcome.Failed -> Triple(
            stringResource(R.string.result_title_error),
            stringResource(outcome.message),
            emptyList<Failure>(),
        )
        is Outcome.Completed -> when {
            outcome.cancelled -> Triple(
                stringResource(R.string.result_title_cancelled),
                stringResource(
                    R.string.result_cancelled,
                    pluralStringResource(R.plurals.file_count, outcome.processed, outcome.processed),
                ),
                outcome.failures,
            )
            outcome.failures.isEmpty() -> Triple(
                stringResource(R.string.result_title_done),
                stringResource(if (isLock) R.string.result_lock_success else R.string.result_unlock_success, processedText),
                emptyList<Failure>(),
            )
            else -> Triple(
                stringResource(R.string.result_title_partial),
                stringResource(
                    R.string.result_partial,
                    pluralStringResource(R.plurals.file_count, outcome.processed, outcome.processed),
                    pluralStringResource(R.plurals.failed_file_count, outcome.failures.size, outcome.failures.size),
                ),
                outcome.failures,
            )
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall)
                }
                if (failures.isNotEmpty()) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        failures.forEach { failure ->
                            Text(failure.path, style = MaterialTheme.typography.titleSmall)
                            Text(failure.message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_ok)) }
        },
    )
}
