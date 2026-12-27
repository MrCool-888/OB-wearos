package com.openbubbles.wear.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TextButton
import androidx.wear.compose.material3.TimeText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import coil.compose.AsyncImage
import com.openbubbles.wear.WatchMedia
import com.openbubbles.wear.WatchRepository
import com.openbubbles.wear.WatchState
import com.openbubbles.wear.protocol.WireMessage
import com.openbubbles.wear.protocol.WireThread
import java.io.File

@Composable
fun ChatScreen(
    state: WatchState,
    threadId: String,
    reverseReplySwipe: Boolean,
    onBack: () -> Unit,
    onReply: () -> Unit,
    onReplyToMessage: (String) -> Unit,
    onOpenPhone: () -> Unit,
    onOpenMedia: (String) -> Unit,
    onSendQueued: () -> Unit,
    onDismissNotice: () -> Unit
) {
    val thread = state.threads[threadId]
    val summary = state.conversations.firstOrNull { it.id == threadId }
    val messages = thread?.messages.orEmpty()
    val listState = rememberScalingLazyListState()
    val scrollPosition = remember(threadId) { ChatScrollPosition() }
    val requesting = threadId in state.requestingThreads
    val canReply = state.canReplyTo(threadId)
    var selectedMessageId by remember(threadId) { mutableStateOf<String?>(null) }
    var editingMessage by remember(threadId) { mutableStateOf<WireMessage?>(null) }
    val haptics = LocalHapticFeedback.current

    val title = thread?.title ?: summary?.title ?: "Conversation"
    val isGroup = thread?.isGroup ?: summary?.isGroup ?: false
    val participants = thread?.participants ?: summary?.participants.orEmpty()

    LaunchedEffect(threadId) {
        WatchRepository.requestThread(threadId)
    }
    LaunchedEffect(threadId, messages.map { it.id }) {
        if (messages.isEmpty()) return@LaunchedEffect
        // The first phone response can arrive before the list has measured the
        // message rows. Wait for that layout without restarting our own scroll.
        val latestIndex = messages.size + 1 // header, status, then message rows
        if (scrollPosition.messageCount == 0) {
            snapshotFlow { listState.layoutInfo.totalItemsCount > latestIndex && !listState.isScrollInProgress }
                .first { it }
        }
        if (scrollPosition.update(messages,
                atLatest = listState.centerItemIndex >= scrollPosition.messageCount,
                scrolling = listState.isScrollInProgress)) {
            listState.scrollToItem(latestIndex)
        }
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
                item(key = "chat-header") {
                    Column {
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
                            ContactAvatar(
                                state = state,
                                avatarId = thread?.avatarId ?: summary?.avatarId,
                                initials = initialsFor(title),
                                size = 32.dp
                            )
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = chatSubtitle(isGroup, participants),
                                    style = MaterialTheme.typography.bodyExtraSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        val notice = state.error
                        if (notice != null) {
                            Spacer(Modifier.height(6.dp))
                            NoticeCard(
                                message = notice,
                                isError = state.error != null,
                                onDismiss = onDismissNotice
                            )
                        }
                    }
                }

                item(key = "chat-status") {
                    ChatStatus(
                        state = state,
                        thread = thread,
                        hasSummary = summary != null,
                        requesting = requesting,
                        canReply = canReply
                    )
                }

                if (thread == null && summary == null) {
                    item(key = "chat-unavailable") {
                        Card(
                            onClick = { WatchRepository.requestThread(threadId) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column {
                                Text(
                                    text = "Conversation not available",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "Enable the Wear patch in OpenBubbles, then refresh this conversation.",
                                    style = MaterialTheme.typography.bodyExtraSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else if (messages.isEmpty()) {
                    item(key = "chat-empty") {
                        NoticeCard(
                            message = if (state.directBridge) "No messages loaded. Refresh the conversation to load recent history."
                                else "Enable the Wear patch in OpenBubbles to load conversation history.",
                            isError = false
                        )
                    }
                } else {
                    items(
                        items = messages,
                        key = { "message:${it.id}" }
                    ) { message ->
                        val primaryMediaId = message.attachmentIds.firstOrNull()
                        MessageBubble(
                            message = message,
                            transport = message.transport ?: thread?.transport ?: summary?.transport,
                            reverseReplySwipe = reverseReplySwipe,
                            media = primaryMediaId?.let { state.media[it] },
                            requestingMedia = primaryMediaId != null && primaryMediaId in state.requestingMedia,
                            showSender = isGroup && !message.fromMe,
                            onOpenMedia = onOpenMedia,
                            onShowActions = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                selectedMessageId = message.id
                            },
                            onReply = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onReplyToMessage(message.id)
                            },
                            reacting = message.id in state.reactingMessages,
                            editing = message.id in state.editingMessages
                        )
                    }
                }

                if (state.error == null && state.info != null) {
                    item(key = "chat-info") {
                        NoticeCard(message = state.info, isError = false, onDismiss = onDismissNotice)
                    }
                }

                item(key = "chat-actions") {
                    ChatActions(
                        state = state,
                        threadId = threadId,
                        canReply = canReply,
                        requesting = requesting,
                        onReply = onReply,
                        onOpenPhone = onOpenPhone,
                        onSendQueued = onSendQueued,
                        onRefresh = { WatchRepository.requestThread(threadId) },
                        onMarkRead = { WatchRepository.markRead(threadId) }
                    )
                }
            }
        }
    }
    messages.firstOrNull { it.id == selectedMessageId && !it.unsent }?.let { message ->
        val canChange = state.phoneOnline && state.directBridge && state.relayEnabled &&
            message.id !in state.unsendingMessages && message.id !in state.editingMessages
        MessageActionsDialog(
            message = message,
            canReact = state.phoneOnline && state.directBridge && state.relayEnabled &&
                message.id !in state.reactingMessages,
            canReply = canReply && state.relayEnabled,
            canUnsend = canChange,
            canEdit = canChange,
            onDismiss = { selectedMessageId = null },
            onReact = { reaction, partIndex ->
                if (WatchRepository.react(threadId, message.id, reaction, partIndex)) selectedMessageId = null
            },
            onReply = {
                selectedMessageId = null
                onReplyToMessage(message.id)
            },
            onEdit = {
                WatchRepository.clearNotices()
                editingMessage = message
                selectedMessageId = null
            },
            onUnsend = {
                if (WatchRepository.unsend(threadId, message.id)) selectedMessageId = null
            }
        )
    }
    editingMessage?.takeIf { draft -> messages.any { it.id == draft.id && !it.unsent } }?.let { message ->
        EditMessageDialog(
            message = message,
            online = state.phoneOnline && state.directBridge && state.relayEnabled,
            error = state.error,
            onDismiss = { editingMessage = null },
            onSave = { text ->
                if (WatchRepository.editMessage(threadId, message.id, message.text, text)) editingMessage = null
            }
        )
    }
}

@Composable
private fun ChatStatus(
    state: WatchState,
    thread: WireThread?,
    hasSummary: Boolean,
    requesting: Boolean,
    canReply: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val color: Color
    val title: String
    val detail: String
    when {
        thread == null && hasSummary -> {
            color = scheme.primary
            title = if (requesting) "Loading conversation…" else "Waiting for the phone"
            detail = "The watch is asking the phone for the latest messages."
        }

        thread == null -> {
            color = scheme.error
            title = "Not loaded"
            detail = "This chat isn't cached on the watch yet."
        }

        !state.phoneOnline -> {
            color = scheme.tertiary
            title = "Phone offline"
            detail = if (state.queuedCount > 0) {
                "Showing cached messages. Your reply is queued until the phone reconnects."
            } else {
                "Showing the last messages cached on the watch. Sends will be queued."
            }
        }

        !canReply -> {
            color = scheme.tertiary
            title = "Read only"
            detail = "Enable the Wear patch in OpenBubbles to send messages."
        }

        else -> {
            color = scheme.primary
            title = "Live through your phone"
            detail = "Your normal OpenBubbles account and encryption are used."
        }
    }
    StatusLine(
        color = color,
        title = title,
        detail = detail,
        modifier = Modifier.padding(horizontal = 8.dp)
    )
}

@Composable
private fun MessageBubble(
    message: WireMessage,
    transport: String?,
    reverseReplySwipe: Boolean,
    media: WatchMedia?,
    requestingMedia: Boolean,
    showSender: Boolean,
    onOpenMedia: (String) -> Unit,
    onShowActions: () -> Unit,
    onReply: () -> Unit,
    reacting: Boolean,
    editing: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val fromMe = message.fromMe
    if (message.unsent) {
        Text(
            text = "Message unsent",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodyExtraSmall,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        return
    }
    val container = if (fromMe) outgoingBubbleColor(transport) else scheme.surfaceContainerHigh
    val content = if (fromMe) Color.White else scheme.onSurface
    val secondaryContent = content.copy(alpha = if (fromMe) 0.9f else 0.7f)
    val shape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = 16.dp,
        bottomStart = if (fromMe) 16.dp else 4.dp,
        bottomEnd = if (fromMe) 4.dp else 16.dp
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp),
        horizontalArrangement = if (fromMe) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.9f)
                .swipeToReply(enabled = message.canReply, fromMe = fromMe,
                    reverse = reverseReplySwipe, onReply = onReply)
                .clip(shape)
                .background(container)
                .combinedClickable(
                    enabled = message.canReact || message.canReply || message.canUnsendAt() || message.canEditAt(),
                    onClick = {},
                    onLongClick = onShowActions,
                    onLongClickLabel = "Message actions"
                )
                .padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            val sender = message.sender
            if (showSender && !sender.isNullOrBlank()) {
                Text(
                    text = sender,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.primary
                )
            }
            message.replyTo?.let { quote ->
                MessageQuote(quote = quote, color = content)
                Spacer(Modifier.height(5.dp))
            }
            if (message.attachment) {
                AttachmentBubble(
                    message = message,
                    media = media,
                    requesting = requestingMedia,
                    content = content,
                    onOpenMedia = onOpenMedia,
                    onLongPress = onShowActions,
                    canShowActions = message.canReact || message.canReply || message.canUnsendAt()
                )
                if (message.text.isNotBlank()) Spacer(Modifier.height(4.dp))
            }
            if (message.text.isNotBlank()) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = content
                )
            } else if (!message.attachment) {
                Text(
                    text = message.displayText,
                    style = MaterialTheme.typography.bodySmall,
                    color = content
                )
            }
            ReactionBadges(message.reactions, content)
            if (message.replyCount > 0) Text(
                text = "${message.replyCount} ${if (message.replyCount == 1) "reply" else "replies"}",
                style = MaterialTheme.typography.labelSmall,
                color = secondaryContent
            )
            if (reacting) Text("Reacting…", style = MaterialTheme.typography.labelSmall, color = secondaryContent)
            if (editing || message.editedAt > 0L) {
                Text(if (editing) "Saving edit…" else "Edited",
                    style = MaterialTheme.typography.labelSmall, color = secondaryContent)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = clockTime(message.timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryContent
                )
                when (message.status) {
                    "retrying" -> Text(
                        text = " · Retrying",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryContent
                    )

                    "sending" -> Text(
                        text = " · Sending…",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryContent
                    )

                    "queued" -> Text(
                        text = " · Queued",
                        style = MaterialTheme.typography.labelSmall,
                        color = content.copy(alpha = 0.8f)
                    )

                    "failed" -> Text(
                        text = " · Not sent",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (fromMe) content else scheme.error,
                        fontWeight = FontWeight.SemiBold
                    )

                    "sent" -> Text(
                        text = " · Sent",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryContent
                    )

                    "delivered" -> Text(
                        text = " · Delivered",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryContent
                    )

                    "read" -> Text(
                        text = " · Read",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryContent
                    )

                    "unconfirmed" -> Text(
                        text = " · Not confirmed",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (fromMe) content else scheme.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentBubble(
    message: WireMessage,
    media: WatchMedia?,
    requesting: Boolean,
    content: Color,
    onOpenMedia: (String) -> Unit,
    onLongPress: () -> Unit,
    canShowActions: Boolean
) {
    val mediaIds = message.attachmentIds
    val mediaId = mediaIds.firstOrNull()
    val isCollection = mediaIds.size > 1
    val isGif = media?.isGif == true || message.mediaMime == "image/gif"
    val thumbnailShape = RoundedCornerShape(10.dp)
    when {
        media != null && mediaId != null -> {
            AsyncImage(
                model = File(media.path),
                contentDescription = when {
                    isCollection -> "${mediaIds.size} photos"
                    isGif -> "Animated GIF"
                    else -> "Photo"
                },
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(112.dp)
                    .clip(thumbnailShape)
                    .combinedClickable(
                        onClick = { onOpenMedia(message.id) },
                        onLongClick = onLongPress.takeIf { canShowActions },
                        onLongClickLabel = "Message actions"
                    )
            )
            Text(
                text = when {
                    isCollection -> "${mediaIds.size} photos · Tap to view"
                    isGif -> "Tap to play GIF"
                    else -> "Tap to view photo"
                },
                style = MaterialTheme.typography.labelSmall,
                color = content.copy(alpha = 0.7f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }

        mediaId != null && requesting && !isCollection -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .clip(thumbnailShape)
                    .background(content.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (isGif) "Loading GIF…" else "Loading photo…",
                    style = MaterialTheme.typography.labelMedium,
                    color = content.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center
                )
            }
        }

        mediaId != null -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .clip(thumbnailShape)
                    .background(content.copy(alpha = 0.12f))
                    .combinedClickable(
                        onClick = {
                            if (isCollection) onOpenMedia(message.id) else WatchRepository.requestMedia(mediaId)
                        },
                        onLongClick = onLongPress.takeIf { canShowActions },
                        onLongClickLabel = "Message actions"
                    ),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = when {
                            isCollection -> "${mediaIds.size} photos"
                            isGif -> "Load GIF"
                            else -> "Load photo"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = content
                    )
                    Text(
                        text = if (isCollection) "Open collection" else "From your phone",
                        style = MaterialTheme.typography.labelSmall,
                        color = content.copy(alpha = 0.7f)
                    )
                }
            }
        }

        else -> {
            Text(
                text = message.displayText,
                style = MaterialTheme.typography.bodySmall,
                color = content
            )
        }
    }
}

