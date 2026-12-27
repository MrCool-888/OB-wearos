package com.openbubbles.wear

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.openbubbles.wear.protocol.ActionResult
import com.openbubbles.wear.protocol.EditMessageRequest
import com.openbubbles.wear.protocol.Protocol
import com.openbubbles.wear.protocol.MediaPayload
import com.openbubbles.wear.protocol.SyncPayload
import com.openbubbles.wear.protocol.WireMessage
import com.openbubbles.wear.protocol.WireThread
import com.openbubbles.wear.protocol.ThreadSummary
import com.openbubbles.wear.protocol.WatchContact
import com.openbubbles.wear.protocol.ContactAddress
import com.openbubbles.wear.protocol.ContactsPage
import com.openbubbles.wear.protocol.PongPayload
import com.openbubbles.wear.protocol.GroupsResult
import com.openbubbles.wear.protocol.ThreadPayload
import com.openbubbles.wear.protocol.MarkReadRequest
import com.openbubbles.wear.protocol.MessageReaction
import com.openbubbles.wear.protocol.MessageReference
import com.openbubbles.wear.protocol.ReactionRequest
import com.openbubbles.wear.protocol.Wire
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class WatchRepositoryTest {
    private lateinit var context: Context
    private lateinit var state: MutableStateFlow<WatchState>
    private lateinit var pending: MutableMap<String, String>
    private lateinit var pendingReactions: MutableMap<String, ReactionRequest>
    private lateinit var threadRequests: MutableMap<String, String>
    private val local = WireMessage(id = "local-request", threadId = "chat", text = "Hello",
        timestamp = 1000, fromMe = true, status = "sending")

    @Before fun reset() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("openbubbles_wear", Context.MODE_PRIVATE).edit().clear().commit()
        fun field(name: String) = WatchRepository::class.java.getDeclaredField(name).apply { isAccessible = true }
        field("initialized").setBoolean(null, true)
        field("appContext").set(null, context)
        @Suppress("UNCHECKED_CAST")
        (field("hiddenThreadIds").get(null) as MutableSet<String>).clear()
        // Drive transport results explicitly instead of racing real Play Services callbacks.
        field("queueFlushing").setBoolean(null, true)
        @Suppress("UNCHECKED_CAST")
        state = field("_state").get(null) as MutableStateFlow<WatchState>
        @Suppress("UNCHECKED_CAST")
        pending = field("pendingSends").get(null) as MutableMap<String, String>
        pending.clear()
        @Suppress("UNCHECKED_CAST")
        pendingReactions = field("pendingReactions").get(null) as MutableMap<String, ReactionRequest>
        pendingReactions.clear()
        @Suppress("UNCHECKED_CAST")
        threadRequests = field("pendingThreadRequests").get(null) as MutableMap<String, String>
        threadRequests.clear()
        WatchRepository::class.java.getDeclaredField("discoveryOffset").apply { isAccessible = true }.setInt(null, 0)
        WatchNavigation.consume()
        state.value = WatchState(loading = false, relayEnabled = false,
            threads = mapOf("chat" to WireThread(id = "chat", title = "Alex", messages = listOf(local))),
            queuedSends = listOf(QueuedSend("request", "chat", "Hello")), sendingThreads = setOf("chat"))
        pending["request"] = "chat"
        WatchNotifications.createChannel(context)
    }

    @Test fun unsendWaitsForConfirmationAndFailurePreservesMessage() {
        val message = local.copy(id = "recent", timestamp = System.currentTimeMillis(), canUnsend = true,
            attachment = true, mediaId = "cached-photo")
        val thread = WireThread("chat", "Test", messages = listOf(message), directHistory = true)
        state.value = state.value.copy(threads = mapOf("chat" to thread))
        assertFalse(WatchRepository.unsend("chat", "recent"))
        assertEquals(message, state.value.threads.getValue("chat").messages.single())
        @Suppress("UNCHECKED_CAST")
        val requests = WatchRepository::class.java.getDeclaredField("pendingUnsends").apply { isAccessible = true }
            .get(null) as MutableMap<String, com.openbubbles.wear.protocol.UnsendRequest>
        requests.clear()
        requests["unsend"] = com.openbubbles.wear.protocol.UnsendRequest(requestId = "unsend", threadId = "chat", messageId = "recent")
        state.value = state.value.copy(unsendingMessages = setOf("recent"))
        WatchRepository.onActionResult(ActionResult(requestId = "unsend", action = Protocol.ACTION_UNSEND,
            ok = false, threadId = "chat", error = "Expired"))
        assertEquals(message, state.value.threads.getValue("chat").messages.single())
        assertTrue(state.value.unsendingMessages.isEmpty())
        assertEquals("Expired", state.value.error)
        requests["unsend2"] = com.openbubbles.wear.protocol.UnsendRequest(requestId = "unsend2", threadId = "chat", messageId = "recent")
        val tombstone = WireMessage(message.id, thread.id, "Message unsent", message.timestamp,
            fromMe = true, unsent = true)
        WatchRepository.onActionResult(ActionResult(requestId = "unsend2", action = Protocol.ACTION_UNSEND,
            ok = true, threadId = "chat"))
        assertEquals(tombstone, state.value.threads.getValue("chat").messages.single())
        WatchRepository.onThread(thread, connected = false)
        assertEquals(tombstone, state.value.threads.getValue("chat").messages.single())
        WatchRepository.onSync(SyncPayload(generatedAt = message.timestamp, phoneName = "Phone", bridgeVersion = "3.0.0",
            relayEnabled = false, conversations = listOf(thread.toSummary())), fromCache = true)
        assertEquals("Message unsent", state.value.conversations.single().lastPreview)

        val newer = message.copy(id = "newer", text = "New message", timestamp = message.timestamp + 1)
        WatchRepository.onSync(SyncPayload(generatedAt = newer.timestamp, phoneName = "Phone", bridgeVersion = "3.0.0",
            relayEnabled = false, conversations = listOf(thread.copy(messages = listOf(newer)).toSummary())),
            fromCache = true)
        assertEquals("New message", state.value.conversations.single().lastPreview)
    }

    @Test fun phoneUnsendReplacesCachedContentAndOnlyAffectsTheRetractedMessage() {
        val photo = local.copy(id = "photo", attachment = true, mediaId = "cached-photo", canReply = true)
        val other = local.copy(id = "other", timestamp = photo.timestamp + 1)
        val thread = WireThread("chat", "Test", messages = listOf(photo, other), directHistory = true)
        state.value = state.value.copy(threads = mapOf("chat" to thread))
        WatchRepository.onThread(thread.copy(messages = listOf(photo.copy(unsent = true), other)), connected = false)
        val (retracted, unchanged) = state.value.threads.getValue("chat").messages
        assertEquals(WireMessage(photo.id, thread.id, "Message unsent", photo.timestamp,
            fromMe = true, unsent = true), retracted)
        assertEquals(other, unchanged)
    }

    @Test fun editWaitsForConfirmationAndFailureKeepsOriginalText() {
        val original = local.copy(id = "recent", timestamp = 1_000L, canEdit = true, status = "sent")
        val thread = WireThread("chat", "Test", messages = listOf(original))
        state.value = state.value.copy(threads = mapOf("chat" to thread))
        @Suppress("UNCHECKED_CAST")
        val requests = WatchRepository::class.java.getDeclaredField("pendingEdits").apply { isAccessible = true }
            .get(null) as MutableMap<String, EditMessageRequest>
        val edit = EditMessageRequest(requestId = "edit", threadId = "chat", messageId = original.id,
            originalText = original.text, text = "Edited text")
        val updated = original.copy(text = edit.text, editedAt = 2_000L)
        requests[edit.requestId] = edit
        state.value = state.value.copy(editingMessages = setOf(original.id))
        WatchRepository.onThread(thread.copy(messages = listOf(updated)))
        assertEquals(original, state.value.threads.getValue("chat").messages.single())

        WatchRepository.onActionResult(ActionResult(requestId = edit.requestId, action = Protocol.ACTION_EDIT,
            ok = false, threadId = "chat", error = "Rejected"))
        assertEquals(original, state.value.threads.getValue("chat").messages.single())
        assertTrue(state.value.editingMessages.isEmpty())
        assertEquals("Rejected", state.value.error)

        val retry = edit.copy(requestId = "edit2")
        requests[retry.requestId] = retry
        state.value = state.value.copy(editingMessages = setOf(original.id))
        WatchRepository.onActionResult(ActionResult(requestId = retry.requestId, action = Protocol.ACTION_EDIT,
            ok = true, threadId = "chat", message = updated))
        assertEquals(updated, state.value.threads.getValue("chat").messages.single())
        assertTrue(state.value.editingMessages.isEmpty())
    }

    @Test fun importedGroupBecomesDirectWithoutReusingOldTitleOrAvatar() {
        val old = WireThread(id = "chat_gmessages-chat-123", title = "Alex & Me",
            isGroup = true, avatarId = "group-art", transport = "RCS")
        state.value = state.value.copy(threads = mapOf(old.id to old), conversations = listOf(old.toSummary()))
        val address = "+12025550124"
        val dm = WireThread(id = old.id, title = address, address = address,
            participants = listOf(address), isGroup = false, transport = "RCS")
        WatchRepository.onSync(SyncPayload(generatedAt = System.currentTimeMillis(), phoneName = "Phone",
            bridgeVersion = "3.3.0-dev.4", conversations = listOf(dm.toSummary())))
        assertEquals(address, state.value.directChats.single().title)
        assertNull(state.value.directChats.single().avatarId)
        assertTrue(state.value.groups.isEmpty())
        val thread = state.value.threads.getValue(old.id)
        assertFalse(thread.isGroup)
        assertEquals(listOf(address), thread.participants)
        assertNull(thread.avatarId)
    }

    @Test fun avatarMetadataSurvivesThreadRefreshWithoutAvatar() {
        val original = WireThread(id = "chat", title = "Group", isGroup = true, avatarId = "avatar-abc")
        state.value = state.value.copy(threads = mapOf(original.id to original),
            conversations = listOf(original.toSummary()))

        WatchRepository.onThread(original.copy(messages = listOf(local)))
        WatchRepository.onThread(WireThread(id = "chat", title = "Group", isGroup = true))

        assertEquals("avatar-abc", state.value.threads.getValue("chat").avatarId)
        assertEquals("avatar-abc", state.value.conversations.single().avatarId)
    }

    @Test fun syncHiddenIdsRemoveArchivedRowsWithoutInferringFromMissingBoundedSummaries() {
        val archived = ThreadSummary(id = "archived", title = "Archived")
        val stillPresent = ThreadSummary(id = "still-present", title = "Still present")
        state.value = state.value.copy(conversations = listOf(archived, stillPresent))
        val hidden = WatchRepository::class.java.getDeclaredField("hiddenThreadIds").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (hidden.get(null) as MutableSet<String>).clear()

        WatchRepository.onSync(SyncPayload(generatedAt = System.currentTimeMillis(), phoneName = "Phone",
            bridgeVersion = "3.3.0", conversations = listOf(stillPresent), hiddenThreadIds = listOf("archived")))

        assertFalse(state.value.conversations.any { it.id == "archived" })
        assertTrue(state.value.conversations.any { it.id == "still-present" })
        assertTrue(state.value.queuedFor("chat"))
        WatchRepository.onThread(WireThread(id = "archived", title = "Late cached thread"), connected = true)
        assertFalse(state.value.conversations.any { it.id == "archived" })
    }

    @Test fun hiddenCachedTransportCannotBeSelectedByContactAddress() {
        val rcs = WireThread(id = "rcs", title = "Alex", address = "+15551234567", transport = "RCS")
        val imessage = WireThread(id = "imessage", title = "Alex", address = "+15551234567", transport = "iMessage")
        @Suppress("UNCHECKED_CAST")
        (WatchRepository::class.java.getDeclaredField("hiddenThreadIds").apply { isAccessible = true }
            .get(null) as MutableSet<String>).apply { clear(); add(rcs.id) }
        state.value = state.value.copy(
            conversations = listOf(rcs.toSummary(), imessage.toSummary()),
            threads = mapOf(rcs.id to rcs, imessage.id to imessage)
        )

        assertEquals(listOf(imessage.id), WatchRepository.chatsByAddress("+15551234567").map { it.id })
    }

    @Test fun avatarMediaFailureIsQuietButAttachmentFailureIsReported() {
        val priorError = "Existing sync warning"
        val avatarId = "avatar-${"a".repeat(64)}"
        state.value = state.value.copy(error = priorError, requestingMedia = setOf(avatarId, "attachment"))

        WatchRepository.onMediaResult(MediaPayload(requestId = "avatar-request", mediaId = avatarId,
            ok = false, error = "Avatar unavailable"))
        assertEquals(priorError, state.value.error)
        assertFalse(avatarId in state.value.requestingMedia)

        WatchRepository.onMediaResult(MediaPayload(requestId = "attachment-request", mediaId = "attachment",
            ok = false, error = "Attachment unavailable"))
        assertEquals("Attachment unavailable", state.value.error)
        assertFalse("attachment" in state.value.requestingMedia)
    }

    private fun status() = state.value.threads.getValue("chat").messages.single().status
    private fun status(id: String) = state.value.threads.getValue("chat").messages.single { it.id == id }.status
    private fun message(id: String, time: Long = 1000, text: String = "Hello") = WireMessage(id, "chat", text, time)
    private fun confirm() = WatchRepository.onActionResult(ActionResult(
        requestId = "request", action = Protocol.ACTION_SEND, ok = true, threadId = "chat"))

    @Test fun fastResultCannotBeOverwrittenByTransportAcceptance() {
        confirm()
        WatchRepository.onSendDispatched("request", "chat", local.id, true)
        assertEquals("sent", status())
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(state.value.sendingThreads.isEmpty())
    }

    @Test fun acceptedSendPreservesBackendSendingStatus() {
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND, ok = true,
            threadId = "chat", message = local.copy(id = "backend", status = "sending")))
        assertEquals("sending", status("backend"))
        assertFalse(state.value.threads.getValue("chat").messages.any { it.id == local.id })
    }

    @Test fun retryStatusUpdatesTheOriginalMessageUntilItsFinalStatusArrives() {
        val sent = local.copy(id = "backend")
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND, ok = true,
            threadId = "chat", message = sent))
        val thread = state.value.threads.getValue("chat")
        for (reportedStatus in listOf("retrying", "failed", "sent")) {
            WatchRepository.onThread(thread.copy(directHistory = true,
                messages = listOf(sent.copy(status = reportedStatus))), connected = false)
            assertEquals(reportedStatus, status())
            assertEquals("backend", state.value.threads.getValue("chat").messages.single().id)
        }
    }

    @Test fun acceptedSendPreservesBackendFailedStatus() {
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND, ok = true,
            threadId = "chat", message = local.copy(id = "backend", status = "failed")))
        assertEquals("failed", status("backend"))
    }

    @Test fun acceptedSendWithoutBackendStatusRemainsUnconfirmed() {
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND, ok = true,
            threadId = "chat", message = local.copy(id = "backend", status = null)))
        assertEquals("unconfirmed", status("backend"))
    }

    @Test fun matchingHistoryKeepsFailureWithoutStatusAndUpdatesWhenPhoneReportsOne() {
        val failed = local.copy(status = "failed")
        val thread = WireThread("chat", "Alex", messages = listOf(failed))
        state.value = state.value.copy(threads = mapOf("chat" to thread))
        val remote = message("backend").copy(fromMe = true)
        WatchRepository.onThread(thread.copy(messages = listOf(remote)), connected = false)
        assertEquals("failed", status("backend"))
        WatchRepository.onThread(thread.copy(directHistory = true,
            messages = listOf(remote.copy(status = "delivered"))), connected = false)
        assertEquals("delivered", status("backend"))
    }

    @Test fun fastResultCannotBeRequeuedByLateTransportFailure() {
        confirm()
        WatchRepository.onSendDispatched("request", "chat", local.id, false)
        assertEquals("sent", status())
        assertTrue(state.value.queuedSends.isEmpty())
    }

    @Test fun transportFailureKeepsMessageQueued() {
        WatchRepository.onSendDispatched("request", "chat", local.id, false)
        assertEquals("queued", status())
        assertEquals(1, state.value.queuedCount)
        assertFalse(pending.containsKey("request"))
        assertTrue(state.value.sendingThreads.isEmpty())
    }

    @Test fun fullOutboxRejectsNewSendWithoutDroppingOldMessages() {
        val queue = List(100) { QueuedSend("request-$it", "chat", "message-$it") }
        state.value = state.value.copy(relayEnabled = true, sendingThreads = emptySet(), queuedSends = queue)
        assertFalse(WatchRepository.sendReply("chat", "New message"))
        assertEquals(queue, state.value.queuedSends)
        assertTrue(state.value.error!!.contains("full"))
    }

    @Test fun pausedRelayDoesNotFlushOutbox() {
        WatchRepository::class.java.getDeclaredField("queueFlushing").apply { isAccessible = true }.setBoolean(null, false)
        pending.clear()
        WatchRepository.flushQueue(manual = true)
        assertEquals(1, state.value.queuedCount)
        assertTrue(pending.isEmpty())
    }

    @Test fun unsentIdenticalTextDoesNotDisappearOnThreadRefresh() {
        val queued = local.copy(status = "queued")
        state.value = state.value.copy(threads = mapOf("chat" to WireThread(id = "chat", title = "Alex", messages = listOf(queued))))
        WatchRepository.onThread(WireThread(id = "chat", title = "Alex", messages = listOf(
            local.copy(id = "old-message", timestamp = 900, status = "sent"))), connected = false)
        assertEquals(setOf("old-message", local.id), state.value.threads.getValue("chat").messages.map { it.id }.toSet())
    }

    @Test fun syncKeepsOfflineNewConversationVisible() {
        val id = "new:+15551234567"
        val thread = WireThread(id = id, title = "Alex", address = "+15551234567", messages = listOf(local.copy(threadId = id)))
        state.value = state.value.copy(threads = mapOf(id to thread),
            queuedSends = listOf(QueuedSend("request", id, "Hello")))
        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "1.3.0",
            conversations = emptyList(), relayEnabled = false), fromCache = true)
        assertEquals(id, state.value.conversations.single().id)
        assertTrue(state.value.threads.containsKey(id))
    }

    @Test fun newConversationMigrationKeepsQueuedMessageAndRemapsOutbox() {
        val oldId = "new:+15551234567"
        val old = WireThread(id = oldId, title = "Alex", address = "+15551234567",
            messages = listOf(local.copy(threadId = oldId, status = "queued")))
        state.value = state.value.copy(threads = mapOf(oldId to old),
            queuedSends = listOf(QueuedSend("request", oldId, "Hello")), sendingThreads = setOf(oldId))
        pending["request"] = oldId
        WatchRepository.onThread(WireThread(id = "chat", title = "Alex", address = old.address), connected = false)
        assertFalse(state.value.threads.containsKey(oldId))
        assertEquals("chat", state.value.queuedSends.single().threadId)
        assertEquals("chat", state.value.threads.getValue("chat").messages.single().threadId)
        assertEquals("chat", pending["request"])
    }

    @Test fun hashCollisionCannotRedirectReplyOrCancelAnotherChat() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        for (id in listOf("Aa", "BB")) {
            val incoming = WireThread(id = id, title = id, unread = true, canReply = true,
                messages = listOf(local.copy(id = "incoming-$id", threadId = id, fromMe = false)))
            WatchNotifications.syncThread(context, incoming, WatchState(),
                alertMessageId = incoming.messages.single().id, hideAlertPreview = false)
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(2, manager.activeNotifications.size)
        for (posted in manager.activeNotifications) {
            assertEquals(posted.tag, shadowOf(posted.notification.contentIntent).savedIntent
                .getStringExtra(Protocol.EXTRA_NOTIFICATION_THREAD))
            val reply = posted.notification.actions.first { it.remoteInputs?.isNotEmpty() == true }.actionIntent
            assertEquals(posted.tag, shadowOf(reply).savedIntent.getStringExtra(WatchNotificationReceiver.EXTRA_THREAD_ID))
        }
        WatchNotifications.cancel(context, "Aa")
        assertEquals("BB", manager.activeNotifications.single().tag)
    }

    @Test fun notificationContentIntentOpensItsChatAndOnlyMessageActionsAreExplicit() {
        val threadId = "chat-open-directly"
        val incoming = WireThread(id = threadId, title = "Alex", unread = true,
            messages = listOf(local.copy(id = "incoming-open", threadId = threadId, fromMe = false)))
        WatchNotifications.syncThread(context, incoming, WatchState(),
            alertMessageId = incoming.messages.single().id, hideAlertPreview = false)

        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        val openIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, openIntent.component?.className)
        assertEquals(WatchNavigation.ACTION_OPEN_CHAT, openIntent.action)
        assertEquals(threadId, openIntent.getStringExtra(WatchNavigation.EXTRA_THREAD_ID))
        assertEquals("openbubbles-wear://chat/$threadId", openIntent.data.toString())

        val actions = notification.actions
        assertEquals(2, actions.size)
        val extender = NotificationCompat.WearableExtender(notification)
        assertNull(extender.dismissalId)
        assertEquals(0, notification.flags and Notification.FLAG_LOCAL_ONLY)
        assertEquals(-1, extender.contentAction)
        assertTrue(extender.contentIntentAvailableOffline)
        assertEquals("Reply", actions[0].title.toString())
        assertTrue(actions[0].remoteInputs?.any { it.resultKey == WatchNotificationReceiver.KEY_REPLY } == true)
        assertEquals("Mark read", actions[1].title.toString())
        assertEquals(WatchNotificationReceiver.ACTION_MARK_READ,
            shadowOf(actions[1].actionIntent).savedIntent.action)
    }

    @Test fun testNotificationDoesNotCreateAChatOrAnyMessageActions() {
        val thread = Protocol.testNotificationThread(1234)
        val before = state.value
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
            thread = thread, alertMessageId = thread.messages.single().id))
        assertEquals(before, state.value)
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        assertNull(NotificationCompat.WearableExtender(notification).dismissalId)
        val openIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, openIntent.component?.className)
        assertNull(openIntent.action)
        assertNull(openIntent.getStringExtra(WatchNavigation.EXTRA_THREAD_ID))
        assertTrue(notification.actions == null || notification.actions.isEmpty())
    }

    @Test fun ineligibleAndNonTestPayloadsCannotCreateATestAlert() {
        val thread = Protocol.testNotificationThread(1234)
        val before = state.value
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(thread = thread))
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
            thread = thread.copy(id = "real-chat"), alertMessageId = thread.messages.single().id))
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
        assertEquals(before, state.value)
    }

    @Test fun laterTestAlertHasANewerDismissalCutoff() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val before = state.value
        fun post(timestamp: Long): Long {
            val thread = Protocol.testNotificationThread(timestamp)
            WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
                thread = thread, alertMessageId = thread.messages.single().id))
            return shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent
                .getLongExtra(Protocol.EXTRA_NOTIFICATION_TIME, 0L)
        }
        val first = post(1234)
        WatchNotifications.cancel(context, Protocol.TEST_NOTIFICATION_THREAD_ID)
        val second = post(1235)
        assertNotEquals(first, second)
        assertEquals(before, state.value)
    }

    @Test fun phoneDismissalClearsOnlyMatchingOlderAlertsAndBlocksLateReplay() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val before = state.value
        val thread = Protocol.testNotificationThread(1000)
        WatchNotifications.dismiss(context, com.openbubbles.wear.protocol.NotificationDismissal(
            threadId = thread.id, postedAt = 1000))
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
            thread = thread, alertMessageId = thread.messages.single().id))
        assertTrue(manager.activeNotifications.isEmpty())
        val newer = Protocol.testNotificationThread(2000)
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
            thread = newer, alertMessageId = newer.messages.single().id))
        WatchNotifications.dismiss(context, com.openbubbles.wear.protocol.NotificationDismissal(
            threadId = thread.id, postedAt = 1000))
        assertEquals(1, manager.activeNotifications.size)
        val other = newer.copy(id = "chat_iMessage;-;other@example.com", messages = listOf(
            newer.messages.single().copy(id = "other", threadId = "chat_iMessage;-;other@example.com")))
        WatchNotifications.syncThread(context, other, state.value, "other", false)
        WatchNotifications.dismiss(context, com.openbubbles.wear.protocol.NotificationDismissal(
            threadId = newer.id, postedAt = 2000))
        assertEquals(other.id, manager.activeNotifications.single().tag)
        assertEquals(before, state.value)
    }

    @Test fun notificationDeleteIntentCarriesAnExactConversationAndCutoff() {
        val thread = Protocol.testNotificationThread(1000)
        WatchRepository.onTestNotification(com.openbubbles.wear.protocol.UpdatePayload(
            thread = thread, alertMessageId = thread.messages.single().id))
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        val deleted = shadowOf(notification.deleteIntent).savedIntent
        assertEquals(WatchNotificationReceiver.ACTION_DISMISS, deleted.action)
        assertEquals(thread.id, deleted.getStringExtra(Protocol.EXTRA_NOTIFICATION_THREAD))
        assertEquals(1000L, deleted.getLongExtra(Protocol.EXTRA_NOTIFICATION_TIME, 0))
        val opened = shadowOf(notification.contentIntent).savedIntent
        assertEquals(thread.id, opened.getStringExtra(Protocol.EXTRA_NOTIFICATION_THREAD))
        assertEquals(1000L, opened.getLongExtra(Protocol.EXTRA_NOTIFICATION_TIME, 0))
    }

    @Test
    @Config(shadows = [PermissionRevokedNotificationManager::class])
    fun revokedNotificationPermissionDoesNotDiscardTheAlert() {
        val incoming = WireThread(id = "incoming", title = "Alex", unread = true,
            messages = listOf(local.copy(id = "incoming-message", threadId = "incoming", fromMe = false)))
        assertTrue(WatchNotifications.areSystemNotificationsAllowed(context))
        WatchNotifications.syncThread(context, incoming, WatchState(),
            alertMessageId = "incoming-message", hideAlertPreview = false)
        WatchNotifications.syncThread(context, incoming, WatchState(),
            alertMessageId = "incoming-message", hideAlertPreview = false)
        val ids = context.getSharedPreferences("openbubbles_wear", Context.MODE_PRIVATE)
            .getString("alerted_backend_message_ids", null)?.let { com.openbubbles.wear.protocol.Wire.decode<List<String>>(it) }.orEmpty()
        assertTrue(ids.contains("incoming-message"))
        assertEquals(1, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
    }

    @Test fun onlyExplicitLiveAlertMarkersCreateNotificationsAndBackendIdsDeduplicate() {
        val incoming = WireThread(id = "incoming", title = "Alex", unread = true,
            messages = listOf(message("backend-id", 1000, "Hello").copy(fromMe = false)))
        state.value = state.value.copy(alertsEnabled = true, notificationPermission = true)
        WatchRepository.onThread(incoming, connected = false)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())

        WatchRepository.onThread(incoming, connected = true, alertMessageId = "backend-id")
        assertEquals(1, manager.activeNotifications.size)
        WatchRepository.onThread(incoming.copy(messages = listOf(
            incoming.messages.single().copy(timestamp = 2000, text = "Updated"))),
            connected = true, alertMessageId = "backend-id")
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test fun reactionAlertShowsOnReadChatAndSurvivesAReadSyncWithoutReplaying() {
        val thread = WireThread(id = "chat_iMessage;-;alex@example.com", title = "Alex", unread = false,
            messages = listOf(message("original", 900, "Hello").copy(threadId = "chat_iMessage;-;alex@example.com", fromMe = true)))
        val event = message("reaction-event", 1000, "👍 to: Hello").copy(threadId = thread.id, sender = "Alex")
        val alert = com.openbubbles.wear.protocol.ReactionAlert(thread = thread, event = event)
        state.value = WatchState(loading = false, alertsEnabled = true, notificationPermission = true)
        WatchRepository.onReactionAlert(alert)
        val manager = context.getSystemService(NotificationManager::class.java)
        assertEquals(1, manager.activeNotifications.size)
        assertEquals("👍 to: Hello", manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        WatchRepository.onThread(thread)
        assertEquals(1, manager.activeNotifications.size)
        WatchRepository.onReactionAlert(alert)
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(listOf("original"), state.value.threads.getValue(thread.id).messages.map { it.id })
        WatchNotifications.dismiss(context, com.openbubbles.wear.protocol.NotificationDismissal(threadId = thread.id, postedAt = 1000))
        assertTrue(manager.activeNotifications.isEmpty())
        WatchRepository.onReactionAlert(alert)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun reactionAlertHonorsVisibilityAndHiddenPreviews() {
        val id = "chat_iMessage;-;alex@example.com"
        val thread = WireThread(id = id, title = "Alex")
        val event = message("private-reaction", 2000, "❤️ to: Secret").copy(threadId = id, sender = "Alex")
        state.value = WatchState(loading = false, visibleThreadId = id)
        WatchRepository.onReactionAlert(com.openbubbles.wear.protocol.ReactionAlert(thread = thread, event = event))
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())
        state.value = state.value.copy(visibleThreadId = null)
        WatchRepository.onReactionAlert(com.openbubbles.wear.protocol.ReactionAlert(thread = thread,
            event = event.copy(id = "private-reaction-2"), hidePreview = true))
        assertEquals("New message", manager.activeNotifications.single().notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test fun hiddenAlertPreviewDoesNotPutMessageTextInNotification() {
        val incoming = WireThread(id = "private", title = "Alex", unread = true,
            messages = listOf(message("private-id", 1000, "Secret text").copy(fromMe = false)))
        WatchNotifications.syncThread(context, incoming, WatchState(),
            alertMessageId = "private-id", hideAlertPreview = true)
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        assertEquals("New message", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val messages = notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        assertTrue(messages.orEmpty().isNotEmpty())
        assertTrue(messages.orEmpty().all {
            (it as? Bundle)?.getCharSequence("text").toString() == "New message"
        })
    }

    @Test
    @Config(shadows = [RecordingPhoneLink::class])
    fun openingNotificationBeforeBridgeConfirmationClearsPhoneWhenLiveSyncArrives() {
        RecordingPhoneLink.requests.clear()
        val thread = WireThread(id = "chat", title = "Alex", unread = true, canMarkRead = true)
        state.value = WatchState(loading = false, threads = mapOf(thread.id to thread))
        WatchRepository.setVisibleThread(thread.id)
        assertFalse(state.value.threads.getValue(thread.id).unread)
        assertTrue(RecordingPhoneLink.requests.isEmpty())

        val sync = SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "3.0.0",
            directBridge = true, conversations = listOf(thread.toSummary()))
        WatchRepository.onSync(sync, fromCache = true)
        assertTrue(RecordingPhoneLink.requests.isEmpty())
        WatchRepository.onSync(sync)
        assertEquals(listOf(thread.id), RecordingPhoneLink.readThreads())
        WatchRepository.onSync(sync.copy(generatedAt = 3000,
            conversations = listOf(thread.copy(unread = false).toSummary())))
        assertEquals(listOf(thread.id), RecordingPhoneLink.readThreads())
    }

    @Test
    @Config(shadows = [RecordingPhoneLink::class])
    fun reconnectingWhileChatIsVisibleRetriesPhoneReadAfterLocalRead() {
        RecordingPhoneLink.requests.clear()
        val thread = WireThread(id = "chat", title = "Alex", unread = true, canMarkRead = true)
        state.value = WatchState(loading = false, threads = mapOf(thread.id to thread))
        WatchRepository.setVisibleThread(thread.id)
        WatchRepository.onPong(PongPayload(directBridge = true))
        assertEquals(listOf(thread.id), RecordingPhoneLink.readThreads())
        WatchRepository.onPong(PongPayload(directBridge = true))
        assertEquals(listOf(thread.id), RecordingPhoneLink.readThreads())
    }

    @Test
    @Config(shadows = [RecordingPhoneLink::class])
    fun liveUnreadSyncClearsOnlyTheVisibleChatAndPausedBridgeDoesNotRead() {
        RecordingPhoneLink.requests.clear()
        val visible = WireThread(id = "chat", title = "Alex", updatedAt = 1000, canMarkRead = true)
        val other = WireThread(id = "other", title = "Sam", updatedAt = 1000, unread = true, canMarkRead = true)
        state.value = WatchState(loading = false, connected = true, directBridge = true,
            visibleThreadId = visible.id, threads = mapOf(visible.id to visible, other.id to other))
        val sync = SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "3.0.0",
            directBridge = true, conversations = listOf(visible.copy(unread = true).toSummary(), other.toSummary()))
        WatchRepository.onSync(sync)
        assertEquals(listOf(visible.id), RecordingPhoneLink.readThreads())
        RecordingPhoneLink.requests.clear()
        WatchRepository.onSync(sync.copy(relayEnabled = false))
        assertTrue(RecordingPhoneLink.requests.isEmpty())
        WatchRepository.onSync(sync)
        assertEquals(listOf(visible.id), RecordingPhoneLink.readThreads())
        assertTrue(state.value.threads.getValue(other.id).unread)
    }

    @Implements(value = PhoneLink::class, isInAndroidSdk = false)
    class RecordingPhoneLink {
        @Implementation
        fun send(context: Context, path: String, bytes: ByteArray, onResult: ((Boolean) -> Unit)?) {
            requests.add(path to bytes)
            onResult?.invoke(true)
        }

        companion object {
            val requests = mutableListOf<Pair<String, ByteArray>>()
            fun readThreads(): List<String> = requests.filter { it.first == Protocol.PATH_MARK_READ }
                .map { Wire.decodeBytes<MarkReadRequest>(it.second)!!.threadId }
        }
    }

    @Implements(NotificationManager::class)
    class PermissionRevokedNotificationManager : ShadowNotificationManager() {
        private var rejected = false
        @Implementation
        override fun notify(tag: String?, id: Int, notification: Notification?) {
            if (!rejected) {
                rejected = true
                throw SecurityException("Notification permission revoked after the availability check")
            }
            super.notify(tag, id, notification)
        }
    }

    @Test fun summaryOnlyConversationCanBeMarkedRead() {
        val summary = WireThread(id = "summary", title = "Alex", unread = true).toSummary()
        state.value = state.value.copy(threads = emptyMap(), conversations = listOf(summary))
        WatchRepository.markReadLocally("summary")
        assertFalse(state.value.conversations.single().unread)
    }

    @Test fun genericAndRawTitlesDoNotReplaceMeaningfulNames() {
        val alex = WireThread(id = "chat", title = "Alex", address = "+15551234567")
        state.value = state.value.copy(threads = mapOf("chat" to alex), conversations = listOf(alex.toSummary()))

        WatchRepository.onThread(alex.copy(title = "Conversation"), connected = false)
        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = true,
            conversations = listOf(alex.toSummary().copy(title = "a".repeat(72)))))

        assertEquals("Alex", state.value.threads.getValue("chat").title)
        assertEquals("Alex", state.value.conversations.single { it.id == "chat" }.title)
    }

    @Test fun meaningfulIncomingTitleUpdatesExistingName() {
        val alex = WireThread(id = "chat", title = "Alex", address = "+15551234567")
        state.value = state.value.copy(threads = mapOf("chat" to alex), conversations = listOf(alex.toSummary()))

        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = true,
            conversations = listOf(alex.toSummary().copy(title = "Alex Work"))))

        assertEquals("Alex Work", state.value.threads.getValue("chat").title)
        assertEquals("Alex Work", state.value.conversations.single { it.id == "chat" }.title)
    }

    @Test fun aliasMigrationKeepsTheExistingNameWhenCanonicalTitleIsRawId() {
        val old = WireThread(id = "old-id", title = "Alex", address = "alex@example.com")
        state.value = state.value.copy(threads = mapOf(old.id to old), conversations = listOf(old.toSummary()))

        WatchRepository.onThread(WireThread(id = "canonical-id", title = "canonical-id",
            address = old.address), connected = false)

        assertEquals("Alex", state.value.threads.getValue("canonical-id").title)
        assertEquals("Alex", state.value.conversations.single { it.id == "canonical-id" }.title)
    }

    @Test fun visibleConversationDoesNotKeepAnUnreadBadge() {
        WatchRepository.setVisibleThread("chat")
        val incoming = local.copy(id = "incoming", fromMe = false, timestamp = System.currentTimeMillis() + 1000)
        WatchRepository.onThread(WireThread(id = "chat", title = "Alex", unread = true, messages = listOf(incoming)), connected = false)
        assertFalse(state.value.threads.getValue("chat").unread)
        assertFalse(state.value.conversations.single().unread)
    }

    @Test fun leavingConversationAllowsUnreadUpdatesAgain() {
        WatchRepository.setVisibleThread("chat")
        WatchRepository.setVisibleThread(null)
        val incoming = local.copy(id = "incoming", fromMe = false, timestamp = System.currentTimeMillis() + 1000)
        WatchRepository.onThread(WireThread(id = "chat", title = "Alex", unread = true, messages = listOf(incoming)), connected = false)
        assertTrue(state.value.threads.getValue("chat").unread)
    }

    private fun contact(id: String) = WatchContact(id, "Alex $id", listOf(ContactAddress("alex$id@example.com")))

    @Test fun contactPagesAppendWithoutDuplicatesAndRejectStaleSearches() {
        state.value = state.value.copy(contacts = listOf(contact("1")), contactsQuery = "Alex",
            contactsRequestId = "page2", contactsRequestOffset = 40)
        WatchRepository.onContactsPage(ContactsPage(requestId = "old-search", query = "Old", contactsAccess = true))
        assertEquals("page2", state.value.contactsRequestId)
        WatchRepository.onContactsPage(ContactsPage(requestId = "page2", query = "Alex", offset = 40,
            contacts = listOf(contact("1"), contact("2")), nextOffset = 42, contactsAccess = true))
        assertEquals(listOf("1", "2"), state.value.contacts.map { it.id })
        assertEquals(42, state.value.contactsNextOffset)
        assertFalse(state.value.contactsLoading)
    }

    @Test fun deniedContactPageClearsCachedAddresses() {
        state.value = state.value.copy(contacts = listOf(contact("1")), contactsRequestId = "r")
        WatchRepository.onContactsPage(ContactsPage(requestId = "r", contactsAccess = false, error = "Allow Contacts"))
        assertTrue(state.value.contacts.isEmpty())
        assertNull(state.value.contactsNextOffset)
        assertEquals("Allow Contacts", state.value.contactsError)
    }

    @Test fun contactPermissionRevocationOnMetadataClearsCache() {
        state.value = state.value.copy(contacts = listOf(contact("1")), contactsNextOffset = 40, contactsRequestId = "r")
        WatchRepository.onPong(PongPayload(relayEnabled = false, contactsAccess = false))
        assertTrue(state.value.contacts.isEmpty())
        assertNull(state.value.contactsRequestId)
    }

    @Test fun oldPhoneMetadataDoesNotEraseCachedContacts() {
        state.value = state.value.copy(contacts = listOf(contact("1")), contactsAccess = true)
        WatchRepository.onPong(PongPayload(relayEnabled = false))
        assertEquals(1, state.value.contacts.size)
        assertEquals(true, state.value.contactsAccess)
    }

    @Test fun pickerIncludesGroupsAndDirectChatsWithoutAddresses() {
        val group = WireThread(id = "group-id", title = "Family", isGroup = true).toSummary()
        val direct = WireThread(id = "person-id", title = "Alex").toSummary()
        val watch = WatchState(conversations = listOf(group, direct))
        assertEquals(listOf(group), watch.groups)
        assertEquals(listOf(direct), watch.directChats)
    }

    @Test fun choosingContactOpensExistingChatAndNeverSendsOnSelection() {
        val thread = WireThread(id = "real-chat", title = "Alex", address = "alex@example.com")
        state.value = state.value.copy(threads = mapOf(thread.id to thread), conversations = listOf(thread.toSummary()), queuedSends = emptyList())
        assertEquals("real-chat", WatchRepository.findChatByAddress("alex@example.com"))
        assertTrue(state.value.queuedSends.isEmpty())
        assertNull(state.value.error)
    }

    @Test fun choosingContactPrefersLatestPhoneIdOverStaleCachedThread() {
        val address = "+15551234567"
        val stale = WireThread(id = "iMessage;-;+15551234567", title = "Alex", address = address)
        val current = WireThread(id = "chat_addr:+15551234567", title = "Alex", address = address).toSummary()
        state.value = state.value.copy(
            threads = mapOf(stale.id to stale),
            conversations = listOf(current)
        )
        assertEquals(current.id, WatchRepository.findChatByAddress(address))
    }

    @Test fun sameNumberPrefersIMessageForLookupButKeepsBothHistories() {
        val address = "+15551234567"
        val imessage = WireThread(id = "notification-imessage", title = "Alex", address = address,
            transport = "iMessage", updatedAt = 1000)
        val rcs = WireThread(id = "chat_gmessages-chat-1", title = "Alex", address = address,
            transport = "RCS", updatedAt = 2000)
        state.value = WatchState(loading = false, threads = mapOf(imessage.id to imessage),
            conversations = listOf(imessage.toSummary()), directBridge = true)

        WatchRepository.onThread(rcs, connected = false)

        assertEquals(setOf(imessage.id, rcs.id), state.value.threads.keys)
        assertEquals(setOf(imessage.id, rcs.id), state.value.conversations.map { it.id }.toSet())
        assertEquals(listOf(imessage.id), WatchRepository.chatsByAddress(address).map { it.id })
        assertEquals(imessage.id, WatchRepository.findChatByAddress(address))
    }

    @Test fun choosingAContactWithOneExistingChatOpensItsExactTransportChat() {
        val thread = WireThread(id = "chat_gmessages-chat-1", title = "Alex", address = "+15551234567",
            transport = "RCS")
        state.value = WatchState(loading = false, threads = mapOf(thread.id to thread),
            conversations = listOf(thread.toSummary()))
        assertEquals(thread.id, WatchRepository.findChatByAddress(thread.address!!))
    }

    @Test fun chatDiscoveryDoesNotReplaceAnotherTransportForTheSameAddress() {
        val imessage = WireThread(id = "chat_contact:legacy", title = "Alex", address = "+15551234567",
            transport = "iMessage").toSummary()
        val rcs = WireThread(id = "chat_gmessages-chat-1", title = "Alex", address = "+15551234567",
            transport = "RCS").toSummary()
        state.value = WatchState(loading = false, conversations = listOf(imessage), discoveryRequestId = "request")

        WatchRepository.onGroups(GroupsResult(requestId = "request", chats = listOf(rcs)))

        assertEquals(setOf(imessage.id, rcs.id), state.value.conversations.map { it.id }.toSet())
    }

    @Test fun discoveryAcceptsOpenBubbles2ChatIds() {
        val group = WireThread(id = "chat_iMessage;+;chat123", title = "Family", isGroup = true).toSummary()
        val direct = WireThread(id = "chat_contact:42", title = "Alex").toSummary()
        state.value = state.value.copy(conversations = emptyList(), discoveryRequestId = "r")
        WatchRepository.onGroups(GroupsResult(requestId = "r", groups = listOf(group), chats = listOf(direct)))
        assertEquals(setOf(group.id, direct.id), state.value.conversations.map { it.id }.toSet())
        assertEquals(listOf(group.id), state.value.groups.map { it.id })
        assertEquals(listOf(direct.id), state.value.directChats.map { it.id })
    }

    @Test fun unknownContactDoesNotCreateAChat() {
        state.value = state.value.copy(threads = emptyMap(), conversations = emptyList())
        assertNull(WatchRepository.findChatByAddress("nobody@example.com"))
        assertTrue(state.value.threads.isEmpty())
        assertTrue(state.value.conversations.isEmpty())
        assertTrue(state.value.error!!.contains("OpenBubbles"))
    }

    @Test fun mismatchedContactQueryOrOffsetCannotReplaceCurrentPage() {
        state.value = state.value.copy(contacts = listOf(contact("1")), contactsQuery = "Alex",
            contactsRequestId = "r", contactsRequestOffset = 40)
        WatchRepository.onContactsPage(ContactsPage(requestId = "r", query = "Other", offset = 40, contactsAccess = true))
        WatchRepository.onContactsPage(ContactsPage(requestId = "r", query = "Alex", offset = 0, contactsAccess = true))
        assertEquals(listOf("1"), state.value.contacts.map { it.id })
        assertEquals("r", state.value.contactsRequestId)
    }

    @Test fun contactCacheIsSeparateFromMessageJournalAndClearedOnRevocation() {
        state.value = state.value.copy(contactsRequestId = "r")
        WatchRepository.onContactsPage(ContactsPage(requestId = "r", contacts = listOf(contact("1")), contactsAccess = true))
        val cache = context.getSharedPreferences("openbubbles_wear_contacts", Context.MODE_PRIVATE)
        assertTrue(cache.getString("contacts", "")!!.contains("alex1@example.com"))
        assertFalse(context.getSharedPreferences("openbubbles_wear", Context.MODE_PRIVATE).contains("contacts"))
        WatchRepository.onPong(PongPayload(relayEnabled = false, contactsAccess = false))
        assertEquals("[]", cache.getString("contacts", ""))
    }

    @Test fun groupResultsAreCorrelatedAndDoNotRemoveNotificationGroups() {
        val old = WireThread(id = "notification-group", title = "Old", isGroup = true).toSummary()
        val found = WireThread(id = "iMessage;+;chat123", title = "Family", isGroup = true).toSummary()
        state.value = state.value.copy(conversations = listOf(old), discoveryRequestId = "new")
        WatchRepository.onGroups(GroupsResult(requestId = "stale", groups = listOf(found)))
        assertEquals("new", state.value.discoveryRequestId)
        assertEquals(listOf(old), state.value.conversations)
        WatchRepository.onGroups(GroupsResult(requestId = "new", groups = listOf(found), note = "Partial list"))
        assertEquals(setOf(old.id, found.id), state.value.groups.map { it.id }.toSet())
        assertNull(state.value.discoveryRequestId)
        assertEquals("Partial list", state.value.discoveryNotice)
    }

    @Test fun discoveryImportsDirectChatsAndMergesByAddress() {
        val old = WireThread(id = "new:+15551234567", title = "Alex", address = "+15551234567",
            unread = true, canSend = true,
            messages = listOf(WireMessage(id = "old", threadId = "new:+15551234567",
                text = "Hi", timestamp = 900L))).toSummary()
        val found = WireThread(id = "iMessage;-;+15551234567", title = "Alex", address = "+15551234567").toSummary()
        state.value = state.value.copy(conversations = listOf(old), discoveryRequestId = "r")
        WatchRepository.onGroups(GroupsResult(requestId = "r", chats = listOf(found)))
        val merged = state.value.conversations.single()
        assertEquals(found.id, merged.id)
        assertEquals("Alex", merged.title)
        assertTrue(merged.unread)
        assertEquals("Hi", merged.lastPreview)
        assertEquals(900L, merged.lastTimestamp)
        assertFalse(merged.canSend)
        assertTrue(state.value.directChats.any { it.id == found.id })
        assertFalse(state.value.groups.any { it.id == found.id })
    }

    @Test fun discoveryPagesMergeWithoutLosingEarlierSummaries() {
        val first = WireThread(id = "first", title = "First").toSummary()
        val second = WireThread(id = "second", title = "Second").toSummary()
        state.value = state.value.copy(directBridge = true, discoveryRequestId = "pages")
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 0, nextOffset = 40, chats = listOf(first)))
        assertTrue(state.value.conversations.any { it.id == first.id })

        WatchRepository::class.java.getDeclaredField("discoveryOffset").apply { isAccessible = true }.setInt(null, 40)
        state.value = state.value.copy(discoveryRequestId = "pages")
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 40, chats = listOf(second)))
        assertEquals(setOf(first.id, second.id), state.value.conversations.map { it.id }.toSet())
        assertNull(state.value.discoveryRequestId)
    }

    @Test fun boundedPhoneSyncPreservesPreviouslyDiscoveredDirectoryEntries() {
        val all = List(95) { index -> WireThread(id = "directory-$index", title = "Chat $index",
            updatedAt = 10_000L - index).toSummary() }
        pending.clear()
        state.value = state.value.copy(directBridge = true, discoveryRequestId = "pages",
            threads = emptyMap(), queuedSends = emptyList(), sendingThreads = emptySet())
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 0, nextOffset = 40, chats = all.take(40)))
        WatchRepository::class.java.getDeclaredField("discoveryOffset").apply { isAccessible = true }.setInt(null, 40)
        state.value = state.value.copy(discoveryRequestId = "pages")
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 40, nextOffset = 80, chats = all.drop(40).take(40)))
        WatchRepository::class.java.getDeclaredField("discoveryOffset").apply { isAccessible = true }.setInt(null, 80)
        state.value = state.value.copy(discoveryRequestId = "pages")
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 80, chats = all.takeLast(15)))
        assertEquals(95, state.value.conversations.size)

        WatchRepository.onSync(SyncPayload(generatedAt = 2_000L, phoneName = "Phone", bridgeVersion = "2.1.2",
            conversations = all.take(60)), fromCache = true)
        assertEquals(95, state.value.conversations.size)
        assertTrue(state.value.conversations.map { it.id }.containsAll(all.map { it.id }))
    }

    @Test fun staleDiscoveryPageCannotReplaceCurrentPage() {
        val current = WireThread(id = "current", title = "Current").toSummary()
        val stale = WireThread(id = "stale", title = "Stale").toSummary()
        state.value = state.value.copy(conversations = listOf(current), discoveryRequestId = "pages")
        WatchRepository::class.java.getDeclaredField("discoveryOffset").apply { isAccessible = true }.setInt(null, 40)
        WatchRepository.onGroups(GroupsResult(requestId = "pages", offset = 0, chats = listOf(stale)))
        assertEquals(listOf(current), state.value.conversations)
        assertEquals("pages", state.value.discoveryRequestId)
    }

    @Test fun groupDiscoveryErrorKeepsSavedChats() {
        val old = state.value.conversations
        state.value = state.value.copy(discoveryRequestId = "r")
        WatchRepository.onGroups(GroupsResult(requestId = "r", error = "Start Shizuku"))
        assertEquals(old, state.value.conversations)
        assertEquals("Start Shizuku", state.value.discoveryNotice)
        assertNull(state.value.discoveryRequestId)
    }

    @Test fun discoveryUsesPhoneReplyAvailabilityInsteadOfStaleCachedFlags() {
        val old = WireThread(id = "chat_contact:42", title = "Alex", canReply = false).toSummary()
        val ready = old.copy(canReply = true, canSend = true)
        state.value = state.value.copy(conversations = listOf(old), discoveryRequestId = "ready")
        WatchRepository.onGroups(GroupsResult(requestId = "ready", chats = listOf(ready)))
        assertTrue(state.value.conversations.single().canReply)
        state.value = state.value.copy(discoveryRequestId = "expired")
        WatchRepository.onGroups(GroupsResult(requestId = "expired", chats = listOf(old)))
        assertFalse(state.value.conversations.single().canReply)
        assertFalse(state.value.conversations.single().canSend)
    }

    @Test fun failedSendIsMarkedFailedAndLeavesTheOutbox() {
        WatchRepository.onActionResult(ActionResult(
            requestId = "request",
            action = Protocol.ACTION_SEND,
            ok = false,
            threadId = "chat",
            error = "The Wear patch is not ready.",
            retryable = true
        ))
        assertEquals("failed", status())
        assertTrue(state.value.queuedSends.isEmpty())
        assertEquals("The Wear patch is not ready.", state.value.error)
        assertTrue(state.value.sendingThreads.isEmpty())
    }

    @Test fun chatWithoutBackendSendCapabilityIsRejectedOnTheWatch() {
        state.value = state.value.copy(
            connected = true,
            relayEnabled = true,
            phoneLocked = true,
            threads = mapOf("chat" to WireThread(
                id = "chat",
                title = "Alex",
                address = "+15551234567",
                canSend = false
            )),
            conversations = emptyList(),
            queuedSends = emptyList(),
            sendingThreads = emptySet()
        )
        assertFalse(WatchRepository.sendReply("chat", "Send now"))
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(state.value.error!!.contains("Wear patch"))
    }

    @Test fun lockedReplyQueuesForThePatchedOpenBubblesBackend() {
        pending.clear()
        state.value = state.value.copy(
            connected = true,
            relayEnabled = true,
            phoneLocked = true,
            threads = mapOf("chat" to WireThread(
                id = "chat",
                title = "Alex",
                address = "+15551234567",
                canReply = true,
                canSend = true
            )),
            conversations = emptyList(),
            queuedSends = emptyList(),
            sendingThreads = emptySet()
        )
        assertTrue(WatchRepository.sendReply("chat", "Live reply"))
        val queued = state.value.queuedSends.single()
        assertEquals(0L, queued.nextAttemptAt)
    }

    @Test fun savedBackendCapabilityAllowsAnOfflineQueuedReply() {
        pending.clear()
        state.value = state.value.copy(
            connected = true,
            relayEnabled = true,
            phoneLocked = true,
            threads = mapOf("chat" to WireThread(
                id = "chat",
                title = "Alex",
                canReply = true
            )),
            conversations = emptyList(),
            queuedSends = emptyList(),
            sendingThreads = emptySet()
        )
        assertTrue(WatchRepository.sendReply("chat", "Saved reply"))
        assertEquals(1, state.value.queuedCount)
        assertNull(state.value.info)
        assertEquals("queued", state.value.threads.getValue("chat").messages.single().status)
    }

    @Test fun quotedReplyIsKeptOnLocalMessageAndRestoredOutboxEntry() {
        val root = MessageReference("root", "Original", "Alex", partIndex = 2)
        val target = message("reply", text = "A reply").copy(canReply = true, replyTo = root)
        state.value = state.value.copy(relayEnabled = true,
            threads = mapOf("chat" to WireThread("chat", "Alex", canReply = true, messages = listOf(target))),
            queuedSends = emptyList(), sendingThreads = emptySet())

        assertTrue(WatchRepository.sendReply("chat", "Quoted", target.id))
        val localMessage = state.value.threads.getValue("chat").messages.last()
        val queued = state.value.queuedSends.single()
        assertEquals(root.copy(partIndex = 0), localMessage.replyTo)
        assertEquals(localMessage.replyTo, queued.replyTo)
        val reload = WatchRepository::class.java.getDeclaredMethod("loadQueue", android.content.SharedPreferences::class.java)
            .apply { isAccessible = true }
        assertEquals(queued, (reload.invoke(WatchRepository, context.getSharedPreferences("openbubbles_wear", Context.MODE_PRIVATE)) as List<*>).single())
    }

    @Test fun missingReplyTargetIsRejectedWithoutSendingPlainText() {
        state.value = state.value.copy(relayEnabled = true, threads = mapOf("chat" to WireThread("chat", "Alex", canReply = true)),
            queuedSends = emptyList(), sendingThreads = emptySet())
        assertFalse(WatchRepository.sendReply("chat", "Must stay quoted", "gone"))
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(state.value.threads.getValue("chat").messages.isEmpty())
    }

    @Test fun plainSendDoesNotReconcileToAQuotedMessageWithTheSameText() {
        val root = MessageReference("root", "Original")
        val plain = local.copy(status = "sending", replyTo = null)
        state.value = state.value.copy(threads = mapOf("chat" to WireThread("chat", "Alex", messages = listOf(plain))))
        val quotedRemote = message("backend", text = plain.text).copy(fromMe = true, replyTo = root)
        WatchRepository.onThread(WireThread("chat", "Alex", messages = listOf(quotedRemote)), connected = false)
        assertEquals(setOf(plain.id, quotedRemote.id), state.value.threads.getValue("chat").messages.map { it.id }.toSet())
    }

    @Test fun reactionResultOnlyUpdatesItsExactTargetAndFailureClearsPendingState() {
        val original = message("target").copy(canReact = true)
        val other = message("other").copy(reactions = listOf(MessageReaction("like")))
        state.value = state.value.copy(threads = mapOf("chat" to WireThread("chat", "Alex", messages = listOf(original, other))),
            requestingThreads = setOf("chat"), reactingMessages = setOf(original.id))
        val request = ReactionRequest(requestId = "react", threadId = "chat", messageId = original.id, reaction = "love")
        pendingReactions[request.requestId] = request
        WatchRepository.onActionResult(ActionResult(requestId = request.requestId, action = Protocol.ACTION_REACTION,
            ok = true, threadId = "chat", message = original.copy(reactions = listOf(MessageReaction("love", 1, true)))))
        assertEquals(listOf(MessageReaction("love", 1, true)), state.value.threads.getValue("chat").messages.first().reactions)
        assertEquals(other, state.value.threads.getValue("chat").messages.last())
        assertTrue(state.value.reactingMessages.isEmpty())

        pendingReactions["wrong-target"] = request.copy(requestId = "wrong-target")
        state.value = state.value.copy(reactingMessages = setOf(original.id))
        WatchRepository.onActionResult(ActionResult(requestId = "wrong-target", action = Protocol.ACTION_REACTION,
            ok = true, threadId = "chat", message = other.copy(reactions = listOf(MessageReaction("laugh")))))
        assertEquals(other, state.value.threads.getValue("chat").messages.last())
        assertTrue(state.value.reactingMessages.isEmpty())

        pendingReactions["failed"] = request.copy(requestId = "failed")
        state.value = state.value.copy(reactingMessages = setOf(original.id))
        WatchRepository.failReaction("failed", "not sent")
        assertTrue(state.value.reactingMessages.isEmpty())
        assertEquals(original.copy(reactions = listOf(MessageReaction("love", 1, true))), state.value.threads.getValue("chat").messages.first())
    }

    @Test fun unavailableReactionCannotEnterPendingState() {
        val unavailable = message("target")
        state.value = state.value.copy(threads = mapOf("chat" to WireThread("chat", "Alex", messages = listOf(unavailable))),
            connected = true, directBridge = true, relayEnabled = true)
        assertFalse(WatchRepository.react("chat", unavailable.id, "love"))
        assertTrue(pendingReactions.isEmpty())
        assertTrue(state.value.reactingMessages.isEmpty())
    }

    @Test fun unlockOnlyUpdatesPhoneState() {
        state.value = state.value.copy(
            phoneLocked = true,
            info = "Existing notice",
            queuedSends = listOf(QueuedSend(
                requestId = "request",
                threadId = "chat",
                text = "Hello",
                attempts = 2,
                nextAttemptAt = System.currentTimeMillis() + 60_000L
            ))
        )
        val retryAt = state.value.queuedSends.single().nextAttemptAt
        WatchRepository.onPong(PongPayload(relayEnabled = false, phoneLocked = false))
        assertFalse(state.value.phoneLocked)
        assertEquals(retryAt, state.value.queuedSends.single().nextAttemptAt)
        assertEquals("Existing notice", state.value.info)
    }

    @Test fun syncAndPongLockChangesDoNotCreateNotices() {
        state.value = WatchState(loading = false, info = "Existing notice")
        for (locked in listOf(true, false, true)) {
            WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone",
                bridgeVersion = "3.0.0", phoneLocked = locked), fromCache = true)
            assertEquals(locked, state.value.phoneLocked)
            assertEquals("Existing notice", state.value.info)
            WatchRepository.onPong(PongPayload(relayEnabled = false, phoneLocked = !locked))
            assertEquals(!locked, state.value.phoneLocked)
            assertEquals("Existing notice", state.value.info)
        }
    }

    @Test fun repeatedSameRecipientSyncDoesNotRedirectAnOpenNativeChatOrMoveItsOutbox() {
        val firstId = "chat_11111111-1111-1111-1111-111111111111"
        val secondId = "chat_22222222-2222-2222-2222-222222222222"
        val first = WireThread(id = firstId, title = "Alex", address = "alex@example.com",
            messages = listOf(local.copy(id = "first-message", threadId = firstId)))
        val second = first.copy(id = secondId,
            messages = listOf(local.copy(id = "second-message", threadId = secondId)))
        state.value = WatchState(loading = false, threads = mapOf(firstId to first, secondId to second),
            conversations = listOf(first.toSummary(), second.toSummary()), visibleThreadId = firstId,
            queuedSends = listOf(QueuedSend("request", firstId, "Hello")))
        pending["request"] = firstId
        repeat(3) { iteration ->
            val summaries = listOf(first.toSummary(), second.toSummary())
            WatchRepository.onSync(SyncPayload(generatedAt = 2000L + iteration, phoneName = "Phone",
                bridgeVersion = "3.0.0", relayEnabled = false,
                conversations = if (iteration % 2 == 0) summaries else summaries.reversed()), fromCache = true)
            assertEquals(firstId, state.value.visibleThreadId)
            assertNull(WatchNavigation.openThread.value)
            assertEquals(firstId, pending["request"])
            assertEquals(firstId, state.value.queuedSends.single().threadId)
            assertEquals(listOf("first-message"), state.value.threads.getValue(firstId).messages.map { it.id })
            assertEquals(listOf("second-message"), state.value.threads.getValue(secondId).messages.map { it.id })
        }
        WatchRepository.onThread(second.copy(updatedAt = 5000), connected = false)
        assertEquals(firstId, state.value.visibleThreadId)
        assertNull(WatchNavigation.openThread.value)
        assertEquals(firstId, pending["request"])
    }

    @Test fun readConfirmationClearsUnreadWithoutShowingANotice() {
        val thread = WireThread(id = "chat", title = "Alex", unread = true)
        for (visibleThreadId in listOf("chat", null)) {
            state.value = WatchState(loading = false, visibleThreadId = visibleThreadId,
                threads = mapOf(thread.id to thread), conversations = listOf(thread.toSummary()))
            WatchRepository.onActionResult(ActionResult(requestId = "read", action = Protocol.ACTION_MARK_READ,
                ok = true, threadId = thread.id))
            assertFalse(state.value.threads.getValue(thread.id).unread)
            assertFalse(state.value.conversations.single().unread)
            assertNull(state.value.info)
        }
    }

    @Test fun directBridgeCreatesAConversationForANewAddress() {
        state.value = state.value.copy(directBridge = true)
        val id = WatchRepository.findChatByAddress("+1 (555) 123-4567")
        assertEquals("new:+15551234567", id)
        assertTrue(state.value.canReplyTo(id!!))
        assertFalse(state.value.threads.getValue(id).canReply)
        assertTrue(state.value.conversations.any { it.id == id })
        WatchRepository.requestThread(id)
        assertFalse(state.value.requestingThreads.contains(id))
    }

    @Test fun directBridgeSendsWhenBackendMarksChatSendable() {
        state.value = state.value.copy(
            directBridge = true,
            relayEnabled = true,
            sendingThreads = emptySet(),
            queuedSends = emptyList(),
            threads = mapOf("chat" to WireThread(
                id = "chat",
                title = "Alex",
                address = "+15551234567",
                canSend = true
            )),
            conversations = emptyList()
        )
        pending.clear()
        assertTrue(WatchRepository.sendReply("chat", "New message"))
        assertEquals(1, state.value.queuedCount)
    }

    @Test fun backendConfirmationReplacesTheExactLocalBubbleAndMigratesTheOpenChat() {
        val oldId = "new:+15551234567"
        val canonical = "chat_iMessage;-;+15551234567"
        val thread = WireThread(id = oldId, title = "Alex", address = "+15551234567",
            messages = listOf(local.copy(threadId = oldId, status = "queued")))
        state.value = state.value.copy(threads = mapOf(oldId to thread),
            visibleThreadId = oldId, requestingThreads = setOf(oldId),
            sendingThreads = setOf(oldId), queuedSends = listOf(QueuedSend("request", oldId, "Hello")))
        pending["request"] = oldId
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND,
            ok = true, threadId = canonical,
            message = local.copy(id = "backend-id", threadId = canonical, timestamp = 9_000_000)))
        assertFalse(state.value.threads.containsKey(oldId))
        assertEquals(listOf("backend-id"), state.value.threads.getValue(canonical).messages.map { it.id })
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(state.value.requestingThreads.isEmpty())
        assertTrue(state.value.queuedSends.isEmpty())
        assertEquals(canonical, state.value.visibleThreadId)
        assertEquals(canonical, WatchNavigation.openThread.value)
        assertTrue(pending.isEmpty())
    }

    @Test fun directDiscoveryReplacesStalePreviewAndUnreadState() {
        val old = WireThread(id = "chat", title = "Alex", unread = true,
            messages = listOf(local)).toSummary()
        val found = old.copy(unread = false, lastTimestamp = 2000, lastPreview = "New preview")
        state.value = state.value.copy(directBridge = true, conversations = listOf(old), discoveryRequestId = "r")
        WatchRepository.onGroups(GroupsResult(requestId = "r", chats = listOf(found)))
        assertEquals(found, state.value.conversations.single())
    }

    @Test fun canonicalThreadAdoptsASummaryOnlyAliasAndAllPendingState() {
        val old = WireThread(id = "chat_addr:+15551234567", title = "Alex", address = "+15551234567").toSummary()
        state.value = state.value.copy(threads = emptyMap(), conversations = listOf(old),
            visibleThreadId = old.id, requestingThreads = setOf(old.id), sendingThreads = setOf(old.id),
            queuedSends = listOf(QueuedSend("request", old.id, "Hello")))
        pending["request"] = old.id
        threadRequests[old.id] = "load"
        WatchRepository.onThread(WireThread(id = "canonical", title = "Alex", address = old.address), connected = false)
        assertEquals(listOf("canonical"), state.value.conversations.map { it.id })
        assertEquals("canonical", state.value.visibleThreadId)
        assertEquals("canonical", WatchNavigation.openThread.value)
        assertEquals("canonical", state.value.queuedSends.single().threadId)
        assertEquals(setOf("canonical"), state.value.sendingThreads)
        assertEquals("canonical", pending["request"])
        assertTrue(state.value.requestingThreads.isEmpty())
        assertTrue(threadRequests.isEmpty())
    }

    @Test fun syncMigratesSummaryOnlyAliasesBeforeReplacingTheDirectory() {
        val old = WireThread(id = "old", title = "Alex", address = "alex@example.com").toSummary()
        state.value = state.value.copy(threads = emptyMap(), conversations = listOf(old),
            visibleThreadId = old.id, queuedSends = listOf(QueuedSend("request", old.id, "Hello")))
        pending["request"] = old.id
        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = false, conversations = listOf(old.copy(id = "canonical"))), fromCache = true)
        assertEquals(listOf("canonical"), state.value.conversations.map { it.id })
        assertEquals("canonical", state.value.visibleThreadId)
        assertEquals("canonical", state.value.queuedSends.single().threadId)
        assertEquals("canonical", pending["request"])
    }

    @Test fun discoveryMigratesCachedHistoryAndQueuedSends() {
        val old = WireThread(id = "old", title = "Alex", address = "alex@example.com", messages = listOf(local.copy(threadId = "old")))
        state.value = state.value.copy(threads = mapOf(old.id to old), conversations = listOf(old.toSummary()),
            discoveryRequestId = "discover", queuedSends = listOf(QueuedSend("request", old.id, "Hello")))
        pending["request"] = old.id
        WatchRepository.onGroups(GroupsResult(requestId = "discover", chats = listOf(old.toSummary().copy(id = "canonical"))))
        assertEquals(setOf("canonical"), state.value.threads.keys)
        assertEquals("canonical", state.value.threads.getValue("canonical").messages.single().threadId)
        assertEquals("canonical", state.value.queuedSends.single().threadId)
        assertEquals("canonical", pending["request"])
    }

    @Test fun aliasMigrationPreservesLocalReadWithoutMergingGroups() {
        val old = WireThread(id = "old", title = "Alex", address = "alex@example.com", messages = listOf(local.copy(id = "history")))
        val summaryOnly = old.toSummary().copy(id = "other-old")
        val group = old.toSummary().copy(id = "group", isGroup = true)
        state.value = state.value.copy(threads = mapOf(old.id to old), conversations = listOf(old.toSummary(), summaryOnly, group))
        WatchRepository.markReadLocally(summaryOnly.id)
        WatchRepository.onThread(WireThread(id = "canonical", title = "Alex", address = old.address, unread = true,
            messages = listOf(local.copy(id = "incoming", threadId = "canonical", fromMe = false, timestamp = 2000))), connected = false)
        assertEquals(setOf("canonical", "group"), state.value.conversations.map { it.id }.toSet())
        val canonical = state.value.threads.getValue("canonical")
        assertEquals(setOf("history", "incoming"), canonical.messages.map { it.id }.toSet())
        assertTrue(canonical.messages.all { it.threadId == "canonical" })
        assertFalse(canonical.unread)
    }

    @Test fun confirmationWithoutABackendMessageStillMigratesTheNewChatId() {
        val oldId = "new:alex@example.com"
        val thread = WireThread(id = oldId, title = "Alex", address = "alex@example.com", messages = listOf(local.copy(threadId = oldId)))
        state.value = state.value.copy(threads = mapOf(oldId to thread), conversations = listOf(thread.toSummary()),
            visibleThreadId = oldId, sendingThreads = setOf(oldId), queuedSends = emptyList())
        pending["request"] = oldId
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND,
            ok = true, threadId = "canonical"))
        assertEquals(setOf("canonical"), state.value.threads.keys)
        assertEquals("sent", state.value.threads.getValue("canonical").messages.single().status)
        assertEquals("canonical", state.value.visibleThreadId)
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(pending.isEmpty())
    }

    @Test fun replyConfirmationMigratesAndReplacesOnlyItsExactLocalBubble() {
        val oldId = "old"
        val other = local.copy(id = "local-other", threadId = oldId, status = "queued")
        val thread = WireThread(id = oldId, title = "Alex", address = "alex@example.com",
            messages = listOf(local.copy(threadId = oldId), other))
        state.value = state.value.copy(threads = mapOf(oldId to thread), conversations = listOf(thread.toSummary()),
            sendingThreads = setOf(oldId), queuedSends = listOf(QueuedSend("other", oldId, "Hello")))
        pending["request"] = oldId
        val confirmation = ActionResult(requestId = "request", action = Protocol.ACTION_REPLY, ok = true,
            threadId = "canonical", message = local.copy(id = "backend", threadId = "canonical"))
        WatchRepository.onActionResult(confirmation)
        WatchRepository.onActionResult(confirmation)
        assertEquals(setOf("local-other", "backend"), state.value.threads.getValue("canonical").messages.map { it.id }.toSet())
        assertEquals(2, state.value.threads.getValue("canonical").messages.size)
        assertEquals("canonical", state.value.queuedSends.single().threadId)
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(pending.isEmpty())
    }

    @Test fun failedReplyResultUsesItsPendingTargetEvenWhenThePhoneReturnsAnotherId() {
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_REPLY,
            ok = false, threadId = "canonical", error = "Not confirmed", retryable = true))
        assertEquals("failed", status())
        assertEquals("Not confirmed", state.value.error)
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(pending.isEmpty())
    }

    @Test fun missingTransportCallbackIsNotRequeued() {
        assertTrue(WatchRepository.prepareSendDispatch("request"))
        WatchRepository.onSendDispatched("request", "chat", local.id, null)
        assertEquals("sending", status())
        assertTrue(state.value.queuedSends.isEmpty())
        assertEquals("chat", pending["request"])
        confirm()
        assertEquals("sent", status())
        assertTrue(state.value.queuedSends.isEmpty())
    }

    @Test fun definiteTransportFailureMakesTheDurableDispatchReplayableAgain() {
        assertTrue(WatchRepository.prepareSendDispatch("request"))
        assertTrue(state.value.queuedSends.single().dispatching)
        WatchRepository.onSendDispatched("request", "chat", local.id, false)
        assertFalse(state.value.queuedSends.single().dispatching)
        assertEquals("queued", status())
    }

    private fun restartRepository() {
        WatchRepository::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(null, false)
        pending.clear()
        WatchRepository.attach(context)
    }

    @Test fun restartNeverReplaysAnUncertainDispatchOrRestoresPatchCapability() {
        state.value = state.value.copy(conversations = listOf(state.value.threads.getValue("chat").toSummary()), directBridge = true)
        assertTrue(WatchRepository.prepareSendDispatch("request"))
        context.getSharedPreferences("openbubbles_wear", Context.MODE_PRIVATE).edit().putBoolean("direct_bridge", true).commit()
        restartRepository()
        assertFalse(state.value.directBridge)
        assertEquals("unconfirmed", status())
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(state.value.error!!.contains("avoid a duplicate"))
    }

    @Test fun disconnectAndCachedSyncCannotReenableThePatch() {
        state.value = state.value.copy(directBridge = true, connected = true, reachable = true)
        WatchRepository.onPeerDisconnected()
        assertFalse(state.value.directBridge)
        WatchRepository.onPeerConnected()
        assertFalse(state.value.directBridge)
        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = false, directBridge = true), fromCache = true)
        assertFalse(state.value.directBridge)
        WatchRepository.onPong(PongPayload(relayEnabled = false, directBridge = true))
        assertTrue(state.value.directBridge)
        WatchRepository.onSync(SyncPayload(generatedAt = 3000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = false), fromCache = true)
        assertTrue(state.value.directBridge)
    }

    @Test fun newChatPlaceholderNeedsTheLiveWearPatchToQueueItsFirstSend() {
        state.value = state.value.copy(directBridge = true, relayEnabled = true, sendingThreads = emptySet(), queuedSends = emptyList())
        val id = WatchRepository.findChatByAddress("new@example.com")!!
        WatchRepository.onPeerDisconnected()
        assertFalse(state.value.canReplyTo(id))
        assertFalse(WatchRepository.sendReply(id, "Hello"))
        assertTrue(state.value.queuedSends.isEmpty())
    }

    @Test fun freshSummaryReplyAvailabilityOverridesStaleCachedFlags() {
        val cached = WireThread(id = "chat", title = "Alex", canReply = false)
        state.value = state.value.copy(threads = mapOf("chat" to cached), conversations = listOf(cached.toSummary().copy(canReply = true)),
            relayEnabled = true, queuedSends = emptyList(), sendingThreads = emptySet())
        assertTrue(state.value.canReplyTo("chat"))
        assertTrue(WatchRepository.sendReply("chat", "Saved reply"))
        state.value = state.value.copy(threads = mapOf("chat" to cached.copy(canReply = true)),
            conversations = listOf(cached.toSummary()))
        assertFalse(state.value.canReplyTo("chat"))
    }

    @Test fun threadTimeoutClearsLoadingEvenWhenCachedHistoryExists() {
        threadRequests["chat"] = "load"
        state.value = state.value.copy(requestingThreads = setOf("chat"))
        WatchRepository.failThreadRequest("chat", "load", "Timed out")
        assertTrue(state.value.requestingThreads.isEmpty())
        assertTrue(threadRequests.isEmpty())
        assertEquals("Timed out", state.value.error)
        assertTrue(state.value.threads.containsKey("chat"))
    }

    @Test fun completedOrOlderRequestTimeoutCannotClearANewerRequestOrOverwriteItsNotice() {
        threadRequests["chat"] = "old"
        state.value = state.value.copy(requestingThreads = setOf("chat"))
        WatchRepository.onThread(state.value.threads.getValue("chat"), connected = false)
        threadRequests["chat"] = "new"
        state.value = state.value.copy(requestingThreads = setOf("chat"), error = "Keep this")
        WatchRepository.failThreadRequest("chat", "old", "Stale timeout", unreachable = true)
        assertEquals(setOf("chat"), state.value.requestingThreads)
        assertEquals("new", threadRequests["chat"])
        assertEquals("Keep this", state.value.error)
    }

    @Test fun threadErrorClearsPendingRequestsAndTheirLaterTimeoutsAreIgnored() {
        threadRequests["chat"] = "load"
        threadRequests["other"] = "other-load"
        state.value = state.value.copy(requestingThreads = setOf("chat", "other"))
        WatchRepository.onThreadPayload(ThreadPayload(error = "Backend unavailable"))
        WatchRepository.failThreadRequest("chat", "load", "Stale timeout")
        assertTrue(state.value.requestingThreads.isEmpty())
        assertTrue(threadRequests.isEmpty())
        assertEquals("Backend unavailable", state.value.error)
    }

    @Test fun notificationRemoteInputUsesTheSameDirectSendOutbox() {
        pending.clear()
        state.value = state.value.copy(directBridge = true, relayEnabled = true, threads = emptyMap(),
            conversations = listOf(WireThread(id = "summary", title = "Alex", address = "alex@example.com", canSend = true).toSummary()),
            queuedSends = emptyList(), sendingThreads = emptySet())
        val intent = Intent(context, WatchNotificationReceiver::class.java)
            .setAction(WatchNotificationReceiver.ACTION_REPLY)
            .putExtra(WatchNotificationReceiver.EXTRA_THREAD_ID, "summary")
        RemoteInput.addResultsToIntent(arrayOf(RemoteInput.Builder(WatchNotificationReceiver.KEY_REPLY).build()), intent,
            Bundle().apply { putCharSequence(WatchNotificationReceiver.KEY_REPLY, "  From notification  ") })
        WatchNotificationReceiver().onReceive(context, intent)
        assertEquals("From notification", state.value.queuedSends.single().text)
        assertEquals("summary", state.value.queuedSends.single().threadId)
        assertEquals("From notification", state.value.threads.getValue("summary").messages.single().text)
    }

    @Test fun syncAndDiscoveryDoNotRestoreUnreadBadgesForALocallyReadChat() {
        val summary = WireThread(id = "chat", title = "Alex", unread = true,
            messages = listOf(local.copy(id = "inbound", fromMe = false))).toSummary()
        state.value = state.value.copy(conversations = listOf(summary))
        WatchRepository.markReadLocally("chat")
        WatchRepository.onSync(SyncPayload(generatedAt = 2000, phoneName = "Phone", bridgeVersion = "test",
            relayEnabled = false, conversations = listOf(summary)), fromCache = true)
        assertFalse(state.value.conversations.single().unread)
        state.value = state.value.copy(discoveryRequestId = "discover", directBridge = true)
        WatchRepository.onGroups(GroupsResult(requestId = "discover", chats = listOf(summary)))
        assertFalse(state.value.conversations.single().unread)
    }

    @Test fun transportFailureClearsTheLivePatchCapabilityAndPendingLoads() {
        state.value = state.value.copy(directBridge = true, connected = true, reachable = true, requestingThreads = setOf("chat"))
        threadRequests["chat"] = "load"
        WatchRepository.failThreadRequest("chat", "load", "Phone unreachable", unreachable = true)
        assertFalse(state.value.directBridge)
        assertFalse(state.value.phoneOnline)
        assertTrue(state.value.requestingThreads.isEmpty())
        assertEquals("Phone unreachable", state.value.error)
    }

    @Test fun unconfirmedSendTimeoutNeverReplaysAndALateResultCanStillConfirmIt() {
        WatchRepository.onSendDispatched("request", "chat", local.id, null)
        WatchRepository.onSendTimedOut("request", local.id)
        assertEquals("unconfirmed", status())
        assertTrue(state.value.queuedSends.isEmpty())
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(pending.isEmpty())
        assertTrue(state.value.error!!.contains("avoid a duplicate"))
        confirm()
        assertEquals("sent", status())
        WatchRepository.onSendTimedOut("request", local.id)
        assertEquals("sent", status())
        assertNull(state.value.error)
    }

    @Test fun migrationDuringTransportKeepsThePendingSendOnItsCanonicalId() {
        val oldId = "new:alex@example.com"
        val thread = WireThread(id = oldId, title = "Alex", address = "alex@example.com", messages = listOf(local.copy(threadId = oldId)))
        state.value = state.value.copy(threads = mapOf(oldId to thread), conversations = listOf(thread.toSummary()),
            queuedSends = listOf(QueuedSend("request", oldId, "Hello")), sendingThreads = setOf(oldId))
        pending["request"] = oldId
        assertTrue(WatchRepository.prepareSendDispatch("request"))
        WatchRepository.onThread(WireThread(id = "canonical", title = "Alex", address = thread.address), connected = false)
        WatchRepository.onSendDispatched("request", oldId, local.id, null)
        assertEquals("canonical", pending["request"])
        assertEquals("sending", state.value.threads.getValue("canonical").messages.single().status)
        assertEquals(setOf("canonical"), state.value.sendingThreads)
        assertTrue(state.value.queuedSends.isEmpty())
    }

    @Test fun directHistoryReplacesAllOldNotificationIdsWithoutCollapsingRepeatedBackendMessages() {
        val derived = Protocol.messageId("chat", 1000, "Alex", "Hello")
        val old = WireThread("chat", "Alex", messages = listOf(message(derived, 1), message("$derived-1")))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        val actual = listOf(message("guid-1"), message("guid-2"))
        WatchRepository.onThread(old.copy(messages = actual, directHistory = true), connected = false)
        assertEquals(actual, state.value.threads.getValue("chat").messages)
        assertTrue(state.value.threads.getValue("chat").directHistory)
    }

    @Test fun directHistoryRemovesDeletionsAndEditsItsWindowWhilePreservingOlderBackendGuids() {
        val old = WireThread("chat", "Alex", directHistory = true, messages = listOf(
            message("older", 1), message("m-not-a-notification-hash", 2),
            message("edited", text = "Original"), message("deleted", 1001)))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(messages = listOf(message("edited", text = "Corrected"))), connected = false)
        val merged = state.value.threads.getValue("chat").messages
        assertEquals(listOf("older", "m-not-a-notification-hash", "edited"), merged.map { it.id })
        assertEquals("Corrected", merged.last().text)
    }

    @Test fun eightyMessageSnapshotDoesNotDiscardOlderGuidHistory() {
        val old = WireThread("chat", "Alex", directHistory = true, messages = listOf(message("older", 1)))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        val recent = List(80) { message("guid-$it", 1000L + it) }
        WatchRepository.onThread(old.copy(messages = recent), connected = false)
        assertEquals(listOf(message("older", 1)) + recent, state.value.threads.getValue("chat").messages)
    }

    @Test fun authoritativeCachedDeletionCanMoveLastActivityBackward() {
        val old = WireThread("chat", "Alex", directHistory = true, updatedAt = 2000,
            messages = listOf(message("kept"), message("deleted-latest", 2000)))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(updatedAt = 1000, messages = listOf(message("kept"))), connected = false)
        assertEquals(listOf("kept"), state.value.threads.getValue("chat").messages.map { it.id })
        WatchRepository.onThread(old.copy(updatedAt = 0, messages = emptyList()), connected = false)
        assertTrue(state.value.threads.getValue("chat").messages.isEmpty())
    }

    @Test fun authoritativeEmptyHistoryRemovesRemoteMessagesButKeepsUnmatchedOptimisticSends() {
        val queued = local.copy(status = "queued")
        val sending = local.copy(id = "local-other", text = "Other")
        val optimistic = local.copy(id = "auto-pending", status = "sent")
        val old = WireThread("chat", "Alex", messages = listOf(message("real"),
            message(Protocol.messageId("chat", 1000, "Alex", "Hello")), queued, sending, optimistic))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(messages = emptyList(), directHistory = true), connected = false)
        assertEquals(setOf(queued.id, sending.id, optimistic.id), state.value.threads.getValue("chat").messages.map { it.id }.toSet())
    }

    @Test fun authoritativeHistoryPreservesMediaForTheSameRealIdInsideTheReplacementWindow() {
        val photo = message("guid-photo").copy(attachment = true, mediaId = "cached-photo", mediaMime = "image/jpeg",
            mediaWidth = 300, mediaHeight = 200, mediaSize = 1024,
            sourceUri = "content://com.openbubbles.messaging.wear.media/photo")
        val old = WireThread("chat", "Alex", messages = listOf(photo), directHistory = true)
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(messages = listOf(message(photo.id, text = "Updated caption"))), connected = false)
        assertEquals(photo.copy(text = "Updated caption"), state.value.threads.getValue("chat").messages.single())
    }

    @Test fun phoneCacheAt240MessagesCannotEvictAnUnmatchedQueuedLocalSend() {
        val queued = local.copy(timestamp = 0, status = "queued")
        val old = WireThread("chat", "Alex", messages = listOf(queued))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(directHistory = true,
            messages = List(240) { message("guid-$it", 1L + it) }), connected = false)
        val merged = state.value.threads.getValue("chat").messages
        assertEquals(220, merged.size)
        assertEquals(queued, merged.first())
        assertEquals("guid-239", merged.last().id)
    }

    @Test fun partialUpdatesPreserveExistingHistoryAndItsDirectMarker() {
        val old = WireThread("chat", "Alex", directHistory = true,
            messages = listOf(message("older", 1), message("newer", 2000)))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onThread(old.copy(messages = listOf(message("delta")), directHistory = false), connected = false)
        val merged = state.value.threads.getValue("chat")
        assertEquals(listOf("older", "delta", "newer"), merged.messages.map { it.id })
        assertTrue(merged.directHistory)
    }

    @Test fun sendConfirmationIsPartialAndCannotDeleteNewerCachedBackendHistory() {
        val other = local.copy(id = "local-other", text = "Other", status = "queued")
        val old = WireThread("chat", "Alex", directHistory = true,
            messages = listOf(message("older", 1), local, other, message("newer", 2000)))
        state.value = state.value.copy(threads = mapOf("chat" to old))
        WatchRepository.onActionResult(ActionResult(requestId = "request", action = Protocol.ACTION_SEND, ok = true,
            threadId = "chat", message = local.copy(id = "confirmed-guid")))
        val merged = state.value.threads.getValue("chat")
        assertEquals(setOf("older", "confirmed-guid", "local-other", "newer"), merged.messages.map { it.id }.toSet())
        assertTrue(merged.directHistory)
        assertTrue(state.value.sendingThreads.isEmpty())
        assertTrue(state.value.queuedSends.isEmpty())
    }

    @Test fun canonicalAuthoritativeHistoryAlsoDiscardsNotificationIdsMigratedFromAnAlias() {
        val old = WireThread("old", "Alex", address = "alex@example.com", messages = listOf(
            message(Protocol.messageId("old", 1, "Alex", "Hello"), 1).copy(threadId = "old"), local.copy(status = "queued", threadId = "old")))
        state.value = state.value.copy(threads = mapOf("old" to old), conversations = listOf(old.toSummary()))
        WatchRepository.onThread(old.copy(id = "chat", directHistory = true, messages = listOf(message("backend"))), connected = false)
        assertEquals(setOf("chat"), state.value.threads.keys)
        assertEquals(setOf("backend", local.id), state.value.threads.getValue("chat").messages.map { it.id }.toSet())
        assertTrue(state.value.threads.getValue("chat").messages.all { it.threadId == "chat" })
    }

    @Test fun correlatedThreadErrorClearsOnlyItsMatchingLoad() {
        threadRequests["chat"] = "load"
        threadRequests["other"] = "other-load"
        state.value = state.value.copy(requestingThreads = setOf("chat", "other"))
        WatchRepository.onThreadPayload(ThreadPayload(requestedThreadId = "chat", error = "Chat unavailable"))
        assertEquals(setOf("other"), state.value.requestingThreads)
        assertEquals(mapOf("other" to "other-load"), threadRequests)
        assertEquals("Chat unavailable", state.value.error)
        WatchRepository.failThreadRequest("chat", "load", "Stale timeout")
        assertEquals("Chat unavailable", state.value.error)
    }

    @Test fun correlatedCachedThreadWithRefreshErrorKeepsBodyAndReportsErrorWithoutMarkingFresh() {
        val cached = WireThread("chat", "Group", isGroup = true, messages = listOf(
            message("cached-group", 1, "Failed group body")
        ))
        threadRequests["chat"] = "load"
        threadRequests["other"] = "other-load"
        state.value = state.value.copy(
            threads = mapOf("chat" to cached),
            requestingThreads = setOf("chat", "other"),
            lastSyncAt = 1234L
        )

        WatchRepository.onThreadPayload(ThreadPayload(
            requestedThreadId = "chat",
            thread = cached,
            error = "OpenBubbles history unavailable"
        ))

        assertEquals("Failed group body", state.value.threads.getValue("chat").messages.single().text)
        assertEquals("OpenBubbles history unavailable", state.value.error)
        assertEquals(setOf("other"), state.value.requestingThreads)
        assertEquals(mapOf("other" to "other-load"), threadRequests)
        assertEquals(1234L, state.value.lastSyncAt)
    }

    @Test fun erroredCachedHistoryCannotRemoveANewerFailedGroupMessage() {
        val older = message("older", 1, "Earlier message")
        val failed = message("failed-group", 2, "Missing group message").copy(fromMe = true, status = "failed")
        val current = WireThread("chat", "Group", isGroup = true, directHistory = true,
            updatedAt = 2, messages = listOf(older, failed))
        state.value = state.value.copy(threads = mapOf("chat" to current))

        WatchRepository.onThreadPayload(ThreadPayload(requestedThreadId = "chat",
            thread = current.copy(messages = listOf(older), updatedAt = 1), error = "History lookup failed"))

        assertEquals(listOf("older", "failed-group"), state.value.threads.getValue("chat").messages.map { it.id })
        assertEquals("failed", status("failed-group"))
        assertEquals("History lookup failed", state.value.error)
    }

    @Test fun successfulThreadPayloadClearsAnOlderError() {
        state.value = state.value.copy(error = "Previous refresh failed")

        WatchRepository.onThreadPayload(ThreadPayload(
            requestedThreadId = "chat",
            thread = WireThread("chat", "Alex")
        ))

        assertNull(state.value.error)
    }

    @Test fun lateCorrelatedErrorCannotClearAnotherLoadOrReplaceItsNotice() {
        threadRequests["other"] = "other-load"
        state.value = state.value.copy(requestingThreads = setOf("other"), error = "Keep this")
        WatchRepository.onThreadPayload(ThreadPayload(requestedThreadId = "chat", error = "Stale error"))
        assertEquals(setOf("other"), state.value.requestingThreads)
        assertEquals(mapOf("other" to "other-load"), threadRequests)
        assertEquals("Keep this", state.value.error)
    }

    @Test fun correlatedCanonicalReplyClearsOriginalAndCanonicalLoadsWithoutTouchingOtherChats() {
        val old = WireThread("original", "Alex")
        state.value = state.value.copy(threads = emptyMap(), conversations = listOf(old.toSummary()),
            visibleThreadId = old.id, requestingThreads = setOf(old.id, "chat", "other"))
        threadRequests[old.id] = "original-load"
        threadRequests["chat"] = "canonical-load"
        threadRequests["other"] = "other-load"
        WatchRepository.onThreadPayload(ThreadPayload(requestedThreadId = old.id,
            thread = WireThread("chat", "Alex", directHistory = true, messages = listOf(message("guid")))))
        assertEquals(setOf("other"), state.value.requestingThreads)
        assertEquals(mapOf("other" to "other-load"), threadRequests)
        assertEquals(listOf("chat"), state.value.conversations.map { it.id })
        assertEquals("chat", state.value.visibleThreadId)
        assertEquals("chat", WatchNavigation.openThread.value)
        WatchRepository.failThreadRequest(old.id, "original-load", "Stale timeout")
        assertNull(state.value.error)
    }

    @Test fun legacySuccessfulThreadReplyStillLeavesUnrelatedLoadsPending() {
        threadRequests["chat"] = "load"
        threadRequests["other"] = "other-load"
        state.value = state.value.copy(requestingThreads = setOf("chat", "other"))
        WatchRepository.onThreadPayload(ThreadPayload(thread = WireThread("chat", "Alex")))
        assertEquals(setOf("other"), state.value.requestingThreads)
        assertEquals(mapOf("other" to "other-load"), threadRequests)
    }
}
