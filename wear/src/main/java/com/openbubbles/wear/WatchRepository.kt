package com.openbubbles.wear

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.openbubbles.wear.protocol.ActionResult
import com.openbubbles.wear.protocol.BridgeError
import com.openbubbles.wear.protocol.ContactsPage
import com.openbubbles.wear.protocol.ContactsRequest
import com.openbubbles.wear.protocol.EditMessageRequest
import com.openbubbles.wear.protocol.WatchContact
import com.openbubbles.wear.protocol.MarkReadRequest
import com.openbubbles.wear.protocol.MediaPayload
import com.openbubbles.wear.protocol.MediaRequest
import com.openbubbles.wear.protocol.MessageReference
import com.openbubbles.wear.protocol.OpenPhoneRequest
import com.openbubbles.wear.protocol.PingPayload
import com.openbubbles.wear.protocol.PongPayload
import com.openbubbles.wear.protocol.Protocol
import com.openbubbles.wear.protocol.ReactionRequest
import com.openbubbles.wear.protocol.UnsendRequest
import com.openbubbles.wear.protocol.Tapback
import com.openbubbles.wear.protocol.SendRequest
import com.openbubbles.wear.protocol.SyncPayload
import com.openbubbles.wear.protocol.SyncRequest
import com.openbubbles.wear.protocol.ThreadPayload
import com.openbubbles.wear.protocol.ThreadRequest
import com.openbubbles.wear.protocol.ThreadSummary
import com.openbubbles.wear.protocol.UpdatePayload
import com.openbubbles.wear.protocol.Wire
import com.openbubbles.wear.protocol.WireMessage
import com.openbubbles.wear.protocol.WireThread
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class QueuedSend(
    val requestId: String,
    val threadId: String,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val attempts: Int = 0,
    /** Time before which an automatic retry should not be attempted. */
    val nextAttemptAt: Long = 0L,
    /** A process restart cannot tell whether this send reached the phone. */
    val dispatching: Boolean = false,
    val replyTo: MessageReference? = null
)

data class WatchMedia(
    val id: String,
    val path: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val size: Long,
    val createdAt: Long = 0L
) {
    val isGif: Boolean get() = mimeType == "image/gif"
}

private fun canonicalRecipientAddress(raw: String?): String? = Protocol.normalizeAddress(raw)?.let { normalized ->
    if ('@' in normalized) normalized else normalized.filter(Char::isDigit).let { digits ->
        if (digits.length == 11 && digits.startsWith('1')) digits.drop(1) else digits
    }
}

private fun ThreadSummary.recipientAddress(): String? = if (isGroup) null else
    canonicalRecipientAddress(address) ?: canonicalRecipientAddress(participants.singleOrNull())

/** A legacy cached row without a route cannot compete with a unique current route. */
private fun hideUnroutedLegacyDuplicates(summaries: List<ThreadSummary>): List<ThreadSummary> {
    val routesByRecipient = summaries.asSequence()
        .filter { !it.isGroup && !it.transport.isNullOrBlank() }
        .mapNotNull { summary -> summary.recipientAddress()?.let { it to summary.transport.normalizedTransport() } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, routes) -> routes.distinct() }
    return summaries.filterNot { summary ->
        !summary.isGroup && summary.transport.isNullOrBlank() &&
            summary.recipientAddress()?.let { routesByRecipient[it]?.size == 1 } == true
    }
}

/** Null means the participant list may be only a display-name or truncated alias list. */
private fun fullParticipantRoster(participants: List<String>): String? {
    // WireThread.forTransport caps this field at 12; a list that reaches the
    // cap may have lost members, so it cannot establish group identity.
    if (participants.size < 2 || participants.size >= 12) return null
    val normalized = participants.map { raw ->
        if (raw.contains("...") || raw.contains('…')) return null
        canonicalRecipientAddress(raw) ?: return null
    }
    if (normalized.distinct().size != normalized.size) return null
    return normalized.sorted().joinToString("|")
}

data class WatchState(
    val loading: Boolean = true,
    val conversations: List<ThreadSummary> = emptyList(),
    val threads: Map<String, WireThread> = emptyMap(),
    val media: Map<String, WatchMedia> = emptyMap(),
    val phoneName: String = "",
    val bridgeVersion: String = "",
    val protocolVersion: Int = 0,
    val relayEnabled: Boolean = true,
    /** The current phone connection confirmed the patch; never restored from cache. */
    val directBridge: Boolean = false,
    val backendState: String = "",
    /** Android is showing a secure keyguard; shown for information only. */
    val phoneLocked: Boolean = false,
    val phoneAwake: Boolean = true,
    val connected: Boolean = false,
    val reachable: Boolean = false,
    val lastSyncAt: Long = 0L,
    val phoneGeneratedAt: Long = 0L,
    val quickReplies: List<String> = Protocol.DEFAULT_QUICK_REPLIES,
    val syncing: Boolean = false,
    val requestingThreads: Set<String> = emptySet(),
    val sendingThreads: Set<String> = emptySet(),
    val reactingMessages: Set<String> = emptySet(),
    val unsendingMessages: Set<String> = emptySet(),
    val editingMessages: Set<String> = emptySet(),
    val requestingMedia: Set<String> = emptySet(),
    val queuedSends: List<QueuedSend> = emptyList(),
    val alertsEnabled: Boolean = true,
    val notificationPermission: Boolean = true,
    val visibleThreadId: String? = null,
    val contacts: List<WatchContact> = emptyList(),
    val contactsQuery: String = "",
    val contactsAccess: Boolean? = null,
    val contactsNextOffset: Int? = null,
    val contactsRequestId: String? = null,
    val contactsRequestOffset: Int = 0,
    val contactsError: String? = null,
    val discoveryRequestId: String? = null,
    val discoveryNotice: String? = null,
    val error: String? = null,
    val info: String? = null
) {
    val phoneOnline: Boolean get() = connected || reachable
    val queuedCount: Int get() = queuedSends.size
    val canPostNotifications: Boolean get() = alertsEnabled && notificationPermission
    val contactsLoading: Boolean get() = contactsRequestId != null
    val conversationsForDisplay: List<ThreadSummary> get() {
        val sameIdentity = conversations.groupBy { summary ->
            when {
                !summary.isGroup && summary.recipientAddress() != null ->
                    "recipient:${summary.recipientAddress()}:${summary.transport.normalizedTransport()}"
                else -> "chat:${summary.id}"
            }
        }.values.map { copies ->
            copies.maxWith(compareBy<ThreadSummary> { it.unread }.thenBy { it.lastTimestamp }.thenBy { it.id })
        }
        val imessageIdentities = sameIdentity.asSequence()
            .filter { it.transport.normalizedTransport() == "imessage" }
            .mapNotNull { summary ->
                if (summary.isGroup) fullParticipantRoster(summary.participants)?.let { "group:$it" }
                else summary.recipientAddress()?.let { "recipient:$it" }
            }
            .toSet()
        val routed = sameIdentity.filterNot { summary ->
            if (summary.transport.normalizedTransport() != "rcs") false else {
                val identity = if (summary.isGroup) fullParticipantRoster(summary.participants)?.let { "group:$it" }
                    else summary.recipientAddress()?.let { "recipient:$it" }
                identity != null && identity in imessageIdentities
            }
        }
        return hideUnroutedLegacyDuplicates(routed).sortedByDescending { it.lastTimestamp }
    }
    val groups: List<ThreadSummary> get() = conversationsForDisplay.filter { it.isGroup }
    val directChats: List<ThreadSummary> get() = conversationsForDisplay.filterNot { it.isGroup }

    fun queuedFor(threadId: String): Boolean = queuedSends.any { it.threadId == threadId }

    fun canReplyTo(threadId: String): Boolean {
        val capable = conversations.firstOrNull { it.id == threadId }?.let { it.canReply || it.canSend }
            ?: threads[threadId]?.let { it.canReply || it.canSend } ?: false
        return capable || (directBridge && threadId.startsWith("new:"))
    }
}

private fun String?.normalizedTransport(): String = when (this?.trim()?.lowercase()) {
    "imessage", "i-message" -> "imessage"
    "rcs" -> "rcs"
    else -> this?.trim()?.lowercase().orEmpty().ifEmpty { "unknown" }
}

object WatchRepository {
    fun dismissNotification(threadId: String?, postedAt: Long): com.google.android.gms.tasks.Task<com.google.android.gms.wearable.DataItem>? {
        val event = com.openbubbles.wear.protocol.NotificationDismissal(threadId = threadId ?: return null, postedAt = postedAt)
        if (!event.isValid()) return null
        val context = appContext ?: return null
        WatchNotifications.dismiss(context, event)
        return runCatching {
            val request = com.google.android.gms.wearable.PutDataMapRequest.create(Protocol.notificationDismissalDataPath(event.threadId))
            request.dataMap.putString(Protocol.DATA_KEY_JSON, Wire.encode(event))
            request.setUrgent()
            Wearable.getDataClient(context).putDataItem(request.asPutDataRequest())
                .addOnFailureListener { Log.w(TAG, "Could not sync notification dismissal", it) }
        }.onFailure { Log.w(TAG, "Could not sync notification dismissal", it) }.getOrNull()
    }

    fun onTestNotification(update: UpdatePayload) {
        if (update.version != Protocol.VERSION || update.thread.id != Protocol.TEST_NOTIFICATION_THREAD_ID) return
        val context = appContext ?: return
        Log.i("OBWearTest", "Test received; eligible=${update.alertMessageId != null}, alerts=${state.value.canPostNotifications}")
        WatchNotifications.syncThread(context, update.thread, state.value,
            update.alertMessageId, update.hideAlertPreview)
    }

    fun onReactionAlert(alert: com.openbubbles.wear.protocol.ReactionAlert) {
        if (!initialized || alert.version != Protocol.VERSION || alert.event.fromMe ||
            alert.event.threadId != alert.thread.id || alert.event.id.isBlank() || alert.event.timestamp <= 0) return
        onThread(alert.thread)
        appContext?.let { WatchNotifications.syncReaction(it, alert.thread, state.value, alert.event, alert.hidePreview) }
    }

