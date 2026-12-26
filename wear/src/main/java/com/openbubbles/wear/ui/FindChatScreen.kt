package com.openbubbles.wear.ui

import android.app.Activity
import android.app.RemoteInput
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.input.RemoteInputIntentHelper
import com.openbubbles.wear.WatchRepository
import com.openbubbles.wear.WatchState
import com.openbubbles.wear.protocol.ThreadSummary

private const val ADDRESS_INPUT_KEY = "openbubbles_wear_new_address"

@Composable
fun FindChatScreen(
    state: WatchState,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onOpenContacts: () -> Unit,
    onDismissNotice: () -> Unit
) {
    val listState = rememberScalingLazyListState()
    var choice by remember { mutableStateOf<String?>(null) }
    val recipients = state.directChats
    val groups = state.groups

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val address = result.data
            ?.let { RemoteInput.getResultsFromIntent(it) }
            ?.getCharSequence(ADDRESS_INPUT_KEY)
            ?.toString()
            ?.trim()
        if (!address.isNullOrEmpty()) {
            if (WatchRepository.chatsByAddress(address).size > 1) choice = address
            else WatchRepository.findChatByAddress(address)?.let(onOpenChat)
        }
    }

    fun enterRecipient() {
        val input = RemoteInput.Builder(ADDRESS_INPUT_KEY)
            .setLabel("Phone number or email")
            .build()
        val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
        RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(input))
        RemoteInputIntentHelper.putTitleExtra(intent, "Find a chat")
        runCatching { launcher.launch(intent) }
    }

    Box(
        Modifier
            .fillMaxSize()
            .swipeToDismiss(onBack)
    ) {
        AppScaffold(timeText = { TimeText() }) {
            ScalingLazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 8.dp,
                    end = 8.dp,
                    top = 30.dp,
                    bottom = 44.dp
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ArrowBack,
                                contentDescription = "Back"
                            )
                        }
                        Spacer(Modifier.width(2.dp))
                        Text(
                            text = "Find a chat",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                choice?.let { address ->
                    item { SectionHeader("Choose a service") }
                    items(WatchRepository.chatsByAddress(address), key = { "route-${it.id}" }) { chat ->
                        RecipientCard(state, chat) { onOpenChat(chat.id) }
                    }
                    item { Button(onClick = { choice = null }) { Text("Cancel") } }
                    return@ScalingLazyColumn
                }

                val notice = state.error ?: state.info
                if (notice != null) {
                    item {
                        NoticeCard(
                            message = notice,
                            isError = state.error != null,
                            onDismiss = onDismissNotice
                        )
                    }
                }

                if (!state.phoneOnline) {
                    item {
                        NoticeCard(
                            message = "Phone offline. Only chats already saved on the watch can be opened.",
                            isError = false
                        )
                    }
                }

                item {
                    Button(onClick = onOpenContacts, modifier = Modifier.fillMaxWidth()) {
                        Text("Choose a contact")
                    }
                }

                item {
                    Button(
                        onClick = { enterRecipient() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Enter number or email")
                    }
                }

                if (recipients.isNotEmpty()) {
                    item {
                        SectionHeader("Recent OpenBubbles chats")
                    }
                    items(
                        items = recipients,
                        key = { it.id }
                    ) { summary ->
                        RecipientCard(state, summary) { onOpenChat(summary.id) }
                    }
                } else {
                    item {
                        Card(
                            onClick = onOpenContacts,
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            )
                        ) {
                            Column {
                                Text(
                                    text = "No recent chats yet",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (state.directBridge) "Choose a contact or enter a number/email. OpenBubbles creates the conversation when you send your first message."
                                        else "Enable the Wear bridge in OpenBubbles to choose a contact or start a conversation.",
                                    style = MaterialTheme.typography.bodyExtraSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                item { SectionHeader("OpenBubbles chats") }
                item { ChatDiscoveryControls(state) }
                items(groups, key = { "group-${it.id}" }) { group ->
                    RecipientCard(state, group) { onOpenChat(group.id) }
                }
                if (groups.isEmpty()) item {
                    Text(if (state.directBridge) "Find existing groups directly in OpenBubbles. Creating new groups is not supported."
                        else "Enable the Wear bridge in OpenBubbles to find existing groups and chats.",
                        style = MaterialTheme.typography.bodyExtraSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                item {
                    Text(
                        text = "Sends are performed by OpenBubbles on your phone. Your account and encryption stay there.",
                        style = MaterialTheme.typography.bodyExtraSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }            }
        }
    }
}

@Composable
private fun RecipientCard(state: WatchState, summary: ThreadSummary, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ContactAvatar(state, summary.avatarId, initialsFor(summary.title))
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(summary.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(transportDisplayName(summary.transport),
                    if (summary.isGroup) "Group chat" else summary.address).joinToString(" · ").ifEmpty { "OpenBubbles" },
                    style = MaterialTheme.typography.bodyExtraSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
