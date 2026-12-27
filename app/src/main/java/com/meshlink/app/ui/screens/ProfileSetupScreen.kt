package com.meshlink.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.meshlink.app.ui.components.IdentityAvatar
import com.meshlink.app.ui.theme.MeshSpace
import com.meshlink.app.ui.theme.isMeshDark
import com.meshlink.app.ui.theme.meshGlassBorder
import com.meshlink.app.ui.theme.meshHeroBrush

/**
 * Mandatory first-launch profile creation screen where a new user picks their mesh nickname
 * and reviews their automatically assigned unique MeshLink device ID.
 */
@Composable
fun ProfileSetupScreen(
    uniqueNodeId: String,
    initialNickname: String,
    initialAbout: String,
    onComplete: (nickname: String, about: String) -> Unit
) {
    // Do not pre-fill the auto-generated "Mesh-xxxxxx" placeholder so the user explicitly chooses a nickname.
    val prefill = remember(initialNickname) {
        if (initialNickname.startsWith("Mesh-")) "" else initialNickname
    }
    var nickname by rememberSaveable { mutableStateOf(prefill) }
    var about by rememberSaveable { mutableStateOf(initialAbout) }
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val trimmed = nickname.trim()
    val valid = trimmed.length in 1..64

    val primaryGlow = MaterialTheme.colorScheme.primary.copy(alpha = if (isMeshDark()) 0.14f else 0.09f)
    val tertiaryGlow = MaterialTheme.colorScheme.tertiary.copy(alpha = if (isMeshDark()) 0.11f else 0.07f)
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(primaryGlow, Color.Transparent),
                            center = Offset(size.width * 0.85f, size.height * 0.12f),
                            radius = size.minDimension * 0.85f
                        )
                    )
                    drawRect(
                        brush = Brush.radialGradient(
                            colors = listOf(tertiaryGlow, Color.Transparent),
                            center = Offset(size.width * 0.15f, size.height * 0.80f),
                            radius = size.minDimension * 0.75f
                        )
                    )
                }
                .systemBarsPadding()
                .imePadding(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = MeshSpace.contentWidth)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(meshHeroBrush(), CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.40f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Text(
                    text = "Create your MeshLink profile",
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Choose the nickname nearby devices will see when you message or relay over the offline Bluetooth mesh.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                IdentityAvatar(trimmed.ifBlank { "?" })

                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it.take(64) },
                    label = { Text("Nickname (required)") },
                    placeholder = { Text("e.g. Alex, Priya, Unit-4") },
                    singleLine = true,
                    isError = nickname.isNotEmpty() && !valid,
                    supportingText = { Text("Visible to nearby participants in chats, groups, and channels.") },
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = about,
                    onValueChange = { about = it.take(160) },
                    label = { Text("Status / info (optional)") },
                    placeholder = { Text("e.g. Floor 3, First aid, Available to relay") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    border = meshGlassBorder(emphasized = true),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Your unique Mesh ID", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            TextButton(
                                onClick = {
                                    clipboard.setText(AnnotatedString(uniqueNodeId))
                                    copied = true
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (copied) "Copied" else "Copy")
                            }
                        }
                        SelectionContainer {
                            Text(
                                text = uniqueNodeId,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Text(
                            text = "Automatically assigned unique device identifier bound to your cryptographic keys for end-to-end encryption and multi-hop routing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))

                Button(
                    onClick = { onComplete(trimmed, about.trim()) },
                    enabled = valid,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                ) {
                    Text("Save profile & continue")
                }
            }
        }
    }
}
