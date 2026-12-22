package dev.herdertower.phone.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * A dialog to type in. It looks like the others, but it stands in the room the
 * keyboard leaves and its buttons are always in view: what doesn't fit (very
 * large letters on a small phone) scrolls above them. The system's own dialog
 * is pushed up as a whole, with Send behind the keyboard. TalkBack says its
 * title when it opens, as it says "Dialog" for the system's.
 * [beside]: a tap beside it, or Back; the same as Cancel unless words would be lost by it.
 */
@Composable
fun WordsDialog(title: String, onClose: () -> Unit, beside: () -> Unit = onClose, scroll: ScrollState = rememberScrollState(), confirm: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val close by rememberUpdatedState(beside)
    Dialog(beside, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // The window is as large as the screen, so a tap beside the dialog is seen here.
        BoxWithConstraints(
            Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { close() } }.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            val edge = if (maxHeight < 360.dp) 16.dp else 24.dp
            Surface(Modifier.widthIn(min = 280.dp, max = 560.dp).semantics { paneTitle = title }.pointerInput(Unit) { detectTapGestures { } }, shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor, tonalElevation = AlertDialogDefaults.TonalElevation) {
                Column(Modifier.padding(start = edge, end = edge, top = edge, bottom = edge - 8.dp)) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(scroll)) {
                        Text(title, Modifier.padding(bottom = 16.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = AlertDialogDefaults.titleContentColor)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
                    }
                    Row(Modifier.fillMaxWidth().padding(top = edge - 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton(onClick = onClose) { Text("Cancel") }
                        confirm()
                    }
                }
            }
        }
    }
}