@Composable
private fun ChatActions(
    state: WatchState,
    threadId: String,
    canReply: Boolean,
    requesting: Boolean,
    onReply: () -> Unit,
    onOpenPhone: () -> Unit,
    onSendQueued: () -> Unit,
    onRefresh: () -> Unit,
    onMarkRead: () -> Unit
) {
    val canMarkRead = state.directBridge && (state.threads[threadId]?.canMarkRead == true ||
        state.conversations.firstOrNull { it.id == threadId }?.canMarkRead == true)
    val sending = threadId in state.sendingThreads
    val queuedCount = state.queuedSends.count { it.threadId == threadId }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(
            onClick = onReply,
            enabled = canReply && state.relayEnabled && !sending,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                when {
                    canReply -> "Send message"
                    else -> "Send unavailable"
                }
            )
        }

        if (!state.phoneOnline && canReply) {
            Text(
                text = "Phone offline. Messages are saved on the watch and sent when it reconnects.",
                style = MaterialTheme.typography.bodyExtraSmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
        }

        if (queuedCount > 0 && !state.phoneOnline) {
            Text(
                text = "$queuedCount queued ${if (queuedCount == 1) "message" else "messages"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            FilledTonalButton(
                onClick = onSendQueued,
                enabled = state.phoneOnline,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    when {
                        state.phoneOnline -> "Send queued now"
                        else -> "Queued until reconnect"
                    }
                )
            }
        }

        if (canMarkRead) {
            FilledTonalButton(
                onClick = onMarkRead,
                enabled = state.phoneOnline,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Mark as read")
            }
        }

        TextButton(
            onClick = onOpenPhone,
            enabled = state.phoneOnline,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Open on phone")
        }

        TextButton(
            onClick = onRefresh,
            enabled = !requesting,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (requesting) "Refreshing…" else "Refresh chat")
        }
    }
}
