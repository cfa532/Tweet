package us.fireshare.tweet.ui.components

import android.net.Uri
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import us.fireshare.tweet.R
import us.fireshare.tweet.datamodel.MimeiFileType
import us.fireshare.tweet.widget.RetainedFilePreview
import us.fireshare.tweet.widget.UploadFilePreview

/**
 * Composable for the main text input field with mention suggestions
 */
@Composable
fun ComposeTextField(
    text: String,
    onTextChange: (String) -> Unit,
    onMentionSearch: (String) -> Unit,
    suggestions: List<String>,
    onSuggestionSelected: (String) -> Unit,
    onClearSuggestions: () -> Unit,
    maxLines: Int = 10,
    modifier: Modifier = Modifier,
    readOnly: Boolean = false,
    minHeight: Dp = 200.dp
) {
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    OutlinedTextField(
        value = text,
        readOnly = readOnly,
        onValueChange = { newText ->
            onTextChange(newText)
            
            // Handle mention suggestions
            if (newText.contains("@") && newText.length > text.length) {
                val query = newText.substringAfterLast("@")
                if (query.isNotEmpty()) {
                    onMentionSearch(query)
                }
            } else {
                onClearSuggestions()
            }
        },
        label = { Text(stringResource(R.string.whats_happening)) },
        maxLines = maxLines,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .alpha(0.7f)
            .focusRequester(focusRequester)
            .onFocusChanged {
                if (it.isFocused) {
                    keyboardController?.show()
                }
            },
        trailingIcon = {
            if (suggestions.isNotEmpty()) {
                IconButton(onClick = onClearSuggestions) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.close_suggestions)
                    )
                }
            }
        }
    )

    // Mention suggestions dropdown
    if (suggestions.isNotEmpty()) {
        DropdownMenu(
            expanded = true,
            onDismissRequest = onClearSuggestions,
            modifier = Modifier
                .height(IntrinsicSize.Min)
                .border(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(8.dp)
                )
        ) {
            suggestions.forEach { suggestion ->
                DropdownMenuItem(
                    text = { Text("@$suggestion") },
                    onClick = {
                        onSuggestionSelected(suggestion)
                        onClearSuggestions()
                        focusManager.clearFocus()
                    }
                )
            }
        }
    }
}

/** An attachment shown in an editor: one already stored on the tweet, or a file to upload. */
sealed interface EditorAttachment {
    data class Stored(val media: MimeiFileType) : EditorAttachment
    data class Upload(val uri: Uri) : EditorAttachment
}

/**
 * Previews the attachments in the order given. With [onMoveAttachment], a long press
 * picks a tile up and dragging it past half of a neighbour swaps the two.
 */
@Composable
fun AttachmentPreviewRow(
    attachments: List<EditorAttachment>,
    onRemoveAttachment: (EditorAttachment) -> Unit,
    modifier: Modifier = Modifier,
    storedAttachmentBaseUrl: String? = null,
    onMoveAttachment: ((from: Int, to: Int) -> Unit)? = null,
    enabled: Boolean = true
) {
    if (attachments.isEmpty()) return
    val spacing = 8.dp
    val spacingPx = with(LocalDensity.current) { spacing.toPx() }
    val latestAttachments by rememberUpdatedState(attachments)
    val latestOnMove by rememberUpdatedState(onMoveAttachment)
    val widths = remember { mutableStateMapOf<EditorAttachment, Int>() }
    var dragged by remember { mutableStateOf<EditorAttachment?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val canMove = onMoveAttachment != null && enabled

    Column(modifier = modifier) {
        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(spacing)
        ) {
            for (attachment in attachments) key(attachment) {
                val isDragged = attachment == dragged
                Box(
                    modifier = Modifier
                        .onSizeChanged { widths[attachment] = it.width }
                        .zIndex(if (isDragged) 1f else 0f)
                        .graphicsLayer { translationX = if (isDragged) dragOffset else 0f }
                        .then(if (!canMove) Modifier else Modifier.pointerInput(attachment) {
                            // The order as this drag has moved it. Several touch events can
                            // arrive before the row recomposes with a move, so each swap must
                            // be decided against the previous swap, not the last composition.
                            var order = emptyList<EditorAttachment>()
                            detectDragGesturesAfterLongPress(
                                onDragStart = { order = latestAttachments; dragged = attachment; dragOffset = 0f },
                                onDragEnd = { dragged = null; dragOffset = 0f },
                                onDragCancel = { dragged = null; dragOffset = 0f },
                                onDrag = { change, amount ->
                                    change.consume()
                                    dragOffset += amount.x
                                    val from = order.indexOf(attachment)
                                    val to = if (dragOffset > 0) from + 1 else from - 1
                                    val neighbour = order.getOrNull(to) ?: return@detectDragGesturesAfterLongPress
                                    val step = (widths[neighbour] ?: 0) + spacingPx
                                    if (abs(dragOffset) > step / 2) {
                                        order = order.toMutableList().apply { add(to, removeAt(from)) }
                                        latestOnMove?.invoke(from, to)
                                        // The tile now sits a step further along; keep it under the finger.
                                        dragOffset -= if (to > from) step else -step
                                    }
                                }
                            )
                        })
                ) {
                    when (attachment) {
                        is EditorAttachment.Stored -> RetainedFilePreview(
                            attachment = attachment.media,
                            baseUrl = storedAttachmentBaseUrl,
                            onRemove = { onRemoveAttachment(attachment) },
                            enabled = enabled
                        )
                        is EditorAttachment.Upload -> UploadFilePreview(
                            uri = attachment.uri,
                            onCheckedChange = { _, isChecked ->
                                if (!isChecked) onRemoveAttachment(attachment)
                            },
                            enabled = enabled
                        )
                    }
                }
            }
        }
    }
}

/**
 * Composable for the action buttons row (checkbox, camera, file picker, send)
 */
@Composable
fun ActionButtonsRow(
    isChecked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    checkboxLabel: String,
    onCameraClick: () -> Unit,
    onFilePickerClick: () -> Unit,
    onSendClick: () -> Unit,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End
    ) {
        Row(
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .weight(1f)
                .alpha(0.9f)
                .size(40.dp)
        ) {
            Checkbox(
                checked = isChecked,
                onCheckedChange = onCheckedChange,
                enabled = enabled
            )
            Text(
                text = checkboxLabel,
                style = MaterialTheme.typography.bodyMedium
            )
        }

        Spacer(Modifier.weight(1f))

        // Camera button
        IconButton(onClick = onCameraClick, enabled = enabled) {
            Icon(
                painter = painterResource(R.drawable.ic_camera),
                contentDescription = stringResource(R.string.open_camera),
                tint = MaterialTheme.colorScheme.surfaceTint,
                modifier = Modifier.size(32.dp)
            )
        }
        
        Spacer(modifier = Modifier.width(8.dp))

        // File picker button
        IconButton(onClick = onFilePickerClick, enabled = enabled) {
            Icon(
                painter = painterResource(R.drawable.ic_photo_plus),
                contentDescription = stringResource(R.string.upload_file),
                tint = MaterialTheme.colorScheme.surfaceTint,
                modifier = Modifier.size(44.dp)
            )
        }
    }
}
