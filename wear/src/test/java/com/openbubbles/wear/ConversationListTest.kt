package com.openbubbles.wear

import com.openbubbles.wear.protocol.ThreadSummary
import org.junit.Assert.*
import org.junit.Test

class ConversationListTest {
    private val dm = ThreadSummary(id = "first", title = "Alex", address = "+15551234567", lastTimestamp = 1000)

    @Test fun localNumberMatchesCountryCodeAndDistinctSameServiceGroupsSurvive() {
        val local = dm.copy(id = "rcs", address = "(555) 123-4567", transport = "RCS")
        val apple = dm.copy(transport = "iMessage")
        val team = dm.copy(id = "team", isGroup = true, transport = "iMessage",
            participants = listOf("+15551234567", "+15557654321"))
        val family = team.copy(id = "family")
        val rows = WatchState(conversations = listOf(apple, local, team, family)).conversationsForDisplay
        assertEquals(setOf(apple.id, team.id, family.id), rows.map { it.id }.toSet())
    }

    @Test fun sameRecipientHasOneRowWithoutChangingTheUnderlyingDirectory() {
        val latest = dm.copy(id = "second", address = "tel:+1 (555) 123-4567", lastTimestamp = 2000)
        val state = WatchState(conversations = listOf(dm, latest))
        assertEquals(listOf(latest), state.conversationsForDisplay)
        assertEquals(listOf(dm, latest), state.conversations)
        assertEquals(listOf(latest), state.directChats)
    }

    @Test fun unreadNativeChatWinsSoTheRowOpensTheConversationThatNeedsReading() {
        val unread = dm.copy(unread = true)
        val newerRead = dm.copy(id = "second", lastTimestamp = 2000)
        assertEquals(unread, WatchState(conversations = listOf(newerRead, unread)).conversationsForDisplay.single())
    }

    @Test fun sameNamesDifferentRecipientsGroupsAndUnknownAddressesStaySeparate() {
        val other = dm.copy(id = "other", address = "+15557654321")
        val group = dm.copy(id = "group", isGroup = true)
        val anotherGroup = group.copy(id = "another-group")
        val unknown = dm.copy(id = "unknown", address = null)
        val anotherUnknown = unknown.copy(id = "another-unknown")
        val entries = listOf(dm, other, group, anotherGroup, unknown, anotherUnknown)
        val state = WatchState(conversations = entries)
        assertEquals(entries.map { it.id }.toSet(), state.conversationsForDisplay.map { it.id }.toSet())
        assertEquals(2, state.groups.size)
    }

    @Test fun singleParticipantAndEmailFormattingIdentifyTheSameRecipient() {
        val first = dm.copy(address = null, participants = listOf("Alex@Example.com"))
        val latest = dm.copy(id = "second", address = "mailto:alex@example.com", lastTimestamp = 2000)
        assertEquals(listOf(latest), WatchState(conversations = listOf(first, latest)).conversationsForDisplay)
    }

    @Test fun sameRecipientOnDifferentTransportsKeepsSeparateRows() {
        val imessage = dm.copy(id = "sms", transport = "SMS")
        val rcs = dm.copy(id = "rcs", transport = "RCS", lastTimestamp = 2000)
        val state = WatchState(conversations = listOf(imessage, rcs))
        assertEquals(setOf("sms", "rcs"), state.conversationsForDisplay.map { it.id }.toSet())
    }

    @Test fun sameRecipientSameTransportStillCollapsesToLatestRow() {
        val first = dm.copy(transport = "RCS")
        val latest = dm.copy(id = "second", transport = "RCS", lastTimestamp = 2000)
        assertEquals(listOf(latest), WatchState(conversations = listOf(first, latest)).conversationsForDisplay)
    }

    @Test fun transportlessLegacySummaryDoesNotCompeteWithOneCurrentRoute() {
        val legacy = dm.copy(id = "legacy", transport = null, lastTimestamp = 3000)
        val current = dm.copy(id = "current", transport = "iMessage", lastTimestamp = 1000)
        assertEquals(listOf(current), WatchState(conversations = listOf(legacy, current)).conversationsForDisplay)
        assertEquals(listOf(current), WatchState(conversations = listOf(legacy, current)).directChats)
    }

    @Test fun transportlessLegacySummaryStaysWhenCurrentRoutesAreAmbiguous() {
        val legacy = dm.copy(id = "legacy", transport = null)
        val sms = dm.copy(id = "sms", transport = "SMS")
        val rcs = dm.copy(id = "rcs", transport = "RCS")
        assertEquals(setOf("legacy", "sms", "rcs"),
            WatchState(conversations = listOf(legacy, sms, rcs)).conversationsForDisplay.map { it.id }.toSet())
    }

    @Test fun rcsCopyIsHiddenOnlyWhenAnExactRecipientImessageRowExists() {
        val imessage = dm.copy(id = "imessage", transport = "iMessage", lastTimestamp = 1_000)
        val rcs = dm.copy(id = "rcs", transport = "RCS", lastTimestamp = 2_000)
        val differentRecipient = rcs.copy(id = "other-rcs", address = "+15557654321")
        val state = WatchState(conversations = listOf(imessage, rcs, differentRecipient))

        assertEquals(setOf("imessage", "other-rcs"), state.conversationsForDisplay.map { it.id }.toSet())
        assertEquals(3, state.conversations.size)
    }

    @Test fun phoneNumbersWithAndWithoutInternationalPrefixShareCanonicalIdentity() {
        val imessage = dm.copy(id = "imessage", address = "+1 (555) 123-4567", transport = "iMessage")
        val rcs = dm.copy(id = "rcs", address = "1 555 123 4567", transport = "RCS", lastTimestamp = 2000)
        assertEquals(listOf(imessage), WatchState(conversations = listOf(imessage, rcs)).conversationsForDisplay)
    }

    @Test fun fullGroupRosterCollapsesAliasesButTruncatedRosterNeverMatches() {
        val group = dm.copy(id = "group-a", isGroup = true,
            participants = listOf("+1 (555) 123-4567", "alice@example.com", "+1 555 765 4321"),
            transport = "iMessage")
        val alias = group.copy(id = "group-b", participants = listOf("alice@example.com", "+15551234567", "+15557654321"),
            transport = "RCS", lastTimestamp = 2000)
        assertEquals(listOf(group), WatchState(conversations = listOf(group, alias)).conversationsForDisplay)

        val truncated = alias.copy(participants = listOf("alice@example.com", "+15551234567", "Group …"))
        assertEquals(2, WatchState(conversations = listOf(group, truncated)).conversationsForDisplay.size)
        val capped = alias.copy(participants = List(12) { "+1555${it.toString().padStart(7, '0')}" })
        assertEquals(2, WatchState(conversations = listOf(group, capped)).conversationsForDisplay.size)
    }
}
