package com.meshlink.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.meshlink.app.domain.search.HistorySearchResult
import com.meshlink.app.domain.search.SearchDatePreset
import com.meshlink.app.domain.search.SearchScope
import com.meshlink.app.presentation.viewmodels.MeshUiState
import com.meshlink.app.ui.components.EmptyConversation
import com.meshlink.app.ui.components.IdentityAvatar
import com.meshlink.app.ui.theme.MeshSpace

@Composable
fun SearchScreen(
    state: MeshUiState,
    onQueryChange: (String) -> Unit,
    onScopeChange: (SearchScope) -> Unit,
    onContactFilterChange: (String?) -> Unit,
    onGroupFilterChange: (String?) -> Unit,
    onChannelFilterChange: (String?) -> Unit,
    onDatePresetChange: (SearchDatePreset) -> Unit,
    onOpenResult: (HistorySearchResult) -> Unit
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            singleLine = true,
            label = { Text("Search encrypted local history") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (state.searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "Clear search")
                    }
                }
            }
        )

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(SearchScope.entries) { scope ->
                FilterChip(
                    selected = state.searchScope == scope,
                    onClick = { onScopeChange(scope) },
                    label = { Text(scope.label) }
                )
            }
        }

        if (state.searchScope == SearchScope.DIRECT && state.destinations.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = state.searchContactId == null,
                        onClick = { onContactFilterChange(null) },
                        label = { Text("All contacts") }
                    )
                }
                items(state.destinations, key = { it.id }) { contact ->
                    FilterChip(
                        selected = state.searchContactId == contact.id,
                        onClick = { onContactFilterChange(if (state.searchContactId == contact.id) null else contact.id) },
                        label = { Text(contact.name) }
                    )
                }
            }
        }

        if (state.searchScope == SearchScope.GROUP && state.groups.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = state.searchGroupId == null,
                        onClick = { onGroupFilterChange(null) },
                        label = { Text("All groups") }
                    )
                }
                items(state.groups, key = { it.id }) { group ->
                    FilterChip(
                        selected = state.searchGroupId == group.id,
                        onClick = { onGroupFilterChange(if (state.searchGroupId == group.id) null else group.id) },
                        label = { Text(group.name) }
                    )
                }
            }
        }

        if (state.searchScope == SearchScope.CHANNEL && state.channels.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = state.searchChannelName == null,
                        onClick = { onChannelFilterChange(null) },
                        label = { Text("All channels") }
                    )
                }
                items(state.channels, key = { it.name }) { ch ->
                    FilterChip(
                        selected = state.searchChannelName == ch.name,
                        onClick = { onChannelFilterChange(if (state.searchChannelName == ch.name) null else ch.name) },
                        label = { Text(ch.name) }
                    )
                }
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(SearchDatePreset.entries) { preset ->
                FilterChip(
                    selected = state.searchDatePreset == preset,
                    onClick = { onDatePresetChange(preset) },
                    label = { Text(preset.label) }
                )
            }
        }

        if (state.searchBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        val hasFilter = state.searchQuery.isNotBlank() ||
            state.searchScope != SearchScope.ALL ||
            state.searchDatePreset != SearchDatePreset.ANY ||
            state.searchContactId != null ||
            state.searchGroupId != null ||
            state.searchChannelName != null

        if (state.searchResults.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                EmptyConversation(
                    title = if (hasFilter) "No matching messages" else "Search your local history",
                    description = if (hasFilter) "Try a different keyword or adjust the contact, group, channel, or date filters."
                    else "Search decrypted messages on this phone by keyword, contact, group, channel, or date."
                )
            }
        } else {
            Text(
                "${state.searchResults.size} result${if (state.searchResults.size == 1) "" else "s"}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(
                    state.searchResults,
                    key = { "${it.targetType}:${it.targetId}:${it.packet.sourceId}:${it.packet.messageId}" }
                ) { result ->
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable { onOpenResult(result) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(MeshSpace.medium),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            IdentityAvatar(result.targetTitle, group = result.targetType != SearchScope.DIRECT)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        result.targetTitle,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stamp(result.packet.timestamp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    "${result.senderLabel}: ${result.previewText}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    when (result.targetType) {
                                        SearchScope.DIRECT -> "Direct chat"
                                        SearchScope.GROUP -> "Group chat"
                                        SearchScope.CHANNEL -> "Local channel"
                                        SearchScope.ALL -> "Message"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
