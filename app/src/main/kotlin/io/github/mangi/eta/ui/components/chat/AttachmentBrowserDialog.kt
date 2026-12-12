package io.github.mangi.eta.ui.components.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.AttachmentDirectoryBrowser
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** All actions are read-only. Nothing is sent until the user sends the chat draft. */
@Composable
internal fun AttachmentBrowserDialog(
    initialPath: String,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onSelect: (List<String>) -> Unit,
) {
    var path by remember { mutableStateOf(initialPath) }
    var revision by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<AttachmentDirectoryBrowser.Result?>(null) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    val filter = remember { TextFieldState() }
    val pathInput = remember(path) { TextFieldState(path) }
    val listState = rememberLazyListState()
    LaunchedEffect(path, revision) {
        loading = true
        result = null
        filter.setTextAndPlaceCursorAtEnd("")
        listState.scrollToItem(0)
        result = withContext(Dispatchers.IO) { AttachmentDirectoryBrowser().list(path) }
        loading = false
    }
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop() ?: backdrop,
        title = stringResource(R.string.attachment_browser_title),
        summary = stringResource(R.string.attachment_browser_notice),
        onDismissRequest = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassTextField(
                    state = pathInput,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    label = stringResource(R.string.ui_absolute_path_9ac6fc),
                    modifier = Modifier.weight(1f),
                )
                BrowserLink(stringResource(R.string.attachment_browser_go)) {
                    val target = pathInput.text.toString()
                    if (AttachmentDirectoryBrowser.validPath(target)) {
                        path = target.trimEnd('/').ifEmpty { "/" }
                        revision++
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                BrowserLink(stringResource(R.string.attachment_browser_storage)) { path = "/storage/emulated/0" }
                BrowserLink("/") { path = "/" }
                BrowserLink("/data") { path = "/data" }
                BrowserLink(stringResource(R.string.attachment_browser_up)) {
                    path = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
                }
            }
            GlassTextField(
                state = filter,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.attachment_browser_filter),
                useLabelAsPlaceholder = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val listing = (result as? AttachmentDirectoryBrowser.Result.Success)?.listing
            LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().height(240.dp)) {
                if (loading) {
                    item { BrowserStatus(stringResource(R.string.attachment_browser_loading)) }
                } else if (result is AttachmentDirectoryBrowser.Result.Failure) {
                    item {
                        val error = (result as AttachmentDirectoryBrowser.Result.Failure).error
                        BrowserStatus(stringResource(when (error) {
                            AttachmentDirectoryBrowser.Error.RootRequired -> R.string.attachment_browser_root_required
                            AttachmentDirectoryBrowser.Error.TimedOut -> R.string.attachment_browser_timeout
                            AttachmentDirectoryBrowser.Error.OutputLimit -> R.string.attachment_browser_output_limit
                            else -> R.string.attachment_browser_denied
                        }))
                        BrowserLink(stringResource(R.string.attachment_browser_retry)) { revision++ }
                    }
                } else if (listing != null) {
                    val visible = listing.entries.filter { it.name.contains(filter.text.toString(), ignoreCase = true) }
                    if (visible.isEmpty()) item { BrowserStatus(stringResource(R.string.attachment_browser_empty)) }
                    items(visible, key = { it.path }) { entry ->
                        val checked = entry.path in selected
                        Text(
                            text = if (entry.directory) entry.name + "/" else
                                (if (checked) "[x] " else "[ ] ") + entry.name,
                            color = if (checked) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                            style = MiuixTheme.textStyles.body2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (entry.directory) path = entry.path
                                else if (checked) selected = selected - entry.path
                                else if (selected.size < 50) selected = selected + entry.path
                            }.padding(vertical = 12.dp),
                        )
                    }
                    if (listing.limited) item { BrowserStatus(stringResource(R.string.attachment_browser_limited)) }
                }
            }
            BrowserStatus(stringResource(R.string.attachment_browser_selection, selected.size))
            if (selected.isNotEmpty()) {
                Text(
                    text = selected.joinToString("\n"),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                BrowserLink(stringResource(R.string.attachment_browser_clear)) { selected = emptySet() }
            }
            DialogActions(
                confirmText = stringResource(R.string.attachment_add),
                confirmEnabled = selected.isNotEmpty() && !loading,
                onCancel = onDismiss,
                onConfirm = { onSelect(selected.toList()) },
            )
        }
    }
}

@Composable
private fun BrowserLink(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        color = MiuixTheme.colorScheme.primary,
        style = MiuixTheme.textStyles.body2,
        modifier = Modifier.clickable(onClick = onClick).padding(vertical = 8.dp),
    )
}

@Composable
private fun BrowserStatus(text: String) {
    Text(text = text, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurface)
}