    private const val TAG = "OBWearRepo"
    private const val PREFS_NAME = "openbubbles_wear"
    private const val CONTACTS_PREFS_NAME = "openbubbles_wear_contacts"
    private const val KEY_THREADS = "threads"
    private const val KEY_CONVERSATIONS = "conversations"
    private const val KEY_QUICK_REPLIES = "quick_replies"
    private const val KEY_PHONE_NAME = "phone_name"
    private const val KEY_BRIDGE_VERSION = "bridge_version"
    private const val KEY_PROTOCOL_VERSION = "protocol_version"
    private const val KEY_RELAY_ENABLED = "relay_enabled"
    private const val KEY_LAST_SYNC = "last_sync"
    private const val KEY_HIDDEN_THREAD_IDS = "hidden_thread_ids"
    private const val KEY_PHONE_GENERATED = "phone_generated"
    private const val KEY_READ_AT = "read_at:"
    private const val KEY_MEDIA_PREFIX = "media:"
    private const val KEY_QUEUE = "send_queue"
    private const val KEY_ALERTS_ENABLED = "alerts_enabled"
    private const val KEY_CONTACTS = "contacts"
    private const val KEY_CONTACTS_QUERY = "contacts_query"
    private const val KEY_CONTACTS_ACCESS = "contacts_access"
    private const val KEY_CONTACTS_NEXT = "contacts_next"
    private const val LOCAL_PREFIX = "local-"
    private const val AUTO_PREFIX = "auto-"
    /** Legacy local ID for a chat started on an older watch build. */
    private const val NEW_THREAD_PREFIX = "new:"
    private const val MEDIA_DIR = "watch_media"
    private const val MAX_MESSAGES = 220
    private const val MAX_THREADS = 40
    private const val MAX_DIRECTORY_SUMMARIES = 5000
    private const val MAX_MEDIA_FILES = 60
    private const val MAX_MEDIA_BYTES = 40L * 1024 * 1024
    private const val MEDIA_TIMEOUT_MS = 45_000L
    private val AVATAR_MEDIA_ID = Regex("avatar-[0-9a-f]{64}")

    private fun isAvatarMedia(mediaId: String): Boolean = AVATAR_MEDIA_ID.matches(mediaId)
    private const val LOCAL_MATCH_WINDOW_MS = 5 * 60_000L
    private const val AUTO_MATCH_WINDOW_MS = 2 * 60_000L
    private const val MAX_REPLY_LENGTH = 800
    private const val MAX_QUEUE = 100
    private const val QUEUE_DISPATCH_TIMEOUT_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mediaWriteLock = Any()
    private val _state = MutableStateFlow(WatchState())
    val state: StateFlow<WatchState> = _state.asStateFlow()

    private var initialized = false
    private val hiddenThreadIds = mutableSetOf<String>()
    private var lastSyncRequestAt = 0L
    @Volatile private var discoveryOffset = 0
    private var dataLayerRestoreStarted = false
    @Volatile
    private var queueFlushing = false
    private val pendingSends = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingThreadRequests = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingReactions = java.util.concurrent.ConcurrentHashMap<String, ReactionRequest>()
    private val pendingUnsends = java.util.concurrent.ConcurrentHashMap<String, UnsendRequest>()
    private val pendingEdits = mutableMapOf<String, EditMessageRequest>()
    @Volatile
    private var appContext: Context? = null

