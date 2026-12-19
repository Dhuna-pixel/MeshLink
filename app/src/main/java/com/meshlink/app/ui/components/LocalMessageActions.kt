package com.meshlink.app.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.meshlink.app.ui.theme.DarkColorScheme

/** Shared bubble actions; the only deletion scope offered is this device. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LocalMessageActions(delete: () -> Unit, enabled: Boolean = true, content: @Composable (Modifier) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    Box {
        content(if (enabled) Modifier.combinedClickable(onClick = {}, onLongClickLabel = "Message actions",
            onLongClick = { menu = true }) else Modifier)
        MaterialTheme(colorScheme = DarkColorScheme) {
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Delete for me") },
                    leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                    onClick = { menu = false; confirm = true })
            }
            if (confirm) AlertDialog(onDismissRequest = { confirm = false },
                title = { Text("Delete this message?") },
                text = { Text("This removes the message from your local history. Other people keep their copy. Messages already sending may still be delivered.") },
                confirmButton = { TextButton({ confirm = false; delete() }) { Text("Delete for me") } },
                dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } })
        }
    }
}
