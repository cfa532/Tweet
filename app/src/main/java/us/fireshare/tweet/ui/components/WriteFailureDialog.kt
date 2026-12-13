package us.fireshare.tweet.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import us.fireshare.tweet.R

/**
 * A failed write (delete, comment, like, follow, pin, profile save...) stays on screen
 * until the user closes it. A toast vanishes after a few seconds, so a failure that lands
 * while the user is looking elsewhere goes unnoticed and the change silently didn't happen.
 *
 * Failures queue and show one at a time, oldest first.
 */
object WriteFailures {
    /** [messageRes] is the headline; [detail] adds the server's or caller's reason, if any. */
    data class Failure(@StringRes val messageRes: Int? = null, val detail: String? = null)

    private val _pending = MutableStateFlow<List<Failure>>(emptyList())
    val pending: StateFlow<List<Failure>> = _pending.asStateFlow()

    fun report(@StringRes messageRes: Int, detail: String? = null) {
        _pending.update { it + Failure(messageRes, detail?.takeIf(String::isNotBlank)) }
    }

    /** For callers that already hold a fully worded, localized message. */
    fun report(message: String) {
        _pending.update { it + Failure(detail = message) }
    }

    fun dismissOldest() {
        _pending.update { it.drop(1) }
    }
}

/** Shown once, at the root of the app, so a failure is visible on whatever screen is open. */
@Composable
fun WriteFailureDialog() {
    val pending by WriteFailures.pending.collectAsState()
    val failure = pending.firstOrNull() ?: return
    val message = listOfNotNull(
        failure.messageRes?.let { stringResource(it) },
        failure.detail
    ).joinToString("\n")

    // A compact card sized to the message, with Close beside it. An AlertDialog's minimum
    // width, 24dp padding and separate button row made a one-line message a large box.
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .widthIn(max = 560.dp),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(vertical = 8.dp)
                )
                TextButton(onClick = WriteFailures::dismissOldest) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    }
}