    @Synchronized
    fun attach(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val contactPrefs = app.getSharedPreferences(CONTACTS_PREFS_NAME, Context.MODE_PRIVATE)
        val threads = prefs.getString(KEY_THREADS, null)
            ?.let { Wire.decode<List<WireThread>>(it) }
            ?.associateBy { it.id }
            ?: emptyMap()
        val conversations = prefs.getString(KEY_CONVERSATIONS, null)
            ?.let { Wire.decode<List<ThreadSummary>>(it) }
            ?: threads.values.map { it.toSummary() }.sortedByDescending { it.lastTimestamp }
        val quickReplies = prefs.getString(KEY_QUICK_REPLIES, null)
            ?.let { Wire.decode<List<String>>(it) }
            ?: Protocol.DEFAULT_QUICK_REPLIES
        val media = loadMedia(prefs, app)
        val restoredQueue = loadQueue(prefs)
        hiddenThreadIds.clear()
        hiddenThreadIds += prefs.getStringSet(KEY_HIDDEN_THREAD_IDS, emptySet()).orEmpty()
        val queued = restoredQueue.filterNot { it.dispatching }
        val reconciledThreads = reconcileQueuedMessages(threads, queued)
        _state.value = WatchState(
            loading = false,
            conversations = conversations.filterNot { it.id in hiddenThreadIds },
            threads = reconciledThreads,
            media = media,
            phoneName = prefs.getString(KEY_PHONE_NAME, "").orEmpty(),
            bridgeVersion = prefs.getString(KEY_BRIDGE_VERSION, "").orEmpty(),
            protocolVersion = prefs.getInt(KEY_PROTOCOL_VERSION, 0),
            relayEnabled = prefs.getBoolean(KEY_RELAY_ENABLED, true),
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC, 0L),
            phoneGeneratedAt = prefs.getLong(KEY_PHONE_GENERATED, 0L),
            quickReplies = quickReplies,
            queuedSends = queued,
            alertsEnabled = prefs.getBoolean(KEY_ALERTS_ENABLED, true),
            notificationPermission = WatchNotifications.areSystemNotificationsAllowed(app),
            contacts = contactPrefs.getString(KEY_CONTACTS, null)?.let { Wire.decode<List<WatchContact>>(it) }.orEmpty(),
            contactsQuery = contactPrefs.getString(KEY_CONTACTS_QUERY, "").orEmpty(),
            contactsAccess = if (contactPrefs.contains(KEY_CONTACTS_ACCESS)) contactPrefs.getBoolean(KEY_CONTACTS_ACCESS, false) else null,
            contactsNextOffset = contactPrefs.getInt(KEY_CONTACTS_NEXT, -1).takeIf { it >= 0 },
            error = if (restoredQueue.any { it.dispatching })
                "A message was not confirmed before restart. Check OpenBubbles before sending again to avoid a duplicate." else null
        )
        initialized = true
        scope.launch {
            val trimmed = trimMedia(app, _state.value.media)
            if (trimmed.size != _state.value.media.size) {
                persistMedia(app, trimmed)
                _state.update { it.copy(media = trimmed) }
            }
        }
        if (threads.isEmpty() || conversations.isEmpty()) {
            restoreFromDataLayer(app, prefs)
        }
        PhoneLink.checkReachable(app) { reachable ->
            if (reachable) _state.update { it.copy(reachable = true) } else onPeerDisconnected()
        }
        ping(app)
        if (queued.isNotEmpty()) {
            scope.launch {
                delay(1_000L)
                flushQueue()
            }
        }
    }

    fun onAppResumed() {
        if (!initialized) return
        // Probe the phone and refresh if this app has been away for a while.
        val context = appContext ?: return
        _state.update {
            it.copy(notificationPermission = WatchNotifications.areSystemNotificationsAllowed(context))
        }
        PhoneLink.checkReachable(context) { reachable ->
            if (reachable) _state.update { it.copy(reachable = true) } else onPeerDisconnected()
        }
        ping(context)
        flushQueue()
        if (System.currentTimeMillis() - _state.value.lastSyncAt > 15_000L) {
            sync(context, manual = false)
        }
    }

    @Synchronized
    fun onSync(payload: SyncPayload, fromCache: Boolean = false) {
        if (!initialized) return
        if (payload.generatedAt > 0L && payload.generatedAt < _state.value.phoneGeneratedAt) return
        if (!fromCache || payload.hiddenThreadIds.isNotEmpty()) {
            hiddenThreadIds.clear()
            hiddenThreadIds += payload.hiddenThreadIds.filter(String::isNotBlank)
        }
        applySync(payload, connected = !fromCache)
        if (!fromCache) flushQueue()
    }

    @Synchronized
    private fun applySync(payload: SyncPayload, connected: Boolean) {
        val previous = _state.value
        val wasReady = previous.connected && previous.relayEnabled && previous.directBridge
        payload.conversations.forEach { migrateThreadIds(it.id, aliasesFor(it.id, it.address, it.isGroup, it.transport)) }
        val summaries = payload.conversations.filterNot { it.id in hiddenThreadIds }.map { incoming ->
            val old = _state.value.conversations.firstOrNull { it.id == incoming.id && it.isGroup == incoming.isGroup }
            val latest = _state.value.threads[incoming.id]?.latestMessage()
            incoming.copy(
                title = Protocol.preferredConversationTitle(incoming.title, old?.title, incoming.id, incoming.address),
                avatarId = incoming.avatarId ?: old?.avatarId,
                lastPreview = if (latest?.unsent == true && incoming.lastTimestamp == latest.timestamp)
                    latest.displayText else incoming.lastPreview
            )
        }.map(::respectLocalRead).sortedByDescending { it.lastTimestamp }
        val byId = summaries.associateBy { it.id }
        val existingThreads = _state.value.threads.mapValues { (id, thread) ->
            val summary = byId[id] ?: return@mapValues thread
            val readAt = readAt(id)
            thread.copy(
                title = summary.title,
                isGroup = summary.isGroup,
                unread = summary.unread && summary.lastTimestamp > readAt,
                canReply = summary.canReply,
                canMarkRead = summary.canMarkRead,
                canSend = summary.canSend,
                address = if (summary.isGroup) null else summary.address ?: thread.address.takeIf { !thread.isGroup },
                transport = summary.transport,
                avatarId = summary.avatarId ?: thread.avatarId.takeIf { thread.isGroup == summary.isGroup },
                participants = summary.participants,
                updatedAt = maxOf(thread.updatedAt, summary.lastTimestamp),
                lastPreview = summary.lastPreview
            )
        }
        val localSummaries = existingThreads.values.filter { thread ->
            thread.id !in byId && thread.id !in hiddenThreadIds &&
                (_state.value.queuedFor(thread.id) || pendingSends.containsValue(thread.id))
        }.map { it.toSummary() }
        val retainedSummaries = _state.value.conversations.filter { it.id !in byId && it.id !in hiddenThreadIds }
        _state.update { current ->
            current.copy(
                loading = false,
                conversations = (summaries + localSummaries + retainedSummaries)
                    .distinctBy { it.id }
                    .sortedByDescending { it.lastTimestamp }
                    .take(MAX_DIRECTORY_SUMMARIES),
                threads = existingThreads,
                phoneName = payload.phoneName,
                bridgeVersion = payload.bridgeVersion,
                protocolVersion = payload.version,
                relayEnabled = payload.relayEnabled,
                // Durable Data Layer snapshots do not prove the patch is still installed or reachable.
                directBridge = if (connected) payload.directBridge else current.directBridge,
                backendState = payload.backendState,
                phoneLocked = payload.phoneLocked,
                phoneAwake = payload.phoneAwake,
                contactsAccess = payload.contactsAccess ?: current.contactsAccess,
                contacts = if (payload.contactsAccess == false) emptyList() else current.contacts,
                contactsNextOffset = if (payload.contactsAccess == false) null else current.contactsNextOffset,
                contactsRequestId = if (payload.contactsAccess == false) null else current.contactsRequestId,
                connected = connected || current.connected,
                reachable = connected || current.reachable,
                lastSyncAt = if (connected) System.currentTimeMillis() else payload.generatedAt,
                phoneGeneratedAt = maxOf(current.phoneGeneratedAt, payload.generatedAt),
                syncing = false,
                error = null
            )
        }
        persist()
        if (payload.contactsAccess == false) persistContacts()
        persistHiddenThreadIds()
        if (connected) {
            // A chat opened before the bridge reconnects was only marked read locally.
            val visible = _state.value.visibleThreadId
            if (visible != null && (!wasReady || payload.conversations.any { it.id == visible && it.unread })) {
                markRead(visible)
            }
            val context = appContext
            if (context != null) {
                summaries.filterNot { it.unread }.forEach { summary ->
                    WatchNotifications.cancelMessages(context, summary.id)
                }
            }
            flushQueue()
        }
    }

    @Synchronized
    fun onThreadPayload(payload: ThreadPayload) {
        if (!initialized) return
        val thread = payload.thread
        val requestedId = payload.requestedThreadId
        if (thread == null) {
            if (requestedId != null) {
                if (requestedId !in _state.value.requestingThreads) return
                pendingThreadRequests.remove(requestedId)
            } else {
                pendingThreadRequests.clear()
            }
            _state.update {
                it.copy(
                    requestingThreads = if (requestedId == null) emptySet() else it.requestingThreads - requestedId,
                    error = payload.error ?: "Unable to load conversation."
                )
            }
            return
        }
        if (requestedId != null) {
            pendingThreadRequests.remove(requestedId)
            _state.update { it.copy(requestingThreads = it.requestingThreads - requestedId) }
            migrateThreadIds(thread.id, setOf(requestedId) - thread.id)
        }
        // A failed refresh's cache cannot authoritatively delete newer history.
        onThread(thread.copy(directHistory = thread.directHistory && payload.error == null),
            connected = payload.error == null)
        if (payload.error != null) {
            _state.update { it.copy(error = payload.error) }
        }
    }

    @Synchronized
    fun onThread(
        thread: WireThread,
        connected: Boolean = true,
        alertMessageId: String? = null,
        hideAlertPreview: Boolean = false
    ) {
        if (!initialized) return
        if (thread.id in hiddenThreadIds) return
        // Backend deletions can lower last activity; it is not an authoritative snapshot revision.
        if (!connected && !thread.directHistory) {
            val old = _state.value.threads[thread.id]
            if (old != null && thread.updatedAt < old.updatedAt) return
        }

        migrateThreadIds(thread.id, aliasesFor(thread.id, thread.address, thread.isGroup, thread.transport))
        pendingThreadRequests.remove(thread.id)
        val visible = _state.value.visibleThreadId == thread.id
        val markPhoneRead = connected && visible && thread.unread &&
            (_state.value.directBridge && thread.canMarkRead)
        val merged = mergeThread(thread).let {
            if (_state.value.visibleThreadId == it.id) {
                markReadAt(it.id, System.currentTimeMillis())
                it.copy(unread = false)
            } else it
        }
        val threads = (_state.value.threads + (merged.id to merged)).toMutableMap()
        val conversations = (
            _state.value.conversations.filterNot { it.id == merged.id } +
                merged.toSummary()
            ).sortedByDescending { it.lastTimestamp }
        _state.update {
            it.copy(
                loading = false,
                threads = capThreads(threads),
                conversations = conversations,
                connected = connected || it.connected,
                reachable = connected || it.reachable,
                lastSyncAt = if (connected) System.currentTimeMillis() else it.lastSyncAt,
                requestingThreads = it.requestingThreads - merged.id,
                syncing = if (connected) false else it.syncing,
                error = null
            )
        }
        persist()
        appContext?.let { context ->
            WatchNotifications.syncThread(
                context = context,
                thread = merged,
                state = _state.value,
                alertMessageId = alertMessageId,
                hideAlertPreview = hideAlertPreview
            )
        }
        if (markPhoneRead) markRead(merged.id)
    }

    @Synchronized
    fun onActionResult(result: ActionResult) {
        if (!initialized) return
        removeQueuedSend(result.requestId)
        val preview = result.threadId
        when (result.action) {
            Protocol.ACTION_REPLY, Protocol.ACTION_SEND -> {
                val localId = LOCAL_PREFIX + result.requestId
                val pendingTarget = pendingSends[result.requestId]
                var target = _state.value.threads.values.firstOrNull { thread ->
                    thread.messages.any { it.id == localId }
                }?.id ?: pendingTarget ?: preview
                if (result.ok && preview != null && target != null) {
                    migrateThreadIds(preview, setOf(target) - preview)
                    target = preview
                }
                val backendMessage = result.message
                val current = _state.value.threads[target]
                if (result.ok && backendMessage != null && current != null) {
                    val replyTo = current.messages.firstOrNull { it.id == localId }?.replyTo
                    val confirmed = current.copy(messages = current.messages.filterNot { it.id == localId })
                    replaceThread(confirmed)
                    onThread(confirmed.copy(
                        // A successful action result means the phone accepted the request;
                        // only its message status tells us whether it was delivered.
                        messages = listOf(backendMessage.copy(
                            threadId = current.id,
                            status = backendMessage.status ?: "unconfirmed",
                            replyTo = backendMessage.replyTo ?: replyTo
                        )),
                        updatedAt = maxOf(confirmed.updatedAt, backendMessage.timestamp),
                        directHistory = false
                    ), connected = false)
                }
                pendingSends.remove(result.requestId)
                updateLocalMessage(
                    threadId = target,
                    messageId = localId,
                    status = if (result.ok) "sent" else "failed"
                )
                _state.update {
                    it.copy(
                        sendingThreads = it.sendingThreads - target.orEmpty() -
                            preview.orEmpty() - pendingTarget.orEmpty(),
                        error = if (result.ok) null
                        else result.error ?: "The message was not sent."
                    )
                }
                if (result.ok && target != null) {
                    markReadLocally(target)
                }
            }

            Protocol.ACTION_REACTION -> {
                val request = pendingReactions.remove(result.requestId) ?: return
                if (result.ok) {
                    val thread = _state.value.threads[request.threadId]
                    val message = result.message?.takeIf {
                        it.id == request.messageId && it.threadId == request.threadId
                    }
                    if (thread != null && message != null) replaceThread(thread.copy(
                        messages = thread.messages.map { if (it.id == message.id) message.mergeMediaFrom(it) else it }
                    ))
                }
                _state.update { it.copy(
                    reactingMessages = it.reactingMessages - request.messageId,
                    error = if (result.ok) null else result.error ?: "Could not send the reaction."
                ) }
                if (result.ok) requestThread(request.threadId)
            }

            Protocol.ACTION_UNSEND -> {
                val request = pendingUnsends.remove(result.requestId) ?: return
                if (result.ok) {
                    val thread = _state.value.threads[request.threadId]
                    val updated = result.message?.takeIf {
                        it.id == request.messageId && it.threadId == request.threadId && it.unsent
                    } ?: thread?.messages?.firstOrNull { it.id == request.messageId }
                    if (thread != null && updated != null) replaceThread(thread.copy(
                        messages = (thread.messages.filterNot { it.id == updated.id } + updated.asUnsent())
                            .sortedBy { it.timestamp }.takeLast(MAX_MESSAGES)
                    ))
                }
                if (_state.value.phoneOnline && _state.value.directBridge && _state.value.relayEnabled)
                    requestThread(request.threadId)
                _state.update { it.copy(
                    unsendingMessages = it.unsendingMessages - request.messageId,
                    error = if (result.ok) null else result.error ?: "Could not unsend the message."
                ) }
            }

            Protocol.ACTION_EDIT -> {
                val request = pendingEdits.remove(result.requestId) ?: return
                val updated = result.message?.takeIf {
                    result.ok && it.id == request.messageId && it.threadId == request.threadId && it.editedAt > 0L
                }
                val thread = _state.value.threads[request.threadId]
                if (thread != null && updated != null) replaceThread(thread.copy(
                    messages = thread.messages.map {
                        if (it.id == updated.id && !it.unsent && !it.hasRetractedParts) updated.mergeMediaFrom(it) else it
                    }
                ))
                if (updated == null && _state.value.phoneOnline && _state.value.directBridge && _state.value.relayEnabled) {
                    requestThread(request.threadId)
                }
                _state.update { it.copy(
                    editingMessages = it.editingMessages - request.messageId,
                    error = if (result.ok) null else result.error ?: "Could not edit the message."
                ) }
            }

            Protocol.ACTION_MARK_READ -> {
                if (result.ok) {
                    markReadLocally(preview)
                } else {
                    _state.update {
                        it.copy(error = result.error ?: "Could not mark the chat as read.")
                    }
                }
            }

            Protocol.ACTION_OPEN_PHONE -> {
                if (result.ok) {
                    _state.update { it.copy(info = "Opened on phone") }
                } else {
                    _state.update {
                        it.copy(error = result.error ?: "Could not open the chat on the phone.")
                    }
                }
            }

            else -> if (!result.ok) {
                _state.update { it.copy(error = result.error ?: "Phone action failed.") }
            }
        }
        persist()
        flushQueue()
    }

    fun onPong(pong: PongPayload) {
        if (!initialized) return
        val previous = _state.value
        val wasReady = previous.connected && previous.relayEnabled && previous.directBridge
        _state.update { current ->
            current.copy(
                connected = true,
                reachable = true,
                phoneName = pong.phoneName,
                bridgeVersion = pong.bridgeVersion,
                relayEnabled = pong.relayEnabled,
                directBridge = pong.directBridge,
                backendState = pong.backendState,
                phoneLocked = pong.phoneLocked,
                phoneAwake = pong.phoneAwake,
                contactsAccess = pong.contactsAccess ?: current.contactsAccess,
                contacts = if (pong.contactsAccess == false) emptyList() else current.contacts,
                contactsNextOffset = if (pong.contactsAccess == false) null else current.contactsNextOffset,
                contactsRequestId = if (pong.contactsAccess == false) null else current.contactsRequestId,
                quickReplies = pong.quickReplies.ifEmpty { Protocol.DEFAULT_QUICK_REPLIES }
            )
        }
        persist()
        if (pong.contactsAccess == false) persistContacts()
        if (!wasReady) _state.value.visibleThreadId?.let(::markRead)
        flushQueue()
    }

    fun onBridgeError(error: BridgeError) {
        error.requestId?.let { failReaction(it, error.error) }
        error.requestId?.let { failUnsend(it, error.error) }
        error.requestId?.let { failEdit(it, error.error) }
        _state.update { it.copy(error = error.error) }
    }

    @Synchronized
    fun requestContacts(query: String = "", more: Boolean = false) {
        if (!initialized) return
        val context = appContext ?: return
        val state = _state.value
        if (!state.phoneOnline || !state.relayEnabled) {
            _state.update { it.copy(contactsError = if (!state.relayEnabled) "Relay is paused on the phone." else "Phone offline. Showing saved contacts.") }
            return
        }
        val search = query.trim().take(80)
        val offset = if (more && search == state.contactsQuery) state.contactsNextOffset ?: return else 0
        val id = UUID.randomUUID().toString()
        _state.update { it.copy(contactsQuery = search, contactsRequestId = id, contactsRequestOffset = offset,
            contacts = if (offset == 0 && search != it.contactsQuery) emptyList() else it.contacts,
            contactsNextOffset = if (offset == 0) null else it.contactsNextOffset, contactsError = null) }
        PhoneLink.send(context, Protocol.PATH_CONTACTS_REQUEST,
            Wire.encodeBytes(ContactsRequest(requestId = id, query = search, offset = offset))) { sent ->
            if (!sent) _state.update { if (it.contactsRequestId != id) it else it.copy(contactsRequestId = null,
                contactsError = "Phone unreachable. Showing saved contacts.") }
        }
        scope.launch {
            delay(20_000L)
            _state.update { if (it.contactsRequestId != id) it else it.copy(contactsRequestId = null,
                contactsError = "No contact list received. Install the matching phone bridge, allow Contacts there, then retry.") }
        }
    }

    @Synchronized
    fun onContactsPage(page: ContactsPage) {
        val current = _state.value
        if (page.requestId != current.contactsRequestId || page.query != current.contactsQuery ||
            page.offset != current.contactsRequestOffset) return
        _state.update { state ->
            val contacts = when {
                !page.contactsAccess -> emptyList()
                page.error != null -> state.contacts
                page.offset == 0 -> page.contacts
                else -> (state.contacts + page.contacts).distinctBy { it.id }
            }.take(5000)
            state.copy(contacts = contacts, contactsAccess = page.contactsAccess, contactsRequestId = null,
                contactsNextOffset = when {
                    !page.contactsAccess -> null
                    page.error != null -> state.contactsNextOffset
                    else -> page.nextOffset?.takeIf { it > page.offset && it <= 5000 }
                }, contactsError = page.error)
        }
        persistContacts()
    }

    fun onPeerConnected() {
        if (!initialized) return
        _state.update { it.copy(reachable = true) }
        flushQueue()
    }

    @Synchronized
    fun onPeerDisconnected() {
        if (!initialized) return
        pendingThreadRequests.clear()
        _state.update { it.copy(connected = false, reachable = false, directBridge = false,
            requestingThreads = emptySet()) }
    }

    fun ping(context: Context) {
        if (!initialized) return
        PhoneLink.send(
            context,
            Protocol.PATH_PING,
            Wire.encodeBytes(PingPayload(watchName = watchName()))
        )
    }

    fun sync(context: Context, manual: Boolean = true) {
        if (!initialized) return
        val now = System.currentTimeMillis()
        if (now - lastSyncRequestAt < 3_000L) return
        lastSyncRequestAt = now
        _state.update { it.copy(syncing = true, error = null, info = null) }
        ping(context)
        val request = SyncRequest(watchName = watchName())
        PhoneLink.send(context, Protocol.PATH_SYNC_REQUEST, Wire.encodeBytes(request)) { sent ->
            if (!sent) {
                _state.update {
                    it.copy(
                        syncing = false,
                        connected = false,
                        reachable = false,
                        directBridge = false,
                        error = if (manual) {
                            "Phone offline. Open the bridge app, then sync again."
                        } else {
                            it.error
                        }
                    )
                }
            }
        }
        scope.launch {
            delay(12_000L)
            if (_state.value.lastSyncAt < now && _state.value.syncing) {
                _state.update {
                    it.copy(
                        syncing = false,
                        error = if (manual) {
                            "No response from the phone. Make sure the bridge app is installed and open."
                        } else {
                            it.error
                        }
                    )
                }
            }
        }
    }

    @Synchronized
    fun requestThread(threadId: String) {
        if (!initialized) return
        // A new address has no phone-side chat until the first explicit send.
        if (threadId.startsWith(NEW_THREAD_PREFIX) && _state.value.threads.containsKey(threadId)) return
        if (_state.value.requestingThreads.contains(threadId)) return
        val context = appContext ?: return
        val requestId = UUID.randomUUID().toString()
        pendingThreadRequests[threadId] = requestId
        _state.update {
            it.copy(requestingThreads = it.requestingThreads + threadId, error = null)
        }
        PhoneLink.send(
            context,
            Protocol.PATH_THREAD_REQUEST,
            Wire.encodeBytes(ThreadRequest(threadId = threadId))
        ) { sent ->
            if (!sent) {
                failThreadRequest(threadId, requestId,
                    "Phone isn't reachable. The cached conversation is shown if available.", unreachable = true)
            }
        }
        scope.launch {
            delay(30_000L)
            failThreadRequest(threadId, requestId, "Could not load this conversation from the phone.")
        }
    }

    @Synchronized
    internal fun failThreadRequest(threadId: String, requestId: String, error: String, unreachable: Boolean = false) {
        if (!pendingThreadRequests.remove(threadId, requestId)) return
        if (unreachable) onPeerDisconnected()
        _state.update { it.copy(requestingThreads = it.requestingThreads - threadId, error = error) }
    }

    @Synchronized
    fun sendReply(threadId: String, rawText: String, replyToMessageId: String? = null): Boolean {
        if (!initialized) return false
        val text = rawText.trim().take(MAX_REPLY_LENGTH)
        if (text.isEmpty()) return false
        val context = appContext ?: return false
        val state = _state.value
        if (!state.relayEnabled) {
            _state.update { it.copy(error = "Relay is paused on the phone.") }
            return false
        }
        if (threadId in state.sendingThreads) return false
        if (state.queuedCount >= MAX_QUEUE) {
            _state.update { it.copy(error = "The outbox is full. Reconnect the phone before sending more.") }
            return false
        }
        val thread = state.threads[threadId]
        val replyTarget = replyToMessageId?.let { id -> thread?.messages?.firstOrNull { it.id == id } }
        if (replyToMessageId != null && replyTarget?.canReply != true) {
            _state.update { it.copy(error = "This message is no longer available to reply to. Refresh the conversation.") }
            return false
        }
        val replyTo = replyTarget?.let {
            it.replyTo?.copy(partIndex = 0) ?: MessageReference(it.id, it.displayText.take(160), it.sender, it.fromMe)
        }
        val summary = state.conversations.firstOrNull { it.id == threadId }
        if (!state.canReplyTo(threadId)) {
            _state.update {
                it.copy(error = "Connect the watch to OpenBubbles with the Wear patch enabled to send messages.")
            }
            return false
        }

        val now = System.currentTimeMillis()
        val requestId = UUID.randomUUID().toString()
        val local = WireMessage(
            id = LOCAL_PREFIX + requestId,
            threadId = threadId,
            text = text,
            timestamp = now,
            fromMe = true,
            status = "queued",
            transport = thread?.transport ?: summary?.transport,
            replyTo = replyTo
        )
        val current = thread ?: summary?.let { item ->
            WireThread(
                id = item.id,
                title = item.title,
                isGroup = item.isGroup,
                participants = item.participants,
                unread = item.unread,
                canReply = item.canReply,
                canMarkRead = item.canMarkRead,
                canSend = item.canSend,
                address = item.address,
                transport = item.transport,
                updatedAt = item.lastTimestamp
            )
        }
        if (current != null) {
            _state.update { it.copy(error = null, info = null) }
            val updated = current.copy(
                messages = (current.messages + local).sortedBy { it.timestamp },
                unread = false
            )
            replaceThread(updated)
        } else {
            _state.update { it.copy(error = null, info = null) }
        }

        markReadAt(threadId, now)
        // Journal before transport; only a definite transport failure may be replayed.
        enqueueSend(
            QueuedSend(
                requestId = requestId,
                threadId = threadId,
                text = text,
                createdAt = now,
                nextAttemptAt = 0L,
                replyTo = replyTo
            )
        )
        if (!persist(synchronous = true)) {
            removeQueuedSend(requestId)
            updateLocalMessage(threadId, local.id, "failed")
            _state.update {
                it.copy(sendingThreads = it.sendingThreads - threadId,
                    error = "Could not save the message. Free some watch storage and try again.")
            }
            return false
        }
        WatchNotifications.cancel(context, threadId)

        flushQueue()
        return true
    }

    @Synchronized
    internal fun onSendDispatched(requestId: String, threadId: String, localId: String, sent: Boolean?) {
        // The action result can arrive before the transport callback.
        val target = pendingSends[requestId] ?: return
        // A missing callback is uncertain, not proof that the phone rejected the send.
        if (sent != false) {
            removeQueuedSend(requestId)
            updateLocalMessage(target, localId, "sending")
            _state.update { it.copy(sendingThreads = it.sendingThreads + target) }
            startSendTimeout(requestId, localId)
        } else {
            pendingSends.remove(requestId)
            _state.update { state -> state.copy(queuedSends = state.queuedSends.map {
                if (it.requestId == requestId) it.copy(dispatching = false) else it
            }) }
            updateLocalMessage(target, localId, "queued")
            _state.update {
                it.copy(
                    sendingThreads = it.sendingThreads - threadId - target,
                    connected = false,
                    reachable = false,
                    directBridge = false,
                    error = null,
                    info = "Phone offline. The message is queued and will send when it reconnects."
                )
            }
            persist()
        }
    }

    private fun startSendTimeout(
        requestId: String,
        localMessageId: String
    ) {
        scope.launch {
            delay(100_000L)
            onSendTimedOut(requestId, localMessageId)
        }
    }

    @Synchronized
    internal fun onSendTimedOut(requestId: String, localMessageId: String) {
        val target = pendingSends.remove(requestId) ?: return
        updateLocalMessage(target, localMessageId, "unconfirmed")
        _state.update {
            it.copy(sendingThreads = it.sendingThreads - target,
                error = "The phone did not confirm the message. Check OpenBubbles before trying again to avoid a duplicate.")
        }
        flushQueue()
    }

    /**
     * Replays only sends that definitely did not reach transport. Acceptance
     * is not delivery confirmation; uncertain sends are never retried blindly.
     */
    @Synchronized
    fun flushQueue(manual: Boolean = false) {
        if (!initialized) return
        val context = appContext ?: return
        val queued = _state.value.queuedSends
        if (queued.isEmpty()) {
            if (manual) _state.update { it.copy(info = "The outbox is empty.") }
            return
        }
        if (!_state.value.phoneOnline && !manual) return
        if (!_state.value.relayEnabled) return
        if (!_state.value.directBridge) return
        if (queueFlushing) {
            if (manual) _state.update { it.copy(info = "Already sending queued messages.") }
            return
        }
        queueFlushing = true
        scope.launch {
            var sentAny = false
            var lastError: String? = null
            try {
                for (item in _state.value.queuedSends.toList()) {
                    if (!manual && item.nextAttemptAt > System.currentTimeMillis()) continue
                    val claimed = synchronized(this@WatchRepository) {
                        val current = _state.value.queuedSends.firstOrNull { it.requestId == item.requestId }
                        if (!_state.value.relayEnabled ||
                            current == null ||
                            pendingSends.isNotEmpty()
                        ) false else {
                            pendingSends[item.requestId] = current.threadId
                            true
                        }
                    }
                    if (!claimed) continue
                    val state = _state.value
                    val target = state.queuedSends.firstOrNull { it.requestId == item.requestId }?.threadId
                    if (target == null) {
                        pendingSends.remove(item.requestId)
                        continue
                    }
                    val thread = state.threads[target]
                    val summary = state.conversations.firstOrNull { it.id == target }
                    if (!state.canReplyTo(target)) {
                        pendingSends.remove(item.requestId)
                        lastError =
                            "A queued message is waiting for its chat to become available on the phone."
                        continue
                    }
                    val payload = Wire.encodeBytes(
                        SendRequest(
                            requestId = item.requestId,
                            threadId = target,
                            text = item.text,
                            address = thread?.address ?: summary?.address,
                            replyToMessageId = item.replyTo?.messageId,
                            replyToPartIndex = item.replyTo?.partIndex ?: 0
                        )
                    )
                    if (!prepareSendDispatch(item.requestId)) break
                    val accepted = dispatchAwait(context, Protocol.PATH_SEND, payload)
                    synchronized(this@WatchRepository) {
                        val alreadyCompleted = !pendingSends.containsKey(item.requestId)
                        onSendDispatched(item.requestId, item.threadId, LOCAL_PREFIX + item.requestId, accepted)
                        if (accepted != false || alreadyCompleted) sentAny = true
                        else lastError = "Phone still offline. Queued messages will send when it reconnects."
                    }
                    if (accepted != true) break
                }
            } finally {
                queueFlushing = false
                persist()
            }
            if (sentAny) {
                _state.update {
                    it.copy(
                        info = if (manual) lastError ?: "Queued messages handed to the phone." else it.info
                    )
                }
            } else if (lastError != null) {
                _state.update {
                    it.copy(
                        error = if (manual) lastError else it.error,
                        info = if (manual) null else it.info
                    )
                }
            } else if (manual) {
                _state.update { it.copy(info = "Nothing could be sent yet.") }
            }
            // A fast action result may have arrived while queueFlushing was
            // still true. Give the next message in that chat a chance to run.
            if (sentAny) flushQueue()
        }
    }

    @Synchronized
    internal fun prepareSendDispatch(requestId: String): Boolean {
        if (!pendingSends.containsKey(requestId) || _state.value.queuedSends.none { it.requestId == requestId }) return false
        _state.update { state -> state.copy(queuedSends = state.queuedSends.map {
            if (it.requestId == requestId) it.copy(dispatching = true) else it
        }) }
        if (persist(synchronous = true)) return true
        pendingSends.remove(requestId)
        _state.update { state -> state.copy(queuedSends = state.queuedSends.map {
            if (it.requestId == requestId) it.copy(dispatching = false) else it
        }, error = "Could not save the outbox. Free some watch storage and try again.") }
        return false
    }

    private suspend fun dispatchAwait(
        context: Context,
        path: String,
        payload: ByteArray
    ): Boolean? {
        val result = CompletableDeferred<Boolean>()
        PhoneLink.send(context, path, payload) { sent -> result.complete(sent) }
        return withTimeoutOrNull(QUEUE_DISPATCH_TIMEOUT_MS) { result.await() }
    }

    private fun enqueueSend(item: QueuedSend) {
        _state.update { state ->
            val without = state.queuedSends.filterNot { it.requestId == item.requestId }
            state.copy(queuedSends = without + item)
        }
    }

    private fun removeQueuedSend(requestId: String) {
        val existing = _state.value.queuedSends
        if (existing.none { it.requestId == requestId }) return
        _state.update { state ->
            state.copy(queuedSends = state.queuedSends.filterNot { it.requestId == requestId })
        }
        persist()
    }

    /**
     * Finds an existing cached or published chat by phone number or email.
     * With the Wear patch, an unknown address gets a temporary conversation so
     * OpenBubbles can create the chat on the first send.
     */
    @Synchronized
    fun chatsByAddress(address: String): List<ThreadSummary> {
        val normalized = canonicalRecipientAddress(address) ?: return emptyList()
        val state = _state.value
        // Prefer current phone IDs over obsolete cached IDs for the same route.
        val current = state.conversations.filter { it.id !in hiddenThreadIds && it.recipientAddress() == normalized }
        val cached = state.threads.values.asSequence().filterNot { it.id in hiddenThreadIds }
            .map { it.toSummary() }.filter { candidate ->
                candidate.recipientAddress() == normalized && current.none {
                    it.id == candidate.id || it.transport == candidate.transport
                }
            }.toList()
        val matches = current + cached
        val hasIMessage = matches.any { it.transport.normalizedTransport() == "imessage" }
        return hideUnroutedLegacyDuplicates(matches.filterNot {
            hasIMessage && it.transport.normalizedTransport() == "rcs"
        })
            .sortedByDescending { it.lastTimestamp }
    }

    fun findChatByAddress(address: String): String? {
        if (!initialized) return null
        // Keep the dial string for a new placeholder; comparison uses the
        // canonical form inside chatsByAddress and recipientAddress.
        val normalized = Protocol.normalizeAddress(address)
        if (normalized == null) {
            _state.update {
                it.copy(error = "Enter a phone number or email address, like +15551234567 or name@example.com.")
            }
            return null
        }
        val matches = chatsByAddress(normalized)
        if (matches.size > 1) {
            _state.update { it.copy(error = "This contact has more than one chat. Choose a service.") }
            return null
        }
        // A single existing native chat is safe to open by contact. The exact ID
        // is retained so the selected Google, SMS, or iMessage route cannot drift.
        val id = matches.singleOrNull()?.id
        if (id == null) {
            if (!_state.value.directBridge) {
                _state.update {
                    it.copy(
                        error = "Enable the Wear patch in OpenBubbles and sync to load this contact's chats."
                    )
                }
                return null
            }
            val placeholderId = NEW_THREAD_PREFIX + normalized
            val placeholder = WireThread(
                id = placeholderId,
                title = normalized,
                address = normalized,
                updatedAt = System.currentTimeMillis()
            )
            _state.update { state ->
                state.copy(
                    threads = state.threads + (placeholderId to placeholder),
                    conversations = (state.conversations.filterNot { it.id == placeholderId } +
                        placeholder.toSummary()).sortedByDescending { it.lastTimestamp },
                    error = null,
                    info = null
                )
            }
            persist()
            return placeholderId
        }
        _state.update { it.copy(error = null, info = null) }
        return id
    }

    @Synchronized
    fun discoverChats() {
        val context = appContext ?: return
        val state = _state.value
        if (!state.phoneOnline || !state.relayEnabled) {
            _state.update { it.copy(discoveryNotice = "Connect the phone and enable the relay to find chats in OpenBubbles.") }
            return
        }
        if (state.discoveryRequestId != null) return
        val id = UUID.randomUUID().toString()
        discoveryOffset = 0
        _state.update { it.copy(discoveryRequestId = id, discoveryNotice = null) }
        requestGroupsPage(context, id, 0)
    }

    private fun requestGroupsPage(context: Context, requestId: String, offset: Int) {
        scope.launch {
            delay(30_000L)
            _state.update { if (it.discoveryRequestId != requestId || discoveryOffset != offset) it else it.copy(
                discoveryRequestId = null,
                discoveryNotice = "No chat list received. Open OpenBubbles and check the Wear bridge in Morphe patches.") }
        }
        PhoneLink.send(context, Protocol.PATH_GROUPS_REQUEST,
            Wire.encodeBytes(com.openbubbles.wear.protocol.GroupsRequest(requestId = requestId, offset = offset))) { sent ->
            if (!sent) _state.update {
                if (it.discoveryRequestId != requestId || discoveryOffset != offset) it else it.copy(
                    discoveryRequestId = null,
                    discoveryNotice = "Phone unreachable. Open the phone bridge, then retry.")
            }
        }
    }

    @Synchronized
    fun onGroups(result: com.openbubbles.wear.protocol.GroupsResult) {
        if (result.requestId != _state.value.discoveryRequestId) return
        // Legacy replies default to offset zero, which is valid only for the first page.
        if (result.offset != discoveryOffset) return
        val responseOffset = result.offset
        val requestedNext = result.nextOffset
        val nextOffset = requestedNext?.takeIf { it > responseOffset && it < MAX_DIRECTORY_SUMMARIES }
        if (requestedNext != null && (requestedNext <= responseOffset || requestedNext > MAX_DIRECTORY_SUMMARIES)) {
            _state.update { it.copy(discoveryRequestId = null,
                discoveryNotice = "OpenBubbles returned an invalid chat-list page. Retry discovery.") }
            return
        }
        val discovered = (result.groups + result.chats)
            .filter { it.id.isNotBlank() }
            .filterNot { it.id in hiddenThreadIds }
            .distinctBy { it.id }
        if (result.error == null) discovered.forEach {
            migrateThreadIds(it.id, aliasesFor(it.id, it.address, it.isGroup, it.transport))
        }
        _state.update { state ->
            val byAddress = state.conversations
                .filterNot { it.isGroup || it.id in hiddenThreadIds }
                .mapNotNull { summary -> canonicalRecipientAddress(summary.address ?: summary.participants.singleOrNull())
                    ?.let { (it to summary.transport.normalizedTransport()) to summary } }
                .toMap()
            val merged = discovered.map { found ->
                val foundAddress = canonicalRecipientAddress(found.address ?: found.participants.singleOrNull())
                val old = state.conversations.firstOrNull { it.id == found.id && it.isGroup == found.isGroup }
                    ?: foundAddress?.let { byAddress[it to found.transport.normalizedTransport()] }
                if (old == null || state.directBridge) found.copy(
                    title = Protocol.preferredConversationTitle(found.title, old?.title, found.id, found.address),
                    avatarId = found.avatarId ?: old?.avatarId
                ) else found.copy(
                    title = Protocol.preferredConversationTitle(found.title, old.title, found.id, found.address),
                    unread = old.unread,
                    lastTimestamp = old.lastTimestamp,
                    lastPreview = old.lastPreview,
                    messageCount = old.messageCount,
                    avatarId = found.avatarId ?: old.avatarId
                )
            }.map(::respectLocalRead)
            val mergedIds = merged.map { it.id }.toSet()
            val mergedAddresses = merged
                .filterNot { it.isGroup }
                .mapNotNull { summary -> canonicalRecipientAddress(summary.address ?: summary.participants.singleOrNull())
                    ?.let { it to summary.transport.normalizedTransport() } }
                .toSet()
            state.copy(
                discoveryRequestId = if (result.error == null && nextOffset != null) result.requestId else null,
                discoveryNotice = if (result.nextOffset == MAX_DIRECTORY_SUMMARIES) "Showing the first $MAX_DIRECTORY_SUMMARIES chats."
                    else if (result.error != null || nextOffset == null) result.error ?: result.note else null,
                conversations = if (result.error != null) state.conversations else {
                    (state.conversations.filterNot { old -> old.id in hiddenThreadIds ||
                        old.id in mergedIds ||
                            (!old.isGroup &&
                                canonicalRecipientAddress(old.address ?: old.participants.singleOrNull())
                                    ?.let { address -> (address to old.transport.normalizedTransport()) in mergedAddresses } == true)
                    } + merged).sortedByDescending { it.lastTimestamp }.take(MAX_DIRECTORY_SUMMARIES)
                }
            )
        }
        if (result.error == null && nextOffset != null) {
            discoveryOffset = nextOffset
            appContext?.let { requestGroupsPage(it, result.requestId, nextOffset) }
                ?: _state.update { it.copy(discoveryRequestId = null, discoveryNotice = "Watch bridge is unavailable. Retry discovery.") }
        } else {
            discoveryOffset = 0
        }
        persist()
    }

    @Synchronized
    private fun persistHiddenThreadIds() {
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()
            ?.putStringSet(KEY_HIDDEN_THREAD_IDS, hiddenThreadIds.toSet())?.apply()
    }

    /**
     * Asks the phone to republish one cached attachment over the Data Layer.
     * The actual bytes arrive as a data-item asset; the message reply only
     * carries success or a user-facing error.
     */
    fun requestMedia(mediaId: String) {
        if (!initialized) return
        val state = _state.value
        if (state.media.containsKey(mediaId)) return
        if (mediaId in state.requestingMedia) return
        if (!state.relayEnabled) {
            if (!isAvatarMedia(mediaId)) _state.update { it.copy(error = "Relay is paused on the phone.") }
            return
        }
        if (state.protocolVersion in 1 until Protocol.VERSION) {
            if (!isAvatarMedia(mediaId)) _state.update {
                it.copy(
                    error = "Update the phone bridge to 1.2.0 or newer to view photos."
                )
            }
            return
        }
        val context = appContext ?: return
        _state.update {
            it.copy(requestingMedia = it.requestingMedia + mediaId,
                error = if (isAvatarMedia(mediaId)) it.error else null)
        }
        PhoneLink.send(
            context,
            Protocol.PATH_MEDIA_REQUEST,
            Wire.encodeBytes(
                MediaRequest(
                    requestId = UUID.randomUUID().toString(),
                    mediaId = mediaId
                )
            )
        ) { sent ->
            if (!sent) {
                _state.update {
                    if (isAvatarMedia(mediaId)) it.copy(requestingMedia = it.requestingMedia - mediaId)
                    else it.copy(
                        requestingMedia = it.requestingMedia - mediaId,
                        connected = false,
                        reachable = false,
                        directBridge = false,
                        error = "Phone isn't reachable. This photo isn't cached on the watch yet.")
                }
            }
        }
        scope.launch {
            delay(MEDIA_TIMEOUT_MS)
            if (mediaId in _state.value.requestingMedia && _state.value.media[mediaId] == null) {
                _state.update {
                    it.copy(requestingMedia = it.requestingMedia - mediaId,
                        error = if (isAvatarMedia(mediaId)) it.error else "The photo took too long to arrive from the phone.")
                }
            }
        }
    }

    fun onMediaResult(payload: MediaPayload) {
        if (!initialized) return
        if (payload.ok) {
            // Keep the loading state until the asset arrives through the Data
            // Layer. The request timeout covers a missing data item.
            return
        }
        _state.update {
            it.copy(
                requestingMedia = it.requestingMedia - payload.mediaId,
                error = if (isAvatarMedia(payload.mediaId)) it.error
                    else payload.error ?: "The photo could not be loaded from the phone."
            )
        }
    }

    /**
     * Reads one media asset off the Data Layer. Called on a listener callback,
     * so the blocking file descriptor read happens on the repository's IO
     * dispatcher rather than the main thread.
     */
    fun onMediaDataItem(context: Context, mediaId: String, dataMap: DataMap) {
        if (!initialized) return
        val asset = dataMap.getAsset(Protocol.DATA_KEY_ASSET) ?: return
        val mimeType = Protocol.normalizeMimeType(dataMap.getString(Protocol.DATA_KEY_MIME))
            ?: "image/webp"
        val width = dataMap.getInt(Protocol.DATA_KEY_WIDTH)
        val height = dataMap.getInt(Protocol.DATA_KEY_HEIGHT)
        val declaredSize = dataMap.getLong(Protocol.DATA_KEY_SIZE)
        scope.launch {
            val response = runCatching {
                Tasks.await(Wearable.getDataClient(context).getFdForAsset(asset), 25, TimeUnit.SECONDS)
            }.onFailure { Log.w(TAG, "Unable to read media asset $mediaId", it) }.getOrNull()
            val saved = response?.inputStream?.use { stream ->
                synchronized(mediaWriteLock) {
                    val file = writeMediaAsset(context, mediaId, stream) ?: return@synchronized false
                    val media = WatchMedia(
                        id = mediaId,
                        path = file.absolutePath,
                        mimeType = mimeType,
                        width = width,
                        height = height,
                        size = if (declaredSize > 0L) declaredSize else file.length(),
                        createdAt = System.currentTimeMillis()
                    )
                    val mediaMap = trimMedia(context, _state.value.media + (mediaId to media))
                    persistMedia(context, mediaMap)
                    _state.update {
                        it.copy(
                            media = mediaMap,
                            requestingMedia = it.requestingMedia - mediaId,
                            error = if (isAvatarMedia(mediaId)) it.error else null
                        )
                    }
                    true
                }
            }
            if (saved != true) {
                _state.update {
                    it.copy(
                        requestingMedia = it.requestingMedia - mediaId,
                        error = if (isAvatarMedia(mediaId)) it.error else "The photo could not be saved on the watch."
                    )
                }
            }
        }
    }

    /**
     * Debug-only helper used by the watch seed receiver: registers a file that
     * was already written by the caller. Never used by the production flow.
     */
    fun importLocalMedia(
        id: String,
        mimeType: String,
        width: Int,
        height: Int,
        bytes: ByteArray
    ): WatchMedia? = synchronized(mediaWriteLock) {
        if (!initialized) return@synchronized null
        val context = appContext ?: return@synchronized null
        val directory = File(context.filesDir, MEDIA_DIR).apply { mkdirs() }
        val file = File(directory, id)
        val written = runCatching { file.writeBytes(bytes) }.isSuccess
        if (!written) return@synchronized null
        val media = WatchMedia(
            id = id,
            path = file.absolutePath,
            mimeType = mimeType,
            width = width,
            height = height,
            size = bytes.size.toLong(),
            createdAt = System.currentTimeMillis()
        )
        val mediaMap = trimMedia(context, _state.value.media + (id to media))
        persistMedia(context, mediaMap)
        _state.update {
            it.copy(
                media = mediaMap,
                requestingMedia = it.requestingMedia - id
            )
        }
        media
    }

    private fun writeMediaAsset(context: Context, mediaId: String, stream: InputStream): File? {
        val directory = File(context.filesDir, MEDIA_DIR).apply { mkdirs() }
        val target = File(directory, mediaId)
        val temp = File(directory, "$mediaId.tmp")
        return runCatching {
            try {
                temp.outputStream().use { output -> stream.copyTo(output) }
                check(temp.length() > 0L) { "Empty asset" }
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                }
                target
            } finally {
                temp.delete()
            }
        }.onFailure {
            Log.w(TAG, "Unable to import media $mediaId", it)
        }.getOrNull()
    }

    @Synchronized
    fun react(threadId: String, messageId: String, reaction: String, partIndex: Int = 0): Boolean {
        if (!initialized) return false
        val context = appContext ?: return false
        val state = _state.value
        val message = state.threads[threadId]?.messages?.firstOrNull { it.id == messageId }
        if (message?.canReact != true || Tapback.fromType(reaction) == null || partIndex < 0) return false
        if (messageId in state.reactingMessages) return false
        if (!state.phoneOnline || !state.directBridge || !state.relayEnabled) {
            _state.update { it.copy(error = "Connect your phone and enable the Wear bridge to react.") }
            return false
        }
        val request = ReactionRequest(
            requestId = UUID.randomUUID().toString(), threadId = threadId, messageId = messageId,
            reaction = reaction,
            remove = message.reactions.any { it.type == reaction && it.partIndex == partIndex && it.fromMe },
            partIndex = partIndex
        )
        pendingReactions[request.requestId] = request
        _state.update { it.copy(reactingMessages = it.reactingMessages + messageId, error = null) }
        PhoneLink.send(context, Protocol.PATH_REACTION, Wire.encodeBytes(request)) { sent ->
            if (!sent) failReaction(request.requestId, "Phone unreachable. The reaction was not sent.")
        }
        scope.launch {
            delay(35_000L)
            failReaction(request.requestId, "Reaction not confirmed. Refresh the conversation before trying again.")
        }
        return true
    }

    @Synchronized
    internal fun failReaction(requestId: String, error: String) {
        val request = pendingReactions.remove(requestId) ?: return
        _state.update { it.copy(reactingMessages = it.reactingMessages - request.messageId, error = error) }
    }

    @Synchronized fun unsend(threadId: String, messageId: String): Boolean {
        if (!initialized) return false
        val context = appContext ?: return false
        val state = _state.value
        val message = state.threads[threadId]?.messages?.firstOrNull { it.id == messageId }
        if (message?.canUnsendAt() != true || messageId in state.unsendingMessages ||
            messageId in state.editingMessages) return false
        if (!state.phoneOnline || !state.directBridge || !state.relayEnabled) {
            _state.update { it.copy(error = "Connect your phone and enable the Wear bridge to unsend.") }
            return false
        }
        val request = UnsendRequest(requestId = UUID.randomUUID().toString(), threadId = threadId, messageId = messageId)
        pendingUnsends[request.requestId] = request
        _state.update { it.copy(unsendingMessages = it.unsendingMessages + messageId, error = null) }
        PhoneLink.send(context, Protocol.PATH_UNSEND, Wire.encodeBytes(request)) { sent ->
            if (!sent) failUnsend(request.requestId, "Phone unreachable. The message was not unsent.")
        }
        scope.launch {
            delay(35_000L)
            failUnsend(request.requestId, "Unsend not confirmed. Refresh the conversation before trying again.")
        }
        return true
    }

    @Synchronized
    internal fun failUnsend(requestId: String, error: String) {
        val request = pendingUnsends.remove(requestId) ?: return
        _state.update { it.copy(unsendingMessages = it.unsendingMessages - request.messageId, error = error) }
    }

    @Synchronized
    fun editMessage(threadId: String, messageId: String, originalText: String, text: String): Boolean {
        if (!initialized) return false
        val context = appContext ?: return false
        val state = _state.value
        val message = state.threads[threadId]?.messages?.firstOrNull { it.id == messageId }
        val error = when {
            message?.canEditAt() != true -> "This message can no longer be edited."
            message.text != originalText -> "This message changed. Reopen it to edit the latest text."
            text.isBlank() || text.length > Protocol.MAX_EDIT_LENGTH -> "Enter a message of 1–800 characters."
            !state.phoneOnline || !state.directBridge || !state.relayEnabled -> "Connect your phone to edit."
            else -> null
        }
        if (error != null) {
            _state.update { it.copy(error = error) }
            return false
        }
        if (text == originalText || messageId in state.editingMessages || messageId in state.unsendingMessages) return false
        val request = EditMessageRequest(requestId = UUID.randomUUID().toString(), threadId = threadId,
            messageId = messageId, originalText = originalText, text = text)
        pendingEdits[request.requestId] = request
        _state.update { it.copy(editingMessages = it.editingMessages + messageId, error = null) }
        PhoneLink.send(context, Protocol.PATH_EDIT, Wire.encodeBytes(request)) { sent ->
            if (!sent) failEdit(request.requestId, "Phone unreachable. The edit was not sent.")
        }
        scope.launch {
            delay(35_000L)
            failEdit(request.requestId, "Edit not confirmed. Refresh the conversation before trying again.")
        }
        return true
    }

    @Synchronized
    private fun failEdit(requestId: String, error: String) {
        val request = pendingEdits.remove(requestId) ?: return
        _state.update { it.copy(editingMessages = it.editingMessages - request.messageId, error = error) }
    }

    fun markRead(threadId: String) {
        if (!initialized) return
        val context = appContext ?: return
        val state = _state.value
        val canMarkRead = state.threads[threadId]?.canMarkRead == true ||
            state.conversations.firstOrNull { it.id == threadId }?.canMarkRead == true
        if (!state.directBridge || !canMarkRead) return
        if (!_state.value.relayEnabled) {
            _state.update { it.copy(error = "Relay is paused on the phone.") }
            return
        }
        markReadLocally(threadId)
        val request = MarkReadRequest(requestId = UUID.randomUUID().toString(), threadId = threadId)
        PhoneLink.send(context, Protocol.PATH_MARK_READ, Wire.encodeBytes(request)) { sent ->
            if (!sent) {
                _state.update {
                    it.copy(
                        connected = false,
                        reachable = false,
                        directBridge = false,
                        error = "Phone offline. The chat was marked read on the watch."
                    )
                }
            }
        }
    }

    fun setVisibleThread(threadId: String?) {
        if (!initialized) return
        if (_state.value.visibleThreadId == threadId) return
        _state.update { it.copy(visibleThreadId = threadId) }
        val context = appContext ?: return
        if (threadId != null) {
            markReadLocally(threadId)
            val state = _state.value
            if (state.connected && state.relayEnabled && !threadId.startsWith(NEW_THREAD_PREFIX) &&
                state.directBridge && (state.threads[threadId]?.canMarkRead == true ||
                    state.conversations.firstOrNull { it.id == threadId }?.canMarkRead == true)) {
                markRead(threadId)
            }
        }
    }

    fun setAlertsEnabled(context: Context, enabled: Boolean) {
        if (!initialized) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ALERTS_ENABLED, enabled)
            .apply()
        _state.update {
            it.copy(
                alertsEnabled = enabled,
                info = if (enabled) "Watch notifications are on." else "Watch notifications are off."
            )
        }
        if (!enabled) WatchNotifications.cancelAll(context)
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        _state.update {
            it.copy(
                notificationPermission = granted,
                info = if (granted) {
                    "Watch notifications are allowed."
                } else {
                    "Notifications are blocked. Allow them in watch Settings."
                },
                error = null
            )
        }
        if (!granted) appContext?.let(WatchNotifications::cancelAll)
    }

    fun refreshNotificationState() {
        val context = appContext ?: return
        _state.update {
            it.copy(notificationPermission = WatchNotifications.areSystemNotificationsAllowed(context))
        }
    }

    fun openOnPhone(threadId: String?) {
        if (!initialized) return
        val context = appContext ?: return
        val request = OpenPhoneRequest(requestId = UUID.randomUUID().toString(), threadId = threadId)
        PhoneLink.send(context, Protocol.PATH_OPEN_PHONE, Wire.encodeBytes(request)) { sent ->
            if (!sent) {
                _state.update {
                    it.copy(
                        connected = false,
                        reachable = false,
                        directBridge = false,
                        error = "Phone isn't reachable. Could not open the chat."
                    )
                }
            }
        }
    }

    fun clearNotices() {
        _state.update { it.copy(error = null, info = null) }
    }

    fun markReadLocally(threadId: String?) {
        if (threadId == null) return
        val now = System.currentTimeMillis()
        markReadAt(threadId, now)
        val context = appContext
        if (context != null) {
            WatchNotifications.cancel(context, threadId)
        }
        val thread = _state.value.threads[threadId]
        if (thread != null) replaceThread(thread.copy(unread = false))
        else _state.update { state ->
            state.copy(conversations = state.conversations.map {
                if (it.id == threadId) it.copy(unread = false) else it
            })
        }
        persist()
    }

    private fun updateLocalMessage(threadId: String?, messageId: String, status: String) {
        if (threadId == null) return
        val thread = _state.value.threads[threadId] ?: return
        val messages = thread.messages.map { message ->
            if (message.id == messageId) message.copy(status = status) else message
        }
        replaceThread(thread.copy(messages = messages))
        persist()
    }

    private fun aliasesFor(threadId: String, address: String?, isGroup: Boolean, transport: String?): Set<String> {
        if (isGroup || threadId.startsWith(NEW_THREAD_PREFIX)) return emptySet()
        val normalized = canonicalRecipientAddress(address) ?: return emptySet()
        val state = _state.value
        return (state.conversations + state.threads.values.map { it.toSummary() })
            // Native chats can share a recipient; only the phone can confirm that their IDs are aliases.
            .filter { it.id != threadId && !Protocol.isChatGuid(it.id) &&
                it.recipientAddress() == normalized && it.transport.normalizedTransport() == transport.normalizedTransport() }
            .map { it.id }.toSet()
    }

    private fun respectLocalRead(summary: ThreadSummary): ThreadSummary = summary.copy(
        unread = summary.unread && summary.id != _state.value.visibleThreadId && summary.lastTimestamp > readAt(summary.id)
    )

    private fun migrateThreadIds(threadId: String, aliases: Set<String>) {
        if (aliases.isEmpty()) return
        val state = _state.value
        val oldThreads = aliases.mapNotNull { state.threads[it] } + listOfNotNull(state.threads[threadId])
        val base = state.threads[threadId] ?: oldThreads.maxByOrNull { it.lastActivity() }
        val migrated = base?.copy(
            id = threadId,
            messages = oldThreads.flatMap { it.messages }.groupBy { it.id }.values.map { copies ->
                copies.reduce { old, new -> if (old.unsent) old else new.mergeMediaFrom(old) }
                    .copy(threadId = threadId)
            }.sortedBy { it.timestamp }.takeLast(MAX_MESSAGES),
            unread = oldThreads.any { it.unread },
            directHistory = oldThreads.any { it.directHistory }
        )
        val summary = state.conversations.firstOrNull { it.id == threadId }
            ?: state.conversations.filter { it.id in aliases }.maxByOrNull { it.lastTimestamp }?.copy(id = threadId)
            ?: migrated?.toSummary()
        val priorTitle = state.conversations
            .filter { it.id == threadId || it.id in aliases }
            .map { it.title }
            .firstOrNull {
                Protocol.isMeaningfulConversationTitle(it, threadId, summary?.address ?: migrated?.address)
            }
        val mergedSummary = summary?.copy(title = Protocol.preferredConversationTitle(
            summary.title, priorTitle, threadId, summary.address ?: migrated?.address
        ))
        val readAt = (aliases + threadId).maxOf { readAt(it) }
        if (readAt > 0L) markReadAt(threadId, readAt)
        appContext?.let { context ->
            aliases.forEach { WatchNotifications.cancel(context, it) }
        }
        aliases.forEach { pendingThreadRequests.remove(it) }
        pendingSends.replaceAll { _, id -> if (id in aliases) threadId else id }
        _state.update { current ->
            current.copy(
                threads = (current.threads - aliases) + if (migrated == null) emptyMap() else mapOf(threadId to migrated),
                conversations = (current.conversations.filterNot { it.id in aliases || it.id == threadId } +
                    listOfNotNull(mergedSummary)).sortedByDescending { it.lastTimestamp },
                queuedSends = current.queuedSends.map { if (it.threadId in aliases) it.copy(threadId = threadId) else it },
                sendingThreads = (current.sendingThreads - aliases).let {
                    if (current.sendingThreads.any { id -> id in aliases }) it + threadId else it
                },
                requestingThreads = current.requestingThreads - aliases,
                visibleThreadId = if (current.visibleThreadId in aliases) threadId else current.visibleThreadId
            )
        }
        if (state.visibleThreadId in aliases) WatchNavigation.requestOpen(threadId)
    }

    private fun replaceThread(thread: WireThread) {
        val threads = _state.value.threads + (thread.id to thread)
        val conversations = (_state.value.conversations.filterNot { it.id == thread.id } + thread.toSummary())
            .sortedByDescending { it.lastTimestamp }
        _state.update {
            it.copy(
                threads = capThreads(threads),
                conversations = conversations
            )
        }
    }

    private fun WireMessage.asUnsent() = WireMessage(
        id = id, threadId = threadId, text = "Message unsent", timestamp = timestamp,
        sender = sender, fromMe = fromMe, transport = transport, unsent = true, hasRetractedParts = hasRetractedParts
    )

    private fun mergeThread(incoming: WireThread): WireThread {
        val old = _state.value.threads[incoming.id]
        val oldMessages = old?.messages.orEmpty().associateBy { it.id }
        val incomingRemote = incoming.messages.filterNot { it.id.startsWith(LOCAL_PREFIX) }
        val oldest = incomingRemote.minOfOrNull { it.timestamp }
        val remote = LinkedHashMap<String, WireMessage>()
        // A backend snapshot is the recent suffix: missing messages at/after its oldest entry were deleted.
        oldMessages.values
            .filterNot { it.id.startsWith(LOCAL_PREFIX) }
            .filter { !incoming.directHistory || it.id.startsWith(AUTO_PREFIX) ||
                (!Protocol.isNotificationMessageId(it.id) && oldest != null && it.timestamp < oldest) }
            .forEach { remote[it.id] = it }
        incomingRemote.forEach { message ->
            val previous = remote[message.id] ?: oldMessages[message.id]
            // A delayed history response can still contain the original after a confirmed unsend.
            val unsent = message.takeIf { it.unsent } ?: previous?.takeIf { it.unsent }
            if (unsent != null) {
                remote[message.id] = unsent.asUnsent()
                return@forEach
            }
            if (message.fromMe && !message.id.startsWith(AUTO_PREFIX)) {
                // The phone records an optimistic "auto-" send until the real
                // message appears. Drop that placeholder when the real one
                // arrives, otherwise the watch would show both.
                val optimistic = remote.values.firstOrNull { candidate ->
                    candidate.id.startsWith(AUTO_PREFIX) &&
                        candidate.fromMe &&
                        candidate.text == message.text &&
                        candidate.replyTo?.messageId == message.replyTo?.messageId &&
                        candidate.replyTo?.partIndex == message.replyTo?.partIndex &&
                        abs(candidate.timestamp - message.timestamp) <=
                        AUTO_MATCH_WINDOW_MS
                }
                if (optimistic != null) remote.remove(optimistic.id)
            }
            remote[message.id] = previous?.let {
                val merged = message.mergeMediaFrom(it).copy(
                    status = message.status ?: it.status,
                    transport = message.transport ?: it.transport
                )
                // OpenBubbles stores the edit optimistically and rolls it back if delivery to Apple fails.
                if (message.id in _state.value.editingMessages && !message.hasRetractedParts) {
                    merged.copy(text = it.text, editedAt = it.editedAt)
                } else merged
            } ?: message
        }
        var mergedRemote = remote.values.sortedBy { it.timestamp }.takeLast(MAX_MESSAGES)

        val locals = (old?.messages.orEmpty() + incoming.messages)
            .filter { it.id.startsWith(LOCAL_PREFIX) }
            .distinctBy { it.id }
        val unmatched = mergedRemote.filter { it.fromMe }.toMutableList()
        val keptLocals = mutableListOf<WireMessage>()
        locals.forEach { local ->
            val match = unmatched.firstOrNull { message ->
                message.id == AUTO_PREFIX + local.id.removePrefix(LOCAL_PREFIX) ||
                    (local.status != "queued" && message.text == local.text &&
                        message.replyTo?.messageId == local.replyTo?.messageId &&
                        message.replyTo?.partIndex == local.replyTo?.partIndex &&
                        abs(message.timestamp - local.timestamp) <= LOCAL_MATCH_WINDOW_MS)
            }
            if (match != null) {
                unmatched.remove(match)
                // Keep a failed local attempt visible until the phone reports an actual status.
                if (local.status == "failed" && match.status == null) {
                    remote[match.id] = match.copy(status = "failed")
                    mergedRemote = remote.values.sortedBy { it.timestamp }.takeLast(MAX_MESSAGES)
                }
            } else {
                keptLocals += local
            }
        }

        val allMessages = (mergedRemote.takeLast((MAX_MESSAGES - keptLocals.size).coerceAtLeast(0)) +
            keptLocals.map { it.copy(threadId = incoming.id) })
            .sortedBy { it.timestamp }
        val readAt = readAt(incoming.id)
        val unread = incoming.unread && incoming.lastActivity() > readAt
        // A reclassified imported DM retains history, never the old group's title or artwork.
        val previousIdentity = old?.takeIf { it.isGroup == incoming.isGroup }
        val summary = _state.value.conversations.firstOrNull {
            it.id == incoming.id && it.isGroup == incoming.isGroup
        }
        return incoming.copy(
            title = Protocol.preferredConversationTitle(incoming.title, previousIdentity?.title
                ?: summary?.title, incoming.id, incoming.address ?: previousIdentity?.address),
            transport = incoming.transport ?: previousIdentity?.transport,
            avatarId = incoming.avatarId ?: previousIdentity?.avatarId ?: summary?.avatarId,
            messages = allMessages, unread = unread,
            directHistory = incoming.directHistory || old?.directHistory == true)
    }

    private fun capThreads(threads: Map<String, WireThread>): Map<String, WireThread> =
        threads.values
            .sortedByDescending { it.lastActivity() }
            .take(MAX_THREADS)
            .associateBy { it.id }

    private fun readAt(threadId: String): Long {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return 0L
        return prefs.getLong(KEY_READ_AT + threadId, 0L)
    }

    private fun markReadAt(threadId: String, timestamp: Long) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        prefs.edit().putLong(KEY_READ_AT + threadId, timestamp).apply()
    }

    private fun loadMedia(
        prefs: android.content.SharedPreferences,
        context: Context
    ): Map<String, WatchMedia> {
        val directory = File(context.filesDir, MEDIA_DIR)
        if (!directory.isDirectory) return emptyMap()
        val loaded = mutableMapOf<String, WatchMedia>()
        prefs.all.forEach { (key, value) ->
            if (!key.startsWith(KEY_MEDIA_PREFIX) || value !is String) return@forEach
            val id = key.removePrefix(KEY_MEDIA_PREFIX)
            val media = decodeMediaRecord(directory, id, value) ?: return@forEach
            loaded[id] = media
        }
        val staleKeys = prefs.all.keys.filter { key ->
            key.startsWith(KEY_MEDIA_PREFIX) &&
                key.removePrefix(KEY_MEDIA_PREFIX) !in loaded
        }
        if (staleKeys.isNotEmpty()) {
            val editor = prefs.edit()
            staleKeys.forEach(editor::remove)
            editor.apply()
        }
        return loaded
    }

    private fun trimMedia(
        context: Context,
        media: Map<String, WatchMedia>
    ): Map<String, WatchMedia> {
        val ordered = media.values.sortedByDescending { it.createdAt }
        val kept = LinkedHashMap<String, WatchMedia>()
        var total = 0L
        for (item in ordered) {
            val file = File(item.path)
            if (!file.isFile || file.length() <= 0L) continue
            if (kept.size >= MAX_MEDIA_FILES) break
            if (kept.isNotEmpty() && total + file.length() > MAX_MEDIA_BYTES) break
            kept[item.id] = item
            total += file.length()
        }
        val keptFiles = kept.values.map { File(it.path).name }.toSet()
        File(context.filesDir, MEDIA_DIR)
            .listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") && it.name !in keptFiles }
            ?.forEach { it.delete() }
        return kept
    }

    private fun persistMedia(context: Context, media: Map<String, WatchMedia>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith(KEY_MEDIA_PREFIX) }
            .forEach(editor::remove)
        media.values.forEach { item ->
            editor.putString(KEY_MEDIA_PREFIX + item.id, encodeMediaRecord(item))
        }
        editor.apply()
    }

    private fun encodeMediaRecord(media: WatchMedia): String = listOf(
        media.mimeType,
        media.width.toString(),
        media.height.toString(),
        media.size.toString(),
        media.createdAt.toString(),
        File(media.path).name
    ).joinToString("\t")

    private fun decodeMediaRecord(
        directory: File,
        id: String,
        raw: String
    ): WatchMedia? {
        val parts = raw.split('\t')
        if (parts.size != 6) return null
        return runCatching {
            val file = File(directory, parts[5])
            if (!file.isFile || file.length() <= 0L) {
                null
            } else {
                WatchMedia(
                    id = id,
                    path = file.absolutePath,
                    mimeType = parts[0],
                    width = parts[1].toInt(),
                    height = parts[2].toInt(),
                    size = parts[3].toLong(),
                    createdAt = parts[4].toLong()
                )
            }
        }.getOrNull()
    }

    private fun loadQueue(prefs: android.content.SharedPreferences): List<QueuedSend> {
        val raw = prefs.getString(KEY_QUEUE, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val requestId = item.optString("requestId").takeIf { it.isNotBlank() }
                        ?: continue
                    val threadId = item.optString("threadId").takeIf { it.isNotBlank() }
                        ?: continue
                    add(
                        QueuedSend(
                            requestId = requestId,
                            threadId = threadId,
                            text = item.optString("text"),
                            createdAt = item.optLong("createdAt", 0L),
                            attempts = item.optInt("attempts", 0),
                            nextAttemptAt = item.optLong("nextAttemptAt", 0L),
                            dispatching = item.optBoolean("dispatching", false),
                            replyTo = item.optJSONObject("replyTo")?.toString()?.let { Wire.decode<MessageReference>(it) }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList()).takeLast(MAX_QUEUE)
    }

    private fun encodeQueue(queue: List<QueuedSend>): String {
        val array = JSONArray()
        queue.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("requestId", item.requestId)
                    put("threadId", item.threadId)
                    put("text", item.text)
                    put("createdAt", item.createdAt)
                    put("attempts", item.attempts)
                    put("nextAttemptAt", item.nextAttemptAt)
                    put("dispatching", item.dispatching)
                    item.replyTo?.let { put("replyTo", JSONObject(Wire.encode(it))) }
                }
            )
        }
        return array.toString()
    }

    /** An interrupted send without a replayable journal entry has an uncertain outcome. */
    private fun reconcileQueuedMessages(
        threads: Map<String, WireThread>,
        queue: List<QueuedSend>
    ): Map<String, WireThread> {
        val queuedIds = queue.map { it.requestId }.toSet()
        return threads.mapValues { (_, thread) ->
            thread.copy(
                messages = thread.messages.map { message ->
                    if (message.status == "retrying") {
                        message.copy(status = "unconfirmed")
                    } else if (!message.id.startsWith(LOCAL_PREFIX)) {
                        message
                    } else {
                        val requestId = message.id.removePrefix(LOCAL_PREFIX)
                        when {
                            requestId in queuedIds -> message.copy(status = "queued")
                            message.status == "sending" || message.status == "queued" ->
                                message.copy(status = "unconfirmed")

                            else -> message
                        }
                    }
                }
            )
        }
    }

    @Synchronized
    private fun persist(synchronous: Boolean = false): Boolean {
        val context = appContext ?: return false
        val state = _state.value
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THREADS, Wire.encode(state.threads.values.toList()))
            .putString(KEY_CONVERSATIONS, Wire.encode(state.conversations))
            .putString(KEY_QUICK_REPLIES, Wire.encode(state.quickReplies))
            .putString(KEY_PHONE_NAME, state.phoneName)
            .putString(KEY_BRIDGE_VERSION, state.bridgeVersion)
            .putInt(KEY_PROTOCOL_VERSION, state.protocolVersion)
            .putBoolean(KEY_RELAY_ENABLED, state.relayEnabled)
            .remove("direct_bridge")
            .putLong(KEY_LAST_SYNC, state.lastSyncAt)
            .putLong(KEY_PHONE_GENERATED, state.phoneGeneratedAt)
            .putBoolean(KEY_ALERTS_ENABLED, state.alertsEnabled)
            .putString(KEY_QUEUE, encodeQueue(state.queuedSends))
        return if (synchronous) editor.commit() else { editor.apply(); true }
    }

    @Synchronized
    private fun persistContacts() {
        val context = appContext ?: return
        val state = _state.value
        val editor = context.getSharedPreferences(CONTACTS_PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_CONTACTS, Wire.encode(state.contacts))
            .putString(KEY_CONTACTS_QUERY, state.contactsQuery)
            .putInt(KEY_CONTACTS_NEXT, state.contactsNextOffset ?: -1)
        state.contactsAccess?.let { editor.putBoolean(KEY_CONTACTS_ACCESS, it) }
        editor.apply()
    }

    private fun restoreFromDataLayer(context: Context, prefs: android.content.SharedPreferences) {
        if (dataLayerRestoreStarted) return
        dataLayerRestoreStarted = true
        appContext = context
        scope.launch {
            val buffer = runCatching {
                Tasks.await(Wearable.getDataClient(context).dataItems, 12, TimeUnit.SECONDS)
            }.getOrNull() ?: return@launch
            try {
                var cachedSync: SyncPayload? = null
                val cachedThreads = mutableListOf<WireThread>()
                for (item in buffer) {
                    val path = item.uri.path ?: continue
                    val json = DataMapItem.fromDataItem(item)
                        .dataMap
                        .getString(Protocol.DATA_KEY_JSON)
                        ?: continue
                    when {
                        path == Protocol.DATA_SYNC -> {
                            cachedSync = Wire.decode<SyncPayload>(json)
                        }
                        path.startsWith(Protocol.DATA_THREAD_PREFIX) -> {
                            Wire.decode<WireThread>(json)?.let { cachedThreads += it }
                        }
                    }
                }
                if (_state.value.threads.isEmpty() && cachedThreads.isNotEmpty()) {
                    cachedThreads.forEach { cached ->
                        val thread = mergeThread(cached)
                        _state.update {
                            it.copy(threads = capThreads(it.threads + (thread.id to thread)))
                        }
                    }
                }
                val sync = cachedSync
                if (sync != null && _state.value.lastSyncAt == 0L) {
                    applySync(sync, connected = false)
                }
                persist()
            } finally {
                buffer.release()
            }
        }
    }

    private fun watchName(): String {
        val model = Build.MODEL.orEmpty().trim()
        return model.ifEmpty { "Wear OS watch" }
    }
}
